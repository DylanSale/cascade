/*
 * Copyright 2026 Dylan Sale
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.cascade.runtime

import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Carries the implicit request-scoped [GraphContext] through structured coroutine scopes
 * created by [cascade].
 */
internal class CascadeContextElement(
    val graphContext: GraphContext,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CascadeContextElement>
}

private val unkeyedNodeSeq = AtomicInteger(0)
private val unkeyedBatchSeq = AtomicInteger(0)

/**
 * Retrieves the implicit [GraphContext] for the current `cascade { ... }` coroutine scope.
 * Used by built-in `@Cascade` DSL functions and compiler-lowered call sites.
 */
@InternalCascadeApi
public suspend fun currentGraphContext(): GraphContext = coroutineContext[CascadeContextElement]?.graphContext
    ?: throw IllegalStateException(
        "No active Cascade GraphContext in coroutineContext. Call inside cascade { ... } or a @Cascade function.",
    )

/**
 * Creates a lazily evaluated [LazyValue] node in the implicit [GraphContext].
 * When [key] is provided, calls with the same key within the same request share the
 * memoized node; when [key] is omitted, a fresh unique key is allocated so non-capturing
 * lambdas never accidentally collide.
 */
@Cascade
@OptIn(InternalCascadeApi::class)
public suspend fun <T> cascadeValue(
    key: Any? = null,
    location: String = "cascadeValue",
    block: @Cascade suspend () -> T,
): LazyValue<T> {
    val ctx = currentGraphContext()
    val nodeKey = key?.hashCode() ?: (0x4000_0000 xor unkeyedNodeSeq.incrementAndGet())
    return ctx.node(key = nodeKey, location = location) { block() }
}

/**
 * Creates a memoized [WarmStream] backed by a sliding-window blueprint in the implicit
 * [GraphContext].
 */
@Cascade
@OptIn(InternalCascadeApi::class)
public suspend fun <T> cascadeStream(
    key: Any? = null,
    location: String = "cascadeStream",
    factory: () -> WarmStream<T>,
): WarmStream<T> {
    val ctx = currentGraphContext()
    val streamKey = key?.hashCode() ?: (0x5000_0000 xor unkeyedNodeSeq.incrementAndGet())
    return ctx.memoizeStream(key = streamKey, location = location, factory = factory)
}

/**
 * Creates an O(1)-skippable random-access [WarmStream] in the implicit [GraphContext].
 */
@Cascade
public suspend fun <T> cascadeRandomAccessStream(
    size: Int,
    @Suppress("UNUSED_PARAMETER") key: Any? = null,
    @Suppress("UNUSED_PARAMETER") location: String = "cascadeRandomAccessStream",
    fetch: @Cascade suspend (Int) -> T,
): WarmStream<T> {
    @OptIn(InternalCascadeApi::class)
    currentGraphContext() // verifies active cascade context
    return randomAccessStream(size, fetch)
}

/**
 * Coalesces a single-key lookup into the request-scoped batch queue named [groupName],
 * flushing deterministically when the current applicative wave reaches quiescence
 * (or after [windowMs] as a fallback when other branches perform non-batch I/O).
 */
@Cascade
@OptIn(InternalCascadeApi::class)
public suspend fun <K, V> cascadeBatch(
    groupName: String,
    key: K,
    windowMs: Long = 2L,
    batchFn: suspend (List<K>) -> Map<K, V>,
): V = currentGraphContext().batchQueue(groupName, windowMs, batchFn).request(key)

/**
 * Coalesces a multi-key lookup into the request-scoped batch queue named [groupName],
 * flushing deterministically when the current applicative wave reaches quiescence
 * (or after [windowMs] as a fallback).
 */
@Cascade
@OptIn(InternalCascadeApi::class)
public suspend fun <K, V> cascadeBatchAll(
    groupName: String,
    keys: List<K>,
    windowMs: Long = 2L,
    batchFn: suspend (List<K>) -> Map<K, V>,
): Map<K, V> = currentGraphContext().batchQueue(groupName, windowMs, batchFn).requestAll(keys)

/**
 * Reusable, stateless single-key and multi-key batch loader backed by the active request's
 * [GraphContext]. Instances can be safely shared across requests (e.g., as repository fields)
 * while isolating batch queues per request.
 */
public class BatchLoader<K, V>(
    public val groupName: String = "BatchLoader@${unkeyedBatchSeq.incrementAndGet()}",
    public val windowMs: Long = 2L,
    private val batchFn: suspend (List<K>) -> Map<K, V>,
) {
    /**
     * Loads a single [key], automatically coalescing with concurrent calls in the active wave.
     */
    @Cascade
    public suspend fun load(key: K): V = cascadeBatch(groupName, key, windowMs, batchFn)

    /**
     * Loads all [keys], automatically coalescing with concurrent calls in the active wave.
     */
    @Cascade
    public suspend fun loadAll(keys: List<K>): Map<K, V> = cascadeBatchAll(groupName, keys, windowMs, batchFn)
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

/**
 * Prefetches all [LazyValue] nodes in this collection in parallel and awaits their results
 * in collection order using the implicit [GraphContext].
 */
@Cascade
@OptIn(InternalCascadeApi::class)
public suspend fun <T> Collection<LazyValue<T>>.awaitAll(): List<T> {
    if (isEmpty()) return emptyList()
    val ctx = currentGraphContext()
    for (node in this) {
        node.prefetch(ctx)
    }
    ctx.sealBlueprints()
    val out = ArrayList<T>(size)
    for (node in this) {
        out.add(node.await())
    }
    return out
}
