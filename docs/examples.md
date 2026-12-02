# Cascade Examples

These examples illustrate how idiomatic, non-suspending Kotlin `@Cascade` DAG functions and `cascadeLeaf` I/O leaves are lowered by the K2 compiler plugin and executed by `:cascade-runtime`.

To build intuition for what the plugin generates, each core example includes an **equivalent hand-written `suspend` coroutine version** that produces the same concurrency, laziness, memoization, and exception-ordering behavior.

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

**Equivalent `suspend` coroutine code:**

```kotlin
class DashboardService(private val userApi: UserApi, private val feedApi: FeedApi) {
    suspend fun execute(id: String): Dashboard = coroutineScope {
        val user = async { userApi.fetch(id) }
        val feed = async { feedApi.fetch(id) }
        // Awaited in source order: both run in parallel, but if both fail,
        // `user`'s exception is always thrown first.
        Dashboard(user.await(), feed.await())
    }
}
```

## 2. Diamond Dependencies & Conditional Branching

When multiple expressions depend on the same intermediate value, Cascade evaluates it once and fans out all downstream consumers in parallel — while never starting nodes inside untaken `if`/`when` branches:

```kotlin
class HomeService(
    private val userApi: UserApi,
    private val recsApi: RecsApi,
    private val notifApi: NotifApi,
) {
    private fun loadUser(id: String): User = cascadeLeaf { userApi.fetch(id) }
    private fun loadRecs(user: User): List<Item> = cascadeLeaf { recsApi.forUser(user.tier) }
    private fun loadNotifs(user: User): List<Alert> = cascadeLeaf { notifApi.unread(user.id) }

    @Cascade
    fun loadHome(id: String, showNotifs: Boolean): HomePage {
        val user = loadUser(id)
        val recs = loadRecs(user)
        val notifs = loadNotifs(user)
        return if (showNotifs) {
            HomePage(user.name, recs, notifs)
        } else {
            // `loadNotifs` is never started when `showNotifs == false`
            HomePage(user.name, recs, emptyList())
        }
    }

    suspend fun execute(id: String, showNotifs: Boolean): HomePage =
        cascade { loadHome(id, showNotifs) }
}
```

**Equivalent `suspend` coroutine code:**

```kotlin
suspend fun execute(id: String, showNotifs: Boolean): HomePage = coroutineScope {
    val user = async(start = CoroutineStart.LAZY) { userApi.fetch(id) }
    val recs = async(start = CoroutineStart.LAZY) { recsApi.forUser(user.await().tier) }
    val notifs = async(start = CoroutineStart.LAZY) { notifApi.unread(user.await().id) }

    if (showNotifs) {
        // Start all dependencies needed by this branch in parallel
        user.start(); recs.start(); notifs.start()
        HomePage(user.await().name, recs.await(), notifs.await())
    } else {
        // Only start `user` and `recs` — `notifs` is never launched
        user.start(); recs.start()
        HomePage(user.await().name, recs.await(), emptyList())
    }
}
```

## 3. Lazy `Pair` / `Triple` / `data class` Pruning (`LazyProduct`)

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

**Equivalent `suspend` coroutine code:**

To get the same per-field pruning by hand, you would have to replace the plain `UserBundle` return type with a struct of `Deferred`s and manually start only the fields read on each branch:

```kotlin
class DeferredUserBundle(
    val profile: Deferred<Profile>,
    val auditLog: Deferred<AuditLog>,
)

suspend fun loadDisplayName(id: String, includeAudit: Boolean): String = coroutineScope {
    val bundle = DeferredUserBundle(
        profile = async(start = CoroutineStart.LAZY) { fetchProfile(id) },
        auditLog = async(start = CoroutineStart.LAZY) { fetchExpensiveAudit(id) },
    )
    if (includeAudit) {
        // Both fields start in parallel when both are read
        bundle.profile.start()
        bundle.auditLog.start()
        "${bundle.profile.await().name} (${bundle.auditLog.await().entries.size})"
    } else {
        // `bundle.auditLog` is never started
        bundle.profile.await().name
    }
}
```

Cascade performs this struct-of-lazies rewrite (`LazyProduct` + `projectLazyField`) automatically for `Pair`, `Triple`, and any `data class`, while keeping your source code as plain value types.

## 4. Parallel Fan-Out (`cascadeMap`), Automatic Leaf Memoization & `@Memoize`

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

**Equivalent `suspend` coroutine code:**

```kotlin
suspend fun priceItems(itemIds: List<String>, currency: String): List<PricedItem> = coroutineScope {
    // Request-scoped single-flight cache (automatic for every `cascadeLeaf` and `@Memoize`)
    val fxCache = ConcurrentHashMap<String, Deferred<Double>>()
    val priceCache = ConcurrentHashMap<String, Deferred<Double>>()

    fun loadFxRateMemo(curr: String): Deferred<Double> =
        fxCache.computeIfAbsent(curr) { async { fetchExchangeRateRpc(curr) } }

    fun loadBasePriceMemo(id: String): Deferred<Double> =
        priceCache.computeIfAbsent(id) { async { fetchBasePriceRpc(id) } }

    // All items fan out in parallel; every item shares the single in-flight `loadFxRateMemo(currency)`
    itemIds.map { id ->
        async {
            val rate = loadFxRateMemo(currency)
            val basePrice = loadBasePriceMemo(id)
            PricedItem(id, basePrice.await() * rate.await())
        }
    }.awaitAll()
}
```

## 5. `WarmStream` Composition, O(1) `skip`, & `tapWithLazy`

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

Use `randomAccessStream` inside `@Cascade` functions when fetching via `@Cascade` / `BatchLoader` calls, or `randomAccessStreamSuspend` when invoking external `suspend` RPCs directly.

## 6. Quiescent Batch Coalescing (`BatchLoader`)

`BatchLoader.load`, `BatchLoader.loadAll`, `cascadeBatch`, and `cascadeBatchAll` are first-class `@Cascade` functions with automatic per-request memoization — call them directly inside `@Cascade` functions without a `cascadeLeaf` wrapper (reserve `cascadeLeaf` for external `suspend` RPCs outside the `GraphContext`):

```kotlin
class CatalogService(private val repo: CatalogRepo) {
    private val itemLoader = BatchLoader<String, Item?>("catalog-items") { ids ->
        repo.batchFetchItems(ids) // explicit null values are preserved via containsKey
    }

    @Cascade
    fun loadItemPair(a: String, b: String): Pair<Item?, Item?> =
        itemLoader.load(a) to itemLoader.load(b)
}
```

## 7. In-Graph Error Recovery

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

**Equivalent `suspend` coroutine code:**

```kotlin
suspend fun loadWithFallback(id: String): Config = coroutineScope {
    val primary = async(start = CoroutineStart.LAZY) { fetchPrimaryConfig(id) }
    val fallback = async(start = CoroutineStart.LAZY) { fetchFallbackConfig(id) }
    try {
        primary.await()
    } catch (e: IllegalArgumentException) {
        // `fallback` is only started if `primary` throws IllegalArgumentException;
        // CancellationException is never swallowed.
        fallback.await()
    }
}
```

## 8. Enabling Lean 4 `verifyIr` & DAG Diagrams in Gradle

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
