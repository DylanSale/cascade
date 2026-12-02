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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

internal class CascadeTraceElement(
    val trace: CascadeStackTrace,
    val currentSpanId: Int? = null,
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
    private val resumed = CascadeAtomicBoolean(false)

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
 * Lightweight [CoroutineDispatcher] wrapper that tracks active Cascade graph execution slices in
 * [RoundCoordinator] across every suspension point (`delay()`, HTTP/DB/gRPC clients, `BatchLoader`,
 * `LazyValue.await()`, `MemoSlot`, and `WarmStream`).
 *
 * Whenever any graph coroutine suspends, the enclosing `dispatch` runnable exits and decrements
 * `activeTasks` in `finally`; when all graph coroutines are suspended (`activeTasks == 0`), any
 * pending [BatchGroupScheduler] rounds flush immediately without waiting for unrelated suspended
 * non-batch RPCs or `windowMs` timers.
 */
private class CascadeRoundDispatcher(
    private val delegate: CoroutineDispatcher,
    private val coordinator: RoundCoordinator,
) : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        coordinator.onTaskStarted()
        try {
            delegate.dispatch(
                context,
                Runnable {
                    try {
                        block.run()
                    } finally {
                        coordinator.onTaskFinished()
                    }
                },
            )
        } catch (t: Throwable) {
            coordinator.onTaskFinished()
            throw t
        }
    }
}

@OptIn(InternalCoroutinesApi::class)
private class CascadeRoundDelayDispatcher(
    private val delegate: CoroutineDispatcher,
    private val delayDelegate: Delay,
    private val coordinator: RoundCoordinator,
) : CoroutineDispatcher(),
    Delay by delayDelegate {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        coordinator.onTaskStarted()
        try {
            delegate.dispatch(
                context,
                Runnable {
                    try {
                        block.run()
                    } finally {
                        coordinator.onTaskFinished()
                    }
                },
            )
        } catch (t: Throwable) {
            coordinator.onTaskFinished()
            throw t
        }
    }
}

@OptIn(InternalCoroutinesApi::class)
internal fun wrapWithRoundDispatcher(
    parentContext: CoroutineContext,
    coordinator: RoundCoordinator,
): CoroutineDispatcher? {
    val parent = parentContext[ContinuationInterceptor] as? CoroutineDispatcher ?: return null
    if (parent === Dispatchers.Unconfined) return null
    return if (parent is Delay) {
        CascadeRoundDelayDispatcher(parent, parent, coordinator)
    } else {
        CascadeRoundDispatcher(parent, coordinator)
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
    private val lock = CascadeLock()
    private var activeTasks: Int = 0
    private val pendingSchedulers = CascadeIdentitySet<BatchGroupScheduler<*, *>>()

    fun onTaskStarted() {
        withLock(lock) {
            activeTasks++
        }
    }

    fun onTaskResumed() {
        withLock(lock) {
            activeTasks++
        }
    }

    fun onTaskFinished() {
        val toFlush = withLock(lock) {
            if (activeTasks > 0) {
                activeTasks--
            }
            drainIfQuiescentLocked()
        }
        flushAll(toFlush)
    }

    fun decrementActiveOnly() {
        withLock(lock) {
            if (activeTasks > 0) {
                activeTasks--
            }
        }
    }

    fun decrementActiveAndRegisterBatch(scheduler: BatchGroupScheduler<*, *>) {
        withLock(lock) {
            if (activeTasks > 0) {
                activeTasks--
            }
            pendingSchedulers.add(scheduler)
        }
    }

    fun registerPendingBatch(scheduler: BatchGroupScheduler<*, *>) {
        withLock(lock) {
            pendingSchedulers.add(scheduler)
        }
    }

    fun checkQuiescence() {
        val toFlush = withLock(lock) {
            drainIfQuiescentLocked()
        }
        flushAll(toFlush)
    }

    private fun drainIfQuiescentLocked(): List<BatchGroupScheduler<*, *>> {
        if (activeTasks != 0 || pendingSchedulers.isEmpty()) {
            return emptyList()
        }
        return pendingSchedulers.drainAll()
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
 * Private zero-allocation sentinel completed on a [MemoSlot]'s deferred when its owner is
 * cancelled, allowing concurrent surviving waiters to retry acquisition instead of being
 * poisoned by the owner's [CancellationException].
 */
internal object MemoOwnerCancelledSentinel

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
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    public suspend fun awaitValue(): Any? {
        if (deferred.isCompleted) {
            val v = deferred.getCompleted()
            if (v === MemoOwnerCancelledSentinel) {
                throw CancellationException("MemoSlot owner cancelled")
            }
            return v
        }
        val v = awaitValueOrRetry()
        if (v === MemoOwnerCancelledSentinel) {
            throw CancellationException("MemoSlot owner cancelled")
        }
        return v
    }

    internal suspend fun awaitValueOrRetry(): Any? {
        if (deferred.isCompleted) return deferred.await()
        val ctx = coroutineContext
        val defaultCtx = ctx[CascadeContextElement]?.graphContext as? DefaultGraphContext
        val coordinator = defaultCtx?.roundCoordinator
        if (coordinator != null && defaultCtx.roundDispatcher == null && isCurrentCoroutineTracked(ctx)) {
            val token = RoundWaitToken(coordinator, isTracked = true)
            coordinator.decrementActiveOnly()
            coordinator.checkQuiescence()
            return try {
                deferred.await()
            } finally {
                token.ensureResumed()
            }
        }
        return deferred.await()
    }

    internal fun complete(value: Any?) {
        deferred.complete(value)
    }

    internal fun fail(error: Throwable) {
        deferred.completeExceptionally(error)
    }

    internal fun notifyOwnerCancelled() {
        deferred.complete(MemoOwnerCancelledSentinel)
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
    private val groupName: String = "",
) {
    private val mutex = Mutex()
    private val pendingKeys = LinkedHashMap<K, CompletableDeferred<V>>()
    private val pendingWaiters = ArrayList<RoundWaitToken>()
    private val pendingCallerSpanIds = ArrayList<Int>()
    private var timerJob: Job? = null
    private var scheduledWindowMs: Long = Long.MAX_VALUE

    public suspend fun request(key: K): V {
        val defaultCtx = context as? DefaultGraphContext
        val coordinator = defaultCtx?.roundCoordinator
        val roundDispatcher = defaultCtx?.roundDispatcher
        val isOnRoundDispatcher = roundDispatcher != null && coroutineContext[ContinuationInterceptor] === roundDispatcher
        val isOffRoundDispatcherInGraph = roundDispatcher != null && !isOnRoundDispatcher &&
            coroutineContext[CascadeContextElement]?.graphContext === context
        val isTracked = coordinator != null && roundDispatcher == null && isCurrentCoroutineTracked(coroutineContext)
        val token = if (isTracked) RoundWaitToken(coordinator, isTracked = true) else null
        val callerSpanId = if (defaultCtx?.profiler != null) {
            coroutineContext[CascadeTraceElement.Key]?.currentSpanId
        } else {
            null
        }
        val effectiveWindowMs = if (isOffRoundDispatcherInGraph) {
            minOf(windowMs, OFF_DISPATCHER_COALESCE_WINDOW_MS)
        } else {
            windowMs
        }
        val deferred: CompletableDeferred<V>
        mutex.withLock {
            deferred = pendingKeys.getOrPut(key) { CompletableDeferred() }
            if (callerSpanId != null) {
                pendingCallerSpanIds.add(callerSpanId)
            }
            if (coordinator != null && token != null) {
                coordinator.decrementActiveAndRegisterBatch(this)
                pendingWaiters.add(token)
            } else if (isOnRoundDispatcher) {
                coordinator?.registerPendingBatch(this)
            }
            ensureTimerScheduledLocked(effectiveWindowMs)
        }
        if (token != null) {
            coordinator?.checkQuiescence()
        }
        return try {
            deferred.await()
        } finally {
            token?.ensureResumed()
        }
    }

    public suspend fun requestAll(keys: List<K>): Map<K, V> {
        if (keys.isEmpty()) return emptyMap()
        val defaultCtx = context as? DefaultGraphContext
        val coordinator = defaultCtx?.roundCoordinator
        val roundDispatcher = defaultCtx?.roundDispatcher
        val isOnRoundDispatcher = roundDispatcher != null && coroutineContext[ContinuationInterceptor] === roundDispatcher
        val isOffRoundDispatcherInGraph = roundDispatcher != null && !isOnRoundDispatcher &&
            coroutineContext[CascadeContextElement]?.graphContext === context
        val isTracked = coordinator != null && roundDispatcher == null && isCurrentCoroutineTracked(coroutineContext)
        val token = if (isTracked) RoundWaitToken(coordinator, isTracked = true) else null
        val callerSpanId = if (defaultCtx?.profiler != null) {
            coroutineContext[CascadeTraceElement.Key]?.currentSpanId
        } else {
            null
        }
        val effectiveWindowMs = if (isOffRoundDispatcherInGraph) {
            minOf(windowMs, OFF_DISPATCHER_COALESCE_WINDOW_MS)
        } else {
            windowMs
        }
        val deferreds = LinkedHashMap<K, CompletableDeferred<V>>(keys.size)
        mutex.withLock {
            for (key in keys) {
                deferreds[key] = pendingKeys.getOrPut(key) { CompletableDeferred() }
            }
            if (callerSpanId != null) {
                pendingCallerSpanIds.add(callerSpanId)
            }
            if (coordinator != null && token != null) {
                coordinator.decrementActiveAndRegisterBatch(this)
                pendingWaiters.add(token)
            } else if (isOnRoundDispatcher) {
                coordinator?.registerPendingBatch(this)
            }
            ensureTimerScheduledLocked(effectiveWindowMs)
        }
        if (token != null) {
            coordinator?.checkQuiescence()
        }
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

    private fun flushCoroutineContext(): CoroutineContext {
        val defaultCtx = context as? DefaultGraphContext
        return CascadeContextElement(context) + (defaultCtx?.roundDispatcher ?: EmptyCoroutineContext)
    }

    private fun ensureTimerScheduledLocked(effectiveWindowMs: Long) {
        if (pendingKeys.isEmpty()) return
        if (timerJob != null && effectiveWindowMs >= scheduledWindowMs) return
        timerJob?.cancel()
        scheduledWindowMs = effectiveWindowMs
        timerJob = context.coroutineScope.launch {
            if (effectiveWindowMs > 0L) {
                delay(effectiveWindowMs)
            }
            context.coroutineScope.launch(flushCoroutineContext()) {
                flushBatch(BatchFlushReason.TIMER_FALLBACK)
            }
        }
    }

    internal fun triggerImmediateFlush() {
        context.coroutineScope.launch(flushCoroutineContext()) {
            flushBatch(BatchFlushReason.QUIESCENT)
        }
    }

    private suspend fun flushBatch(flushReason: BatchFlushReason) {
        val batchToExecute: Map<K, CompletableDeferred<V>>
        val waitersToResume: List<RoundWaitToken>
        val callerSpanIds: List<Int>
        mutex.withLock {
            if (pendingKeys.isEmpty()) return
            batchToExecute = LinkedHashMap(pendingKeys)
            waitersToResume = pendingWaiters.toList()
            callerSpanIds = pendingCallerSpanIds.toList()
            pendingKeys.clear()
            pendingWaiters.clear()
            pendingCallerSpanIds.clear()
            timerJob?.cancel()
            timerJob = null
            scheduledWindowMs = Long.MAX_VALUE
        }

        val defaultCtx = context as? DefaultGraphContext
        val profiler = defaultCtx?.profiler
        val coordinator = defaultCtx?.roundCoordinator
        val startNanos = profiler?.startBatchTimestamp() ?: 0L

        fun recordRound(status: ProfileSpanStatus) {
            profiler?.finishBatchRound(
                groupName = groupName.ifBlank { "batch" },
                startNanos = startNanos,
                keyCount = batchToExecute.size,
                flushReason = flushReason,
                status = status,
                callerSpanIds = callerSpanIds,
            )
        }

        try {
            val results = batchFn(batchToExecute.keys.toList())
            recordRound(ProfileSpanStatus.OK)
            coordinator?.onTaskStarted()
            try {
                waitersToResume.forEach { it.transferToActive() }
                for ((key, deferred) in batchToExecute) {
                    if (results.containsKey(key)) {
                        @Suppress("UNCHECKED_CAST")
                        deferred.complete(results[key] as V)
                    } else {
                        deferred.completeExceptionally(NoSuchElementException("Batch result missing for key: $key"))
                    }
                }
            } finally {
                coordinator?.onTaskFinished()
            }
        } catch (e: CancellationException) {
            recordRound(ProfileSpanStatus.CANCELLED)
            coordinator?.onTaskStarted()
            try {
                waitersToResume.forEach { it.transferToActive() }
                batchToExecute.values.forEach { it.cancel(e) }
            } finally {
                coordinator?.onTaskFinished()
            }
            throw e
        } catch (t: Throwable) {
            recordRound(ProfileSpanStatus.FAILED)
            coordinator?.onTaskStarted()
            try {
                waitersToResume.forEach { it.transferToActive() }
                batchToExecute.values.forEach { it.completeExceptionally(t) }
            } finally {
                coordinator?.onTaskFinished()
            }
        }
    }

    private companion object {
        const val OFF_DISPATCHER_COALESCE_WINDOW_MS: Long = 10L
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

    /**
     * Generates a fresh per-invocation node key derived from [baseKey] for loops and dynamic
     * collection lambdas so repeated iterations at the same call site never collide.
     */
    @InternalCascadeApi
    public fun nextDynamicKey(baseKey: Int): Int

    @InternalCascadeApi
    public suspend fun <T> withTraceFrame(location: String, block: suspend () -> T): T
}

@OptIn(InternalCascadeApi::class)
internal class DefaultGraphContext(
    override val coroutineScope: CoroutineScope,
    override val callSiteTrace: CascadeStackTrace = CascadeStackTrace(),
    private val stallThresholdMs: Long? = null,
    private val onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    internal val profiler: CascadeProfileCollector? = null,
) : GraphContext {

    internal val roundCoordinator = RoundCoordinator()
    internal val roundDispatcher: CoroutineDispatcher? = wrapWithRoundDispatcher(
        parentContext = coroutineScope.coroutineContext,
        coordinator = roundCoordinator,
    )

    private val nodes = CascadeConcurrentMap<Int, LazyValue<*>>()
    private val streamBlueprints = CascadeConcurrentMap<Int, WarmStreamBlueprint<*>>()
    private val memoSlotCache = CascadeConcurrentMap<MemoizeKey, CompletableDeferred<Any?>>()
    private val batchSchedulers = CascadeConcurrentMap<String, BatchGroupScheduler<*, *>>()
    private val dynamicKeySeq = CascadeAtomicInt(0)

    override fun nextDynamicKey(baseKey: Int): Int = baseKey xor (dynamicKeySeq.incrementAndGet() * 0x9E3779B9.toInt())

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
        memoSlotCache[memoKey]?.let {
            profiler?.recordMemoEvent(memoKey.functionId, hit = true)
            return MemoSlot(isOwner = false, key = memoKey, deferred = it)
        }
        val candidate = CompletableDeferred<Any?>()
        val existing = memoSlotCache.putIfAbsent(memoKey, candidate)
        return if (existing == null) {
            profiler?.recordMemoEvent(memoKey.functionId, hit = false)
            MemoSlot(isOwner = true, key = memoKey, deferred = candidate)
        } else {
            profiler?.recordMemoEvent(memoKey.functionId, hit = true)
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
            slot.notifyOwnerCancelled()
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
        BatchGroupScheduler(this, windowMs, batchFn, groupName)
    } as BatchGroupScheduler<K, V>

    override fun sealBlueprints() {
        for (blueprint in streamBlueprints.valuesSnapshot()) {
            blueprint.seal()
        }
    }

    override suspend fun <T> withTraceFrame(location: String, block: suspend () -> T): T = withTraceFrameAndSpan(location, spanId = coroutineContext[CascadeTraceElement.Key]?.currentSpanId, block = block)

    internal suspend fun <T> withTraceFrameAndSpan(
        location: String,
        spanId: Int?,
        block: suspend () -> T,
    ): T {
        val previous = coroutineContext[CascadeTraceElement.Key]?.trace ?: callSiteTrace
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
        val childTracked = if (propagateTracked) CascadeTrackedTaskElement() else null
        val traceCtx: CoroutineContext = if (childTracked != null) {
            CascadeTraceElement(updated, currentSpanId = spanId) + childTracked
        } else {
            CascadeTraceElement(updated, currentSpanId = spanId)
        }

        return try {
            withContext(traceCtx) {
                if (childTracked != null) {
                    childTracked.trackedJob = coroutineContext[Job]
                }
                block()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CascadeExecutionException) {
            val chained = CascadeStackTrace(listOf(location) + e.cascadeTrace.frames)
            throw CascadeExecutionException(chained, e.cause ?: e)
        } catch (e: Exception) {
            throw CascadeExecutionException(updated, e)
        } finally {
            watchdog?.cancel()
        }
    }
}

/**
 * Low-level suspending entry point exposing the underlying [GraphContext] explicitly for internal
 * runtime tests, benchmarks, and custom runtime integrations.
 */
@InternalCascadeApi
public suspend fun <T> cascadeWithContext(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    onProfile: ((CascadeProfileReport) -> Unit)? = null,
    block: suspend (GraphContext) -> T,
): T = coroutineScope {
    val profiler = if (onProfile != null) CascadeProfileCollector() else null
    val context = DefaultGraphContext(
        coroutineScope = this,
        stallThresholdMs = stallThresholdMs,
        onStall = onStall,
        profiler = profiler,
    )
    val rootSpanId = profiler?.startNodeSpan("cascade.root", parentSpanId = null)
    val roundDispatcher = context.roundDispatcher
    val taskElement: CoroutineContext = if (roundDispatcher == null) {
        CascadeTrackedTaskElement()
    } else {
        EmptyCoroutineContext
    }
    val traceElement: CoroutineContext = if (rootSpanId != null) {
        CascadeTraceElement(CascadeStackTrace(listOf("cascade.root")), currentSpanId = rootSpanId)
    } else {
        EmptyCoroutineContext
    }
    val extraContext: CoroutineContext = CascadeContextElement(context) +
        taskElement +
        traceElement +
        (roundDispatcher ?: EmptyCoroutineContext)
    var status = ProfileSpanStatus.OK
    if (roundDispatcher == null) {
        context.roundCoordinator.onTaskStarted()
    }
    try {
        withContext(extraContext) {
            if (taskElement is CascadeTrackedTaskElement) {
                taskElement.trackedJob = coroutineContext[Job]
            }
            block(context)
        }
    } catch (e: CancellationException) {
        status = ProfileSpanStatus.CANCELLED
        throw e
    } catch (t: Throwable) {
        status = ProfileSpanStatus.FAILED
        throw t
    } finally {
        if (roundDispatcher == null) {
            context.roundCoordinator.onTaskFinished()
        }
        if (profiler != null && rootSpanId != null) {
            profiler.finishNodeSpan(rootSpanId, status)
            onProfile?.invoke(profiler.buildReport())
        }
    }
}

/**
 * Low-level profiling entry point exposing [GraphContext] for runtime tests and integrations.
 */
@InternalCascadeApi
public suspend fun <T> cascadeProfiledWithContext(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    block: suspend (GraphContext) -> T,
): CascadeProfiledResult<T> {
    var captured: CascadeProfileReport? = null
    val value = cascadeWithContext(
        stallThresholdMs = stallThresholdMs,
        onStall = onStall,
        onProfile = { captured = it },
        block = block,
    )
    return CascadeProfiledResult(
        value = value,
        profile = requireNotNull(captured) { "CascadeProfileReport was not captured" },
    )
}
