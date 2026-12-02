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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.lincheck.Lincheck
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class CascadeConcurrencyTest {

    @Test
    fun `Lincheck verifies ValueGate mutual exclusion between triggerEarlyPrefetch and releaseUnused`() = Lincheck.runConcurrentTest(invocations = 100) {
        val prefetchCount = AtomicInteger(0)
        val releasedCount = AtomicInteger(0)
        val ticket = object : StreamTicket<Int> {
            override fun openCursor(context: GraphContext): StreamCursor<Int> = error("unused")
            override fun release() {
                releasedCount.incrementAndGet()
            }
        }

        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined)
        val ctx = DefaultGraphContext(scope)
        val node = LazyValueImpl(
            context = ctx,
            location = "gate-test",
            onReserveTickets = { listOf(ticket) },
            compute = {
                prefetchCount.incrementAndGet()
                42
            },
        )
        val gate = node.reserveGate(ctx)

        val t1 = thread { gate.triggerEarlyPrefetch() }
        val t2 = thread { runBlocking(Dispatchers.Unconfined) { gate.releaseUnused() } }
        t1.join()
        t2.join()

        // Mutual exclusion invariant (matches `gate_mutual_exclusion` in CascadeProof.lean):
        // Either early prefetch won (prefetchCount == 1, releasedCount == 0)
        // OR releaseUnused won (prefetchCount == 0, releasedCount == 1). Never both!
        val prefetched = prefetchCount.get()
        val released = releasedCount.get()
        assertFalse(
            prefetched > 0 && released > 0,
            "TOCTOU violation: both triggerEarlyPrefetch ($prefetched) and releaseUnused ($released) succeeded",
        )
        assertTrue(
            prefetched == 1 || released == 1,
            "Progress violation: neither transition succeeded (prefetched=$prefetched, released=$released)",
        )
    }

    @Test
    fun `Lincheck verifies LazyValue executes compute at most once under concurrent prefetch and await`() = Lincheck.runConcurrentTest(invocations = 100) {
        val invocations = AtomicInteger(0)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined)
        val ctx = DefaultGraphContext(scope)
        val lazy = ctx.lazyValue(key = 1, location = "lincheck-lazy") {
            invocations.incrementAndGet()
            99
        }
        val r1 = AtomicInteger(-1)
        val r2 = AtomicInteger(-1)
        val t1 = thread { r1.set(runBlocking(Dispatchers.Unconfined) { lazy.await() }) }
        val t2 = thread { r2.set(runBlocking(Dispatchers.Unconfined) { lazy.prefetch(ctx).await() }) }
        t1.join()
        t2.join()

        assertEquals(1, invocations.get(), "LazyValue compute must run exactly once")
        assertEquals(99, r1.get())
        assertEquals(99, r2.get())
    }

    @Test
    fun `Multi-threaded stress hammer verifies LazyValue at-most-once and cache coherence across 64 coroutines`() = runBlocking(Dispatchers.Default) {
        repeat(50) { round ->
            val invocations = AtomicInteger(0)
            cascadeWithContext { ctx ->
                val shared = ctx.lazyValue(key = round, location = "hammer-$round") {
                    invocations.incrementAndGet()
                    delay(1)
                    round * 7 + 13
                }
                val results = coroutineScope {
                    List(64) { idx ->
                        async(Dispatchers.Default) {
                            if (idx % 2 == 0) {
                                shared.prefetch(ctx).await()
                            } else {
                                shared.await()
                            }
                        }
                    }.awaitAll()
                }
                assertEquals(1, invocations.get(), "Compute must execute exactly once per request")
                assertTrue(results.all { it == round * 7 + 13 })
            }
        }
    }

    @Test
    fun `Multi-threaded stress hammer verifies ValueGate mutual exclusion across 200 races`() = runBlocking(Dispatchers.Default) {
        repeat(200) {
            val prefetched = AtomicBoolean(false)
            val released = AtomicBoolean(false)
            val ticket = object : StreamTicket<Int> {
                override fun openCursor(context: GraphContext): StreamCursor<Int> = error("unused")
                override fun release() {
                    released.set(true)
                }
            }
            val ctx = DefaultGraphContext(this)
            val node = LazyValueImpl(
                context = ctx,
                location = "hammer-gate",
                onReserveTickets = { listOf(ticket) },
                compute = {
                    prefetched.set(true)
                    1
                },
            )
            val gate = node.reserveGate(ctx)

            val j1 = launch(Dispatchers.Default) { gate.triggerEarlyPrefetch() }
            val j2 = launch(Dispatchers.Default) { gate.releaseUnused() }
            j1.join()
            j2.join()

            assertFalse(
                prefetched.get() && released.get(),
                "Both triggerEarlyPrefetch and releaseUnused fired in the same race",
            )
            assertTrue(
                prefetched.get() || released.get(),
                "Neither transition fired",
            )
        }
    }

    @Test
    fun `Multi-threaded stress hammer verifies GatedEvictingLog read safety and zero-leak flush`() = runBlocking(Dispatchers.Default) {
        repeat(20) {
            val log = GatedEvictingLog<Int>()
            val itemCount = 100
            val ticketIds = List(4) { log.registerTicket(0) }

            val producer = launch(Dispatchers.Default) {
                for (i in 0 until itemCount) {
                    log.append(i)
                }
                log.markCompleted()
            }

            val consumers = ticketIds.map { tid ->
                async(Dispatchers.Default) {
                    val seen = mutableListOf<Int>()
                    var idx = 0
                    try {
                        while (true) {
                            val res = log.readAt(tid, idx)
                            if (res.isDone) break
                            seen.add(res.value)
                            idx++
                            log.advanceTicket(tid, idx)
                        }
                    } finally {
                        log.releaseTicket(tid)
                    }
                    seen
                }
            }

            producer.join()
            val allSeen = consumers.awaitAll()
            val expected = (0 until itemCount).toList()
            for (seen in allSeen) {
                assertEquals(expected, seen)
            }
            assertEquals(0, log.currentWindowSize, "Sliding window must flush to 0 after all tickets release")
        }
    }

    @Test
    fun `Lincheck verifies MemoSlot prevents thundering herd across concurrent callers`() = Lincheck.runConcurrentTest(invocations = 100) {
        val owners = AtomicInteger(0)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined)
        val ctx = DefaultGraphContext(scope)
        val key = MemoizeKey("fn", listOf("k"))
        val r1 = AtomicInteger(-1)
        val r2 = AtomicInteger(-1)

        val t1 = thread {
            runBlocking(Dispatchers.Unconfined) {
                val slot = ctx.acquireMemoSlot(key)
                if (slot.isOwner) {
                    owners.incrementAndGet()
                    r1.set(ctx.completeMemoSlot(slot, 77))
                } else {
                    r1.set(slot.awaitValue() as Int)
                }
            }
        }
        val t2 = thread {
            runBlocking(Dispatchers.Unconfined) {
                val slot = ctx.acquireMemoSlot(key)
                if (slot.isOwner) {
                    owners.incrementAndGet()
                    r2.set(ctx.completeMemoSlot(slot, 77))
                } else {
                    r2.set(slot.awaitValue() as Int)
                }
            }
        }
        t1.join()
        t2.join()

        assertEquals(1, owners.get(), "Exactly one thread must own the MemoSlot")
        assertEquals(77, r1.get())
        assertEquals(77, r2.get())
    }

    @Test
    fun `Multi-threaded stress hammer verifies BatchGroupScheduler coalescing, multi-window flush, and failure isolation`() = runBlocking(Dispatchers.Default) {
        // 1. Duplicate key coalescing + multi-window back-to-back flush
        val batchCalls = AtomicInteger(0)
        val totalKeysSent = AtomicInteger(0)
        cascadeWithContext { ctx ->
            val scheduler = ctx.batchQueue<Int, String>(groupName = "hammer-batch", windowMs = 10L) { keys ->
                batchCalls.incrementAndGet()
                totalKeysSent.addAndGet(keys.size)
                delay(5)
                keys.associateWith { "v-$it" }
            }

            // Wave 1: 32 coroutines requesting only 4 distinct keys concurrently
            val wave1 = coroutineScope {
                List(32) { idx ->
                    async(Dispatchers.Default) {
                        scheduler.request(idx % 4)
                    }
                }.awaitAll()
            }
            for (i in wave1.indices) {
                assertEquals("v-${i % 4}", wave1[i])
            }
            assertTrue(batchCalls.get() >= 1, "At least one batch round must have executed")
            assertTrue(totalKeysSent.get() <= 8, "Duplicate keys must coalesce within windows")

            // Wave 2: immediately after flush, new requests must cleanly open a fresh window
            val wave2 = coroutineScope {
                List(16) { idx ->
                    async(Dispatchers.Default) {
                        scheduler.request(100 + (idx % 4))
                    }
                }.awaitAll()
            }
            for (i in wave2.indices) {
                assertEquals("v-${100 + (i % 4)}", wave2[i])
            }
        }

        // 2. Partial/failing batch isolates failure without poisoning subsequent batches
        val shouldFail = AtomicBoolean(true)
        cascadeWithContext { ctx ->
            val scheduler = ctx.batchQueue<Int, String>(groupName = "fail-batch", windowMs = 5L) { keys ->
                if (shouldFail.get()) {
                    throw IllegalStateException("BATCH_DOWN")
                }
                keys.associateWith { "ok-$it" }
            }

            val failedWave = coroutineScope {
                List(8) { idx ->
                    async(Dispatchers.Default) {
                        runCatching { scheduler.request(idx) }.exceptionOrNull()
                    }
                }.awaitAll()
            }
            assertTrue(failedWave.all { it is IllegalStateException && it.message == "BATCH_DOWN" })

            // Next batch recovers cleanly
            shouldFail.set(false)
            val recoveredWave = coroutineScope {
                List(8) { idx ->
                    async(Dispatchers.Default) { scheduler.request(idx) }
                }.awaitAll()
            }
            assertEquals((0 until 8).map { "ok-$it" }, recoveredWave)
        }
    }

    @Test
    fun `Lincheck verifies GatedEvictingLog concurrent append, readAt, advance, release, and failure termination`() = Lincheck.runConcurrentTest(invocations = 100) {
        val log = GatedEvictingLog<Int>()
        val t1 = log.registerTicket(0)
        val readItems = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val readerFailed = AtomicBoolean(false)

        val producer = thread {
            runBlocking(Dispatchers.Unconfined) {
                log.append(10)
                log.append(20)
                log.markCompleted()
            }
        }
        val consumer = thread {
            runBlocking(Dispatchers.Unconfined) {
                var idx = 0
                try {
                    while (true) {
                        val r = log.readAt(t1, idx)
                        if (r.isDone) break
                        readItems.add(r.value)
                        idx++
                        log.advanceTicket(t1, idx)
                    }
                } catch (_: Throwable) {
                    readerFailed.set(true)
                } finally {
                    log.releaseTicket(t1)
                }
            }
        }
        producer.join()
        consumer.join()

        assertFalse(readerFailed.get(), "Consumer must never observe underflow or unexpected failure")
        assertEquals(listOf(10, 20), readItems.toList())
        assertEquals(0, log.currentWindowSize, "Buffer window must drain to 0 once all tickets release")
    }

    @Test
    fun `Lincheck verifies MemoSlot owner cancellation recovers cleanly for concurrent waiter`() = Lincheck.runConcurrentTest(invocations = 100) {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined)
        val ctx = DefaultGraphContext(scope)
        val key = MemoizeKey("cancelRecover", listOf("k"))
        val waiterResult = AtomicInteger(-1)

        val t1 = thread {
            runBlocking(Dispatchers.Unconfined) {
                val slot = ctx.acquireMemoSlot(key)
                if (slot.isOwner) {
                    ctx.failMemoSlot(slot, kotlinx.coroutines.CancellationException("owner-cancelled"))
                } else {
                    slot.awaitValueOrRetry()
                }
            }
        }
        val t2 = thread {
            runBlocking(Dispatchers.Unconfined) {
                while (true) {
                    val slot = ctx.acquireMemoSlot(key)
                    if (slot.isOwner) {
                        waiterResult.set(ctx.completeMemoSlot(slot, 42))
                        break
                    } else {
                        val res = slot.awaitValueOrRetry()
                        if (res !== MemoOwnerCancelledSentinel) {
                            waiterResult.set(res as Int)
                            break
                        }
                    }
                }
            }
        }
        t1.join()
        t2.join()

        assertEquals(42, waiterResult.get(), "Surviving thread must always recover and observe 42")
    }
}
