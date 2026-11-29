package io.cascade.runtime

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Carries the implicit request-scoped [GraphContext] through structured coroutine scopes
 * created by [cascade].
 */
internal class CascadeContextElement(
    val graphContext: GraphContext
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CascadeContextElement>
}

/**
 * Retrieves the implicit [GraphContext] for the current `cascade { ... }` coroutine scope.
 * Used by built-in `@Cascade` remember functions and compiler-lowered call sites.
 */
@InternalCascadeApi
public suspend fun currentGraphContext(): GraphContext =
    coroutineContext[CascadeContextElement]?.graphContext
        ?: throw IllegalStateException(
            "No active Cascade GraphContext in coroutineContext. Call inside cascade { ... } or a @Cascade function."
        )

/**
 * Remembers a lazily evaluated, memoized [LazyValue] node in the implicit [GraphContext]
 * (analogous to `remember` in Jetpack Compose).
 */
@Cascade
@OptIn(InternalCascadeApi::class)
public suspend fun <T> rememberNode(
    key: Any? = null,
    location: String = "rememberNode",
    block: suspend () -> T
): LazyValue<T> {
    val ctx = currentGraphContext()
    val nodeKey = key?.hashCode() ?: System.identityHashCode(block)
    return ctx.node(key = nodeKey, location = location) { block() }
}

/**
 * Remembers a memoized [WarmStream] backed by a sliding-window blueprint in the implicit
 * [GraphContext].
 */
@Cascade
@OptIn(InternalCascadeApi::class)
public suspend fun <T> rememberStream(
    key: Any? = null,
    location: String = "rememberStream",
    factory: () -> WarmStream<T>
): WarmStream<T> {
    val ctx = currentGraphContext()
    val streamKey = key?.hashCode() ?: System.identityHashCode(factory)
    return ctx.memoizeStream(key = streamKey, location = location, factory = factory)
}

/**
 * Remembers an O(1)-skippable random-access [WarmStream] in the implicit [GraphContext].
 */
@Cascade
public suspend fun <T> rememberRandomAccessStream(
    size: Int,
    @Suppress("UNUSED_PARAMETER") key: Any? = null,
    @Suppress("UNUSED_PARAMETER") location: String = "rememberRandomAccessStream",
    fetch: suspend (Int) -> T
): WarmStream<T> {
    @OptIn(InternalCascadeApi::class)
    currentGraphContext() // verifies active cascade context
    return randomAccessStream(size, fetch)
}

/**
 * Collects all elements of a [WarmStream] into a [List] using the implicit [GraphContext].
 */
@Cascade
@OptIn(InternalCascadeApi::class)
public suspend fun <T> WarmStream<T>.collectToList(): List<T> {
    val ctx = currentGraphContext()
    ctx.sealBlueprints()
    return awaitCollectToList(ctx)
}
