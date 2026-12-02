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
- **`FirCascadeCallChecker`**: Walks `containingDeclarations` innermost-outward to enforce call-graph coloring (including transitive interface overrides) — `@Cascade` and `cascadeLeaf` functions (including `BatchLoader.load`/`loadAll`, `cascadeBatch`/`cascadeBatchAll`, `WarmStream.collectToList`, and `@Cascade randomAccessStream`) may only be called from another `@Cascade` function or inside the `block` / `transform` / `fetch` lambda of `cascade { ... }`, `cascadeProfiled { ... }`, `cascadeMap { ... }`, or `randomAccessStream { ... }`, stepping only through `InlineStatus.Inline` lambdas (never leaking across non-inline lambdas, non-`@Cascade` sibling lambda parameters, or local classes).
- **`FirCascadeSafetyChecker`**: Enforces pure-DAG and structured-concurrency safety by rejecting:
  - `suspend`, `inline`, and `vararg` modifiers on `@Cascade` / `cascadeLeaf` functions, as well as `@Cascade` overrides of non-`@Cascade` base methods.
  - Non-expression-body `cascadeLeaf { ... }` calls and unannotated non-private `cascadeLeaf` functions.
  - Non-lambda-literal arguments passed to `cascade`, `cascadeProfiled`, `cascadeMap`, or `@Cascade randomAccessStream` (resolved via `resolvedArgumentMapping` so named arguments work in any order).
  - Mutable `var` reassignment inside pure `@Cascade` DAG wiring (imperative local `var` mutation remains allowed inside `cascadeLeaf { ... }` suspend lambdas).
  - Direct and mutual recursion among `@Cascade` functions (including cross-file lambda cycles caught in IR).
  - Callable references (`::fn`) to `@Cascade` functions (including transitive overrides).
  - Swallowing `CancellationException` (explicit or via broad/typealiased `Exception`/`Throwable`/`RuntimeException`/`IllegalStateException` catches without a live rethrow), raw `withTimeout`, and eager `Flow.toList()` inside `cascadeLeaf { ... }` blocks.

### 2. Backend (IR) Lowering Passes
Passes run in deterministic order inside `CascadeIrGenerationExtension`:

1. **Acyclic Call-Graph Check & Pre-Lowering Snapshot**: Verifies module-wide call-graph acyclicity across all `@Cascade` (including transitive overrides and lambda bodies) and implicit `= cascadeLeaf { ... }` functions, and records pre-lowering signatures and edges for `CascadeIrVerifier`.
2. **`CascadeDagExporter` (optional)**: When `dagOutputDir` is configured by the Gradle plugin, exports per-source-file incremental static DAG metadata JSON (`<module>-<hash>.cascade-dag.json`, including transitive `@Cascade` overrides) for `cascadeDagDiagram`.
3. **`CascadePureDagLowering`** (decomposed across `CascadeIrSymbols`, `CascadeIrBuilders`, `CascadeStructLowering`, `CascadeControlFlowLowering`, `CascadeLazyReadRewriter`, and `CascadePureDagLowering`):
   - Rewrites `@Cascade` and implicit `cascadeLeaf` functions (including transitive overrides, local nested `@Cascade` functions, `Unit`-returning functions without explicit `return`, and extension receivers) to return `LazyValue<T>`, lift regular & extension-receiver parameters to `LazyValue<P>`, and thread hidden `$context: GraphContext`.
   - Lowers `cascadeLeaf { ... }` (external `suspend` RPC/I/O leaves outside the `GraphContext`) into `$context.node(location, prefetch = ...) { ... }` wrapped in automatic request-scoped `memoizeLazyValue(...)` (no `@Memoize` annotation required). Because memoization computes its cache key from the full argument tuple, **all parameters of a `cascadeLeaf` (or `@Memoize`) function are pulled in parallel whenever its returned value is demanded**, whether or not they are used in the body (pruned leaves never evaluate any parameters).
   - Lowers `Pair`, `Triple`, `to`, and pure `data class` constructors (excluding data classes with `init { ... }` validation blocks, and remapping dependent constructor default arguments) into `LazyProduct<T>`, rewriting field/destructuring reads into `projectLazyField(...)` so unread sibling fields are never evaluated.
   - Lowers `if`/`when` (including nested early-return fallthroughs and `IMPLICIT_COERCION_TO_UNIT`-wrapped branches) into lazy selector nodes that evaluate only the first condition unconditionally and pull only the taken branch; lowers `try`/`catch`/`finally` with transparent `CascadeExecutionException` cause unwrapping for domain catches; hoists outer `lazyVars` captured by non-inline non-suspend lambdas and SAM conversions.
   - Lowers built-in `@Cascade` runtime primitives directly against `$context`: `cascadeMap { ... }`, `tapWithLazy(...)` (including `computeMetric` closures capturing outer `lazyVars`), `BatchLoader.load`/`loadAll` and `cascadeBatch`/`cascadeBatchAll` (with automatic per-request `MemoSlot` deduplication), `WarmStream.collectToList`, and `@Cascade randomAccessStream { ... }` (alongside `randomAccessStreamSuspend` for external `suspend` RPC blocks).
   - Lowers default parameters referencing earlier parameters, lazy dispatch receivers (without eagerly prefetching unused arguments), and opt-in `@Memoize` on composite (non-leaf) `@Cascade` functions (keyed by full recursive `IrType` signature ID + receiver & resolved arguments with fresh per-return IR nodes).
   - Lowers `cascade { ... }` and `cascadeProfiled { ... }` entry points into `cascadeGraphInternal` / `cascadeGraphProfiledInternal`.
4. **`CascadeIrVerifier` (optional `-P plugin:com.mindphunk.cascade.compiler:verifyIr=true`)**: Extracts real pre/post-lowering IR obligations (module call-graph edges + topological ranks, lowered signatures, per-`GraphContext.node` `prefetch` vs unconditional/conditional-only `.await()` sets across lambdas and catch blocks, `LazyProduct` arities & `projectLazyField` indices, and `@Memoize` / implicit-leaf return coverage & key-tuple arity) and invokes Lean 4's `pure_dag_verify` tactic to machine-check them inside Lean's kernel.

## Runtime Concurrency & Memory Architecture

Every concurrency primitive in `:cascade-runtime` maps 1-to-1 to a state machine in `cascade-proof/CascadeProof.lean`:

- **`LazyValueImpl`**:
  - Stores a `@Volatile` `CompletableDeferred<T>?` for a lock-free fast path in `prefetchWithTrace` and synchronous `def.getCompleted()` hot-hit reads in `await()`.
  - Uses `withLock(lock)` (JVM `ReentrantLock`, Native POSIX recursive `pthread_mutex_t`) solely to publish a single `CompletableDeferred<T>` and record trace metadata, then **releases the lock before recursing** into `prefetchDeps()` (eliminating AB-BA monitor deadlocks).
  - Propagates `resultDeferred` cancellation to the background job, completes/cancels `resultDeferred` if post-publish dependency prefetch throws, isolates domain exceptions into `resultDeferred.completeExceptionally(t)`, and never wraps JVM `Error`s.
- **`ValueGateImpl`**:
  - Uses a single `AtomicReference<GateState>` (`RESERVED` -> `OPENED` | `RELEASED`) to guarantee mutual exclusion between `triggerEarlyPrefetch()`/`openAndAwait()` and `releaseUnused()`.
- **`MemoSlot` (`DefaultGraphContext`)**:
  - Backed by `ConcurrentHashMap<MemoizeKey, CompletableDeferred<Any?>>` with a zero-allocation `get` fast path on hot hits.
  - Prevents thundering-herd duplicate execution, caches `null` return values natively, keeps domain failures sticky, and **evicts cancelled slots** (`CancellationException`) while completing with `MemoOwnerCancelledSentinel` so both concurrent live waiters and subsequent callers recover cleanly.
- **`WarmStream` & `GatedEvictingLog`**:
  - Composable Functor (`map`), Applicative (`zip`), `take`/`skip` (with O(1) structural `skip(n)` push-down to `RandomAccessSource`, saturating offset arithmetic, and clamped `TakeWarmStream.skip`).
  - Bounded reference-counted sliding-window buffer discards items immediately when zero consumers hold tickets, clamps late ticket registrations to `baseOffset`, evicts items behind the slowest active ticket (`maxWindowSizeObserved <= 1` for single-consumer streams), uses direct single-consumer continuation handoff outside locks, cancels producers when the last consumer closes, drains all buffered items before surfacing errors, and terminates `append()` cleanly on failure/completion without livelock.
- **`BatchLoader` / `BatchGroupScheduler`**:
  - Coalesces concurrent requests into a single quiescent batch `batchFn(keys)` call (including calls invoked from `withContext(Dispatchers.IO)` and nested `BatchLoader` calls inside `batchFn`), deduplicates identical keys, preserves explicit `null` map values via `containsKey`, isolates partial/failed batches, and cancels all pending `CompletableDeferred` waiters on `CancellationException`.
- **Diagnostics**:
  - `withTraceFrameAndSpan` chains multi-hop `CascadeExecutionException` traces without double-wrapping or wrapping `Error`s, supports optional stall watchdogs (`stallThresholdMs`, `onStall`), and records parent-linked spans with exact await-interval self-time attribution in `CascadeProfiler`.
