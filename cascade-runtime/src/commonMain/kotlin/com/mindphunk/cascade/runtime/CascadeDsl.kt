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
 */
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
    public suspend fun load(key: K): V = cascadeBatch(groupName, key, windowMs, batchFn)

    /**
     * Loads all [keys], automatically coalescing with concurrent calls in the active wave.
     */
    public suspend fun loadAll(keys: List<K>): Map<K, V> = cascadeBatchAll(groupName, keys, windowMs, batchFn)
}

/**
 * Collects all elements of a [WarmStream] into a [List] using the active [GraphContext].
 */
@OptIn(InternalCascadeApi::class)
public suspend fun <T> WarmStream<T>.collectToList(): List<T> {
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
