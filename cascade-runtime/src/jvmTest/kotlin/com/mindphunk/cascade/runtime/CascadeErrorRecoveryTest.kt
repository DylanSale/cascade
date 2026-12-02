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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class CascadeErrorRecoveryTest {

    @Test
    fun `BatchGroupScheduler cancellation of batchFn cancels waiting callers instead of hanging`() = runBlocking(Dispatchers.Default) {
        val batchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ctx = DefaultGraphContext(batchScope)
            val scheduler = ctx.batchQueue<Int, String>(groupName = "cancel-batch", windowMs = 5L) { _ ->
                throw CancellationException("batch cancelled")
            }

            val err = withTimeout(1_500) {
                runCatching { scheduler.request(1) }.exceptionOrNull()
            }
            assertTrue(
                err is CancellationException,
                "Expected CancellationException propagated to caller without hanging, got: $err",
            )
        } finally {
            batchScope.cancel()
        }
    }

    @Test
    fun `BatchGroupScheduler partial result map succeeds for present keys and fails only missing keys`() = runBlocking(Dispatchers.Default) {
        cascadeWithContext { ctx ->
            val scheduler = ctx.batchQueue<Int, String>(groupName = "partial-batch", windowMs = 10L) { keys ->
                // Deliberately omit key 2
                keys.filter { it != 2 }.associateWith { "ok-$it" }
            }

            val results = coroutineScope {
                listOf(1, 2, 3, 4).map { k ->
                    async(Dispatchers.Default) {
                        k to runCatching { scheduler.request(k) }
                    }
                }.awaitAll()
            }.toMap()

            assertEquals("ok-1", results[1]?.getOrNull())
            assertTrue(results[2]?.exceptionOrNull() is NoSuchElementException)
            assertEquals("ok-3", results[3]?.getOrNull())
            assertEquals("ok-4", results[4]?.getOrNull())
        }
    }

    @Test
    fun `GatedEvictingLog drains already-buffered items before throwing upstream failure`() = runBlocking(Dispatchers.Default) {
        val log = GatedEvictingLog<Int>()
        val tid = log.registerTicket(0)

        // Producer emits 5 items and then fails before slow consumer reads anything
        // Register a second ticket briefly so single-consumer backpressure doesn't block append
        val helperTid = log.registerTicket(0)
        for (i in 0 until 5) {
            log.append(i)
        }
        log.markFailed(IllegalStateException("UPSTREAM_FAIL_AT_5"))
        log.releaseTicket(helperTid)

        val received = mutableListOf<Int>()
        var caught: Throwable? = null
        try {
            var idx = 0
            while (true) {
                val res = log.readAt(tid, idx)
                if (res.isDone) break
                received.add(res.value)
                idx++
                log.advanceTicket(tid, idx)
            }
        } catch (e: IllegalStateException) {
            caught = e
        } finally {
            log.releaseTicket(tid)
        }

        assertEquals(listOf(0, 1, 2, 3, 4), received, "Buffered items emitted before failure must be delivered first")
        assertEquals("UPSTREAM_FAIL_AT_5", caught?.message)
        assertEquals(0, log.currentWindowSize)
    }

    @Test
    fun `WarmStreamBlueprint producer cancellation wakes parked consumer instead of hanging`() = runBlocking(Dispatchers.Default) {
        val producerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val producerStarted = CompletableDeferred<Unit>()
        val ctx = DefaultGraphContext(producerScope)
        val blueprint = ctx.memoizeStream<Int>(1, "cancel-stream") {
            RandomAccessSource(1) {
                producerStarted.complete(Unit)
                delay(5_000)
                1
            }
        }
        val cursor = blueprint.openCursor(ctx)
        blueprint.seal()

        val reader = async(Dispatchers.Default) {
            runCatching { cursor.next() }.exceptionOrNull()
        }
        producerStarted.await()
        producerScope.cancel("producer scope cancelled")

        val err = withTimeout(1_500) { reader.await() }
        cursor.close()
        assertTrue(
            err is CancellationException,
            "Parked consumer must wake with CancellationException when producer is cancelled, got: $err",
        )
    }

    @Test
    fun `MemoSlot owner cancellation evicts slot so subsequent live caller recovers`() = runBlocking(Dispatchers.Default) {
        cascadeWithContext { ctx ->
            val key = MemoizeKey("recover.fn", listOf("x"))
            val attempts = AtomicInteger(0)
            val ownerEntered = CompletableDeferred<Unit>()

            // Owner 1 gets cancelled mid-flight
            val cancelledJob = launch(Dispatchers.Default) {
                val slot = ctx.acquireMemoSlot(key)
                assertTrue(slot.isOwner)
                try {
                    attempts.incrementAndGet()
                    ownerEntered.complete(Unit)
                    delay(5_000)
                    ctx.completeMemoSlot(slot, "never")
                } catch (t: Throwable) {
                    ctx.failMemoSlot(slot, t)
                    throw t
                }
            }
            ownerEntered.await()
            cancelledJob.cancel()
            cancelledJob.join()

            // Live caller 2 should NOT get a poisoned CancellationException; it should become owner and succeed
            val slot2 = ctx.acquireMemoSlot(key)
            val recovered = if (slot2.isOwner) {
                attempts.incrementAndGet()
                ctx.completeMemoSlot(slot2, "recovered-value")
            } else {
                slot2.awaitValue() as String
            }

            assertEquals("recovered-value", recovered)
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun `LazyValueImpl opposite-order concurrent prefetch does not AB-BA deadlock`() = runBlocking(Dispatchers.Default) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ctx = DefaultGraphContext(scope)
            lateinit var nodeA: LazyValueImpl<Int>
            lateinit var nodeB: LazyValueImpl<Int>
            val startedBoth = CountDownLatch(2)
            val finished = CountDownLatch(2)

            nodeA = LazyValueImpl(
                context = ctx,
                location = "A",
                prefetchDeps = { listOf(nodeB) },
                compute = { 1 },
            )
            nodeB = LazyValueImpl(
                context = ctx,
                location = "B",
                prefetchDeps = { listOf(nodeA) },
                compute = { 2 },
            )

            val deadlocked = AtomicBoolean(false)
            val t1 = thread {
                startedBoth.countDown()
                startedBoth.await(1, TimeUnit.SECONDS)
                nodeA.prefetch(ctx)
                finished.countDown()
            }
            val t2 = thread {
                startedBoth.countDown()
                startedBoth.await(1, TimeUnit.SECONDS)
                nodeB.prefetch(ctx)
                finished.countDown()
            }

            if (!finished.await(2, TimeUnit.SECONDS)) {
                deadlocked.set(true)
            }
            assertFalse(deadlocked.get(), "Concurrent cyclic prefetch caused AB-BA monitor deadlock!")
            t1.join(500)
            t2.join(500)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `Nested 3-level CascadeExecutionException preserves full trace without double-wrapping`() = runBlocking {
        val caught = runCatching {
            cascadeWithContext { ctx ->
                ctx.withTraceFrame("root") {
                    ctx.withTraceFrame("mid") {
                        ctx.withTraceFrame("leaf") {
                            throw IllegalArgumentException("bad-input")
                        }
                    }
                }
            }
        }.exceptionOrNull()

        assertTrue(caught is CascadeExecutionException, "Expected CascadeExecutionException, got: $caught")
        val cee = caught as CascadeExecutionException
        assertFalse(cee.cause is CascadeExecutionException, "Must NOT double-wrap CascadeExecutionException")
        assertTrue(cee.cause is IllegalArgumentException && cee.cause?.message == "bad-input")
        val formatted = cee.cascadeTrace.format()
        assertTrue(formatted.contains("root"), "Trace missing 'root': $formatted")
        assertTrue(formatted.contains("mid"), "Trace missing 'mid': $formatted")
        assertTrue(formatted.contains("leaf"), "Trace missing 'leaf': $formatted")
    }
}
