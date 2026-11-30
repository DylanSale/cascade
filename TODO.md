# Cascade Roadmap & TODO

Prioritized engineering roadmap derived from the gap analysis comparing Cascade against Google QFlow and Haskell Haxl.

## P0 — Immediate High-Impact Priorities

- [x] **Deterministic Round-Based Batching + Single-Key API** *(Inspired by Haskell Haxl)*
  - Add a quiescent-round barrier (`RoundCoordinator`) to `GraphContext` / `BatchGroupScheduler` so concurrent batches flush immediately (`0 ms` timer penalty) once all active tracked graph tasks are suspended waiting on batch queues or `LazyValue`s, while keeping `windowMs` as a max fallback when other branches perform non-batch I/O.
  - Add single-key batch ergonomics (`cascadeBatch`, `cascadeBatchAll`, and reusable `BatchLoader<K, V>`) so callers can write `fetchUser(id)` instead of `fetchUsers(listOf(id)).getValue(id)`.
- [x] **Per-Node Profiler & Perfetto Critical-Path Export** *(Inspired by Google QFlow & Haskell Haxl)*
  - Extend `CascadeTraceElement` to record node start/suspend/resume/complete timestamps, cache hits, and batch rounds.
  - Emit Chrome/Perfetto JSON traces with critical-path slack and drag calculations.

## P1 — Testing, Pruning & Speculative Combinators

- [ ] **Request Cache Record & Offline Replay** *(Inspired by Haskell Haxl)*
  - Add an opt-in `CascadeRecorder` / `CascadeReplayScope` that captures `@Memoize` and `@BatchGroup` results into a deterministic JSON snapshot for offline unit tests and incident reproduction.
- [x] **Multi-Output Dead-Branch Pruning** *(via `LazyProduct` / `projectLazyField` for `Pair`, `Triple`, and `data class`)* + [ ] **Speculative Parallel Booleans (`cascadeAnd`/`cascadeOr`)** *(Inspired by Google QFlow & Haskell Haxl)*
  - Support `@CascadeOutputs` data classes whose fields lower to lazy `LazyValue` properties so unread outputs (e.g., `debugTrace`) prune entire unused subgraphs.
  - Add speculative cancelling `cascadeAnd` / `cascadeOr` boolean combinators (matching Haxl's `pAnd` / `pOr`).

## P2 — Advanced Runtime & Compiler Optimizations

- [ ] **Static Single-Consumer Stream Elision & `@CascadeInline`** *(Inspired by Google QFlow)*
  - Detect `WarmStream` nodes with static fan-out == 1 in IR lowering and lower directly to a zero-buffer pull iterator without `GatedEvictingLog` overhead.
  - Add `@CascadeInline` for zero-dispatch carrier-thread execution of cheap pure-CPU transforms and evaluate a flat `CoroutineContext` wrapper.
- [ ] **Ambient Graph DI & Opt-In Bounded Dynamic Subgraphs** *(Inspired by Google QFlow & Haskell Haxl)*
  - Provide a Kotlin context-parameter or Metro/Dagger adapter for ambient `LazyValue` dependency captures (`[userCtx, Sanitize]` style).
  - Add an explicit opt-in bounded dynamic loop boundary (e.g., `cascadeDynamic(maxIterations)`) for multi-turn LLM/agentic tool loops without weakening static DAG enforcement elsewhere.
