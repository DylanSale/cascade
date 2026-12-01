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

import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CascadeEdgeCaseRuntimeTest {

    @Test
    fun `Phase-1 parallel prefetch preserves sequential first-exception ordering`() = runBlocking {
        // B fails in 5ms, A fails in 40ms. Phase-1 prefetches both; Phase-2 awaits A then B.
        // Sequential semantics require A's exception to be observed first.
        val caught = runCatching {
            cascadeWithContext { ctx ->
                val a = ctx.lazyValue<Int>(key = 1, location = "rpcA") {
                    delay(40)
                    throw IllegalStateException("A_FAILED")
                }
                val b = ctx.lazyValue<Int>(key = 2, location = "rpcB") {
                    delay(5)
                    throw IllegalArgumentException("B_FAILED")
                }
                // Phase-1 hoisted prefetch
                a.prefetch(ctx)
                b.prefetch(ctx)
                // Phase-2 sequential await
                a.await() + b.await()
            }
        }.exceptionOrNull()

        assertTrue(caught != null, "Expected failure")
        // Unwrap CascadeExecutionException if present
        val root = (caught as? CascadeExecutionException)?.cause ?: caught
        assertTrue(
            root is IllegalStateException && root.message == "A_FAILED",
            "Expected A_FAILED first in sequential order, got: $root",
        )
    }

    @Test
    fun `LazyValue memoizes failure across concurrent and subsequent awaiters`() = runBlocking(Dispatchers.Default) {
        val executions = AtomicInteger(0)
        val errors = mutableListOf<Throwable?>()
        runCatching {
            cascadeWithContext { ctx ->
                val failing = ctx.lazyValue<Int>(key = 1, location = "failOnce") {
                    delay(15)
                    executions.incrementAndGet()
                    throw IllegalStateException("FAIL_ONCE")
                }
                val batch = coroutineScope {
                    List(16) {
                        async(Dispatchers.Default) {
                            runCatching { failing.await() }.exceptionOrNull()
                        }
                    }.awaitAll()
                }
                errors.addAll(batch)
                errors.add(runCatching { failing.await() }.exceptionOrNull())
            }
        }
        assertEquals(1, executions.get(), "Failing LazyValue must execute producer at most once")
        assertEquals(17, errors.size)
        assertTrue(
            errors.all { err ->
                val root = (err as? CascadeExecutionException)?.cause ?: err
                root is IllegalStateException && root.message == "FAIL_ONCE"
            },
        )
    }

    @Test
    fun `Mid-flight cascade cancellation releases GatedEvictingLog and ValueGate tickets`() = runBlocking(Dispatchers.Default) {
        val log = GatedEvictingLog<Int>()
        val gateReleased = AtomicBoolean(false)

        val job = launch(Dispatchers.Default) {
            cascadeWithContext { ctx ->
                val tid = log.registerTicket(0)
                val ticket = object : StreamTicket<Int> {
                    override fun openCursor(context: GraphContext): StreamCursor<Int> = error("unused")
                    override fun release() {
                        gateReleased.set(true)
                        log.releaseTicket(tid)
                    }
                }
                val node = LazyValueImpl(
                    context = ctx,
                    location = "cancel-node",
                    onReserveTickets = { listOf(ticket) },
                    compute = { 1 },
                )
                val gate = node.reserveGate(ctx)
                try {
                    log.append(10)
                    log.append(20)
                    delay(5_000) // cancelled while suspended
                } finally {
                    gate.releaseUnused()
                }
            }
        }

        delay(40)
        job.cancelAndJoin()

        assertTrue(gateReleased.get(), "ValueGate ticket must be released on cancellation")
        assertEquals(0, log.currentWindowSize, "GatedEvictingLog must flush to 0 after cancellation")
    }

    @Test
    fun `Mid-stream producer failure wakes all parked GatedEvictingLog readers without deadlock`() = runBlocking(Dispatchers.Default) {
        val log = GatedEvictingLog<Int>()
        val t1 = log.registerTicket(0)
        val t2 = log.registerTicket(0)

        val r1 = async(Dispatchers.Default) {
            try {
                assertEquals(1, log.readAt(t1, 0).value)
                log.advanceTicket(t1, 1)
                log.readAt(t1, 1) // parks until producer fails
                null
            } catch (e: RuntimeException) {
                e
            } finally {
                log.releaseTicket(t1)
            }
        }
        val r2 = async(Dispatchers.Default) {
            try {
                assertEquals(1, log.readAt(t2, 0).value)
                log.advanceTicket(t2, 1)
                log.readAt(t2, 1) // parks until producer fails
                null
            } catch (e: RuntimeException) {
                e
            } finally {
                log.releaseTicket(t2)
            }
        }

        log.append(1)
        delay(25)
        log.markFailed(IllegalStateException("UPSTREAM_BOOM"))

        val e1 = r1.await()
        val e2 = r2.await()
        assertTrue(e1 is IllegalStateException && e1.message == "UPSTREAM_BOOM")
        assertTrue(e2 is IllegalStateException && e2.message == "UPSTREAM_BOOM")
        assertEquals(0, log.currentWindowSize)
    }

    @Test
    fun `Property - uneven zip and take release tickets and keep single-consumer window bounded`() {
        runBlocking {
            checkAll(
                40,
                Arb.int(0..30),
                Arb.int(0..30),
                Arb.int(0..15),
            ) { lenA, lenB, takeN ->
                // 1. Verify uneven zip + take produces exact expected prefix
                cascadeWithContext { ctx ->
                    val sA = ctx.memoizeStream(1, "sA") {
                        RandomAccessSource(lenA) { it }
                    }
                    val sB = ctx.memoizeStream(2, "sB") {
                        RandomAccessSource(lenB) { it * 10 }
                    }
                    val actual = sA.zip(sB) { a, b -> a + b }.take(takeN).awaitCollectToList(ctx)
                    val expectedLen = minOf(lenA, lenB, takeN)
                    val expected = (0 until expectedLen).map { it + it * 10 }
                    assertEquals(expected, actual)
                }

                // 2. Verify single-consumer GatedEvictingLog keeps maxWindowSizeObserved <= 1
                val log = GatedEvictingLog<Int>()
                val tid = log.registerTicket(0)
                val producer = launch(Dispatchers.Default) {
                    for (i in 0 until lenA) {
                        log.append(i)
                    }
                    log.markCompleted()
                }
                val collected = mutableListOf<Int>()
                var idx = 0
                try {
                    while (idx < takeN) {
                        val res = log.readAt(tid, idx)
                        if (res.isDone) break
                        collected.add(res.value)
                        idx++
                        log.advanceTicket(tid, idx)
                    }
                } finally {
                    log.releaseTicket(tid)
                }
                producer.join()
                assertEquals((0 until minOf(lenA, takeN)).toList(), collected)
                assertTrue(
                    log.maxWindowSizeObserved <= 1,
                    "Single-consumer window should stay <= 1, observed ${log.maxWindowSizeObserved}",
                )
                assertEquals(0, log.currentWindowSize)
            }
        }
    }
}
