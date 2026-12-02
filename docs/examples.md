# Cascade Examples

These examples illustrate how idiomatic, non-suspending Kotlin `@Cascade` DAG functions and `cascadeLeaf` I/O leaves are lowered by the K2 compiler plugin and executed by `:cascade-runtime`.

## 1. Pure Non-Suspending `@Cascade` Functions & Parallel Leaves

```kotlin
class DashboardService(private val userApi: UserApi, private val feedApi: FeedApi) {
    private fun loadUser(id: String): User = cascadeLeaf { userApi.fetch(id) }
    private fun loadFeed(id: String): Feed = cascadeLeaf { feedApi.fetch(id) }

    @Cascade
    fun loadDashboard(id: String): Dashboard {
        val user = loadUser(id)
        val feed = loadFeed(id)
        return Dashboard(user, feed)
    }

    suspend fun execute(id: String): Dashboard = cascade { loadDashboard(id) }
}
```

Both `loadUser` and `loadFeed` run concurrently in parallel while preserving exact sequential return and exception ordering (`user`'s failure is always thrown before `feed`'s if both fail).

## 2. Lazy `Pair` / `Triple` / `data class` Pruning (`LazyProduct`)

```kotlin
data class UserBundle(val profile: Profile, val auditLog: AuditLog)

class ProfileService {
    private fun loadProfile(id: String): Profile = cascadeLeaf { fetchProfile(id) }
    private fun loadAuditLog(id: String): AuditLog = cascadeLeaf { fetchExpensiveAudit(id) }

    @Cascade
    fun loadBundle(id: String): UserBundle =
        UserBundle(loadProfile(id), loadAuditLog(id))

    @Cascade
    fun loadDisplayName(id: String, includeAudit: Boolean): String {
        val bundle = loadBundle(id)
        // `bundle.auditLog` is never prefetched or evaluated when `includeAudit == false`!
        return if (includeAudit) {
            "${bundle.profile.name} (${bundle.auditLog.entries.size})"
        } else {
            bundle.profile.name
        }
    }
}
```

## 3. Parallel Fan-Out (`cascadeMap`), Automatic Leaf Memoization & `@Memoize`

Every `= cascadeLeaf { ... }` function is **automatically memoized per request** by `(function, receiver, resolvedArgs)` — you do **not** need `@Memoize` on leaves. Use `@Memoize` only on composite (non-leaf) `@Cascade` functions when you want to deduplicate their combined result across multiple call sites.

> **Parameter pulling on `cascadeLeaf` / `@Memoize`:** When a `cascadeLeaf` (or `@Memoize`) value is demanded, **all of its parameters are pulled in parallel** to build the memoization cache key — even if a parameter is unused or only conditionally read inside the function body. (If the returned value itself is pruned and never pulled, none of its parameters are evaluated.)

```kotlin
class PricingService {
    // Automatically memoized per request — no @Memoize needed!
    @Cascade
    fun loadFxRate(currency: String): Double = cascadeLeaf {
        fetchExchangeRateRpc(currency)
    }

    private fun loadBasePrice(id: String): Double = cascadeLeaf {
        fetchBasePriceRpc(id)
    }

    // Optional @Memoize on a composite (non-leaf) @Cascade function:
    @Cascade
    @Memoize
    fun computeDiscountTier(userId: String, currency: String): Double {
        val fx = loadFxRate(currency)
        val profile = loadProfile(userId)
        return profile.discountPct * fx
    }

    @Cascade
    fun priceItems(itemIds: List<String>, currency: String): List<PricedItem> {
        // Fan-out runs concurrently across all items; loadFxRate(currency) executes once per request.
        return itemIds.cascadeMap { id ->
            val rate = loadFxRate(currency)
            val basePrice = loadBasePrice(id)
            PricedItem(id, basePrice * rate)
        }
    }
}
```

## 4. `WarmStream` Composition, O(1) `skip`, & `tapWithLazy`

```kotlin
suspend fun fetchPage(includeTelemetry: Boolean): List<String> = cascade {
    val ids = randomAccessStream(size = 100_000) { idx -> "item-$idx" }
    val scores = randomAccessStream(size = 100_000) { idx -> idx * 10 }

    // Pushes skip(99_990) down in O(1) — fetches only 10 elements from each source
    ids.zip(scores) { id, score -> "$id:$score" }
        .skip(99_990)
        .take(10)
        .collectToList()
}
```

## 5. Quiescent Batch Coalescing (`BatchLoader`)

```kotlin
class CatalogService(private val repo: CatalogRepo) {
    private val itemLoader = BatchLoader<String, Item?>("catalog-items") { ids ->
        repo.batchFetchItems(ids) // explicit null values are preserved via containsKey
    }

    @Cascade
    fun loadItem(id: String): Item? = cascadeLeaf {
        itemLoader.load(id)
    }
}
```

## 6. In-Graph Error Recovery

Because `FirCascadeSafetyChecker` bans catching broad supertypes of `CancellationException` without rethrowing the caught parameter, recover from node failures by catching either a specific non-cancellation domain exception directly (Cascade transparently unwraps `CascadeExecutionException.cause` in `@Cascade` `try/catch` blocks) or `CascadeExecutionException`:

```kotlin
@Cascade
fun loadWithFallback(id: String): Config =
    try {
        loadPrimaryConfig(id)
    } catch (e: IllegalArgumentException) {
        loadFallbackConfig(id)
    }
```

## 7. Enabling Lean 4 `verifyIr` & DAG Diagrams in Gradle

```kotlin
plugins {
    id("com.mindphunk.cascade")
}

cascade {
    verifyIr = true
    leanProofDir = file("cascade-proof").absolutePath
    // Optional: override if `lean` is not on PATH
    // leanBinary = "/path/to/lean"

    // Static HTML/SVG/Mermaid DAG diagrams (`./gradlew cascadeDagDiagram`)
    dagDiagramEnabled = true
    sourceLinkTemplate = "https://github.com/org/repo/blob/main/{path}#L{line}"
}
```
