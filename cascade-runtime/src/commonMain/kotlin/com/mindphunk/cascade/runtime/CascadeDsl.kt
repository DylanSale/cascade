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

package com.mindphunk.cascade.runtime

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Carries the implicit request-scoped [GraphContext] through structured coroutine scopes
 * created by [cascade] and [cascadeProfiled].
 */
internal class CascadeContextElement(
    val graphContext: GraphContext,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CascadeContextElement>
}

private val unkeyedBatchSeq = CascadeAtomicInt(0)

/**
 * Retrieves the implicit [GraphContext] for the active `cascade { ... }` execution scope.
 * Used by suspending leaf helpers ([cascadeBatch], [BatchLoader.load], [WarmStream.collectToList]).
 */
@InternalCascadeApi
public suspend fun currentGraphContext(): GraphContext = coroutineContext[CascadeContextElement]?.graphContext
    ?: throw IllegalStateException(
        "No active Cascade GraphContext in coroutineContext. Call inside a cascadeLeaf { ... } or cascade { ... } execution.",
    )

/**
 * Coalesces a single-key lookup into the request-scoped batch queue named [groupName],
 * flushing deterministically when the current applicative wave reaches quiescence
 * (or after [windowMs] as a fallback when other branches perform non-batch I/O).
 *
 * Results are automatically memoized per request by `(groupName, key)`.
 */
@Cascade
public fun <K, V> cascadeBatch(
    @Suppress("UNUSED_PARAMETER") groupName: String,
    @Suppress("UNUSED_PARAMETER") key: K,
    @Suppress("UNUSED_PARAMETER") windowMs: Long = 2L,
    @Suppress("UNUSED_PARAMETER") batchFn: suspend (List<K>) -> Map<K, V>,
): V = error(
    "cascadeBatch() must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascade { ... } block.",
)

/**
 * Low-level suspending variant of [cascadeBatch] using the implicit [currentGraphContext].
 * Intended for runtime tests and internal suspending callers not compiled with the Cascade K2 plugin.
 */
@InternalCascadeApi
public suspend fun <K, V> cascadeBatchSuspend(
    groupName: String,
    key: K,
    windowMs: Long = 2L,
    batchFn: suspend (List<K>) -> Map<K, V>,
): V = currentGraphContext().batchQueue(groupName, windowMs, batchFn).request(key)

/**
 * Coalesces a multi-key lookup into the request-scoped batch queue named [groupName],
 * flushing deterministically when the current applicative wave reaches quiescence
 * (or after [windowMs] as a fallback).
 *
 * Results are automatically memoized per request by `(groupName, keys)`.
 */
@Cascade
public fun <K, V> cascadeBatchAll(
    @Suppress("UNUSED_PARAMETER") groupName: String,
    @Suppress("UNUSED_PARAMETER") keys: List<K>,
    @Suppress("UNUSED_PARAMETER") windowMs: Long = 2L,
    @Suppress("UNUSED_PARAMETER") batchFn: suspend (List<K>) -> Map<K, V>,
): Map<K, V> = error(
    "cascadeBatchAll() must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascade { ... } block.",
)

/**
 * Low-level suspending variant of [cascadeBatchAll] using the implicit [currentGraphContext].
 * Intended for runtime tests and internal suspending callers not compiled with the Cascade K2 plugin.
 */
@InternalCascadeApi
public suspend fun <K, V> cascadeBatchAllSuspend(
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
     * Loads a single [key], automatically coalescing with concurrent calls in the active wave
     * and memoizing per request.
     */
    @Cascade
    public fun load(
        @Suppress("UNUSED_PARAMETER") key: K,
    ): V = error(
        "BatchLoader.load() must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascade { ... } block.",
    )

    /**
     * Loads all [keys], automatically coalescing with concurrent calls in the active wave
     * and memoizing per request.
     */
    @Cascade
    public fun loadAll(
        @Suppress("UNUSED_PARAMETER") keys: List<K>,
    ): Map<K, V> = error(
        "BatchLoader.loadAll() must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascade { ... } block.",
    )

    /**
     * Low-level suspending variant of [load] using the implicit [currentGraphContext].
     */
    @InternalCascadeApi
    public suspend fun loadSuspend(key: K): V = cascadeBatchSuspend(groupName, key, windowMs, batchFn)

    /**
     * Low-level suspending variant of [loadAll] using the implicit [currentGraphContext].
     */
    @InternalCascadeApi
    public suspend fun loadAllSuspend(keys: List<K>): Map<K, V> = cascadeBatchAllSuspend(groupName, keys, windowMs, batchFn)

    @InternalCascadeApi
    internal suspend fun loadWithContext(context: GraphContext, key: K): V = context.batchQueue(groupName, windowMs, batchFn).request(key)

    @InternalCascadeApi
    internal suspend fun loadAllWithContext(context: GraphContext, keys: List<K>): Map<K, V> = context.batchQueue(groupName, windowMs, batchFn).requestAll(keys)
}

/**
 * Collects all elements of a [WarmStream] into a [List] using the active [GraphContext].
 */
@Cascade
public fun <T> WarmStream<T>.collectToList(): List<T> = error(
    "WarmStream.collectToList() must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascade { ... } block.",
)

/**
 * Low-level suspending variant of [collectToList] using the implicit [currentGraphContext].
 */
@InternalCascadeApi
public suspend fun <T> WarmStream<T>.collectToListSuspend(): List<T> {
    val ctx = currentGraphContext()
    ctx.sealBlueprints()
    return awaitCollectToList(ctx)
}

/**
 * Prefetches all [LazyValue] nodes in this collection in parallel and awaits their results
 * in collection order using the active [GraphContext].
 */
@InternalCascadeApi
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
