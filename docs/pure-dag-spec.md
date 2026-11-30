# Cascade Pure Non-Suspending DAG Specification (Prototype)

This document specifies the prototype **non-suspending, implicit-`LazyValue` `@Cascade` DAG model** implemented in `:cascade-runtime` (`PureDag.kt`) and `:cascade-compiler` (`CascadePureDagLowering.kt`), inspired by Google QFlow's declarative `.q` graph wiring and Haskell/Haxl's call-by-need applicative semantics.

---

## 1. Core Design Principle: Separate Construction from Execution

Previously, `@Cascade` functions were `suspend` and mixed **DAG construction** (`cascadeValue`, `cascadeStream`) with **DAG execution** (`.await()`, `.collectToList()`). That required custom FIR heuristics to police the boundary between static graph wiring and post-await execution.

In the pure non-suspending model:

1. **`@Cascade` functions are never `suspend`.** They are pure, synchronous graph constructors.
2. **Pulling is `suspend`, wiring is not.** Execution happens exclusively at the root entry point (`cascadeGraph { ... }` / `cascadeGraphProfiled { ... }`) and inside explicit async leaf bridges (`cascadeLeaf { ... }`).
3. **Every parameter and return value is implicitly `LazyValue<T>`.** Developers write ordinary Kotlin without manual `cascadeValue { ... }` wrappers or `.await()` calls.
4. **Graph context is a hidden IR parameter (`$context: GraphContext`, `$key: Int`)**, not a `CoroutineContext` lookup during graph construction.

---

## 2. User-Facing API

```kotlin
// 1. Leaf I/O bridge: the ONLY place `suspend` appears inside the graph
@Cascade
fun loadShelter(shelterId: String): ShelterInfo = cascadeLeaf("loadShelter") {
    backends.shelterLoader.load(shelterId)
}

@Cascade
fun loadInventory(petId: String): InventoryStatus = cascadeLeaf("loadInventory") {
    backends.inventoryLoader.load(petId)
}

@Cascade
fun loadVetRecord(vetRecordId: String): VetRecord = cascadeLeaf("loadVetRecord") {
    backends.vetLoader.load(vetRecordId)
}

// 2. Pure non-suspending DAG wiring — zero `suspend`, zero `cascadeValue`, zero `.await()`
@Cascade
fun hydratePet(summary: PetSummary, includeVet: Boolean): String {
    val shelter = loadShelter(summary.shelterId)
    val inventory = loadInventory(summary.petId)
    val vet = if (includeVet) loadVetRecord(summary.vetRecordId).lastCheckupDate else "none"
    return "${summary.name}@${shelter.city}[avail=${inventory.available}, vet=$vet]"
}

// 3. Root execution boundary — `suspend` only when pulling the result
val card: String = cascadeGraph {
    hydratePet(summary, includeVet = false)
}
```

### Runtime Primitives (`com.mindphunk.cascade.runtime.PureDag`)

| Primitive | Signature | Role |
|---|---|---|
| `cascadeLeaf` | `@Cascade fun <T> cascadeLeaf(location: String = "cascadeLeaf", block: suspend () -> T): T` | Marks an async I/O leaf inside a non-suspending `@Cascade` function; lowered to `$context.node(...)`. |
| `cascadeGraph` | `suspend fun <T> cascadeGraph(..., block: @Cascade () -> T): T` | Root suspending entry point; builds the DAG synchronously and pulls the root `LazyValue<T>`. |
| `cascadeGraphProfiled` | `suspend fun <T> cascadeGraphProfiled(..., block: @Cascade () -> T): CascadeProfiledResult<T>` | Same as `cascadeGraph`, returning both the value and a `CascadeProfileReport` (with critical-path slack/drag and Perfetto JSON). |
| `pureLazyValue` | `@InternalCascadeApi fun <T> pureLazyValue(value: T): LazyValue<T>` | Zero-coroutine-overhead constant `LazyValue<T>` (`PureLazyValue`) for literals and eager arguments. |

---

## 3. K2 FIR & IR Lowering Rules

### 3.1 FIR Rules
- `FirCascadeSafetyChecker` allows non-suspending `@Cascade` functions (while still requiring `suspend` and `List<K> -> Map<K, V>` for `@BatchGroup`).
- `FirCascadeCallChecker` adds `cascadeGraph` and `cascadeGraphProfiled` to `CASCADE_ENTRY_FQ_NAMES` so `@Cascade` functions can only be invoked inside other `@Cascade` functions or a `cascadeGraph` / `cascadeGraphProfiled` root.
- `checkAcyclicCascadeCallGraph` in `CascadeIrGenerationExtension` continues to enforce an acyclic `@Cascade` call graph across the module.

### 3.2 IR Pass 1 — Implicit `LazyValue<T>` Signature Rewriting (`CascadePureDagLowering`)
For every non-suspending `@Cascade` function:
```kotlin
// Source:
@Cascade
fun f(a: A, b: B): R

// Lowered IR:
fun f(
    a: LazyValue<A>,
    b: LazyValue<B>,
    $context: GraphContext,
    $key: Int,
): LazyValue<R>
```

### 3.3 IR Pass 2 — Body & Expression Lifting
Inside a lowered pure `@Cascade` function, every parameter and local `val` is tracked in `lazyVars` (holding its unwrapped inner type `T`):

1. **Calls to other pure `@Cascade` functions**:
   - Each argument is lifted to `LazyValue<P>` (passed directly if already in `lazyVars`, lifted to a combinator node if it references `lazyVars`, or wrapped in `pureLazyValue(...)` if constant/eager).
   - Hidden `($context, nextNodeKey())` arguments are appended.
   - Inside the callee, every `$context.node(...)` key is computed as `$key xor localNodeKey`, guaranteeing that multiple calls to the same `@Cascade` function (e.g., `loadPet("a")` and `loadPet("b")`) allocate distinct `LazyValue` slots.
2. **`cascadeLeaf(location) { suspendBody }`**:
   - Lowers to `$context.node(key = $key xor localKey, location = location, prefetch = { listOf(capturedLazyVars...) }) { _ -> suspendBody[v -> v.await()] }`.
   - Captured `lazyVars` are automatically prefetched in parallel and `.await()`ed inside the suspend body.
3. **Lazy `if` / `when` selectors**:
   - Lowers to `$context.node(prefetch = { listOf(conditionLazyVarsOnly...) }) { _ -> when { cond[v -> v.await()] -> liftedBranch.await() ... } }`.
   - Only condition dependencies are prefetched; untaken branches are never prefetched or executed.
4. **General expressions & `return` statements**:
   - Expressions referencing no `lazyVars` wrap in `pureLazyValue(expr)`.
   - Expressions referencing `lazyVars` `[v1, v2, ...]` lower to `$context.node(prefetch = { listOf(v1, v2, ...) }) { _ -> expr[v_i -> v_i.await()] }`.
   - Unused `val` declarations are never referenced in any `prefetch` list or `.await()`, so they are lazily pruned with zero execution.

### 3.4 IR Pass 3 — Root Entry Point Lowering
`cascadeGraph { body }` and `cascadeGraphProfiled { body }` lower to `cascadeGraphInternal { $context -> <loweredBody> }` and `cascadeGraphProfiledInternal { $context -> <loweredBody> }`, which:
1. Create `DefaultGraphContext` (with `RoundCoordinator` and optional `CascadeProfileCollector`).
2. Invoke `build(context)` synchronously to construct the root `LazyValue<T>`.
3. Call `context.sealBlueprints()`.
4. Call `rootNode.await()` to pull the graph lazily with automatic parallel prefetching and deterministic quiescent-round batching.

---

## 4. Verified Capabilities (Current Prototype)

Covered by `CascadePureDagIrTest` and `PetShopExampleTest`:
- Parallel execution of independent `cascadeLeaf` nodes with zero `suspend`, `cascadeValue`, or `.await()` in user DAG code.
- Automatic lazy pruning of unused local `val` bindings.
- Automatic lazy pruning of untaken `if` branches.
- Distinct node keys across repeated calls to the same `@Cascade` function (`$key xor localKey`).
- Full interoperability with deterministic quiescent-round `BatchLoader` coalescing and `cascadeGraphProfiled` Perfetto JSON profiling.
- Multiplatform runtime (`PureDag.kt` lives in `commonMain`, compiling cleanly on JVM, JS, and Kotlin/Native).

---

## 5. Next Steps for Full Migration

1. **Cross-module pure `@Cascade` stub patching**: Mirror `CascadeSignatureLowering`'s external-stub patching for non-suspending `@Cascade` functions so Module B can call pure `@Cascade` functions compiled in Module A.
2. **`@Memoize` on pure `@Cascade` functions**: Lower `@Memoize` on non-suspending `@Cascade` functions by keying `MemoSlot` on the resolved argument values inside the returned `LazyValue`.
3. **Eager vs. Lazy parameter optimization (`@Eager`)**: Allow static configuration parameters (e.g., `includeVet: Boolean`, `offset: Int`) to stay unboxed so static `if` branches prune at graph-build time without allocating a selector `LazyValue`.
4. **Pure `WarmStream` combinators**: Add non-suspending `@Cascade` stream builders (`cascadeStreamLeaf`, `map`, `skip`, `take`, `tapWith`) that compose cleanly inside `cascadeGraph { ... }`.
5. **Deprecate & remove `suspend @Cascade`**: Once cross-module stubs, `@Memoize`, and `WarmStream` are migrated, forbid `suspend` on `@Cascade` functions in FIR and retire `CascadeDemandHoister` in favor of the simpler pure-DAG lowering.
