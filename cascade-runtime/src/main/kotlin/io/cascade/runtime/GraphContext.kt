package io.cascade.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Synthesized Cascade data-flow stack trace showing the chain of @Cascade dependencies.
 */
public data class CascadeStackTrace(public val frames: List<String> = emptyList()) {
    public fun append(location: String): CascadeStackTrace = CascadeStackTrace(frames + location)

    public fun format(): String = frames.joinToString(separator = "\n  at ")
}

/**
 * Exception thrown when a Cascade DAG node fails, carrying the synthesized [CascadeStackTrace].
 */
public class CascadeExecutionException(
    public val cascadeTrace: CascadeStackTrace,
    cause: Throwable
) : RuntimeException("Cascade node execution failed:\n  at ${cascadeTrace.format()}", cause)

/**
 * Composite key for per-request [@Memoize] slot caching.
 */

/**
 * Atomic per-request memoization slot preventing thundering-herd duplicate execution,
 * caching `null` return values, and propagating exceptions to concurrent waiters.
 */
@InternalCascadeApi
public class MemoSlot(
    public val isOwner: Boolean,
    internal val key: MemoizeKey,
    internal val deferred: CompletableDeferred<Any?>
) {
    public suspend fun awaitValue(): Any? = deferred.await()

    internal fun complete(value: Any?) {
        deferred.complete(value)
    }

    internal fun fail(error: Throwable) {
        deferred.completeExceptionally(error)
    }

    internal fun cancel(error: CancellationException) {
        deferred.cancel(error)
    }
}

@InternalCascadeApi
public data class MemoizeKey(
    public val functionId: String,
    public val args: List<Any?>
)

/**
 * Coalesces concurrent calls within [windowMs] into a single batch execution.
 */
@InternalCascadeApi
public class BatchGroupScheduler<K, V>(
    private val context: GraphContext,
    private val windowMs: Long,
    private val batchFn: suspend (List<K>) -> Map<K, V>
) {
    private val mutex = Mutex()
    private val pendingKeys = LinkedHashMap<K, CompletableDeferred<V>>()
    private var scheduledJob: Job? = null

    public suspend fun request(key: K): V {
        val deferred: CompletableDeferred<V>
        mutex.withLock {
            deferred = pendingKeys.getOrPut(key) { CompletableDeferred() }
            if (scheduledJob == null) {
                scheduledJob = context.coroutineScope.launch {
                    delay(windowMs)
                    flushBatch()
                }
            }
        }
        return deferred.await()
    }

    public suspend fun requestAll(keys: List<K>): Map<K, V> {
        val deferreds = LinkedHashMap<K, CompletableDeferred<V>>(keys.size)
        mutex.withLock {
            for (key in keys) {
                deferreds[key] = pendingKeys.getOrPut(key) { CompletableDeferred() }
            }
            if (scheduledJob == null && pendingKeys.isNotEmpty()) {
                scheduledJob = context.coroutineScope.launch {
                    delay(windowMs)
                    flushBatch()
                }
            }
        }
        val out = LinkedHashMap<K, V>(deferreds.size)
        for ((k, d) in deferreds) {
            out[k] = d.await()
        }
        return out
    }

    private suspend fun flushBatch() {
        val batchToExecute: Map<K, CompletableDeferred<V>>
        mutex.withLock {
            batchToExecute = HashMap(pendingKeys)
            pendingKeys.clear()
            scheduledJob = null
        }
        if (batchToExecute.isEmpty()) return

        try {
            val results = batchFn(batchToExecute.keys.toList())
            for ((key, deferred) in batchToExecute) {
                val value = results[key]
                if (value != null) {
                    deferred.complete(value)
                } else {
                    deferred.completeExceptionally(NoSuchElementException("Batch result missing for key: $key"))
                }
            }
        } catch (e: CancellationException) {
            batchToExecute.values.forEach { it.cancel(e) }
            throw e
        } catch (t: Throwable) {
            batchToExecute.values.forEach { it.completeExceptionally(t) }
        }
    }
}

/**
 * Hidden execution context injected by the compiler into every @Cascade function ($context: GraphContext)
 * to manage node memoization, stream blueprints, batching, stall detection, and traces.
 */
public interface GraphContext {
    public val coroutineScope: CoroutineScope
    public val callSiteTrace: CascadeStackTrace

    @InternalCascadeApi
    public fun <T> node(
        key: Int,
        location: String,
        onReserveTickets: () -> List<StreamTicket<*>> = ::emptyList,
        prefetch: () -> List<LazyValue<*>> = ::emptyList,
        compute: suspend (reservedTickets: List<StreamTicket<*>>) -> T
    ): LazyValue<T>

    @InternalCascadeApi
    public fun <T> memoizeStream(
        key: Int,
        location: String,
        factory: () -> WarmStream<T>
    ): WarmStreamBlueprint<T>

    @InternalCascadeApi
    public fun <T> memoize(
        memoKey: MemoizeKey,
        compute: suspend () -> T
    ): LazyValue<T>


    /** Atomically acquires a per-request memoization slot (owner computes, others await). */
    @InternalCascadeApi
    public fun acquireMemoSlot(memoKey: MemoizeKey): MemoSlot

    /** Completes an owned memoization slot with [value] (including `null`). */
    @InternalCascadeApi
    public fun <T> completeMemoSlot(slot: MemoSlot, value: T): T

    /** Completes an owned memoization slot exceptionally so concurrent waiters never hang. */
    @InternalCascadeApi
    public fun failMemoSlot(slot: MemoSlot, error: Throwable)

    @InternalCascadeApi
    public fun <K, V> batchQueue(
        groupName: String,
        windowMs: Long = 2L,
        batchFn: suspend (List<K>) -> Map<K, V>
    ): BatchGroupScheduler<K, V>

    @InternalCascadeApi
    public fun sealBlueprints()

    @InternalCascadeApi
    public suspend fun <T> withTraceFrame(location: String, block: suspend () -> T): T
}

@OptIn(InternalCascadeApi::class)
internal class DefaultGraphContext(
    override val coroutineScope: CoroutineScope,
    override val callSiteTrace: CascadeStackTrace = CascadeStackTrace(),
    private val stallThresholdMs: Long? = null,
    private val onStall: ((CascadeStackTrace, Long) -> Unit)? = null
) : GraphContext {

    private val nodes = ConcurrentHashMap<Int, LazyValue<*>>()
    private val streamBlueprints = ConcurrentHashMap<Int, WarmStreamBlueprint<*>>()
    private val memoizedSlots = ConcurrentHashMap<MemoizeKey, LazyValue<*>>()
    private val memoSlotCache = ConcurrentHashMap<MemoizeKey, CompletableDeferred<Any?>>()
    private val batchSchedulers = ConcurrentHashMap<String, BatchGroupScheduler<*, *>>()
    private val activeTrace = ThreadLocal<CascadeStackTrace>()


    @Suppress("UNCHECKED_CAST")
    override fun <T> node(
        key: Int,
        location: String,
        onReserveTickets: () -> List<StreamTicket<*>>,
        prefetch: () -> List<LazyValue<*>>,
        compute: suspend (reservedTickets: List<StreamTicket<*>>) -> T
    ): LazyValue<T> {
        return nodes.computeIfAbsent(key) {
            LazyValueImpl(
                context = this,
                location = location,
                onReserveTickets = onReserveTickets,
                prefetchDeps = prefetch,
                compute = compute
            )
        } as LazyValue<T>
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> memoizeStream(
        key: Int,
        location: String,
        factory: () -> WarmStream<T>
    ): WarmStreamBlueprint<T> {
        return streamBlueprints.computeIfAbsent(key) {
            WarmStreamBlueprint(this, location, factory)
        } as WarmStreamBlueprint<T>
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> memoize(
        memoKey: MemoizeKey,
        compute: suspend () -> T
    ): LazyValue<T> {
        return memoizedSlots.computeIfAbsent(memoKey) {
            LazyValueImpl(
                context = this,
                location = "memoize:${memoKey.functionId}",
                compute = { compute() }
            )
        } as LazyValue<T>
    }

    override fun acquireMemoSlot(memoKey: MemoizeKey): MemoSlot {
        memoSlotCache[memoKey]?.let { return MemoSlot(isOwner = false, key = memoKey, deferred = it) }
        val candidate = CompletableDeferred<Any?>()
        val existing = memoSlotCache.putIfAbsent(memoKey, candidate)
        return if (existing == null) {
            MemoSlot(isOwner = true, key = memoKey, deferred = candidate)
        } else {
            MemoSlot(isOwner = false, key = memoKey, deferred = existing)
        }
    }

    override fun <T> completeMemoSlot(slot: MemoSlot, value: T): T {
        slot.complete(value)
        return value
    }

    override fun failMemoSlot(slot: MemoSlot, error: Throwable) {
        if (error is CancellationException) {
            memoSlotCache.remove(slot.key, slot.deferred)
            slot.cancel(error)
        } else {
            slot.fail(error)
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <K, V> batchQueue(
        groupName: String,
        windowMs: Long,
        batchFn: suspend (List<K>) -> Map<K, V>
    ): BatchGroupScheduler<K, V> {
        return batchSchedulers.computeIfAbsent(groupName) {
            BatchGroupScheduler(this, windowMs, batchFn)
        } as BatchGroupScheduler<K, V>
    }

    override fun sealBlueprints() {
        for (blueprint in streamBlueprints.values) {
            blueprint.seal()
        }
    }

    override suspend fun <T> withTraceFrame(location: String, block: suspend () -> T): T {
        val previous = activeTrace.get() ?: callSiteTrace
        val updated = previous.append(location)
        activeTrace.set(updated)

        val watchdog: Job? = if (stallThresholdMs != null && onStall != null) {
            coroutineScope.launch {
                delay(stallThresholdMs)
                onStall.invoke(updated, stallThresholdMs)
            }
        } else null

        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: CascadeExecutionException) {
            val chained = CascadeStackTrace(listOf(location) + e.cascadeTrace.frames)
            throw CascadeExecutionException(chained, e.cause ?: e)
        } catch (t: Throwable) {
            throw CascadeExecutionException(updated, t)
        } finally {
            watchdog?.cancel()
            if (previous === callSiteTrace) {
                activeTrace.remove()
            } else {
                activeTrace.set(previous)
            }
        }
    }
}

/**
 * Root entry point DSL for executing Cascade DAG pipelines with an implicit [GraphContext].
 * Construct nodes and streams inside [block] using built-in `@Cascade` functions such as
 * [rememberNode] and [rememberStream].
 */
public suspend fun <T> cascade(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    block: @Cascade suspend () -> T
): T = coroutineScope {
    val context = DefaultGraphContext(
        coroutineScope = this,
        stallThresholdMs = stallThresholdMs,
        onStall = onStall
    )
    withContext(CascadeContextElement(context)) {
        block()
    }
}

/**
 * Low-level entry point exposing the underlying [GraphContext] explicitly for internal tests
 * and custom runtime integrations.
 */
@InternalCascadeApi
public suspend fun <T> cascadeWithContext(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    block: suspend (GraphContext) -> T
): T = coroutineScope {
    val context = DefaultGraphContext(
        coroutineScope = this,
        stallThresholdMs = stallThresholdMs,
        onStall = onStall
    )
    withContext(CascadeContextElement(context)) {
        block(context)
    }
}
