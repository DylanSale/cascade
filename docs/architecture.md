# Cascade Architecture

Cascade (`com.mindphunk.cascade`) is a standalone Kotlin K2 compiler plugin, coroutine runtime, Gradle plugin, and Lean 4 formal verification library. It lets developers write sequential, idiomatic Kotlin `suspend` functions while automatically lowering them into a pull-based, lazily evaluated, proactively parallel Applicative Directed Acyclic Graph (DAG).

## Module Layout

| Module | Responsibility |
| :--- | :--- |
| **`:cascade-runtime`** | Coroutine primitives (`LazyValue`, `ValueGate`, `GraphContext`, `MemoSlot`, `WarmStream`, `GatedEvictingLog`, `RandomAccessSource`, `SideTap`, `BatchGroupScheduler`), annotations (`@Cascade`, `@Memoize`, `@BatchGroup`), synthesized `CascadeStackTrace` / `CascadeExecutionException`, and stall watchdog. |
| **`:cascade-compiler`** | Kotlin K2 compiler plugin (`CascadePluginRegistrar`) implementing FIR static checkers, DI-agnostic FIR descriptor hooks, multi-pass IR lowerings, and the optional Lean 4 `verifyIr` translation validator (`CascadeIrVerifier`). |
| **`:cascade-gradle-plugin`** | Gradle `KotlinCompilerPluginSupportPlugin` (`id("com.mindphunk.cascade")`) exposing `cascade { verifyIr.set(...) }` configuration. |
| **`cascade-proof/`** | Standalone Lean 4 (`4.36.0`) formalization (`CascadeProof.lean`) proving functional, concurrency, error-recovery, and deadlock-freedom invariants with zero `sorry`s. |

## K2 Compiler Pipeline

### 1. Frontend (FIR) Checkers & Hooks
- **`FirCascadeCallChecker`**: Enforces call-graph coloring — `@Cascade` functions may only be called from another `@Cascade` function or inside a `cascade { ... }` root block. Calling a `@Cascade` function from plain Kotlin produces a compile-time error.
- **`FirCascadeSafetyChecker`**: Prevents structured-concurrency footguns, signature mismatches, and monadic DAG violations inside `@Cascade` functions and `cascade { ... }` lambdas by rejecting:
  - Catching `Exception`, `Throwable`, `RuntimeException`, or `IllegalStateException` without rethrowing `CancellationException`.
  - Raw `withTimeout` calls (which throw `TimeoutCancellationException`, a `CancellationException` subclass).
  - Eager `Flow.toList()` calls (in favor of `collectToList()`).
  - Non-`suspend` `@Cascade` functions and malformed `@BatchGroup` signatures.
  - Monadic `cascadeValue`/`cascadeStream` declarations after `.await()` or dynamic `@Cascade` calls inside Tier-3 data-dependent branches or loops.

### 2. Backend (IR) Lowering Passes
Passes run in deterministic order inside `CascadeIrGenerationExtension`:

1. **`CascadeSignatureLowering`**: Injects hidden intrinsic parameters (`$context: GraphContext`, `$key: Int`) into `@Cascade` functions (including cross-module external stubs and polymorphic interface overrides) and threads `$context` or `currentGraphContext()` at call sites.
2. **`CascadeDemandHoister`**: Splits every `@Cascade` function body into **Phase 1 (Demand Header)** + `$context.sealBlueprints()` + **Phase 2 (Sequential Execution)**:
   - **Tier-1 (Unconditional)**: Top-level `x.await()` calls are hoisted as `x.prefetch($context)` at Line 0 so independent RPCs run concurrently.
   - **Tier-2 (Loop-Invariant Conditional)**: `if`/`else` conditions referencing only immutable parameters or pre-suspension local `val`s are evaluated once into synthetic `val _cascadeCond_N` variables, and branch prefetches are hoisted under conjoined/negated guards (`if (_cascadeCond_N)` / `if (!_cascadeCond_N)`).
   - **Tier-3 (Data-Dependent Gate)**: Branches depending on mutable `var`s or post-suspension results reserve a `ValueGate` (`val _cascadeGate_N = x.reserveGate($context)`) at Line 0 to pin upstream stream tickets without firing RPCs early, inject monotonic positive-conjunction `triggerEarlyPrefetch()` latches where sound, rewrite `.await()` to `.openAndAwait()`, and wrap Phase 2 in `try { ... } finally { _cascadeGate_N.releaseUnused() }` so pinned tickets always flush on untaken or exception paths.
   - **Stream Cursor Hoisting**: Top-level `WarmStream.collect { ... }` calls are hoisted to `val _cascadeCursor_N = stream.openCursor($context)` before `sealBlueprints()` and rewritten to `_cascadeCursor_N.collectWith(...)`.
   - **Control-Flow Safety Guards**: `collectDemands` never hoists demands past an early `return`/`throw`, across short-circuit `&&`/`||`/Elvis `?:` right-hand sides, out of `for`/`while` loops or nested lambdas, or out of `catch`/`finally` blocks.
3. **`CascadeMemoizeLowering`**: Lowers `@Cascade @Memoize` functions to an atomic `MemoSlot` (`acquireMemoSlot` / `completeMemoSlot` / `failMemoSlot`) keyed by `(functionFqName, regularArgs)` within the active `GraphContext`.
4. **`CascadeBatchGroupLowering`**: Lowers `@Cascade @BatchGroup` functions to route requests through `GraphContext.batchQueue(...)` (`BatchGroupScheduler`).
5. **`CascadeIrVerifier` (optional `-P plugin:com.mindphunk.cascade.compiler:verifyIr=true`)**: Snapshots each `@Cascade` function's IR before and after `CascadeDemandHoister`, emits a `.lean` obligation certificate, and invokes Lean 4 with the `cascade_verify` tactic to machine-check equivalence, latch monotonicity, `finally`-scoped gate cleanup, and Phase-1/Phase-2 variable data-race freedom.

## Runtime Concurrency & Memory Architecture

Every concurrency primitive in `:cascade-runtime` maps 1-to-1 to a state machine in `cascade-proof/CascadeProof.lean`:

- **`LazyValueImpl`**:
  - Uses `synchronized(lock)` solely to publish a single `CompletableDeferred<T>` and record trace metadata, then **releases the lock before recursing** into `prefetchDeps()` (eliminating AB-BA monitor deadlocks).
  - Executes `compute(tickets)` inside `context.coroutineScope.launch(CoroutineStart.UNDISPATCHED)` and isolates domain exceptions into `resultDeferred.completeExceptionally(t)` so a fast-failing sibling prefetch never cancels an earlier node (preserving exact sequential exception order) while still rethrowing `CancellationException`.
- **`ValueGateImpl`**:
  - Uses a single `AtomicReference<GateState>` (`RESERVED` -> `OPENED` | `RELEASED`) to guarantee mutual exclusion between `triggerEarlyPrefetch()`/`openAndAwait()` and `releaseUnused()`.
- **`MemoSlot` (`DefaultGraphContext`)**:
  - Backed by `ConcurrentHashMap<MemoizeKey, CompletableDeferred<Any?>>` with a zero-allocation `get` fast path on hot hits.
  - Prevents thundering-herd duplicate execution, caches `null` return values natively, keeps domain failures sticky, and **evicts cancelled slots** (`CancellationException`) so subsequent live callers can recover.
- **`WarmStream` & `GatedEvictingLog`**:
  - Composable Functor (`map`), Applicative (`zip`), and O(1) structural `skip(n)` push-down to `RandomAccessSource`.
  - Reference-counted sliding-window buffer evicts items immediately behind the slowest active ticket (`maxWindowSizeObserved <= 1` for single-consumer streams).
  - `readAt()` drains all buffered items (`index < totalEmitted`) before throwing an upstream `failure`, and `markFailed()` wakes both parked readers (`waiters`) and parked writers (`spaceWaiters`).
- **`BatchGroupScheduler`**:
  - Coalesces concurrent requests within a configurable `windowMs` into a single `batchFn(keys)` call, deduplicating identical keys, isolating partial/failed batches from future windows, and cancelling all pending `CompletableDeferred` waiters if `batchFn` is cancelled.
- **Diagnostics**:
  - `withTraceFrame` chains multi-hop `CascadeExecutionException` traces without double-wrapping and runs an optional stall watchdog (`stallThresholdMs`, `onStall`).
