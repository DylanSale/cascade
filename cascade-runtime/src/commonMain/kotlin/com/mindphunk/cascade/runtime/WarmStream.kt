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

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume

private fun saturatingAdd(a: Int, b: Int): Int {
    val sum = a.toLong() + b.toLong()
    return when {
        sum >= Int.MAX_VALUE.toLong() -> Int.MAX_VALUE
        sum <= Int.MIN_VALUE.toLong() -> Int.MIN_VALUE
        else -> sum.toInt()
    }
}

/**
 * Result of pulling the next element from a [StreamCursor].
 */
@InternalCascadeApi
public sealed class CursorResult<out T> {
    public data class Item<out T>(public override val value: T) : CursorResult<T>()
    public data object Done : CursorResult<Nothing>()

    public val isDone: Boolean get() = this is Done

    public open val value: T
        get() = when (this) {
            is Item -> value
            is Done -> throw NoSuchElementException("Cursor is Done")
        }
}

/**
 * Stateful per-consumer cursor supporting O(1) structural [skip] and demand-driven [next].
 */
@InternalCascadeApi
public interface StreamCursor<out T> : AutoCloseable {
    public suspend fun skip(count: Int)
    public suspend fun next(): CursorResult<T>

    public suspend fun collectInto(action: suspend (T) -> Unit) {
        try {
            while (true) {
                val res = next()
                if (res.isDone) break
                action(res.value)
            }
        } finally {
            close()
        }
    }

    public suspend fun collectToList(): List<T> {
        val result = mutableListOf<T>()
        try {
            while (true) {
                val res = next()
                if (res.isDone) break
                result.add(res.value)
            }
        } finally {
            close()
        }
        return result
    }
}

/**
 * Consumer reservation ticket on a [WarmStreamBlueprint].
 */
@InternalCascadeApi
public interface StreamTicket<out T> {
    public fun openCursor(context: GraphContext): StreamCursor<T>
    public fun release()
}

/**
 * Pair of streams returned by [WarmStream.tapWith].
 */
public data class InstrumentedStreamPair<out T, out M>(
    public val resultStream: WarmStream<T>,
    public val tapStream: WarmStream<M>,
)

/**
 * Lazy-start, sliding-window memoized [Flow] supporting Functor [map], Applicative [zip],
 * and O(1) [skip] push-down.
 */
public sealed interface WarmStream<out T> : Flow<T> {
    @InternalCascadeApi
    public fun openCursor(context: GraphContext): StreamCursor<T>

    public fun <R> map(transform: suspend (T) -> R): WarmStream<R> = MappedWarmStream(this, transform)

    public fun <B, R> zip(other: WarmStream<B>, combine: suspend (T, B) -> R): WarmStream<R> = ZipWarmStream(this, other, combine)

    public fun skip(count: Int): WarmStream<T> = if (count <= 0) this else SkippedWarmStream(this, count)

    public fun take(count: Int): WarmStream<T> = TakeWarmStream(this, count)

    public fun <M, D> tapWith(
        dependency: LazyValue<D>,
        computeMetric: (item: T, index: Int, elapsedNs: Long, dep: D) -> M,
    ): InstrumentedStreamPair<T, M> = InstrumentedStreamPairImpl(this, dependency, computeMetric).let {
        InstrumentedStreamPair(it.resultStream, it.tapStream)
    }

    @OptIn(InternalCascadeApi::class)
    public override suspend fun collect(collector: FlowCollector<T>) {
        // Reuse the active implicit GraphContext when inside cascade { ... }, else bind producer jobs
        // to a structured coroutineScope for this collect invocation.
        val existingCtx = kotlinx.coroutines.currentCoroutineContext()[CascadeContextElement]?.graphContext
        if (existingCtx != null) {
            collectWithContext(existingCtx, collector)
        } else {
            kotlinx.coroutines.coroutineScope {
                collectWithContext(DefaultGraphContext(this), collector)
            }
        }
    }

    @OptIn(InternalCascadeApi::class)
    private suspend fun collectWithContext(ctx: GraphContext, collector: FlowCollector<T>) {
        val cursor = openCursor(ctx)
        ctx.sealBlueprints()
        try {
            while (true) {
                val res = cursor.next()
                if (res.isDone) break
                collector.emit(res.value)
            }
        } finally {
            cursor.close()
        }
    }
}

@OptIn(InternalCascadeApi::class)
public suspend fun <T> WarmStream<T>.awaitCollectToList(context: GraphContext): List<T> {
    val cursor = openCursor(context)
    context.sealBlueprints()
    return try {
        cursor.collectToList()
    } finally {
        cursor.close()
    }
}

/**
 * Sliding-window append log backed by reference-counted consumer offsets.
 * Evicts items immediately behind the slowest active consumer/ticket.
 */
@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
@InternalCascadeApi
public class GatedEvictingLog<T> {
    private val lock = CascadeLock()
    private val buffer = ArrayDeque<T>()
    private var baseOffset: Int = 0
    private var totalEmitted: Int = 0
    private var completed: Boolean = false
    private var failure: Throwable? = null
    private var singleTicketId: Int = -1
    private var singleTicketOffset: Int = 0
    private var multiOffsets: MutableMap<Int, Int>? = null
    private val nextTicketId = CascadeAtomicInt(0)
    private var directReader: CancellableContinuation<CursorResult<T>>? = null
    private var directReaderTicketId: Int = -1
    private var directReaderIndex: Int = -1
    private var singleWaiter: CancellableContinuation<Unit>? = null
    private var extraWaiters: MutableList<CancellableContinuation<Unit>>? = null
    private var singleSpaceWaiter: CancellableContinuation<Unit>? = null
    private var extraSpaceWaiters: MutableList<CancellableContinuation<Unit>>? = null

    @Volatile
    public var maxWindowSizeObserved: Int = 0
        private set

    public val currentWindowSize: Int
        get() = withLock(lock) { buffer.size }

    private fun activeConsumerCountLocked(): Int {
        val m = multiOffsets
        return when {
            m != null -> m.size
            singleTicketId != -1 -> 1
            else -> 0
        }
    }

    private fun minConsumerOffsetLocked(): Int {
        val m = multiOffsets
        if (m != null) {
            if (m.isEmpty()) return totalEmitted
            var minVal = Int.MAX_VALUE
            for (v in m.values) {
                if (v < minVal) minVal = v
            }
            return minVal
        }
        return if (singleTicketId != -1) singleTicketOffset else totalEmitted
    }

    private fun addWaiterLocked(cont: CancellableContinuation<Unit>) {
        if (singleWaiter == null) {
            singleWaiter = cont
        } else {
            val extras = extraWaiters ?: ArrayList<CancellableContinuation<Unit>>(2).also { extraWaiters = it }
            extras.add(cont)
        }
    }

    private fun removeWaiterLocked(cont: CancellableContinuation<Unit>) {
        if (singleWaiter === cont) {
            singleWaiter = null
        } else {
            extraWaiters?.remove(cont)
        }
    }

    private fun addSpaceWaiterLocked(cont: CancellableContinuation<Unit>) {
        if (singleSpaceWaiter == null) {
            singleSpaceWaiter = cont
        } else {
            val extras = extraSpaceWaiters ?: ArrayList<CancellableContinuation<Unit>>(2).also { extraSpaceWaiters = it }
            extras.add(cont)
        }
    }

    private fun removeSpaceWaiterLocked(cont: CancellableContinuation<Unit>) {
        if (singleSpaceWaiter === cont) {
            singleSpaceWaiter = null
        } else {
            extraSpaceWaiters?.remove(cont)
        }
    }

    private fun resumeContinuations(
        first: CancellableContinuation<Unit>?,
        rest: List<CancellableContinuation<Unit>>?,
    ) {
        if (first != null && first.isActive) {
            first.resume(Unit)
        }
        if (rest != null) {
            for (c in rest) {
                if (c.isActive) c.resume(Unit)
            }
        }
    }

    internal fun activeConsumerCount(): Int = withLock(lock) { activeConsumerCountLocked() }

    private fun hasSpaceForAppendLocked(): Boolean {
        val count = activeConsumerCountLocked()
        return when {
            count == 0 -> true
            count == 1 -> buffer.isEmpty()
            else -> buffer.size < MAX_MULTI_CONSUMER_BUFFER
        }
    }

    internal fun registerTicketFromBase(requestedOffset: Int = 0): Pair<Int, Int> = withLock(lock) {
        val id = nextTicketId.incrementAndGet()
        val effectiveOffset = maxOf(requestedOffset, baseOffset)
        val m = multiOffsets
        if (m != null) {
            m[id] = effectiveOffset
        } else if (singleTicketId == -1) {
            singleTicketId = id
            singleTicketOffset = effectiveOffset
        } else {
            val map = HashMap<Int, Int>(4)
            map[singleTicketId] = singleTicketOffset
            map[id] = effectiveOffset
            singleTicketId = -1
            multiOffsets = map
        }
        id to effectiveOffset
    }

    public fun registerTicket(initialOffset: Int = 0): Int = registerTicketFromBase(initialOffset).first

    public fun advanceTicket(ticketId: Int, newOffset: Int) {
        var firstSpace: CancellableContinuation<Unit>? = null
        var restSpace: List<CancellableContinuation<Unit>>? = null
        withLock(lock) {
            val m = multiOffsets
            if (m != null) {
                val cur = m[ticketId] ?: return@withLock
                if (newOffset <= cur) return@withLock
                m[ticketId] = newOffset
            } else if (singleTicketId == ticketId) {
                if (newOffset <= singleTicketOffset) return@withLock
                singleTicketOffset = newOffset
            } else {
                return@withLock
            }
            evictLocked()
            if (hasSpaceForAppendLocked()) {
                firstSpace = singleSpaceWaiter
                singleSpaceWaiter = null
                val ex = extraSpaceWaiters
                if (ex != null && ex.isNotEmpty()) {
                    restSpace = ex.toList()
                    ex.clear()
                }
            }
        }
        resumeContinuations(firstSpace, restSpace)
    }

    public fun releaseTicket(ticketId: Int) {
        var firstSpace: CancellableContinuation<Unit>? = null
        var restSpace: List<CancellableContinuation<Unit>>? = null
        withLock(lock) {
            val m = multiOffsets
            if (m != null) {
                m.remove(ticketId)
            } else if (singleTicketId == ticketId) {
                singleTicketId = -1
            }
            evictLocked()
            if (hasSpaceForAppendLocked()) {
                firstSpace = singleSpaceWaiter
                singleSpaceWaiter = null
                val ex = extraSpaceWaiters
                if (ex != null && ex.isNotEmpty()) {
                    restSpace = ex.toList()
                    ex.clear()
                }
            }
        }
        resumeContinuations(firstSpace, restSpace)
    }

    public suspend fun append(item: T) {
        while (true) {
            var shouldWait = false
            var alreadyDone = false
            var failToThrow: Throwable? = null
            var firstWaiter: CancellableContinuation<Unit>? = null
            var restWaiters: List<CancellableContinuation<Unit>>? = null
            var handedOffReader: CancellableContinuation<CursorResult<T>>? = null
            var handedOffToken: Any? = null
            withLock(lock) {
                val f = failure
                if (f != null) {
                    failToThrow = f
                } else if (completed) {
                    alreadyDone = true
                } else {
                    val count = activeConsumerCountLocked()
                    val minOffset = minConsumerOffsetLocked()
                    if (count == 0 || totalEmitted < minOffset) {
                        // No active consumers or all active consumers have already skipped past totalEmitted:
                        // discard immediately without buffering to prevent unbounded retention.
                        totalEmitted++
                        baseOffset = totalEmitted
                        firstWaiter = singleWaiter
                        singleWaiter = null
                        val ex = extraWaiters
                        if (ex != null && ex.isNotEmpty()) {
                            restWaiters = ex.toList()
                            ex.clear()
                        }
                    } else if (count == 1 && buffer.isEmpty() && directReader != null && directReaderIndex == totalEmitted) {
                        // Direct zero-buffer handoff to the sole waiting reader
                        val reader = directReader!!
                        val token = reader.tryResume(CursorResult.Item(item), idempotent = null)
                        if (token != null) {
                            directReader = null
                            val ticketId = directReaderTicketId
                            directReaderTicketId = -1
                            directReaderIndex = -1
                            totalEmitted++
                            baseOffset = totalEmitted
                            val m = multiOffsets
                            if (m != null) {
                                m[ticketId] = totalEmitted
                            } else if (singleTicketId == ticketId) {
                                singleTicketOffset = totalEmitted
                            }
                            handedOffReader = reader
                            handedOffToken = token
                        } else {
                            directReader = null
                            directReaderTicketId = -1
                            directReaderIndex = -1
                            buffer.addLast(item)
                            totalEmitted++
                            if (buffer.size > maxWindowSizeObserved) {
                                maxWindowSizeObserved = buffer.size
                            }
                        }
                    } else if ((count == 1 && buffer.isNotEmpty()) || (count > 1 && buffer.size >= MAX_MULTI_CONSUMER_BUFFER)) {
                        shouldWait = true
                    } else {
                        buffer.addLast(item)
                        totalEmitted++
                        if (buffer.size > maxWindowSizeObserved) {
                            maxWindowSizeObserved = buffer.size
                        }
                        val reader = directReader
                        if (reader != null && directReaderIndex == totalEmitted - 1) {
                            val token = reader.tryResume(CursorResult.Item(item), idempotent = null)
                            if (token != null) {
                                val ticketId = directReaderTicketId
                                directReader = null
                                directReaderTicketId = -1
                                directReaderIndex = -1
                                val m = multiOffsets
                                if (m != null) {
                                    m[ticketId] = totalEmitted
                                } else if (singleTicketId == ticketId) {
                                    singleTicketOffset = totalEmitted
                                }
                                evictLocked()
                                handedOffReader = reader
                                handedOffToken = token
                            } else {
                                directReader = null
                                directReaderTicketId = -1
                                directReaderIndex = -1
                            }
                        }
                        firstWaiter = singleWaiter
                        singleWaiter = null
                        val ex = extraWaiters
                        if (ex != null && ex.isNotEmpty()) {
                            restWaiters = ex.toList()
                            ex.clear()
                        }
                    }
                }
            }
            failToThrow?.let { throw it }
            if (alreadyDone) return
            if (!shouldWait) {
                val reader = handedOffReader
                val token = handedOffToken
                if (reader != null && token != null) {
                    reader.completeResume(token)
                }
                resumeContinuations(firstWaiter, restWaiters)
                return
            }
            suspendCancellableCoroutine<Unit> { cont ->
                var resumeNow = false
                withLock(lock) {
                    if (failure != null || completed || hasSpaceForAppendLocked()) {
                        resumeNow = true
                    } else {
                        addSpaceWaiterLocked(cont)
                    }
                }
                if (resumeNow) {
                    cont.resume(Unit)
                } else {
                    cont.invokeOnCancellation {
                        withLock(lock) { removeSpaceWaiterLocked(cont) }
                    }
                }
            }
        }
    }

    public fun markCompleted() {
        var firstWaiter: CancellableContinuation<Unit>? = null
        var restWaiters: List<CancellableContinuation<Unit>>? = null
        var firstSpace: CancellableContinuation<Unit>? = null
        var restSpace: List<CancellableContinuation<Unit>>? = null
        var doneReader: CancellableContinuation<CursorResult<T>>? = null
        var doneToken: Any? = null
        withLock(lock) {
            completed = true
            val reader = directReader
            if (reader != null) {
                directReader = null
                directReaderTicketId = -1
                directReaderIndex = -1
                doneToken = reader.tryResume(CursorResult.Done, idempotent = null)
                if (doneToken != null) {
                    doneReader = reader
                }
            }
            firstWaiter = singleWaiter
            singleWaiter = null
            val ex = extraWaiters
            if (ex != null && ex.isNotEmpty()) {
                restWaiters = ex.toList()
                ex.clear()
            }
            firstSpace = singleSpaceWaiter
            singleSpaceWaiter = null
            val exs = extraSpaceWaiters
            if (exs != null && exs.isNotEmpty()) {
                restSpace = exs.toList()
                exs.clear()
            }
        }
        val r = doneReader
        val tok = doneToken
        if (r != null && tok != null) {
            r.completeResume(tok)
        }
        resumeContinuations(firstWaiter, restWaiters)
        resumeContinuations(firstSpace, restSpace)
    }

    public fun markFailed(t: Throwable) {
        var firstWaiter: CancellableContinuation<Unit>? = null
        var restWaiters: List<CancellableContinuation<Unit>>? = null
        var firstSpace: CancellableContinuation<Unit>? = null
        var restSpace: List<CancellableContinuation<Unit>>? = null
        var failReader: CancellableContinuation<CursorResult<T>>? = null
        var failToken: Any? = null
        withLock(lock) {
            failure = t
            completed = true
            val reader = directReader
            if (reader != null) {
                directReader = null
                directReaderTicketId = -1
                directReaderIndex = -1
                failToken = reader.tryResumeWithException(t)
                if (failToken != null) {
                    failReader = reader
                }
            }
            firstWaiter = singleWaiter
            singleWaiter = null
            val ex = extraWaiters
            if (ex != null && ex.isNotEmpty()) {
                restWaiters = ex.toList()
                ex.clear()
            }
            firstSpace = singleSpaceWaiter
            singleSpaceWaiter = null
            val exs = extraSpaceWaiters
            if (exs != null && exs.isNotEmpty()) {
                restSpace = exs.toList()
                exs.clear()
            }
        }
        val r = failReader
        val tok = failToken
        if (r != null && tok != null) {
            r.completeResume(tok)
        }
        resumeContinuations(firstWaiter, restWaiters)
        resumeContinuations(firstSpace, restSpace)
    }

    public suspend fun readAt(ticketId: Int, index: Int): CursorResult<T> {
        while (true) {
            var itemResult: CursorResult<T>? = null
            var failToThrow: Throwable? = null
            var firstSpace: CancellableContinuation<Unit>? = null
            var restSpace: List<CancellableContinuation<Unit>>? = null
            withLock(lock) {
                if (index < totalEmitted) {
                    val bufIdx = index - baseOffset
                    val item = buffer[bufIdx]
                    val m = multiOffsets
                    if (m != null) {
                        m[ticketId] = index + 1
                    } else if (singleTicketId == ticketId) {
                        singleTicketOffset = index + 1
                    }
                    evictLocked()
                    if (hasSpaceForAppendLocked()) {
                        firstSpace = singleSpaceWaiter
                        singleSpaceWaiter = null
                        val ex = extraSpaceWaiters
                        if (ex != null && ex.isNotEmpty()) {
                            restSpace = ex.toList()
                            ex.clear()
                        }
                    }
                    itemResult = CursorResult.Item(item)
                } else {
                    val f = failure
                    if (f != null) {
                        failToThrow = f
                    } else if (completed) {
                        itemResult = CursorResult.Done
                    }
                }
            }
            if (firstSpace != null || restSpace != null) {
                resumeContinuations(firstSpace, restSpace)
            }
            failToThrow?.let { throw it }
            itemResult?.let { return it }

            val ctx = kotlin.coroutines.coroutineContext
            val defaultCtx = ctx[CascadeContextElement]?.graphContext as? DefaultGraphContext
            val coordinator = defaultCtx?.roundCoordinator
            val tracked = coordinator != null && defaultCtx.roundDispatcher == null && isCurrentCoroutineTracked(ctx)
            if (!tracked) {
                // Fast direct-handoff path for single-consumer / non-tracked readers
                val handed = parkDirectOrFallback(ticketId, index)
                if (handed != null) return handed
            } else {
                val token = RoundWaitToken(coordinator, isTracked = true)
                coordinator.decrementActiveOnly()
                coordinator.checkQuiescence()
                try {
                    parkUnitReader(index)
                } finally {
                    token.ensureResumed()
                }
            }
        }
    }

    private suspend fun parkDirectOrFallback(ticketId: Int, index: Int): CursorResult<T>? {
        var useDirect = false
        var immediate: CursorResult<T>? = null
        var immediateFail: Throwable? = null
        var firstSpace: CancellableContinuation<Unit>? = null
        var restSpace: List<CancellableContinuation<Unit>>? = null
        val result = suspendCancellableCoroutine<CursorResult<T>?> { cont ->
            withLock(lock) {
                if (index < totalEmitted) {
                    val bufIdx = index - baseOffset
                    val item = buffer[bufIdx]
                    val m = multiOffsets
                    if (m != null) {
                        m[ticketId] = index + 1
                    } else if (singleTicketId == ticketId) {
                        singleTicketOffset = index + 1
                    }
                    evictLocked()
                    if (hasSpaceForAppendLocked()) {
                        firstSpace = singleSpaceWaiter
                        singleSpaceWaiter = null
                        val ex = extraSpaceWaiters
                        if (ex != null && ex.isNotEmpty()) {
                            restSpace = ex.toList()
                            ex.clear()
                        }
                    }
                    immediate = CursorResult.Item(item)
                } else if (failure != null) {
                    immediateFail = failure
                } else if (completed) {
                    immediate = CursorResult.Done
                } else if (directReader == null && index == totalEmitted) {
                    @Suppress("UNCHECKED_CAST")
                    directReader = cont as CancellableContinuation<CursorResult<T>>
                    directReaderTicketId = ticketId
                    directReaderIndex = index
                    useDirect = true
                }
            }
            if (firstSpace != null || restSpace != null) {
                resumeContinuations(firstSpace, restSpace)
            }
            val fail = immediateFail
            val imm = immediate
            if (fail != null) {
                cont.resumeWith(Result.failure(fail))
            } else if (imm != null) {
                cont.resume(imm)
            } else if (useDirect) {
                cont.invokeOnCancellation {
                    withLock(lock) {
                        if (directReader === cont) {
                            directReader = null
                            directReaderTicketId = -1
                            directReaderIndex = -1
                        }
                    }
                }
            } else {
                cont.resume(null)
            }
        }
        if (result != null) return result
        parkUnitReader(index)
        return null
    }

    private suspend fun parkUnitReader(index: Int) {
        suspendCancellableCoroutine<Unit> { cont ->
            var resumeNow = false
            withLock(lock) {
                if (index < totalEmitted || failure != null || completed) {
                    resumeNow = true
                } else {
                    addWaiterLocked(cont)
                }
            }
            if (resumeNow) {
                cont.resume(Unit)
            } else {
                cont.invokeOnCancellation {
                    withLock(lock) { removeWaiterLocked(cont) }
                }
            }
        }
    }

    private fun evictLocked() {
        val count = activeConsumerCountLocked()
        if (count == 0) {
            buffer.clear()
            baseOffset = totalEmitted
        } else {
            val minOffset = minConsumerOffsetLocked()
            while (baseOffset < minOffset && buffer.isNotEmpty()) {
                buffer.removeFirst()
                baseOffset++
            }
        }
    }

    private companion object {
        const val MAX_MULTI_CONSUMER_BUFFER = 1024
    }
}

/**
 * Memoized stream blueprint that coordinates consumer tickets and lazy producer start.
 */
@InternalCascadeApi
public class WarmStreamBlueprint<T>(
    private val context: GraphContext,
    public val location: String,
    private val factory: () -> WarmStream<T>,
) : WarmStream<T> {

    private val log = GatedEvictingLog<T>()
    private val lock = CascadeLock()
    private var hasConsumers = false
    private var sealed = false
    private var producerJob: Job? = null

    public val maxWindowSizeObserved: Int get() = log.maxWindowSizeObserved
    public val currentWindowSize: Int get() = log.currentWindowSize

    public fun registerConsumer(): StreamTicket<T> {
        val (ticketId, startOffset) = log.registerTicketFromBase(0)
        withLock(lock) {
            hasConsumers = true
        }
        return object : StreamTicket<T> {
            public override fun openCursor(context: GraphContext): StreamCursor<T> {
                ensureProducerStartedIfSealed()
                return BlueprintCursor(ticketId, startOffset)
            }

            override fun release() {
                log.releaseTicket(ticketId)
                cancelProducerIfNoConsumers()
            }
        }
    }

    public override fun openCursor(context: GraphContext): StreamCursor<T> {
        val (ticketId, startOffset) = log.registerTicketFromBase(0)
        withLock(lock) {
            hasConsumers = true
        }
        ensureProducerStartedIfSealed()
        return BlueprintCursor(ticketId, startOffset)
    }

    public fun seal() {
        withLock(lock) {
            sealed = true
            if (hasConsumers && log.activeConsumerCount() > 0) {
                startProducerLocked()
            }
        }
    }

    private fun ensureProducerStartedIfSealed() {
        withLock(lock) {
            if (sealed && producerJob == null && log.activeConsumerCount() > 0) {
                startProducerLocked()
            }
        }
    }

    private fun cancelProducerIfNoConsumers() {
        val jobToCancel = withLock(lock) {
            if (sealed && log.activeConsumerCount() == 0) {
                producerJob
            } else {
                null
            }
        }
        jobToCancel?.cancel()
    }

    private fun startProducerLocked() {
        if (producerJob != null) return
        val upstream = factory()
        val job = context.coroutineScope.launch {
            val upCursor = upstream.openCursor(context)
            try {
                while (true) {
                    val res = upCursor.next()
                    if (res.isDone) break
                    log.append(res.value)
                }
                log.markCompleted()
            } catch (e: CancellationException) {
                log.markFailed(e)
                throw e
            } catch (t: Throwable) {
                log.markFailed(t)
            } finally {
                upCursor.close()
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                log.markFailed(cause)
            }
        }
        producerJob = job
    }

    private inner class BlueprintCursor(
        private val ticketId: Int,
        initialIndex: Int,
    ) : StreamCursor<T> {
        private var currentIndex = initialIndex
        private var closed = false

        override suspend fun skip(count: Int) {
            if (count > 0 && !closed) {
                currentIndex = saturatingAdd(currentIndex, count)
                log.advanceTicket(ticketId, currentIndex)
            }
        }

        override suspend fun next(): CursorResult<T> {
            if (closed) return CursorResult.Done
            val res = log.readAt(ticketId, currentIndex)
            if (!res.isDone) {
                currentIndex++
            }
            return res
        }

        override fun close() {
            if (!closed) {
                closed = true
                log.releaseTicket(ticketId)
                cancelProducerIfNoConsumers()
            }
        }
    }
}

@OptIn(InternalCascadeApi::class)
internal class ProducerWarmStream<T>(
    private val producer: suspend (emit: suspend (T) -> Unit) -> Unit,
) : WarmStream<T> {

    public override fun openCursor(context: GraphContext): StreamCursor<T> {
        val log = GatedEvictingLog<T>()
        val ticketId = log.registerTicket(0)
        val job = context.coroutineScope.launch {
            try {
                producer { item -> log.append(item) }
                log.markCompleted()
            } catch (e: CancellationException) {
                log.markFailed(e)
                throw e
            } catch (t: Throwable) {
                log.markFailed(t)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                log.markFailed(cause)
            }
        }
        return object : StreamCursor<T> {
            private var index = 0
            private var closed = false

            override suspend fun skip(count: Int) {
                if (count > 0 && !closed) {
                    index = saturatingAdd(index, count)
                    log.advanceTicket(ticketId, index)
                }
            }

            override suspend fun next(): CursorResult<T> {
                if (closed) return CursorResult.Done
                val res = log.readAt(ticketId, index)
                if (!res.isDone) index++
                return res
            }

            override fun close() {
                if (!closed) {
                    closed = true
                    log.releaseTicket(ticketId)
                    job.cancel()
                }
            }
        }
    }
}

public fun <T> warmStream(producer: suspend (emit: suspend (T) -> Unit) -> Unit): WarmStream<T> = ProducerWarmStream(producer)

/**
 * Random-access stream supporting true O(1) index skipping and bounded lookahead prefetching
 * when constrained by [take] (coalescing all fetched indices into a single quiescent batch round).
 */
@InternalCascadeApi
public class RandomAccessSource<T> internal constructor(
    private val size: Int,
    private val startIndex: Int,
    private val endIndex: Int,
    private val prefetchBounded: Boolean,
    private val fetch: suspend (Int) -> T,
) : WarmStream<T> {

    public constructor(
        size: Int,
        fetch: suspend (Int) -> T,
    ) : this(
        size = size,
        startIndex = 0,
        endIndex = size,
        prefetchBounded = false,
        fetch = fetch,
    )

    override fun skip(count: Int): WarmStream<T> {
        if (count <= 0) return this
        val clampedEnd = endIndex.coerceIn(0, size)
        val newStart = saturatingAdd(startIndex, count).coerceAtMost(clampedEnd)
        return RandomAccessSource(
            size = size,
            fetch = fetch,
            startIndex = newStart,
            endIndex = clampedEnd,
            prefetchBounded = prefetchBounded,
        )
    }

    override fun take(count: Int): WarmStream<T> {
        if (count <= 0) return TakeWarmStream(this, 0)
        val clampedStart = startIndex.coerceIn(0, size)
        val clampedEnd = endIndex.coerceIn(clampedStart, size)
        val newEnd = saturatingAdd(clampedStart, count).coerceAtMost(clampedEnd)
        return RandomAccessSource(
            size = size,
            fetch = fetch,
            startIndex = clampedStart,
            endIndex = newEnd,
            prefetchBounded = true,
        )
    }

    override fun openCursor(context: GraphContext): StreamCursor<T> = object : StreamCursor<T> {
        private val boundEnd = endIndex.coerceIn(0, size)
        private var index = startIndex.coerceIn(0, boundEnd)
        private var closed = false
        private var prefetchedNodes: List<LazyValue<T>>? = null
        private var prefetchedDeferreds: List<kotlinx.coroutines.Deferred<T>>? = null
        private var prefetchBaseIndex = index

        override suspend fun skip(count: Int) {
            if (count > 0 && !closed) {
                index = saturatingAdd(index, count).coerceAtMost(boundEnd)
            }
        }

        override suspend fun next(): CursorResult<T> {
            if (closed || index >= boundEnd) return CursorResult.Done
            if (prefetchBounded) {
                var deferreds = prefetchedDeferreds
                var nodes = prefetchedNodes
                if (deferreds == null) {
                    prefetchBaseIndex = index
                    val count = boundEnd - index
                    val defaultCtx = context as? DefaultGraphContext
                    val roundDispatcher = defaultCtx?.roundDispatcher
                    if (roundDispatcher != null && defaultCtx.profiler == null) {
                        // Fast zero-wrapper path: launch lightweight UNDISPATCHED async jobs directly on
                        // roundDispatcher so synchronous fetches complete with zero lock/node overhead while
                        // suspending BatchLoader fetches still coalesce into a single quiescent batch round.
                        val coordinator = defaultCtx.roundCoordinator
                        val launchCtx = CascadeContextElement(context) + roundDispatcher
                        val createdDeferreds = ArrayList<kotlinx.coroutines.Deferred<T>>(count)
                        coordinator.onTaskStarted()
                        try {
                            for (idx in index until boundEnd) {
                                createdDeferreds.add(
                                    context.coroutineScope.async(
                                        launchCtx,
                                        start = CoroutineStart.UNDISPATCHED,
                                    ) {
                                        fetch(idx)
                                    },
                                )
                            }
                        } finally {
                            coordinator.onTaskFinished()
                        }
                        prefetchedDeferreds = createdDeferreds
                        deferreds = createdDeferreds
                    } else {
                        val created = ArrayList<LazyValue<T>>(count)
                        val createdDeferreds = ArrayList<kotlinx.coroutines.Deferred<T>>(count)
                        for (idx in index until boundEnd) {
                            val lv = LazyValueImpl(
                                context = context,
                                location = "randomAccess[$idx]",
                                onReserveTickets = ::emptyList,
                                prefetchDeps = ::emptyList,
                                compute = { fetch(idx) },
                            )
                            created.add(lv)
                            createdDeferreds.add(lv.prefetch(context))
                        }
                        prefetchedNodes = created
                        prefetchedDeferreds = createdDeferreds
                        nodes = created
                        deferreds = createdDeferreds
                    }
                }
                val pos = index - prefetchBaseIndex
                index++
                val value = if (nodes != null) nodes[pos].await() else deferreds[pos].await()
                return CursorResult.Item(value)
            }
            val item = fetch(index)
            index++
            return CursorResult.Item(item)
        }

        override fun close() {
            if (!closed) {
                closed = true
                val deferreds = prefetchedDeferreds
                if (deferreds != null) {
                    val startCancel = (index - prefetchBaseIndex).coerceIn(0, deferreds.size)
                    for (i in startCancel until deferreds.size) {
                        deferreds[i].cancel()
                    }
                }
            }
        }
    }
}

/**
 * Creates a [WarmStream] backed by a `suspend` random-access [fetch] function, supporting O(1)
 * structural `skip(n)` push-down and parallel bounded `take(n)` prefetching.
 *
 * Use [randomAccessStream] inside `@Cascade` functions when fetching via `@Cascade` / [BatchLoader]
 * calls, or [randomAccessStreamSuspend] when calling external `suspend` RPCs directly.
 */
@OptIn(InternalCascadeApi::class)
public fun <T> randomAccessStreamSuspend(size: Int, fetch: suspend (Int) -> T): WarmStream<T> = RandomAccessSource(size, fetch)

@OptIn(InternalCascadeApi::class)
internal class MappedWarmStream<T, R>(
    private val upstream: WarmStream<T>,
    private val transform: suspend (T) -> R,
) : WarmStream<R> {

    override fun skip(count: Int): WarmStream<R> = if (count <= 0) this else MappedWarmStream(upstream.skip(count), transform)

    override fun openCursor(context: GraphContext): StreamCursor<R> {
        val upCursor = upstream.openCursor(context)
        return object : StreamCursor<R> {
            override suspend fun skip(count: Int) = upCursor.skip(count)
            override suspend fun next(): CursorResult<R> {
                val res = upCursor.next()
                return if (res.isDone) CursorResult.Done else CursorResult.Item(transform(res.value))
            }
            override fun close() = upCursor.close()
        }
    }
}

@OptIn(InternalCascadeApi::class)
internal class ZipWarmStream<A, B, R>(
    private val left: WarmStream<A>,
    private val right: WarmStream<B>,
    private val combine: suspend (A, B) -> R,
) : WarmStream<R> {

    override fun skip(count: Int): WarmStream<R> = if (count <= 0) this else ZipWarmStream(left.skip(count), right.skip(count), combine)

    override fun openCursor(context: GraphContext): StreamCursor<R> {
        val leftCursor = left.openCursor(context)
        val rightCursor = try {
            right.openCursor(context)
        } catch (t: Throwable) {
            leftCursor.close()
            throw t
        }
        return object : StreamCursor<R> {
            override suspend fun skip(count: Int) {
                leftCursor.skip(count)
                rightCursor.skip(count)
            }

            override suspend fun next(): CursorResult<R> {
                val l = leftCursor.next()
                if (l.isDone) return CursorResult.Done
                val r = rightCursor.next()
                if (r.isDone) return CursorResult.Done
                return CursorResult.Item(combine(l.value, r.value))
            }

            override fun close() {
                leftCursor.close()
                rightCursor.close()
            }
        }
    }
}

@OptIn(InternalCascadeApi::class)
internal class SkippedWarmStream<T>(
    private val upstream: WarmStream<T>,
    private val skipCount: Int,
) : WarmStream<T> {

    override fun skip(count: Int): WarmStream<T> = if (count <= 0) this else SkippedWarmStream(upstream, saturatingAdd(skipCount, count))

    public override fun openCursor(context: GraphContext): StreamCursor<T> {
        val upCursor = upstream.openCursor(context)
        return object : StreamCursor<T> {
            private var skipped = false

            override suspend fun skip(count: Int) {
                upCursor.skip(count)
            }

            override suspend fun next(): CursorResult<T> {
                if (!skipped) {
                    skipped = true
                    upCursor.skip(skipCount)
                }
                return upCursor.next()
            }

            override fun close() = upCursor.close()
        }
    }
}

@OptIn(InternalCascadeApi::class)
internal class TakeWarmStream<T>(
    private val upstream: WarmStream<T>,
    private val limit: Int,
) : WarmStream<T> {

    public override fun openCursor(context: GraphContext): StreamCursor<T> {
        if (limit <= 0) {
            return object : StreamCursor<T> {
                override suspend fun skip(count: Int) {}

                override suspend fun next(): CursorResult<T> = CursorResult.Done

                override fun close() {}
            }
        }
        val upCursor = upstream.openCursor(context)
        return object : StreamCursor<T> {
            private var taken = 0

            override suspend fun skip(count: Int) {
                if (count <= 0) return
                val remaining = limit - taken
                if (remaining <= 0) return
                val toSkip = minOf(count, remaining)
                taken += toSkip
                upCursor.skip(toSkip)
            }

            override suspend fun next(): CursorResult<T> {
                if (taken >= limit) return CursorResult.Done
                val res = upCursor.next()
                if (!res.isDone) taken++
                return res
            }

            override fun close() = upCursor.close()
        }
    }
}

@OptIn(InternalCascadeApi::class)
internal class InstrumentedStreamPairImpl<T, M, D>(
    private val upstream: WarmStream<T>,
    private val lazyDependency: LazyValue<D>,
    private val computeMetric: (item: T, index: Int, elapsedNs: Long, dep: D) -> M,
) {
    private val metricLog = GatedEvictingLog<Triple<T, Int, Long>>()
    private val tapOpened = CascadeAtomicInt(0)

    private inner class ResultStream : WarmStream<T> {
        public override fun openCursor(context: GraphContext): StreamCursor<T> {
            val upCursor = upstream.openCursor(context)
            val startNs = monotonicTimeNanos()
            var index = 0
            return object : StreamCursor<T> {
                override suspend fun skip(count: Int) {
                    if (count > 0) {
                        index = saturatingAdd(index, count)
                        upCursor.skip(count)
                    }
                }

                override suspend fun next(): CursorResult<T> {
                    val res = try {
                        upCursor.next()
                    } catch (t: Throwable) {
                        metricLog.markFailed(t)
                        throw t
                    }
                    if (res.isDone) {
                        metricLog.markCompleted()
                        return CursorResult.Done
                    }
                    if (tapOpened.get() > 0) {
                        metricLog.append(Triple(res.value, index, monotonicTimeNanos() - startNs))
                    }
                    index++
                    return res
                }

                override fun close() {
                    metricLog.markCompleted()
                    upCursor.close()
                }
            }
        }
    }

    val resultStream: WarmStream<T> = ResultStream()

    private inner class TapStream : WarmStream<M> {
        override fun openCursor(context: GraphContext): StreamCursor<M> {
            tapOpened.incrementAndGet()
            val (ticketId, startOffset) = metricLog.registerTicketFromBase(0)
            // Proactively prefetch the side-channel dependency at T=0 when tapStream is opened!
            val depDeferred = lazyDependency.prefetch(context)
            var currentIndex = startOffset
            var closed = false

            return object : StreamCursor<M> {
                override suspend fun skip(count: Int) {
                    if (count > 0 && !closed) {
                        currentIndex = saturatingAdd(currentIndex, count)
                        metricLog.advanceTicket(ticketId, currentIndex)
                    }
                }

                override suspend fun next(): CursorResult<M> {
                    if (closed) return CursorResult.Done
                    val res = metricLog.readAt(ticketId, currentIndex)
                    if (res.isDone) return CursorResult.Done
                    currentIndex++
                    val (item, idx, elapsedNs) = res.value
                    val dep = depDeferred.await()
                    return CursorResult.Item(computeMetric(item, idx, elapsedNs, dep))
                }

                override fun close() {
                    if (!closed) {
                        closed = true
                        metricLog.releaseTicket(ticketId)
                    }
                }
            }
        }
    }

    val tapStream: WarmStream<M> = TapStream()
}
