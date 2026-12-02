# Cascade Architecture

Cascade (`com.mindphunk.cascade`) is a standalone Kotlin K2 compiler plugin, multiplatform coroutine runtime, Gradle plugin, and Lean 4 formal verification library. Developers write clean, non-suspending `@Cascade` DAG functions alongside `= cascadeLeaf { ... }` async I/O leaves, and Cascade automatically lowers them into a pull-based, lazily evaluated, proactively parallel Applicative Directed Acyclic Graph (DAG).

## Module Layout

| Module | Responsibility |
| :--- | :--- |
| **`:cascade-runtime`** | Multiplatform (JVM, JS, Native) coroutine primitives (`LazyValue`, `LazyProduct`, `ValueGate`, `GraphContext`, `MemoSlot`, `WarmStream`, `GatedEvictingLog`, `RandomAccessSource`, `SideTap`, `BatchLoader` / `BatchGroupScheduler`), annotations (`@Cascade`, `@Memoize`), `CascadeProfiler` (Perfetto JSON + interactive HTML DAG), synthesized `CascadeStackTrace` / `CascadeExecutionException`, and stall watchdog. |
| **`:cascade-compiler`** | Kotlin K2 compiler plugin (`CascadePluginRegistrar`) implementing FIR static checkers (`FirCascadeCallChecker`, `FirCascadeSafetyChecker`), pure non-suspending DAG IR lowering (`CascadePureDagLowering`), static DAG exporter (`CascadeDagExporter`), and Lean 4 translation validator (`CascadeIrVerifier`). |
| **`:cascade-gradle-plugin`** | Gradle `KotlinCompilerPluginSupportPlugin` (`id("com.mindphunk.cascade")`) exposing `cascade { verifyIr = ...; dagDiagramEnabled = ... }` and the `cascadeDagDiagram` task (HTML/SVG/Mermaid diagrams with clickable source links). |
| **`:cascade-example-petshop`** | End-to-end showcase application demonstrating deep O(1) pagination, coalesced batch hydration, per-field `LazyProduct` pruning, `@Memoize` deduplication, `tapWithLazy`, SSE streaming, and Perfetto profiling. |
| **`cascade-proof/`** | Standalone Lean 4 (`4.36.0`) formalization (`CascadeProof.lean`) proving functional, concurrency, error-recovery, deadlock-freedom, and Pure DAG translation-validation invariants with zero `sorry`s. |

## K2 Compiler Pipeline

### 1. Frontend (FIR) Checkers
- **`FirCascadeCallChecker`**: Enforces call-graph coloring (including transitive interface overrides) — `@Cascade` and `cascadeLeaf` functions may only be called from another `@Cascade` function or inside the `block` / `transform` lambda of `cascade { ... }`, `cascadeProfiled { ... }`, or `cascadeMap { ... }`. Calling a `@Cascade` function from plain Kotlin or from a non-lambda argument of `cascade(...)` is a compile-time error.
- **`FirCascadeSafetyChecker`**: Enforces pure-DAG and structured-concurrency safety by rejecting:
  - `suspend` modifiers on `@Cascade` functions or transitive overrides (`CASCADE_CANNOT_BE_SUSPEND`).
  - Non-expression-body `cascadeLeaf { ... }` calls and unannotated non-private `cascadeLeaf` functions.
  - Non-lambda-literal arguments passed to `cascade`, `cascadeProfiled`, or `cascadeMap` (resolved via `resolvedArgumentMapping` so named arguments work in any order).
  - Mutable `var` reassignment inside pure `@Cascade` DAG wiring (imperative local `var` mutation remains allowed inside `cascadeLeaf { ... }` suspend lambdas).
  - Direct and mutual recursion among `@Cascade` functions.
  - Callable references (`::fn`) to `@Cascade` functions.
  - Catching `Exception`, `Throwable`, `RuntimeException`, or `IllegalStateException` without rethrowing the caught `CancellationException` parameter, raw `withTimeout`, and eager `Flow.toList()` inside `cascadeLeaf { ... }` blocks.

### 2. Backend (IR) Lowering Passes
Passes run in deterministic order inside `CascadeIrGenerationExtension`:

1. **Acyclic Call-Graph Check & Pre-Lowering Snapshot**: Verifies module-wide call-graph acyclicity across all `@Cascade` (including transitive overrides) and implicit `= cascadeLeaf { ... }` functions, and records pre-lowering signatures and edges for `CascadeIrVerifier`.
2. **`CascadeDagExporter` (optional)**: When `dagOutputDir` is configured by the Gradle plugin, exports static DAG nodes, edges, and source file/line metadata to JSON for `cascadeDagDiagram`.
3. **`CascadePureDagLowering`**:
   - Rewrites `@Cascade` and implicit `cascadeLeaf` functions (including transitive overrides and extension receivers) to return `LazyValue<T>`, lift regular & extension-receiver parameters to `LazyValue<P>`, and thread hidden `$context: GraphContext` and `$key: Int`.
   - Lowers `cascadeLeaf { ... }` into `$context.node(key, location, prefetch = ...) { ... }` wrapped in automatic request-scoped `memoizeLazyValue(...)` (no `@Memoize` annotation required). Because memoization computes its cache key from the full argument tuple, **all parameters of a `cascadeLeaf` (or `@Memoize`) function are pulled in parallel whenever its returned value is demanded**, whether or not they are used in the body (pruned leaves never evaluate any parameters).
   - Lowers `Pair`, `Triple`, `to`, and `data class` constructors into `LazyProduct<T>` and rewrites field/destructuring reads (`.first`, `.second`, `.prop`, `componentN()`) into `projectLazyField(...)` so unread sibling fields are never evaluated.
   - Lowers `if`/`when` into lazy selector nodes that evaluate only the first condition unconditionally (preserving short-circuit `when` semantics) and pull only the taken branch, and lowers `try`/`catch`/`finally` and bare side-effect statements into lazy DAG nodes sequenced before return.
   - Lowers `cascadeMap { ... }`, `tapWithLazy(...)`, default parameters referencing earlier parameters, lazy dispatch receivers, and opt-in `@Memoize` on composite (non-leaf) `@Cascade` functions (keyed by unique overloaded signature ID + receiver & resolved arguments).
   - Lowers `cascade { ... }` and `cascadeProfiled { ... }` entry points into `cascadeGraphInternal` / `cascadeGraphProfiledInternal`.
4. **`CascadeIrVerifier` (optional `-P plugin:com.mindphunk.cascade.compiler:verifyIr=true`)**: Extracts real pre/post-lowering IR obligations (module call-graph edges + topological ranks, lowered signatures, per-`GraphContext.node` `prefetch` vs unconditional/conditional-only `.await()` sets, `LazyProduct` arities & `projectLazyField` indices, and `@Memoize` return coverage & key-tuple arity) and invokes Lean 4's `pure_dag_verify` tactic to machine-check them inside Lean's kernel.

## Runtime Concurrency & Memory Architecture

Every concurrency primitive in `:cascade-runtime` maps 1-to-1 to a state machine in `cascade-proof/CascadeProof.lean`:

- **`LazyValueImpl`**:
  - Stores a `@Volatile` `CompletableDeferred<T>?` for a lock-free fast path in `prefetchWithTrace` and synchronous `def.getCompleted()` hot-hit reads in `await()`.
  - Uses `synchronized(lock)` solely to publish a single `CompletableDeferred<T>` and record trace metadata, then **releases the lock before recursing** into `prefetchDeps()` (eliminating AB-BA monitor deadlocks).
  - Isolates domain exceptions into `resultDeferred.completeExceptionally(t)` so a fast-failing sibling prefetch never cancels an earlier node (preserving exact sequential exception order) while propagating `CancellationException`.
- **`ValueGateImpl`**:
  - Uses a single `AtomicReference<GateState>` (`RESERVED` -> `OPENED` | `RELEASED`) to guarantee mutual exclusion between `triggerEarlyPrefetch()`/`openAndAwait()` and `releaseUnused()`.
- **`MemoSlot` (`DefaultGraphContext`)**:
  - Backed by `ConcurrentHashMap<MemoizeKey, CompletableDeferred<Any?>>` with a zero-allocation `get` fast path on hot hits.
  - Prevents thundering-herd duplicate execution, caches `null` return values natively, keeps domain failures sticky, and **evicts cancelled slots** (`CancellationException`) so subsequent live callers can recover.
- **`WarmStream` & `GatedEvictingLog`**:
  - Composable Functor (`map`), Applicative (`zip`), `take`/`skip` (with O(1) structural `skip(n)` push-down to `RandomAccessSource` and clamped `TakeWarmStream.skip`).
  - Reference-counted sliding-window buffer discards items immediately when zero consumers hold tickets, evicts items behind the slowest active ticket (`maxWindowSizeObserved <= 1` for single-consumer streams), uses direct single-consumer continuation handoff outside locks, drains all buffered items before surfacing errors, and wakes all parked readers/writers on failure or producer cancellation.
- **`BatchLoader` / `BatchGroupScheduler`**:
  - Coalesces concurrent requests into a single quiescent batch `batchFn(keys)` call, deduplicates identical keys, preserves explicit `null` map values via `containsKey`, isolates partial/failed batches, and cancels all pending `CompletableDeferred` waiters on `CancellationException`.
- **Diagnostics**:
  - `withTraceFrame` chains multi-hop `CascadeExecutionException` traces without double-wrapping, supports optional stall watchdogs (`stallThresholdMs`, `onStall`), and records parent-linked spans in `CascadeProfiler`.
