# Cascade

> [!WARNING]
> **Experimental & AI-Generated:** Cascade is an experimental project and was largely AI-generated. APIs, compiler behavior, and formal proofs are under active iteration and are **not** recommended for production use without thorough independent review and testing.

**Write sequential, idiomatic Kotlin. Get a lazy, maximally parallel, auto-batched DAG.**

Cascade (`com.mindphunk.cascade`) is a standalone Kotlin Multiplatform K2 compiler plugin, coroutine runtime, Gradle plugin, and Lean 4 formal verification library. It transforms ordinary **non-suspending** `@Cascade` functions into a pull-based, lazily evaluated, proactively parallel Applicative Directed Acyclic Graph (DAG).

---

## The Problem Cascade Solves

Modern backend services, BFFs, and data-aggregation layers spend most of their time orchestrating async RPCs, database lookups, and streams. With standard Kotlin coroutines, teams are forced into an uncomfortable trade-off:

1. **Sequential `suspend` code is clean, but slow and wasteful:**
   - Calling `val user = fetchUser(id)` followed by `val orders = fetchOrders(id)` runs them one after another instead of in parallel.
   - Returning a shared helper `data class` or `Pair` eagerly fetches **every** field, even when the caller only inspects one branch or one property.
   - Calling a helper across a list of items triggers N+1 RPCs and redundant duplicate calls unless you thread caches and batchers everywhere by hand.
2. **Manual `async`/`Deferred`/`DataLoader` plumbing is fast, but fragile:**
   - Wrapping return types in `Deferred<T>` leaks concurrency mechanics into every function signature and breaks normal refactoring.
   - Adding an `if`/`when` branch makes it easy to accidentally over-fetch untaken paths, serialize independent calls, or swallow `CancellationException`.

**Cascade eliminates the trade-off.** You separate pure dataflow wiring (`@Cascade`, non-suspending) from async I/O (`= cascadeLeaf { ... }`). At compile time, Cascade's K2 IR plugin rewrites `@Cascade` functions into a pull-based lazy graph where:

- Independent dependencies automatically execute **in parallel** while preserving exact sequential return and exception ordering.
- `Pair`, `Triple`, and `data class` fields stay **individually lazy** (`LazyProduct`) — unread fields are never fetched or computed.
- `if` / `when` branches **never speculatively prefetch** untaken paths.
- Fan-out calls (`cascadeMap`) automatically coalesce into **quiescent batch RPCs** (`BatchLoader`), and `cascadeLeaf` functions are **automatically memoized** per request (`@Memoize` is only needed on composite `@Cascade` functions).
- Streams (`WarmStream`) push `skip(n)` down in **O(1)** and keep single-consumer memory bounded to 1 item.

![Cascade Before vs. After Execution Trace Comparison](docs/images/cascade-trace-comparison.png)

---

## Examples

### 1. Automatic Parallelism & Per-Field Lazy Pruning

Write plain, non-suspending Kotlin functions and compose them naturally:

```kotlin
data class UserBundle(
    val profile: Profile,
    val billing: BillingSummary,
    val auditLog: AuditLog,
)

class AccountService(private val api: AccountApi) {
    private fun loadProfile(id: String): Profile = cascadeLeaf { api.fetchProfile(id) }
    private fun loadBilling(id: String): BillingSummary = cascadeLeaf { api.fetchBilling(id) }
    private fun loadAuditLog(id: String): AuditLog = cascadeLeaf { api.fetchExpensiveAudit(id) }

    @Cascade
    fun loadBundle(id: String): UserBundle =
        UserBundle(loadProfile(id), loadBilling(id), loadAuditLog(id))

    @Cascade
    fun loadAccountView(id: String, includeAudit: Boolean): AccountView {
        val bundle = loadBundle(id)
        return if (includeAudit) {
            // profile, billing, and auditLog run concurrently in parallel
            AccountView(bundle.profile, bundle.billing, bundle.auditLog)
        } else {
            // profile and billing run in parallel; loadAuditLog is NEVER called!
            AccountView(bundle.profile, bundle.billing, auditLog = null)
        }
    }

    suspend fun execute(id: String, includeAudit: Boolean): AccountView = cascade {
        loadAccountView(id, includeAudit)
    }
}
```

Even though `loadBundle` constructs a `UserBundle` with all three fields, Cascade lowers it to a `LazyProduct` and projects each field lazily. When `includeAudit == false`, `loadAuditLog` is completely pruned — zero RPCs, zero wasted latency.

### 2. Fan-Out (`cascadeMap`), Automatic Leaf Memoization & Batch Coalescing (`BatchLoader`)

```kotlin
class PricingService(private val fxApi: FxApi, private val inventoryRepo: InventoryRepo) {
    private val stockLoader = BatchLoader<String, Int>("inventory-stock") { itemIds ->
        // Coalesces all concurrent item lookups from the same round into 1 batch RPC
        inventoryRepo.batchFetchStock(itemIds)
    }

    @Cascade
    fun loadFxRate(currency: String): Double = cascadeLeaf {
        // Every `cascadeLeaf` function is automatically memoized per request (no @Memoize needed!)
        fxApi.fetchRate(currency)
    }

    private fun loadStock(itemId: String): Int = cascadeLeaf {
        stockLoader.load(itemId)
    }

    @Cascade
    fun priceCatalog(itemIds: List<String>, currency: String): List<PricedItem> =
        itemIds.cascadeMap { id ->
            val rate = loadFxRate(currency)
            val stock = loadStock(id)
            PricedItem(id = id, inStock = stock > 0, fxRate = rate)
        }
}
```

For 50 items, `priceCatalog` makes **1** `fxApi.fetchRate` call (automatically deduplicated because `loadFxRate` is a `cascadeLeaf`) and **1** `inventoryRepo.batchFetchStock` call (coalesced via `BatchLoader`) — all running concurrently without any manual `async` or `DataLoader` boilerplate in your business logic.

> [!NOTE]
> **Leaf Memoization & Parameter Pulling:** You do **not** need `@Memoize` on `= cascadeLeaf { ... }` functions — Cascade automatically memoizes every leaf per request by `(function, receiver, resolvedArgs)` (`@Memoize` is only needed on composite non-leaf `@Cascade` functions). Because memoization builds its cache key from the full argument tuple, **every parameter passed to a `cascadeLeaf` (or `@Memoize`) function is pulled in parallel when its returned value is demanded, whether or not that parameter is used in the function body** (if the returned value is pruned and never demanded, none of its parameters are evaluated).

### 3. O(1) Streaming Pagination (`WarmStream`)

```kotlin
suspend fun fetchPage(): List<String> = cascade {
    val ids = randomAccessStream(size = 100_000) { idx -> "item-$idx" }
    val scores = randomAccessStream(size = 100_000) { idx -> idx * 10 }

    // Pushes skip(99_990) down in O(1) — fetches only 10 elements from each source
    ids.zip(scores) { id, score -> "$id:$score" }
        .skip(99_990)
        .take(10)
        .collectToList()
}
```

---

## Documentation

| Document | What It Covers |
| :--- | :--- |
| **[Examples](docs/examples.md)** | Practical patterns for pure `@Cascade` / `cascadeLeaf`, `LazyProduct` pruning, `cascadeMap`, `WarmStream`, `BatchLoader`, `@Memoize`, in-graph error recovery, and Gradle `verifyIr` / `cascadeDagDiagram` setup. |
| **[Architecture](docs/architecture.md)** | Module layout, K2 FIR checkers, `CascadePureDagLowering` IR pipeline, Lean 4 `CascadeIrVerifier` translation validation, and runtime concurrency/memory primitives. |
| **[Pure DAG Specification](docs/pure-dag-spec.md)** | Detailed design spec for non-suspending `@Cascade` semantics, `LazyProduct` projection rules, control-flow lowering, and cross-module ABI. |
| **[Testing & Verification Strategy](docs/testing-strategy.md)** | 6-layer verification pyramid: Lean 4 formal proofs, K2 compiler integration tests, Kotest property testing, JetBrains Lincheck concurrency model checking, error-recovery tests, and JVM 25 micro/macro benchmarks. |
| **[Lean 4 Verification](docs/lean-verification.md)** | Exact guarantees proved by `verifyIr` translation validation (`pure_dag_verify`) and the static Lean 4 proof library, plus the Trusted Computing Base (TCB) and what Lean does not prove. |
| **[Formal Proof Library](cascade-proof/CascadeProof.lean)** | Zero-`sorry` Lean 4 (`4.36.0`) formalization of concurrency soundness, `GatedEvictingLog` safety, `LazyProduct` sibling pruning, and the `pure_dag_verify` compile-time translation validator. |
| **[Pet Shop Example](cascade-example-petshop/)** | Full runnable SSE streaming & hydration showcase (`./gradlew :cascade-example-petshop:run`) with live `/pets/stream`, Perfetto `/pets/profile.json` + `/pets/profile-flow.json`, and interactive `/pets/dag.html`. |

---

## Quickstart & Gradle Setup

Apply the Gradle plugin (`id("com.mindphunk.cascade")`) across JVM, JS, iOS/Native, and Common Kotlin Multiplatform targets:

```kotlin
plugins {
    id("com.mindphunk.cascade")
}

cascade {
    // Optional: generate static HTML/SVG + Mermaid DAG diagrams (`./gradlew cascadeDagDiagram`)
    dagDiagramEnabled = true
    sourceLinkTemplate = "https://github.com/your-org/your-repo/blob/main/{path}#L{line}"

    // Optional: machine-check lowered IR with Lean 4 (`pure_dag_verify`) at compile time
    verifyIr = true
    leanProofDir = file("cascade-proof").absolutePath
}
```

### Supported Targets & Toolchain

- **Targets**: JVM (`JVM_21` bytecode), JS (`nodejs()`), Native (`iosArm64`, `iosSimulatorArm64`, `iosX64`, `linuxX64`)
- **Toolchain**: Gradle `9.9.3`, Kotlin `2.4.21` (K2), JVM Toolchain `25`, Kotlinx Coroutines `1.11.0`, Lean `4.36.0`

### Building & Verifying Locally

```bash
# 1. Run the full verification suite (compiles CascadeProof.olean automatically, plus JVM, JS, Native, compiler, Lean verifyIr, Lincheck, benchmarks, Pet Shop, Spotless)
./gradlew clean check

# 2. Generate JaCoCo coverage reports across runtime, compiler, and Gradle plugin
./gradlew -Pcascade.coverage=true jacocoTestReport

# 3. Generate interactive HTML + Mermaid DAG diagrams for a module
./gradlew cascadeDagDiagram

# 4. Run the interactive Pet Shop SSE & Perfetto profiling demo
./gradlew :cascade-example-petshop:run

# 5. Publish artifacts to mavenLocal() for downstream projects
./gradlew publishToMavenLocal
```
