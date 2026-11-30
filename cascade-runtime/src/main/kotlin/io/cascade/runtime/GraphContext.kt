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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

internal class CascadeTraceElement(
    val trace: CascadeStackTrace,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CascadeTraceElement>
}

/**
 * Marker element placed on tracked Cascade graph tasks (root `cascade { ... }` scope and
 * `LazyValueImpl` node coroutines) so [RoundCoordinator] can detect deterministic wave quiescence
 * without being perturbed by untracked user-launched coroutines.
 */
internal class CascadeTrackedTaskElement(
    @Volatile var trackedJob: Job? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CascadeTrackedTaskElement>
}

internal fun isCurrentCoroutineTracked(context: CoroutineContext): Boolean {
    val element = context[CascadeTrackedTaskElement.Key] ?: return false
    val currentJob = context[Job] ?: return false
    return element.trackedJob === currentJob
}

/**
 * One-shot atomic handoff token balancing [RoundCoordinator]'s active task count when a tracked
 * coroutine suspends on a [LazyValue] or [BatchGroupScheduler].
 *
 * Calling [transferToActive] right before completing the awaited deferred guarantees that the
 * waking waiter is already accounted for as active before the producer finishes, preventing
 * premature multi-wave flushes across dispatcher threads.
 */
internal class RoundWaitToken(
    private val coordinator: RoundCoordinator,
    private val isTracked: Boolean,
) {
    private val resumed = AtomicBoolean(false)

    fun transferToActive() {
        if (isTracked && resumed.compareAndSet(false, true)) {
            coordinator.onTaskResumed()
        }
    }

    fun ensureResumed() {
        if (isTracked && resumed.compareAndSet(false, true)) {
            coordinator.onTaskResumed()
        }
    }
}

/**
 * Tracks active Cascade graph tasks within a [GraphContext] and immediately flushes pending
 * [BatchGroupScheduler] queues as soon as all tracked tasks reach quiescence (`activeTasks == 0`),
 * eliminating fixed `windowMs` timer latency for deterministic applicative waves.
 *
 * Lock ordering invariant: `RoundCoordinator`'s internal lock is strictly a leaf lock and never
 * acquires `LazyValueImpl.lock` or `BatchGroupScheduler.mutex`.
 */
@OptIn(InternalCascadeApi::class)
internal class RoundCoordinator {
    private val lock = Any()
    private var activeTasks: Int = 0
    private val pendingSchedulers: MutableSet<BatchGroupScheduler<*, *>> =
        Collections.newSetFromMap(IdentityHashMap())

    fun onTaskStarted() {
        synchronized(lock) {
            activeTasks++
        }
    }

    fun onTaskResumed() {
        synchronized(lock) {
            activeTasks++
        }
    }

    fun onTaskFinished() {
        val toFlush = synchronized(lock) {
            if (activeTasks > 0) {
                activeTasks--
            }
            drainIfQuiescentLocked()
        }
        flushAll(toFlush)
    }

    fun decrementActiveOnly() {
        synchronized(lock) {
            if (activeTasks > 0) {
                activeTasks--
            }
        }
    }

    fun decrementActiveAndRegisterBatch(scheduler: BatchGroupScheduler<*, *>) {
        synchronized(lock) {
            if (activeTasks > 0) {
                activeTasks--
            }
            pendingSchedulers.add(scheduler)
        }
    }

    fun registerPendingBatch(scheduler: BatchGroupScheduler<*, *>) {
        synchronized(lock) {
            pendingSchedulers.add(scheduler)
        }
    }

    fun checkQuiescence() {
        val toFlush = synchronized(lock) {
            drainIfQuiescentLocked()
        }
        flushAll(toFlush)
    }

    private fun drainIfQuiescentLocked(): List<BatchGroupScheduler<*, *>> {
        if (activeTasks != 0 || pendingSchedulers.isEmpty()) {
            return emptyList()
        }
        val drained = pendingSchedulers.toList()
        pendingSchedulers.clear()
        return drained
    }

    private fun flushAll(schedulers: List<BatchGroupScheduler<*, *>>) {
        for (scheduler in schedulers) {
            scheduler.triggerImmediateFlush()
        }
    }
}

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
    cause: Throwable,
) : RuntimeException("Cascade node execution failed:\n  at ${cascadeTrace.format()}", cause)

/**
 * Atomic per-request memoization slot preventing thundering-herd duplicate execution,
 * caching `null` return values, and propagating exceptions to concurrent waiters.
 */
@InternalCascadeApi
public class MemoSlot(
    public val isOwner: Boolean,
    internal val key: MemoizeKey,
    internal val deferred: CompletableDeferred<Any?>,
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

/**
 * Composite key for per-request [@Memoize] slot caching.
 */
@InternalCascadeApi
public data class MemoizeKey(
    public val functionId: String,
    public val args: List<Any?>,
)

/**
 * Coalesces concurrent calls into a single batch execution.
 *
 * Inside tracked Cascade graphs (`cascade { ... }` / `LazyValue` waves), batches flush
 * deterministically as soon as all active graph tasks reach quiescence (`0 ms` timer overhead).
 * [windowMs] acts as a maximum fallback window when unrelated graph branches are blocked on
 * non-batch external I/O or when called from untracked coroutines.
 */
@InternalCascadeApi
public class BatchGroupScheduler<K, V>(
    private val context: GraphContext,
    private val windowMs: Long,
    private val batchFn: suspend (List<K>) -> Map<K, V>,
) {
    private val mutex = Mutex()
    private val pendingKeys = LinkedHashMap<K, CompletableDeferred<V>>()
    private val pendingWaiters = ArrayList<RoundWaitToken>()
    private var timerJob: Job? = null

    public suspend fun request(key: K): V {
        val coordinator = (context as? DefaultGraphContext)?.roundCoordinator
        val isTracked = coordinator != null && isCurrentCoroutineTracked(coroutineContext)
        val token = if (isTracked) RoundWaitToken(coordinator, isTracked = true) else null
        val deferred: CompletableDeferred<V>
        mutex.withLock {
            deferred = pendingKeys.getOrPut(key) { CompletableDeferred() }
            if (coordinator != null && token != null) {
                coordinator.decrementActiveAndRegisterBatch(this)
                pendingWaiters.add(token)
            } else {
                coordinator?.registerPendingBatch(this)
            }
            ensureTimerScheduledLocked()
        }
        coordinator?.checkQuiescence()
        return try {
            deferred.await()
        } finally {
            token?.ensureResumed()
        }
    }

    public suspend fun requestAll(keys: List<K>): Map<K, V> {
        if (keys.isEmpty()) return emptyMap()
        val coordinator = (context as? DefaultGraphContext)?.roundCoordinator
        val isTracked = coordinator != null && isCurrentCoroutineTracked(coroutineContext)
        val token = if (isTracked) RoundWaitToken(coordinator, isTracked = true) else null
        val deferreds = LinkedHashMap<K, CompletableDeferred<V>>(keys.size)
        mutex.withLock {
            for (key in keys) {
                deferreds[key] = pendingKeys.getOrPut(key) { CompletableDeferred() }
            }
            if (coordinator != null && token != null) {
                coordinator.decrementActiveAndRegisterBatch(this)
                pendingWaiters.add(token)
            } else {
                coordinator?.registerPendingBatch(this)
            }
            ensureTimerScheduledLocked()
        }
        coordinator?.checkQuiescence()
        return try {
            val out = LinkedHashMap<K, V>(deferreds.size)
            for ((k, d) in deferreds) {
                out[k] = d.await()
            }
            out
        } finally {
            token?.ensureResumed()
        }
    }

    private fun ensureTimerScheduledLocked() {
        if (timerJob == null && pendingKeys.isNotEmpty()) {
            timerJob = context.coroutineScope.launch {
                if (windowMs > 0L) {
                    delay(windowMs)
                }
                context.coroutineScope.launch {
                    flushBatch()
                }
            }
        }
    }

    internal fun triggerImmediateFlush() {
        context.coroutineScope.launch {
            flushBatch()
        }
    }

    private suspend fun flushBatch() {
        val batchToExecute: Map<K, CompletableDeferred<V>>
        val waitersToResume: List<RoundWaitToken>
        mutex.withLock {
            if (pendingKeys.isEmpty()) return
            batchToExecute = LinkedHashMap(pendingKeys)
            waitersToResume = pendingWaiters.toList()
            pendingKeys.clear()
            pendingWaiters.clear()
            timerJob?.cancel()
            timerJob = null
        }

        try {
            val results = batchFn(batchToExecute.keys.toList())
            waitersToResume.forEach { it.transferToActive() }
            for ((key, deferred) in batchToExecute) {
                val value = results[key]
                if (value != null) {
                    deferred.complete(value)
                } else {
                    deferred.completeExceptionally(NoSuchElementException("Batch result missing for key: $key"))
                }
            }
        } catch (e: CancellationException) {
            waitersToResume.forEach { it.transferToActive() }
            batchToExecute.values.forEach { it.cancel(e) }
            throw e
        } catch (t: Throwable) {
            waitersToResume.forEach { it.transferToActive() }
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
        compute: suspend (reservedTickets: List<StreamTicket<*>>) -> T,
    ): LazyValue<T>

    @InternalCascadeApi
    public fun <T> memoizeStream(
        key: Int,
        location: String,
        factory: () -> WarmStream<T>,
    ): WarmStreamBlueprint<T>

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
        batchFn: suspend (List<K>) -> Map<K, V>,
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
    private val onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
) : GraphContext {

    internal val roundCoordinator = RoundCoordinator()

    private val nodes = ConcurrentHashMap<Int, LazyValue<*>>()
    private val streamBlueprints = ConcurrentHashMap<Int, WarmStreamBlueprint<*>>()
    private val memoSlotCache = ConcurrentHashMap<MemoizeKey, CompletableDeferred<Any?>>()
    private val batchSchedulers = ConcurrentHashMap<String, BatchGroupScheduler<*, *>>()

    @Suppress("UNCHECKED_CAST")
    override fun <T> node(
        key: Int,
        location: String,
        onReserveTickets: () -> List<StreamTicket<*>>,
        prefetch: () -> List<LazyValue<*>>,
        compute: suspend (reservedTickets: List<StreamTicket<*>>) -> T,
    ): LazyValue<T> = nodes.computeIfAbsent(key) {
        LazyValueImpl(
            context = this,
            location = location,
            onReserveTickets = onReserveTickets,
            prefetchDeps = prefetch,
            compute = compute,
        )
    } as LazyValue<T>

    @Suppress("UNCHECKED_CAST")
    override fun <T> memoizeStream(
        key: Int,
        location: String,
        factory: () -> WarmStream<T>,
    ): WarmStreamBlueprint<T> = streamBlueprints.computeIfAbsent(key) {
        WarmStreamBlueprint(this, location, factory)
    } as WarmStreamBlueprint<T>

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
        batchFn: suspend (List<K>) -> Map<K, V>,
    ): BatchGroupScheduler<K, V> = batchSchedulers.computeIfAbsent(groupName) {
        BatchGroupScheduler(this, windowMs, batchFn)
    } as BatchGroupScheduler<K, V>

    override fun sealBlueprints() {
        for (blueprint in streamBlueprints.values) {
            blueprint.seal()
        }
    }

    override suspend fun <T> withTraceFrame(location: String, block: suspend () -> T): T {
        val previous = coroutineContext[CascadeTraceElement]?.trace ?: callSiteTrace
        val updated = previous.append(location)

        val watchdog: Job? = if (stallThresholdMs != null && onStall != null) {
            coroutineScope.launch {
                delay(stallThresholdMs)
                onStall.invoke(updated, stallThresholdMs)
            }
        } else {
            null
        }

        val outerTracked = coroutineContext[CascadeTrackedTaskElement.Key]
        val outerJob = coroutineContext[Job]
        val propagateTracked = outerTracked != null && outerJob != null && outerTracked.trackedJob === outerJob

        return try {
            withContext(CascadeTraceElement(updated)) {
                if (propagateTracked) {
                    outerTracked.trackedJob = coroutineContext[Job]
                }
                try {
                    block()
                } finally {
                    if (propagateTracked) {
                        outerTracked.trackedJob = outerJob
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CascadeExecutionException) {
            val chained = CascadeStackTrace(listOf(location) + e.cascadeTrace.frames)
            throw CascadeExecutionException(chained, e.cause ?: e)
        } catch (t: Throwable) {
            throw CascadeExecutionException(updated, t)
        } finally {
            watchdog?.cancel()
        }
    }
}

/**
 * Root entry point DSL for executing Cascade DAG pipelines with an implicit [GraphContext].
 * Construct nodes and streams inside [block] using built-in `@Cascade` functions such as
 * [cascadeValue] and [cascadeStream].
 */
public suspend fun <T> cascade(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    block: @Cascade suspend () -> T,
): T = coroutineScope {
    val context = DefaultGraphContext(
        coroutineScope = this,
        stallThresholdMs = stallThresholdMs,
        onStall = onStall,
    )
    val taskElement = CascadeTrackedTaskElement()
    context.roundCoordinator.onTaskStarted()
    try {
        withContext(CascadeContextElement(context) + taskElement) {
            taskElement.trackedJob = coroutineContext[Job]
            block()
        }
    } finally {
        context.roundCoordinator.onTaskFinished()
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
    block: suspend (GraphContext) -> T,
): T = coroutineScope {
    val context = DefaultGraphContext(
        coroutineScope = this,
        stallThresholdMs = stallThresholdMs,
        onStall = onStall,
    )
    val taskElement = CascadeTrackedTaskElement()
    context.roundCoordinator.onTaskStarted()
    try {
        withContext(CascadeContextElement(context) + taskElement) {
            taskElement.trackedJob = coroutineContext[Job]
            block(context)
        }
    } finally {
        context.roundCoordinator.onTaskFinished()
    }
}
