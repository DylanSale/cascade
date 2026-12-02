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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.coroutines.coroutineContext

/**
 * Lazy, memoized single-value node in the Cascade DAG.
 */
public interface LazyValue<out T> {
    /**
     * Starts evaluation proactively in the background without suspending the caller.
     */
    @InternalCascadeApi
    public fun prefetch(context: GraphContext): Deferred<T>

    /**
     * Reserves stream tickets without firing expensive RPC prefetches (for data-dependent gates).
     */
    @InternalCascadeApi
    public fun reserveGate(context: GraphContext): ValueGate<T>

    /**
     * Awaits the memoized result.
     */
    public suspend fun await(): T
}

/**
 * Pins upstream [WarmStream] tickets at index 0 while an async/stream condition is pending,
 * without firing upstream RPCs until opened or triggered early.
 */
@InternalCascadeApi
public interface ValueGate<out T> {
    /**
     * Starts prefetching RPCs early as soon as a monotonic boolean latch flips to true.
     */
    public fun triggerEarlyPrefetch()

    /**
     * Opens the gate, runs the node with its reserved stream tickets, and awaits the result.
     */
    public suspend fun openAndAwait(): T

    /**
     * Releases all reserved stream tickets (setting offsets to Int.MAX_VALUE to flush buffers).
     */
    public suspend fun releaseUnused()
}

@OptIn(InternalCascadeApi::class)
internal class LazyValueImpl<T>(
    private val context: GraphContext,
    private val location: String,
    private val onReserveTickets: () -> List<StreamTicket<*>> = ::emptyList,
    private val prefetchDeps: () -> List<LazyValue<*>> = ::emptyList,
    private val compute: suspend (reservedTickets: List<StreamTicket<*>>) -> T,
) : LazyValue<T> {

    private val lock = CascadeLock()

    @Volatile
    private var deferred: CompletableDeferred<T>? = null
    private var reservedTickets: List<StreamTicket<*>>? = null
    private var completed: Boolean = false
    private val waiters = ArrayList<RoundWaitToken>()

    @Volatile
    private var profileSpanId: Int? = null

    fun reserveTicketsOnce(): List<StreamTicket<*>> {
        withLock(lock) {
            return reservedTickets ?: onReserveTickets().also { reservedTickets = it }
        }
    }

    @Volatile
    private var parentTracePrefix: List<String> = emptyList()

    private fun drainWaitersOnCompletion(): List<RoundWaitToken> = withLock(lock) {
        completed = true
        val drained = waiters.toList()
        waiters.clear()
        drained
    }

    fun prefetchWithTrace(
        context: GraphContext,
        callerTrace: List<String>,
        callerSpanId: Int? = null,
    ): Deferred<T> {
        deferred?.let { return it }
        val resultDeferred: CompletableDeferred<T>
        val childTrace: List<String>
        val depsToPrefetch: List<LazyValue<*>>
        val tickets: List<StreamTicket<*>>
        val traceForJob: List<String>
        val defaultCtx = context as? DefaultGraphContext
        val profiler = defaultCtx?.profiler
        val spanId: Int?
        withLock(lock) {
            if (deferred == null && callerTrace.isNotEmpty()) {
                parentTracePrefix = callerTrace
            }
            deferred?.let { return it }
            tickets = reserveTicketsOnce()
            childTrace = parentTracePrefix + location
            depsToPrefetch = prefetchDeps()
            traceForJob = parentTracePrefix
            resultDeferred = CompletableDeferred()
            spanId = profiler?.startNodeSpan(location = location, parentSpanId = callerSpanId)
            profileSpanId = spanId
            deferred = resultDeferred
        }
        // Recurse into dependencies OUTSIDE withLock(lock) to prevent AB-BA monitor deadlocks.
        // If any dependency prefetch or coroutine launch fails after `deferred` was published,
        // complete/cancel `resultDeferred` so concurrent awaiters never hang indefinitely.
        try {
            for (dep in depsToPrefetch) {
                if (dep is LazyValueImpl<*>) {
                    dep.prefetchWithTrace(context, childTrace, callerSpanId = spanId)
                } else {
                    dep.prefetch(context)
                }
            }
            val roundDispatcher = defaultCtx?.roundDispatcher
            if (roundDispatcher != null) {
                val coordinator = defaultCtx.roundCoordinator
                coordinator.onTaskStarted()
                val job = try {
                    context.coroutineScope.launch(
                        CascadeContextElement(context) + roundDispatcher,
                        start = CoroutineStart.UNDISPATCHED,
                    ) {
                        val fullLoc = (traceForJob + location).joinToString(" -> ")
                        try {
                            val value = defaultCtx.withTraceFrameAndSpan(fullLoc, spanId) {
                                compute(tickets)
                            }
                            if (profiler != null && spanId != null) {
                                profiler.finishNodeSpan(spanId, ProfileSpanStatus.OK)
                            }
                            resultDeferred.complete(value)
                        } catch (e: CancellationException) {
                            if (profiler != null && spanId != null) {
                                profiler.finishNodeSpan(spanId, ProfileSpanStatus.CANCELLED)
                            }
                            resultDeferred.cancel(e)
                            throw e
                        } catch (t: Throwable) {
                            if (profiler != null && spanId != null) {
                                profiler.finishNodeSpan(spanId, ProfileSpanStatus.FAILED)
                            }
                            resultDeferred.completeExceptionally(t)
                        }
                    }
                } finally {
                    coordinator.onTaskFinished()
                }
                job.invokeOnCompletion { cause ->
                    if (!resultDeferred.isCompleted) {
                        if (profiler != null && spanId != null) {
                            profiler.finishNodeSpan(spanId, ProfileSpanStatus.CANCELLED)
                        }
                        val cancelCause = cause as? CancellationException
                            ?: CancellationException("Cascade node cancelled", cause)
                        resultDeferred.cancel(cancelCause)
                    }
                }
                resultDeferred.invokeOnCompletion { cause ->
                    if (cause is CancellationException && job.isActive) {
                        job.cancel(cause)
                    }
                }
                return resultDeferred
            }
            val coordinator = defaultCtx?.roundCoordinator
            val taskElement = CascadeTrackedTaskElement()
            val taskFinished = CascadeAtomicBoolean(false)
            coordinator?.onTaskStarted()
            val job = context.coroutineScope.launch(
                CascadeContextElement(context) + taskElement,
                start = CoroutineStart.UNDISPATCHED,
            ) {
                taskElement.trackedJob = coroutineContext[Job]
                val fullLoc = (traceForJob + location).joinToString(" -> ")
                try {
                    val value = if (defaultCtx != null) {
                        defaultCtx.withTraceFrameAndSpan(fullLoc, spanId) {
                            compute(tickets)
                        }
                    } else {
                        context.withTraceFrame(fullLoc) {
                            compute(tickets)
                        }
                    }
                    if (profiler != null && spanId != null) {
                        profiler.finishNodeSpan(spanId, ProfileSpanStatus.OK)
                    }
                    drainWaitersOnCompletion().forEach { it.transferToActive() }
                    resultDeferred.complete(value)
                } catch (e: CancellationException) {
                    if (profiler != null && spanId != null) {
                        profiler.finishNodeSpan(spanId, ProfileSpanStatus.CANCELLED)
                    }
                    drainWaitersOnCompletion().forEach { it.transferToActive() }
                    resultDeferred.cancel(e)
                    throw e
                } catch (t: Throwable) {
                    if (profiler != null && spanId != null) {
                        profiler.finishNodeSpan(spanId, ProfileSpanStatus.FAILED)
                    }
                    drainWaitersOnCompletion().forEach { it.transferToActive() }
                    resultDeferred.completeExceptionally(t)
                } finally {
                    if (taskFinished.compareAndSet(false, true)) {
                        coordinator?.onTaskFinished()
                    }
                }
            }
            job.invokeOnCompletion { cause ->
                drainWaitersOnCompletion().forEach { it.transferToActive() }
                if (!resultDeferred.isCompleted) {
                    if (profiler != null && spanId != null) {
                        profiler.finishNodeSpan(spanId, ProfileSpanStatus.CANCELLED)
                    }
                    val cancelCause = cause as? CancellationException
                        ?: CancellationException("Cascade node cancelled", cause)
                    resultDeferred.cancel(cancelCause)
                }
                if (taskFinished.compareAndSet(false, true)) {
                    coordinator?.onTaskFinished()
                }
            }
            resultDeferred.invokeOnCompletion { cause ->
                if (cause is CancellationException && job.isActive) {
                    job.cancel(cause)
                }
            }
            return resultDeferred
        } catch (e: CancellationException) {
            drainWaitersOnCompletion().forEach { it.transferToActive() }
            if (!resultDeferred.isCompleted) {
                if (profiler != null && spanId != null) {
                    profiler.finishNodeSpan(spanId, ProfileSpanStatus.CANCELLED)
                }
                resultDeferred.cancel(e)
            }
            throw e
        } catch (t: Throwable) {
            drainWaitersOnCompletion().forEach { it.transferToActive() }
            if (!resultDeferred.isCompleted) {
                if (profiler != null && spanId != null) {
                    profiler.finishNodeSpan(spanId, ProfileSpanStatus.FAILED)
                }
                resultDeferred.completeExceptionally(t)
            }
            throw t
        }
    }

    override fun prefetch(context: GraphContext): Deferred<T> = prefetchWithTrace(context, emptyList())

    override fun reserveGate(context: GraphContext): ValueGate<T> {
        val tickets = reserveTicketsOnce()
        return ValueGateImpl(this, context, tickets)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override suspend fun await(): T {
        val def = deferred
        val defaultCtx = context as? DefaultGraphContext
        // Preserve Kotlin suspend tail-call optimization (0 B allocation) on hot cache hits:
        // getCompleted() is synchronous, leaving awaitSlowPath as the sole tail-position suspend call.
        if (def != null && defaultCtx?.profiler == null && def.isCompleted) {
            return def.getCompleted()
        }
        return awaitSlowPath(def, defaultCtx)
    }

    private suspend fun awaitSlowPath(existingDef: CompletableDeferred<T>?, defaultCtx: DefaultGraphContext?): T {
        val profiler = defaultCtx?.profiler
        val callerSpanId = if (profiler != null) {
            coroutineContext[CascadeTraceElement.Key]?.currentSpanId
        } else {
            null
        }
        val def: Deferred<T> = existingDef ?: prefetchWithTrace(context, emptyList(), callerSpanId = callerSpanId)
        if (profiler != null) {
            val depSpanId = profileSpanId
            if (depSpanId != null && callerSpanId != null) {
                profiler.recordDependency(consumerSpanId = callerSpanId, dependencySpanId = depSpanId)
            }
        }
        if (def.isCompleted) {
            return def.await()
        }
        val awaitStartNanos = if (profiler != null && callerSpanId != null) profiler.currentTimestampNanos() else -1L
        val coordinator = defaultCtx?.roundCoordinator
        if (coordinator == null || defaultCtx.roundDispatcher != null || !isCurrentCoroutineTracked(coroutineContext)) {
            return try {
                def.await()
            } finally {
                if (awaitStartNanos >= 0L && profiler != null && callerSpanId != null) {
                    profiler.recordAwaitInterval(callerSpanId, awaitStartNanos, profiler.currentTimestampNanos())
                }
            }
        }
        val token = RoundWaitToken(coordinator, isTracked = true)
        val registered = withLock(lock) {
            if (completed) {
                false
            } else {
                coordinator.decrementActiveOnly()
                waiters.add(token)
                true
            }
        }
        if (!registered) {
            return try {
                def.await()
            } finally {
                if (awaitStartNanos >= 0L && profiler != null && callerSpanId != null) {
                    profiler.recordAwaitInterval(callerSpanId, awaitStartNanos, profiler.currentTimestampNanos())
                }
            }
        }
        coordinator.checkQuiescence()
        return try {
            def.await()
        } finally {
            token.ensureResumed()
            if (awaitStartNanos >= 0L && profiler != null && callerSpanId != null) {
                profiler.recordAwaitInterval(callerSpanId, awaitStartNanos, profiler.currentTimestampNanos())
            }
        }
    }
}

/**
 * Atomic lifecycle states of a [ValueGate], matching `GateState` in `CascadeProof.lean` 1-to-1.
 */
private enum class GateState {
    RESERVED,
    OPENED,
    RELEASED,
}

@OptIn(InternalCascadeApi::class)
internal class ValueGateImpl<T>(
    private val node: LazyValueImpl<T>,
    private val context: GraphContext,
    private val tickets: List<StreamTicket<*>>,
) : ValueGate<T> {

    private val state = CascadeAtomicRef(GateState.RESERVED)

    override fun triggerEarlyPrefetch() {
        if (state.compareAndSet(GateState.RESERVED, GateState.OPENED) || state.get() == GateState.OPENED) {
            node.prefetch(context)
        }
    }

    override suspend fun openAndAwait(): T {
        if (!state.compareAndSet(GateState.RESERVED, GateState.OPENED) && state.get() != GateState.OPENED) {
            throw IllegalStateException("Cannot open a ValueGate that has already been released")
        }
        return node.await()
    }

    override suspend fun releaseUnused() {
        if (state.compareAndSet(GateState.RESERVED, GateState.RELEASED)) {
            for (ticket in tickets) {
                ticket.release()
            }
        }
    }
}

/**
 * Creates a standalone [LazyValue] node inside a [GraphContext].
 */
@InternalCascadeApi
public fun <T> GraphContext.lazyValue(
    key: Int = 0,
    location: String = "unknown",
    block: suspend () -> T,
): LazyValue<T> = node(key = key, location = location) { block() }
