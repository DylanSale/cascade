# Cascade Pure Non-Suspending DAG Specification (Prototype)

This document specifies the prototype **non-suspending, implicit-`LazyValue` `@Cascade` DAG model** implemented in `:cascade-runtime` (`PureDag.kt`) and `:cascade-compiler` (`CascadePureDagLowering.kt`), inspired by Google QFlow's declarative `.q` graph wiring and Haskell/Haxl's call-by-need applicative semantics.

## 1. Core Design Principle: Separate Construction from Execution

In the pure non-suspending model:

1. **`@Cascade` functions are never `suspend`.** They are pure, synchronous graph constructors.
2. **Pulling is `suspend`, wiring is not.** Execution happens exclusively at the root entry point (`cascade { ... }` / `cascadeProfiled { ... }`) and inside expression-body leaf definitions (`fun loadX(...) = cascadeLeaf { ... }`).
3. **Every parameter and return value is implicitly `LazyValue<T>`.** Developers write ordinary Kotlin without manual `cascadeValue { ... }` wrappers or `.await()` calls.
4. **`Pair`, `Triple`, and `data class` values stay lazy per-field** via `LazyProduct<T>` and `projectLazyField(...)`, so reading one field never prefetches or evaluates unused sibling fields.
5. **Graph context is a hidden IR parameter (`$context: GraphContext`)**, not a `CoroutineContext` lookup during graph construction.

## 2. User-Facing API

```kotlin
data class PetHydrationOutputs(
    val card: HydratedPetCard,
    val vetAuditSummary: String,
)

// 1. Private/internal leaf functions are implicitly @Cascade with auto-inferred location!
//    Public/protected leaf functions must be explicitly annotated with @Cascade.
private fun loadShelter(shelterId: String): ShelterInfo = cascadeLeaf {
    backends.shelterLoader.load(shelterId)
}

private fun loadInventory(petId: String): InventoryStatus = cascadeLeaf {
    backends.inventoryLoader.load(petId)
}

private fun loadVetRecord(vetRecordId: String): VetRecord = cascadeLeaf {
    backends.vetLoader.load(vetRecordId)
}

// 2. Pure non-suspending DAG wiring — zero `suspend`, zero `cascadeValue`, zero `.await()`
@Cascade
fun hydrateWithOutputs(summary: PetSummary): PetHydrationOutputs {
    val shelter = loadShelter(summary.shelterId)
    val inventory = loadInventory(summary.petId)
    val audit = loadVetRecord(summary.vetRecordId).lastCheckupDate
    return PetHydrationOutputs(
        card = buildCard(summary, shelter, inventory),
        vetAuditSummary = audit,
    )
}

// Reading only `.card` completely prunes `loadVetRecord` (0 RPCs)!
@Cascade
fun hydrateCardOnly(summary: PetSummary): HydratedPetCard =
    hydrateWithOutputs(summary).card

// 3. Root execution boundary — `suspend` only when pulling the result
val card: HydratedPetCard = cascade {
    hydrateCardOnly(summary)
}
```

### Runtime Primitives (`com.mindphunk.cascade.runtime.PureDag`)

| Primitive | Signature | Role |
|---|---|---|
| `cascadeLeaf` | `@Cascade fun <T> cascadeLeaf(location: String = "", block: suspend () -> T): T` | Top-level expression-body leaf I/O bridge (`= cascadeLeaf { ... }`); auto-fills `location` from enclosing `ClassName.funName`. |
| `cascade` | `suspend fun <T> cascade(..., block: @Cascade () -> T): T` | Root suspending entry point; builds the DAG synchronously and pulls the root `LazyValue<T>`. |
| `cascadeProfiled` | `suspend fun <T> cascadeProfiled(..., block: @Cascade () -> T): CascadeProfiledResult<T>` | Same as `cascade`, returning both the value and a `CascadeProfileReport` (with critical-path slack/drag and Perfetto JSON). |
| `LazyProduct` / `lazyProduct` | `@InternalCascadeApi fun <T> lazyProduct(context, location, fields, materialize): LazyValue<T>` | Struct-of-lazies carrier for `Pair`, `Triple`, and `data class` values; implements `LazyValue<T>` with zero ABI change. |
| `projectLazyField` | `@InternalCascadeApi fun <S, F> projectLazyField(source, fieldIndex, context, location, fallbackExtract): LazyValue<F>` | Projects `source.field(fieldIndex)` directly on `LazyProduct` without touching sibling fields, with fallback for opaque `LazyValue`s. |
| `pureLazyValue` | `@InternalCascadeApi fun <T> pureLazyValue(value: T): LazyValue<T>` | Zero-coroutine-overhead constant `LazyValue<T>` (`PureLazyValue`) for literals and eager arguments. |

## 3. K2 FIR & IR Lowering Rules

### 3.1 FIR Rules
- **Expression-body-only `cascadeLeaf`**: `FirCascadeSafetyChecker.CallChecker` enforces `CASCADE_LEAF_MUST_BE_EXPRESSION_BODY` — `cascadeLeaf { ... }` may only appear as the single top-level return expression of a non-suspending function (`fun f(...) = cascadeLeaf { ... }`).
- **Explicit `@Cascade` on public leaf APIs**: `FirCascadeSafetyChecker.FunctionChecker` enforces `PUBLIC_CASCADE_LEAF_REQUIRES_ANNOTATION` for `public`, `protected`, and `internal` functions defined with `= cascadeLeaf { ... }`. `private` and local leaf functions are implicitly treated as `@Cascade` by both `FirCascadeCallChecker` and `CascadePureDagLowering`.
- **Entry points**: `FirCascadeCallChecker` recognizes `cascade` and `cascadeProfiled`.

### 3.2 IR Pass 1 — Implicit `LazyValue<T>` Signature Rewriting (`CascadePureDagLowering`)
For every non-suspending `@Cascade` function and implicit non-public `= cascadeLeaf { ... }` function:
```kotlin
// Source:
@Cascade fun f(a: A, b: B): R

// Lowered IR:
fun f(a: LazyValue<A>, b: LazyValue<B>, $context: GraphContext): LazyValue<R>
```

### 3.3 IR Pass 2 — Body, Leaf, Struct & Expression Lowering
1. **Auto-location, node identity & memoization**:
   - Blank/omitted `location` in `cascadeLeaf { ... }` defaults to `"ClassName.funName"` (or `"funName"` for top-level functions).
   - Every `= cascadeLeaf { ... }` function is automatically memoized per request context via `memoizeLazyValue` (Haxl-style `DataCache`, keyed by `(uniqueSignatureId, receiver, resolvedArgs)`) — `@Memoize` is **not** needed on `cascadeLeaf` functions and is only needed on composite (non-leaf) `@Cascade` functions.
   - Because `memoizeLazyValue` builds its cache key from all resolved arguments, **every parameter of a `cascadeLeaf` (or `@Memoize`) function is prefetched in parallel and awaited whenever the returned `LazyValue` is pulled**, regardless of whether the parameter is actually read in the function body. If the returned `LazyValue` itself is pruned (never pulled), none of its parameters are evaluated.
   - Every `$context.node(...)` allocates a fresh, reference-identity `LazyValue` with no shared integer-key table, so repeated or dynamic calls to the same `@Cascade` function can never collide. Request-scoped deduplication is handled exclusively by `memoizeLazyValue` (for `cascadeLeaf` and `@Memoize`).
2. **Per-field lazy `Pair`, `Triple`, and `data class` (`LazyProduct` + `projectLazyField`)**:
   - `Pair(a, b)`, `a to b`, `Triple(a, b, c)`, and primary constructors of any `data class` lower to `lazyProduct(...)` holding each field as an independent `LazyValue<F_i>`.
   - Property getters (`p.second`, `out.response`) and destructuring (`val (_, _, third) = makeTriple()`, i.e. `componentN()`) lower to `projectLazyField(...)`.
   - Inline field projections inside larger expressions (such as `"got:${p.second}"`) are hoisted into temporary projected `LazyValue` variables *before* the enclosing combinator node so sibling fields are never added to `prefetch`.
   - When a `LazyProduct` escapes to `cascade { ... }` or non-`@Cascade` code, `LazyProduct.await()` prefetches all fields in parallel and materializes the concrete Kotlin object.
3. **Lazy `if` / `when` selectors**:
   - Only condition `lazyVars` are prefetched; untaken branches are never prefetched or executed.
4. **General expressions**:
   - Expressions referencing `lazyVars` `[v1, v2, ...]` lower to `$context.node(prefetch = { listOf(v1, v2, ...) }) { _ -> expr[v_i -> v_i.await()] }`; unused `val` bindings are lazily pruned.

## 4. Verified Capabilities

Covered by `CascadePureDagIrTest` and `PetShopExampleTest`:
- Parallel execution of independent leaves with zero `suspend`, `cascadeValue`, or `.await()`.
- Auto-inferred `ClassName.funName` locations in `CascadeProfileReport` / Perfetto JSON.
- FIR enforcement of expression-body-only `cascadeLeaf` and explicit `@Cascade` on public leaf APIs, with implicit `@Cascade` on `private`/local leaves.
- Per-field lazy pruning on `Pair` (`to`), `Triple` (destructuring), and `data class` multi-output returns (`SearchOutput`, `PetHydrationOutputs`).
- Full interoperability with quiescent `BatchLoader` coalescing and multiplatform `commonMain` runtime (JVM, JS Node, Linux Native / iOS).

## 5. Additional Completed Capabilities & Lean 4 Formalization

- **Cross-module external stub patching**: `CascadePureDagLowering.resolveOrPatchPureFn` patches external non-suspending `@Cascade` stubs across Gradle modules (verified in `CascadePureDagIrTest`).
- **Per-request `@Memoize` on pure `@Cascade` functions**: `memoizeLazyValue` resolves argument `LazyValue`s before acquiring `MemoSlot`, avoiding duplicate computation on cache hits (verified in `CascadePureDagIrTest`).
- **Lean 4.36.0 machine-checked proofs (`cascade-proof/CascadeProof.lean`)**: Proves `lazy_product_projection_prunes_siblings`, `lazy_product_projection_evaluates_target`, and `pure_dag_memo_deduplicates` with zero `sorry`s.

## 6. Pure Stream & Parallel Collection Combinators (`cascadeMap`, `tapWithLazy`)

- **`List<T>.cascadeMap { item -> ... }`**: Lowers to `cascadeMapInternal`, allocating a fresh `LazyValue` per element and prefetching all items in parallel, enabling quiescent `BatchLoader` coalescing over dynamic lists without `cascadeValue` or `.awaitAll()`.
- **`WarmStream<T>.tapWithLazy(dependency) { ... }`**: Lowers to `tapWithLazyInternal` returning a `LazyProduct<Pair<WarmStream<T>, WarmStream<M>>>` so `dependency` is never evaluated unless the telemetry stream (`second`) is collected.
- **Full Pet Shop Migration**: `:cascade-example-petshop` (`PetShopDagService`, `PetShopSseServer`, `PetShopExampleTest`) now runs 100% on the pure non-suspending `@Cascade` DAG with zero `suspend` on `@Cascade` functions, zero `cascadeValue`, and zero `.await()`.
