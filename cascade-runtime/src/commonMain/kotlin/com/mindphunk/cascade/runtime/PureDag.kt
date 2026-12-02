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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ensureActive

/**
 * Constant, already-completed [LazyValue] used by the Cascade K2 compiler plugin to lift
 * eager arguments and literals into implicit [LazyValue] parameters with zero coroutine overhead.
 */
@InternalCascadeApi
public class PureLazyValue<out T>(
    internal val value: T,
) : LazyValue<T> {
    @InternalCascadeApi
    override fun prefetch(context: GraphContext): Deferred<T> = CompletableDeferred(value)

    @InternalCascadeApi
    override fun reserveGate(context: GraphContext): ValueGate<T> = object : ValueGate<T> {
        override fun triggerEarlyPrefetch() {}

        override suspend fun openAndAwait(): T = value

        override suspend fun releaseUnused() {}
    }

    override suspend fun await(): T = value
}

/**
 * Struct-of-lazies carrier implementing [LazyValue] for `Pair`, `Triple`, and `data class`
 * values constructed inside pure non-suspending `@Cascade` functions.
 *
 * - Projecting an individual field via [field] (or [projectLazyField]) returns that field's
 *   [LazyValue] directly without ever prefetching or evaluating sibling fields.
 * - Materializing the whole struct via [await] or [prefetch] (e.g., when returning from
 *   [cascade] or passing to a non-`@Cascade` function) prefetches all fields in parallel
 *   and constructs the concrete Kotlin instance once.
 */
@InternalCascadeApi
public class LazyProduct<out T>(
    private val context: GraphContext,
    private val location: String,
    private val fields: Array<LazyValue<*>>,
    private val materialize: suspend (Array<LazyValue<*>>) -> T,
) : LazyValue<T> {
    private val lock = CascadeLock()
    private var materializedNode: LazyValue<T>? = null

    private fun ensureMaterialized(): LazyValue<T> = withLock(lock) {
        materializedNode ?: context.node(
            location = location,
            prefetch = { fields.toList() },
            compute = { materialize(fields) },
        ).also { materializedNode = it }
    }

    @Suppress("UNCHECKED_CAST")
    public fun <F> field(index: Int): LazyValue<F> = fields[index] as LazyValue<F>

    @InternalCascadeApi
    override fun prefetch(context: GraphContext): Deferred<T> = ensureMaterialized().prefetch(context)

    @InternalCascadeApi
    override fun reserveGate(context: GraphContext): ValueGate<T> = ensureMaterialized().reserveGate(context)

    override suspend fun await(): T = ensureMaterialized().await()
}

/**
 * Creates a [LazyProduct] carrier for `Pair`, `Triple`, or `data class` constructors lowered by
 * the Cascade K2 compiler plugin.
 */
@InternalCascadeApi
public fun <T> lazyProduct(
    context: GraphContext,
    location: String,
    fields: Array<LazyValue<*>>,
    materialize: suspend (Array<LazyValue<*>>) -> T,
): LazyValue<T> = LazyProduct(
    context = context,
    location = location,
    fields = fields,
    materialize = materialize,
)

/**
 * Projects a single field at [fieldIndex] from a [LazyValue] representing a `Pair`, `Triple`,
 * or `data class`:
 * - If [source] is a [LazyProduct], returns the individual field's [LazyValue] directly so
 *   sibling fields are never prefetched or evaluated.
 * - Otherwise (e.g., an opaque [LazyValue] from `cascadeLeaf` or [PureLazyValue]), falls back
 *   to extracting the field lazily via [fallbackExtract].
 */
@InternalCascadeApi
public fun <S, F> projectLazyField(
    source: LazyValue<S>,
    fieldIndex: Int,
    context: GraphContext,
    location: String,
    fallbackExtract: (S) -> F,
): LazyValue<F> {
    if (source is LazyProduct<*>) {
        return source.field(fieldIndex)
    }
    if (source is PureLazyValue<S>) {
        return pureLazyValue(fallbackExtract(source.value))
    }
    return context.node(
        location = location,
        prefetch = { listOf(source) },
        compute = { fallbackExtract(source.await()) },
    )
}

/**
 * Per-request `@Memoize` wrapper for pure non-suspending `@Cascade` functions.
 * Resolves [argValues] first, acquires an atomic [MemoSlot] keyed by `(functionId, resolvedArgs)`,
 * and only pulls [inner] on a cache miss (preventing thundering-herd duplicate execution).
 */
@InternalCascadeApi
public fun <T> memoizeLazyValue(
    context: GraphContext,
    functionId: String,
    argValues: Array<LazyValue<*>>,
    inner: LazyValue<T>,
): LazyValue<T> = context.node(
    location = "memo:$functionId",
    prefetch = { argValues.toList() },
    compute = {
        val resolvedArgs = ArrayList<Any?>(argValues.size)
        for (arg in argValues) {
            resolvedArgs.add(arg.await())
        }
        val memoKey = MemoizeKey(functionId, resolvedArgs)
        while (true) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val slot = context.acquireMemoSlot(memoKey)
            if (slot.isOwner) {
                try {
                    val value = inner.await()
                    return@node context.completeMemoSlot(slot, value)
                } catch (t: Throwable) {
                    context.failMemoSlot(slot, t)
                    throw t
                }
            } else {
                val res = slot.awaitValueOrRetry()
                if (res !== MemoOwnerCancelledSentinel) {
                    @Suppress("UNCHECKED_CAST")
                    return@node res as T
                }
                // Previous owner was cancelled; re-loop to let a surviving caller acquire ownership.
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    },
)

/**
 * Wraps an already-computed value in a zero-overhead [LazyValue].
 * Primarily emitted by the Cascade K2 compiler plugin for non-suspending `@Cascade` functions.
 */
@InternalCascadeApi
public fun <T> pureLazyValue(value: T): LazyValue<T> = PureLazyValue(value)

/**
 * Parallel fan-out combinator over a [List] inside a pure non-suspending `@Cascade` function.
 *
 * The Cascade K2 compiler plugin lowers `list.cascadeMap { item -> ... }` into
 * [cascadeMapInternal], prefetching all element subgraphs in parallel (enabling deterministic
 * quiescent `BatchLoader` coalescing across the list).
 */
@Cascade
public fun <T, R> List<T>.cascadeMap(
    @Suppress("UNUSED_PARAMETER") transform: @Cascade (T) -> R,
): List<R> = error(
    "cascadeMap() must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascade { ... } block.",
)

/**
 * Compiler-lowered runtime implementation of [cascadeMap].
 */
@InternalCascadeApi
public fun <T, R> cascadeMapInternal(
    items: LazyValue<List<T>>,
    context: GraphContext,
    location: String,
    transform: (LazyValue<T>, GraphContext) -> LazyValue<R>,
): LazyValue<List<R>> = context.node(
    location = location,
    prefetch = { listOf(items) },
    compute = {
        val list = items.await()
        if (list.isEmpty()) return@node emptyList()
        val nodes = ArrayList<LazyValue<R>>(list.size)
        for (elem in list) {
            val node = transform(pureLazyValue(elem), context)
            node.prefetch(context)
            nodes.add(node)
        }
        val out = ArrayList<R>(nodes.size)
        for (node in nodes) {
            out.add(node.await())
        }
        out
    },
)

/**
 * Pure-DAG side-channel tap on a [WarmStream]: [dependency] is passed as an ordinary `@Cascade`
 * value and lowered to its underlying `LazyValue<D>` without evaluating it unless the returned
 * telemetry stream (`second`) is actually collected.
 */
@Cascade
public fun <T, M, D> WarmStream<T>.tapWithLazy(
    @Suppress("UNUSED_PARAMETER") dependency: D,
    @Suppress("UNUSED_PARAMETER") computeMetric: (item: T, index: Int, elapsedNs: Long, dep: D) -> M,
): Pair<WarmStream<T>, WarmStream<M>> = error(
    "tapWithLazy() must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascade { ... } block.",
)

/**
 * Compiler-lowered runtime implementation of [tapWithLazy].
 * Returns a [LazyProduct] over the `(resultsStream, telemetryStream)` pair so collecting only
 * `first` never evaluates `dependency` or opens `second`.
 */
@InternalCascadeApi
public fun <T, M, D> tapWithLazyInternal(
    stream: LazyValue<WarmStream<T>>,
    dependency: LazyValue<D>,
    context: GraphContext,
    location: String,
    computeMetric: (item: T, index: Int, elapsedNs: Long, dep: D) -> M,
): LazyValue<Pair<WarmStream<T>, WarmStream<M>>> {
    val pairNode: LazyValue<Pair<WarmStream<T>, WarmStream<M>>> = context.node(
        location = location,
        prefetch = { listOf(stream) },
        compute = {
            val (results, metrics) = stream.await().tapWith(dependency, computeMetric)
            results to metrics
        },
    )
    val firstField = context.node(
        location = "$location.results",
        prefetch = { listOf(pairNode) },
        compute = { pairNode.await().first },
    )
    val secondField = context.node(
        location = "$location.telemetry",
        prefetch = { listOf(pairNode) },
        compute = { pairNode.await().second },
    )
    return lazyProduct(
        context = context,
        location = "$location.pair",
        fields = arrayOf(firstField, secondField),
        materialize = { pairNode.await() },
    )
}

@OptIn(InternalCascadeApi::class)
private suspend fun <T> memoizedInContext(
    context: GraphContext,
    memoKey: MemoizeKey,
    compute: suspend () -> T,
): T {
    while (true) {
        kotlin.coroutines.coroutineContext.ensureActive()
        val slot = context.acquireMemoSlot(memoKey)
        if (slot.isOwner) {
            try {
                val value = compute()
                return context.completeMemoSlot(slot, value)
            } catch (t: Throwable) {
                context.failMemoSlot(slot, t)
                throw t
            }
        } else {
            val res = slot.awaitValueOrRetry()
            if (res !== MemoOwnerCancelledSentinel) {
                @Suppress("UNCHECKED_CAST")
                return res as T
            }
            // Previous owner was cancelled; re-loop to let a surviving caller acquire ownership.
        }
    }
    @Suppress("UNREACHABLE_CODE")
    error("Unreachable")
}

/**
 * Compiler-lowered runtime implementation of [BatchLoader.load].
 * Automatically deduplicates repeated lookups for the same `(loader, key)` within a request
 * via [GraphContext.acquireMemoSlot] while coalescing distinct keys into quiescent batch rounds.
 */
@InternalCascadeApi
public fun <K, V> batchLoaderLoadInternal(
    loader: LazyValue<BatchLoader<K, V>>,
    key: LazyValue<K>,
    context: GraphContext,
    location: String,
): LazyValue<V> = context.node(
    location = location,
    prefetch = { listOf(loader, key) },
    compute = {
        val resolvedLoader = loader.await()
        val resolvedKey = key.await()
        memoizedInContext(
            context = context,
            memoKey = MemoizeKey("batchLoader:${resolvedLoader.groupName}", listOf(resolvedLoader, resolvedKey)),
        ) {
            resolvedLoader.loadWithContext(context, resolvedKey)
        }
    },
)

/**
 * Compiler-lowered runtime implementation of [BatchLoader.loadAll].
 * Automatically deduplicates repeated lookups for the same `(loader, keys)` within a request.
 */
@InternalCascadeApi
public fun <K, V> batchLoaderLoadAllInternal(
    loader: LazyValue<BatchLoader<K, V>>,
    keys: LazyValue<List<K>>,
    context: GraphContext,
    location: String,
): LazyValue<Map<K, V>> = context.node(
    location = location,
    prefetch = { listOf(loader, keys) },
    compute = {
        val resolvedLoader = loader.await()
        val resolvedKeys = keys.await()
        memoizedInContext(
            context = context,
            memoKey = MemoizeKey("batchLoaderAll:${resolvedLoader.groupName}", listOf(resolvedLoader, resolvedKeys)),
        ) {
            resolvedLoader.loadAllWithContext(context, resolvedKeys)
        }
    },
)

/**
 * Compiler-lowered runtime implementation of [cascadeBatch].
 */
@InternalCascadeApi
public fun <K, V> cascadeBatchInternal(
    groupName: LazyValue<String>,
    key: LazyValue<K>,
    windowMs: LazyValue<Long>,
    batchFn: suspend (List<K>) -> Map<K, V>,
    context: GraphContext,
    location: String,
): LazyValue<V> = context.node(
    location = location,
    prefetch = { listOf(groupName, key, windowMs) },
    compute = {
        val g = groupName.await()
        val k = key.await()
        val w = windowMs.await()
        memoizedInContext(
            context = context,
            memoKey = MemoizeKey("cascadeBatch:$g", listOf(k)),
        ) {
            context.batchQueue(g, w, batchFn).request(k)
        }
    },
)

/**
 * Compiler-lowered runtime implementation of [cascadeBatchAll].
 */
@InternalCascadeApi
public fun <K, V> cascadeBatchAllInternal(
    groupName: LazyValue<String>,
    keys: LazyValue<List<K>>,
    windowMs: LazyValue<Long>,
    batchFn: suspend (List<K>) -> Map<K, V>,
    context: GraphContext,
    location: String,
): LazyValue<Map<K, V>> = context.node(
    location = location,
    prefetch = { listOf(groupName, keys, windowMs) },
    compute = {
        val g = groupName.await()
        val ks = keys.await()
        val w = windowMs.await()
        memoizedInContext(
            context = context,
            memoKey = MemoizeKey("cascadeBatchAll:$g", listOf(ks)),
        ) {
            context.batchQueue(g, w, batchFn).requestAll(ks)
        }
    },
)

/**
 * Compiler-lowered runtime implementation of [WarmStream.collectToList].
 */
@InternalCascadeApi
public fun <T> collectToListInternal(
    stream: LazyValue<WarmStream<T>>,
    context: GraphContext,
    location: String,
): LazyValue<List<T>> = context.node(
    location = location,
    prefetch = { listOf(stream) },
    compute = {
        val resolvedStream = stream.await()
        context.sealBlueprints()
        resolvedStream.awaitCollectToList(context)
    },
)

/**
 * Pure `@Cascade` random-access [WarmStream] supporting O(1) structural `skip(n)` push-down
 * and parallel bounded `take(n)` prefetching where each element is computed by a `@Cascade` lambda
 * (e.g., `randomAccessStream(size = 10_000) { idx -> catalogLoader.load(idx) }`).
 */
@Cascade
public fun <T> randomAccessStream(
    @Suppress("UNUSED_PARAMETER") size: Int,
    @Suppress("UNUSED_PARAMETER") fetch: @Cascade (Int) -> T,
): WarmStream<T> = error(
    "randomAccessStream(@Cascade) must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascade { ... } block.",
)

/**
 * Compiler-lowered runtime implementation of `@Cascade` [randomAccessStream].
 */
@InternalCascadeApi
public fun <T> randomAccessStreamInternal(
    size: LazyValue<Int>,
    context: GraphContext,
    location: String,
    fetch: (LazyValue<Int>, GraphContext) -> LazyValue<T>,
): LazyValue<WarmStream<T>> = context.node(
    location = location,
    prefetch = { listOf(size) },
    compute = {
        val resolvedSize = size.await()
        randomAccessStreamSuspend(size = resolvedSize) { idx ->
            val node = fetch(pureLazyValue(idx), context)
            node.prefetch(context)
            node.await()
        }
    },
)

/**
 * Leaf I/O bridge defining an async leaf function via expression-body syntax:
 * `fun loadUser(id: String): User = cascadeLeaf { userApi.fetch(id) }`.
 *
 * - Must be used strictly as the top-level expression body of a non-suspending function.
 * - When [location] is omitted, the Cascade K2 compiler plugin automatically populates it
 *   with the enclosing function's name for stack traces and Perfetto profiling.
 * - `public`, `protected`, and `internal` leaf functions must also be annotated with `@Cascade`;
 *   `private` and local leaf functions are implicitly treated as `@Cascade`.
 * - **Automatic request-scoped memoization:** Every `= cascadeLeaf { ... }` function is
 *   automatically memoized per [GraphContext] (keyed by function signature, receiver, and resolved
 *   arguments) — `@Memoize` is not needed.
 * - **Parameter pulling semantics:** Because memoization resolves the full argument tuple to look
 *   up the cache key, **all parameters of a `cascadeLeaf` function are pulled (prefetched in
 *   parallel and awaited) whenever the leaf's returned value is demanded**, whether or not they
 *   are actually used in the function body. If the leaf's returned value is pruned and never
 *   pulled, none of its parameters are evaluated.
 */
@Cascade
public fun <T> cascadeLeaf(
    @Suppress("UNUSED_PARAMETER") location: String = "",
    @Suppress("UNUSED_PARAMETER") block: suspend () -> T,
): T = error(
    "cascadeLeaf() must be compiled with the Cascade K2 compiler plugin as a function expression body.",
)

/**
 * Root suspending entry point for executing a pure, non-suspending `@Cascade` DAG.
 *
 * The Cascade K2 compiler plugin lowers [block] into a synchronous `(GraphContext) -> LazyValue<T>`
 * graph builder (calling [cascadeGraphInternal]) and pulls the resulting root [LazyValue].
 */
public suspend fun <T> cascade(
    @Suppress("UNUSED_PARAMETER") stallThresholdMs: Long? = null,
    @Suppress("UNUSED_PARAMETER") onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") onProfile: ((CascadeProfileReport) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") block: @Cascade () -> T,
): T = error(
    "cascade() must be compiled with the Cascade K2 compiler plugin.",
)

/**
 * Profiling variant of [cascade] returning both the computed result and its
 * [CascadeProfileReport] (with critical-path slack/drag and Perfetto JSON export).
 */
public suspend fun <T> cascadeProfiled(
    @Suppress("UNUSED_PARAMETER") stallThresholdMs: Long? = null,
    @Suppress("UNUSED_PARAMETER") onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") block: @Cascade () -> T,
): CascadeProfiledResult<T> = error(
    "cascadeProfiled() must be compiled with the Cascade K2 compiler plugin.",
)

/**
 * Compiler-lowered runtime implementation of [cascade]: builds the DAG synchronously via
 * [build], seals stream blueprints, and lazily pulls the root [LazyValue] inside a tracked
 * [GraphContext].
 */
@InternalCascadeApi
public suspend fun <T> cascadeGraphInternal(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    onProfile: ((CascadeProfileReport) -> Unit)? = null,
    build: (GraphContext) -> LazyValue<T>,
): T = cascadeWithContext(
    stallThresholdMs = stallThresholdMs,
    onStall = onStall,
    onProfile = onProfile,
) { context ->
    val rootNode = build(context)
    context.sealBlueprints()
    rootNode.await()
}

/**
 * Compiler-lowered runtime implementation of [cascadeProfiled].
 */
@InternalCascadeApi
public suspend fun <T> cascadeGraphProfiledInternal(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    build: (GraphContext) -> LazyValue<T>,
): CascadeProfiledResult<T> {
    var captured: CascadeProfileReport? = null
    val value = cascadeGraphInternal(
        stallThresholdMs = stallThresholdMs,
        onStall = onStall,
        onProfile = { captured = it },
        build = build,
    )
    return CascadeProfiledResult(
        value = value,
        profile = requireNotNull(captured) { "CascadeProfileReport was not captured" },
    )
}
