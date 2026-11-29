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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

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

    private val lock = Any()
    private var deferred: Deferred<T>? = null
    private var reservedTickets: List<StreamTicket<*>>? = null

    fun reserveTicketsOnce(): List<StreamTicket<*>> {
        synchronized(lock) {
            return reservedTickets ?: onReserveTickets().also { reservedTickets = it }
        }
    }

    @Volatile
    private var parentTracePrefix: List<String> = emptyList()

    fun prefetchWithTrace(context: GraphContext, callerTrace: List<String>): Deferred<T> {
        val resultDeferred: CompletableDeferred<T>
        val childTrace: List<String>
        val depsToPrefetch: List<LazyValue<*>>
        val tickets: List<StreamTicket<*>>
        val traceForJob: List<String>
        synchronized(lock) {
            if (deferred == null && callerTrace.isNotEmpty()) {
                parentTracePrefix = callerTrace
            }
            deferred?.let { return it }
            tickets = reserveTicketsOnce()
            childTrace = parentTracePrefix + location
            depsToPrefetch = prefetchDeps()
            traceForJob = parentTracePrefix
            resultDeferred = CompletableDeferred()
            deferred = resultDeferred
        }
        // Recurse into dependencies OUTSIDE synchronized(lock) to prevent AB-BA monitor deadlocks
        for (dep in depsToPrefetch) {
            if (dep is LazyValueImpl<*>) {
                dep.prefetchWithTrace(context, childTrace)
            } else {
                dep.prefetch(context)
            }
        }
        context.coroutineScope.launch(CascadeContextElement(context), start = CoroutineStart.UNDISPATCHED) {
            val fullLoc = (traceForJob + location).joinToString(" -> ")
            try {
                val value = context.withTraceFrame(fullLoc) {
                    compute(tickets)
                }
                resultDeferred.complete(value)
            } catch (e: CancellationException) {
                resultDeferred.cancel(e)
                throw e
            } catch (t: Throwable) {
                resultDeferred.completeExceptionally(t)
            }
        }
        return resultDeferred
    }

    override fun prefetch(context: GraphContext): Deferred<T> = prefetchWithTrace(context, emptyList())

    override fun reserveGate(context: GraphContext): ValueGate<T> {
        val tickets = reserveTicketsOnce()
        return ValueGateImpl(this, context, tickets)
    }

    override suspend fun await(): T = prefetch(context).await()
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

    private val state = AtomicReference(GateState.RESERVED)

    override fun triggerEarlyPrefetch() {
        if (state.compareAndSet(GateState.RESERVED, GateState.OPENED) || state.get() == GateState.OPENED) {
            node.prefetch(context)
        }
    }

    override suspend fun openAndAwait(): T {
        if (!state.compareAndSet(GateState.RESERVED, GateState.OPENED) && state.get() != GateState.OPENED) {
            throw IllegalStateException("Cannot open a ValueGate that has already been released")
        }
        return node.prefetch(context).await()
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
