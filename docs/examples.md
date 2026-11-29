# Cascade Examples

These examples illustrate how sequential Kotlin `@Cascade` code is lowered by the K2 compiler plugin and executed by `:cascade-runtime`.

## 1. Tier-1 Parallel Demand Hoisting

**What you write:**
```kotlin
@Cascade
suspend fun loadDashboard(user: LazyValue<User>, feed: LazyValue<Feed>): Dashboard {
    val u = user.await()
    val f = feed.await()
    return Dashboard(u, f)
}
```

**What Cascade lowers it to (conceptually):**
```kotlin
suspend fun loadDashboard(
    user: LazyValue<User>,
    feed: LazyValue<Feed>,
    $context: GraphContext,
    $key: Int
): Dashboard {
    // Phase 1: Demand Header (parallel prefetch)
    user.prefetch($context)
    feed.prefetch($context)
    $context.sealBlueprints()

    // Phase 2: Sequential await & exception order
    val u = user.await()
    val f = feed.await()
    return Dashboard(u, f)
}
```
Both RPCs run concurrently while preserving exact sequential return and exception ordering (`user`'s failure is always thrown before `feed`'s if both fail).

## 2. Tier-2 Loop-Invariant Conditional Hoisting

**What you write:**
```kotlin
@Cascade
suspend fun loadProfile(
    includeBilling: Boolean,
    billing: LazyValue<Billing>,
    summary: LazyValue<Summary>
): ProfileView {
    return if (includeBilling) {
        ProfileView(billing = billing.await())
    } else {
        ProfileView(summary = summary.await())
    }
}
```

**What Cascade lowers it to:**
- Evaluates `includeBilling` once into `val _cascadeCond_0 = includeBilling`.
- Emits `if (_cascadeCond_0) billing.prefetch($context)` and `if (!_cascadeCond_0) summary.prefetch($context)` in Phase 1.
- Never speculatively prefetches the untaken branch.

## 3. Tier-3 Data-Dependent `ValueGate` & Monotonic Latch

**What you write:**
```kotlin
@Cascade
suspend fun conditionalEnrich(
    events: WarmStream<Event>,
    enrichment: LazyValue<Details>
): Details? {
    var hasVip = false
    events.collect { e ->
        if (e.isVip) hasVip = true
    }
    return if (hasVip) enrichment.await() else null
}
```

**What Cascade lowers it to:**
1. Reserves `val _cascadeGate_0 = enrichment.reserveGate($context)` and `val _cascadeCursor_0 = events.openCursor($context)` in Phase 1 (pinning stream tickets without firing `enrichment` yet).
2. Injects `_cascadeGate_0.triggerEarlyPrefetch()` immediately when the monotonic latch `hasVip = true` fires during stream collection.
3. Rewrites `enrichment.await()` to `_cascadeGate_0.openAndAwait()` and wraps Phase 2 in `try { ... } finally { _cascadeGate_0.releaseUnused() }` so pinned tickets always flush on untaken or exception paths.

## 4. `WarmStream` Composition & O(1) `skip`

```kotlin
suspend fun fetchPage(): List<String> = cascade { ctx ->
    val ids = ctx.memoizeStream(key = 1, location = "ids") {
        RandomAccessSource(size = 100_000) { idx -> "item-$idx" }
    }
    val scores = ctx.memoizeStream(key = 2, location = "scores") {
        RandomAccessSource(size = 100_000) { idx -> idx * 10 }
    }

    // Pushes skip(99_990) down in O(1) — fetches only 10 elements from each source
    ids.zip(scores) { id, score -> "$id:$score" }
        .skip(99_990)
        .take(10)
        .awaitCollectToList(ctx)
}
```

## 5. Request-Scoped `@Memoize` & `@BatchGroup`

```kotlin
object UserService {
    @Cascade
    @Memoize
    suspend fun resolvePermissions(userId: String): Permissions? {
        // Concurrent callers with the same userId coalesce onto a single MemoSlot;
        // null results are cached, and cancelled owners evict cleanly for recovery.
        return fetchPermissionsFromStore(userId)
    }

    @Cascade
    @BatchGroup(groupName = "user-profiles", windowMs = 5L)
    suspend fun loadUsers(ids: List<String>): Map<String, User> {
        return fetchUsersBatchRpc(ids)
    }
}
```

## 6. In-Graph Error Recovery

Because `FirCascadeSafetyChecker` bans catching broad supertypes of `CancellationException`, recover from node failures by catching `CascadeExecutionException` (or a specific non-cancellation domain exception):

```kotlin
@Cascade
suspend fun loadWithFallback(
    primary: LazyValue<Config>,
    fallback: LazyValue<Config>
): Config {
    return try {
        primary.await()
    } catch (e: CascadeExecutionException) {
        if (e.cause !is IllegalArgumentException) throw e
        fallback.await()
    }
}
```

## 7. Enabling Lean 4 `verifyIr` in Gradle

```kotlin
plugins {
    id("io.cascade")
}

cascade {
    verifyIr.set(true)
    leanProofDir.set(file("cascade-proof").absolutePath)
    // Optional: override if `lean` is not on PATH
    // leanBinary.set("/path/to/lean")
}
```
