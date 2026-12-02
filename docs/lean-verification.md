# Lean 4 Formal Verification in Cascade

Cascade uses Lean 4 (`4.36.0`) in [`cascade-proof/CascadeProof.lean`](../cascade-proof/CascadeProof.lean) with **zero `sorry`s** and **zero warnings**. Verification is split into two distinct layers:

1. **Compile-Time Translation Validation (`verifyIr = true` / `pure_dag_verify`)**: Runs *during Kotlin compilation* on concrete certificates extracted directly from the pre- and post-lowering K2 IR of your module.
2. **Static Runtime & Algebra Proof Library (`CascadeProof.lean`)**: Machine-checked theorems about abstract state-machine models of Cascade's concurrency primitives, stream laws, and hoisting rules, verified once whenever `CascadeProof.olean` is compiled.

---

## 1. What Compile-Time `verifyIr = true` Proves About Your Code

When `-P plugin:com.mindphunk.cascade.compiler:verifyIr=true` (or `cascade { verifyIr = true }` in Gradle) is enabled, [`CascadeIrVerifier`](../cascade-compiler/src/main/kotlin/com/mindphunk/cascade/compiler/ir/CascadeIrVerifier.kt) snapshots every `@Cascade` and implicit `= cascadeLeaf { ... }` function before lowering, inspects the lowered K2 IR afterward, computes Kahn topological rank witnesses, writes a temporary `.lean` certificate, and invokes Lean 4's kernel with the `pure_dag_verify` tactic (`exact CascadeProof.verifyPureDagModule_sound (by decide)`).

If Lean accepts the certificate, `verifyPureDagModule_sound` proves the following properties (`PureDagModuleValid`) for **every compiled `@Cascade` / `cascadeLeaf` function in the module**:

### 1.1 Module Call-Graph Acyclicity
- **Theorem**: `verifyAcyclicGraph_sound`
- **What it proves**: Using the extracted inter-function call edges `(caller, callee)` and topological rank witness `funcRanks`, every edge strictly increases rank (`rankOf u < rankOf v`). Therefore `∀ u, ¬ Reachable m.callEdges u u` — there are no direct or mutual recursion cycles across `@Cascade` functions in the module.

### 1.2 Lowered Signature Preservation
- **Predicate**: `PureDagFnValid`
- **What it proves** for every lowered function:
  - `isNonSuspend = true` — the lowered function is non-suspending (synchronous DAG builder).
  - `returnsLazyValue = true` — return type is `LazyValue<T>`.
  - `hasContextParam = true` — hidden `$context: GraphContext` parameter is present.
  - `origParamCount = liftedLazyParamCount` — every original regular and extension-receiver parameter was lifted to `LazyValue<P>`.

### 1.3 Intra-Function Node DAG Acyclicity & Prefetch Soundness
- **Theorems**: `verifyAcyclicGraph_sound`, `verifyPureDagNode_sound`
- **What it proves** for every lowered `GraphContext.node(...)` inside a function:
  - **Acyclic intra-function dataflow**: `∀ u, ¬ Reachable (fnNodeEdges f.nodes) u u` (via `varRanks`).
  - **No self-dependency**: `n.nodeId ∉ n.prefetchDeps` (a node never prefetches itself).
  - **Complete parallel prefetch**: `∀ d ∈ n.uncondAwaitedDeps, d ∈ n.prefetchDeps` — every dependency unconditionally awaited in the node's `compute` body is prefetched up front in parallel.
  - **No speculative branch prefetch**: `∀ d ∈ n.condOnlyAwaitedDeps, d ∉ n.prefetchDeps` — dependencies that are only awaited inside conditional (`if`/`when`) branch bodies or `try`/`catch` handlers are **never** speculatively prefetched at node entry.

### 1.4 `LazyProduct` Bounds Safety & Unread-Sibling Pruning
- **Theorems**: `verifyLazyProductObl_sound`, `lazy_product_multi_project_prunes_unprojected`
- **What it proves** for every lowered `lazyProduct(...)` / `projectLazyField(...)` (`Pair`, `Triple`, and pure `data class` values):
  - `0 < arity` and every projected field index satisfies `idx < arity` (no out-of-bounds field projection).
  - Projecting `projectedIndices` from a freshly constructed `LazyProduct` leaves every unprojected sibling field `j ∉ projectedIndices` unevaluated (`evaluated j = false`).

### 1.5 `@Memoize` & Implicit `cascadeLeaf` Coverage
- **Theorem**: `verifyMemoObl_sound`
- **What it proves** for every `@Memoize` function and every automatically memoized `= cascadeLeaf { ... }` function:
  - `allReturnsWrapped = true` and `actualArgCounts ≠ []` — every `IrReturn` path in the function is wrapped in `memoizeLazyValue(...)`.
  - `∀ c ∈ actualArgCounts, c = expectedArgCount` — every return path passes the exact expected key-tuple arity (`(if hasDispatchReceiver then 1 else 0) + origParamCount`) so no receiver or parameter is accidentally omitted from the cache key.

---

## 2. What the Static Proof Library (`CascadeProof.lean`) Proves

In addition to `pure_dag_verify`, `CascadeProof.lean` proves standalone theorems over abstract mathematical models of Cascade's runtime protocols and algebraic laws.

### 2.1 `LazyValue` Concurrency & Deadlock Freedom
Models `LazyValueImpl` (`idle → running → done v`) and its lock discipline:
- `lazy_at_most_once_start`: Once a cell leaves `.idle`, no concurrent thread can start it again.
- `lazy_cache_coherence`: Any reachable `.done v` state under arbitrary interleaving equals the deterministic oracle value `val`.
- `heap_step_diamond`: **Scheduling confluence (diamond property)** — two concurrent atomic steps from the same heap either took the same step or converge in one step to a common heap.
- `heap_concurrent_deterministic`: Under *any* multi-threaded interleaving starting from `emptyHeap`, every completed node yields `oracle n`.
- `lock_released_before_recurse_deadlock_free`: Releasing `synchronized(lock)` before recursing into `prefetchDeps()` makes AB-BA monitor deadlocks unreachable across any two threads.

### 2.2 `GatedEvictingLog` Bounds Safety, Eviction & Error Recovery
Models `GatedEvictingLog` in [`WarmStream.kt`](../cascade-runtime/src/commonMain/kotlin/com/mindphunk/cascade/runtime/WarmStream.kt):
- `evicting_log_read_safe`: For any active ticket `idx ∈ tickets` with `idx < totalEmitted`, `baseOffset ≤ idx` and `idx - baseOffset < bufLen` (no out-of-bounds buffer read).
- `log_step_preserves_safety`: Every atomic `LogStep` (`append`, clamped `registerTicket`, bounded `evict`, `releaseAll`) preserves read safety.
- `evicting_log_release_all_empty`: Releasing all tickets flushes `bufLen` to `0`.
- `evicting_log_append_no_consumers_zero_buf`: Appending when `tickets = []` discards immediately and keeps `bufLen = 0` (preventing unbounded memory growth on untapped logs).
- `log_drains_buffered_before_error`: Buffered items (`idx < totalEmitted`) are still delivered before surfacing a downstream/upstream failure.
- `log_markFailed_wakes_all`: `markFailed` wakes both parked readers (`waiters = 0`) and parked writers (`spaceWaiters = 0`).
- `log_append_terminates_on_failure`: Checking `failed` before parking in `append` prevents spin-livelock even when `bufferFull = true`.

### 2.3 `WarmStream` Algebraic Laws
Models `WarmStream` `map`, `zip`, `skip`, and `take` over lists:
- `skip_map_comm`: `drop n (map f xs) = map f (drop n xs)`
- `skip_zip_comm`: `drop n (zipWith f xs ys) = zipWith f (drop n xs) (drop n ys)`
- `skip_add`: `drop b (drop a xs) = drop (a + b) xs`
- `take_skip_comm`: `drop s (take n xs) = take (n - s) (drop s xs)` (matches `TakeWarmStream.openCursor.skip` clamping to `limit - taken`).

### 2.4 `ValueGate`, `MemoSlot`, `BatchGroupScheduler` & `LazyProduct`
- **`ValueGateImpl`**:
  - `gate_mutual_exclusion`: Once `.released`, no concurrent thread can transition a gate to `.opened` (eliminates TOCTOU races between `triggerEarlyPrefetch` and `releaseUnused`).
  - `gate_progress_deadlock_free`: Every `.reserved` gate can always transition to `.opened` or `.released` without blocking on another gate.
- **`MemoSlot` & `@Memoize`**:
  - `memo_cancel_allows_recovery`: When an owner is cancelled (`cancelEvict`), the slot returns to `.empty w` without cancelling the `w` live concurrent waiters, allowing a surviving caller to acquire ownership and complete.
  - `memo_domain_failure_sticky`: Domain failures (`.failed e`) are terminal and never re-execute the producer.
  - `pure_dag_memo_deduplicates`: Calling a memoized node twice with the same resolved key `k` evaluates the body at most once.
- **`BatchGroupScheduler`**:
  - `batch_no_orphaned_waiters`: Every terminal `flushBatch` outcome (`ok`, `domainError`, `cancelled`) resolves all pending waiters (`pendingWaiters = 0`).
  - `batch_resolve_present_null` / `batch_resolve_absent_fails`: Presence-aware lookup (`containsKey`) returns `.ok none` for keys mapped to Kotlin `null` and fails only for absent keys.
- **`LazyProduct`**:
  - `lazy_product_projection_prunes_siblings` & `lazy_product_projection_evaluates_target`: Single-field projection evaluates the target field and leaves all sibling fields unevaluated.

### 2.5 Core Hoisting & Legacy Demand-Hoister Theorems
- `hoist_tier1_sound`, `hoist_tier2_sound`, `if_else_negated_guard_sound`, `monotonic_latch_sound`, `early_return_blocks_subsequent_exec`, `hoist_preserves_first_exception`: Prove RPC-set equivalence, non-speculative branching, monotonic latch safety, and sequential first-exception ordering.
- `verifyLowering_sound` + `cascade_verify`: Sound reflection checker for `LoweringObligation` (exhaustive over `2^numVars` boolean valuations, latch guards, balanced `ValueGate`s, variable race-freedom, and applicative discipline).

---

## 3. Trusted Computing Base (TCB) & What Lean Does *Not* Prove

Being explicit about what is **outside** the Lean proof boundary is just as important as what is inside:

1. **The Kotlin IR Extractor (`CascadeIrVerifier.kt`)**: Lean checks the certificate rendered by `CascadeIrVerifier`, not raw JVM/JS/Native bytecode. A bug in IR extraction could theoretically emit an inaccurate certificate. This is mitigated by extraction-assertion tests (`CascadeIrVerifierExtractionTest`) and negative kernel-rejection tests (`CascadeLeanVerifyIrTest`).
2. **Model-to-Code Correspondence for Runtime Primitives**: The concurrency theorems in Section 2 prove properties of the Lean state machines, not the Kotlin implementations directly. Keeping each transition isolated 1-to-1 in `LazyValueImpl`, `ValueGateImpl`, `MemoSlot`, `GatedEvictingLog`, and `BatchGroupScheduler` — combined with **JetBrains Lincheck `3.7`** interleaving exploration, **Kotest property tests**, and **error-recovery tests** — bridges that gap.
3. **Unmodeled Runtime Details & User Business Logic**: Lean does not verify arbitrary Kotlin code inside `cascadeLeaf { ... }` lambdas, third-party I/O libraries, JVM GC/OS behavior, or runtime data structures that aren't part of the Lean model.

---

## 4. Running & Inspecting Lean Verification

```bash
# Compile the Lean 4 proof library directly (must produce zero warnings and zero sorrys)
lean -o cascade-proof/CascadeProof.olean cascade-proof/CascadeProof.lean

# Run the Lean 4 verifyIr compiler tests (also compiles CascadeProof.olean via :cascade-compiler:compileLeanProof)
./gradlew :cascade-compiler:test --tests "*CascadeLeanVerifyIrTest*" --tests "*CascadeIrVerifierExtractionTest*"
```

To inspect the exact `.lean` certificate generated for a module during compilation, set the system property `-Dcascade.verifyIr.dumpFile=/path/to/cert.lean` when compiling with `verifyIr = true`.
