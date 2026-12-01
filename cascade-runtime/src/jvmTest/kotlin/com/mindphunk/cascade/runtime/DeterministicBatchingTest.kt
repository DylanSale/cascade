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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeterministicBatchingTest {

    @Test
    fun `single-wave BatchLoader flushes immediately on quiescence without waiting for windowMs`() = runBlocking(Dispatchers.Default) {
        val batchCalls = AtomicInteger(0)
        val batchSizes = CopyOnWriteArrayList<Int>()
        // Huge 60-second fallback window proves quiescence triggers the flush, not the timer
        val userLoader = BatchLoader<String, String>(groupName = "users-q1", windowMs = 60_000L) { ids ->
            batchCalls.incrementAndGet()
            batchSizes.add(ids.size)
            ids.associateWith { "User-$it" }
        }

        val result = withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val u1 = ctx.lazyValue(key = 101) { userLoader.load("u1") }
                val u2 = ctx.lazyValue(key = 102) { userLoader.load("u2") }
                val u3 = ctx.lazyValue(key = 103) { userLoader.load("u3") }
                listOf(u1, u2, u3).awaitAll()
            }
        }

        assertEquals(listOf("User-u1", "User-u2", "User-u3"), result)
        assertEquals(1, batchCalls.get(), "All 3 concurrent keys must coalesce into a single quiescent batch")
        assertEquals(listOf(3), batchSizes.toList())
    }

    @Test
    fun `multi-wave deterministic batching coalesces wave 1 and wave 2 into one batch each with 60s windowMs`() = runBlocking(Dispatchers.Default) {
        val userBatchCalls = AtomicInteger(0)
        val userBatchSizes = CopyOnWriteArrayList<Int>()
        val orgBatchCalls = AtomicInteger(0)
        val orgBatchSizes = CopyOnWriteArrayList<Int>()

        val userLoader = BatchLoader<String, String>(groupName = "users-w1", windowMs = 60_000L) { ids ->
            userBatchCalls.incrementAndGet()
            userBatchSizes.add(ids.size)
            ids.associateWith { "org-for-$it" }
        }
        val orgLoader = BatchLoader<String, String>(groupName = "orgs-w2", windowMs = 60_000L) { orgIds ->
            orgBatchCalls.incrementAndGet()
            orgBatchSizes.add(orgIds.size)
            orgIds.associateWith { "OrgName($it)" }
        }

        val result = withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val r1 = ctx.lazyValue(key = 104) {
                    val orgId = userLoader.load("u1")
                    orgLoader.load(orgId)
                }
                val r2 = ctx.lazyValue(key = 105) {
                    val orgId = userLoader.load("u2")
                    orgLoader.load(orgId)
                }
                val r3 = ctx.lazyValue(key = 106) {
                    val orgId = userLoader.load("u3")
                    orgLoader.load(orgId)
                }
                listOf(r1, r2, r3).awaitAll()
            }
        }

        assertEquals(
            listOf("OrgName(org-for-u1)", "OrgName(org-for-u2)", "OrgName(org-for-u3)"),
            result,
        )
        assertEquals(1, userBatchCalls.get(), "Wave 1 must execute in a single batch")
        assertEquals(listOf(3), userBatchSizes.toList())
        assertEquals(1, orgBatchCalls.get(), "Wave 2 must execute in a single batch via atomic waiter handoff")
        assertEquals(listOf(3), orgBatchSizes.toList())
    }

    @Test
    fun `single-key cascadeBatch call with no siblings flushes immediately with zero timer wait`() = runBlocking(Dispatchers.Default) {
        val calls = AtomicInteger(0)
        val result = withTimeout(1_000L) {
            cascadeWithContext { ctx ->
                cascadeBatch("solo-key", "k42", windowMs = 60_000L) { keys ->
                    calls.incrementAndGet()
                    keys.associateWith { "val-$it" }
                }
            }
        }

        assertEquals("val-k42", result)
        assertEquals(1, calls.get())
    }

    @Test
    fun `windowMs fallback flushes batch promptly even while sibling node is blocked on unrelated slow IO`() = runBlocking(Dispatchers.Default) {
        val slowFinished = AtomicBoolean(false)
        val batchFlushedBeforeSlowFinished = AtomicBoolean(false)

        val result = withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val slow = ctx.lazyValue(key = 107) {
                    delay(150L)
                    slowFinished.set(true)
                    "slow-done"
                }
                val fast = ctx.lazyValue(key = 108) {
                    cascadeBatch("fast-fallback", "k1", windowMs = 15L) { keys ->
                        batchFlushedBeforeSlowFinished.set(!slowFinished.get())
                        keys.associateWith { "fast-$it" }
                    }
                }
                listOf(slow, fast).awaitAll()
            }
        }

        assertEquals(listOf("slow-done", "fast-k1"), result)
        assertTrue(
            batchFlushedBeforeSlowFinished.get(),
            "Fallback windowMs timer must flush batch without waiting for unrelated slow I/O",
        )
    }

    @Test
    fun `shared BatchLoader isolates batch queues across concurrent cascade requests`() = runBlocking(Dispatchers.Default) {
        val seenBatches = CopyOnWriteArrayList<List<String>>()
        val sharedLoader = BatchLoader<String, String>(windowMs = 60_000L) { ids ->
            seenBatches.add(ids.sorted())
            ids.associateWith { "V-$it" }
        }

        val (reqA, reqB) = withTimeout(2_000L) {
            val a = async {
                cascadeWithContext { ctx ->
                    val n1 = ctx.lazyValue(key = 109) { sharedLoader.load("a1") }
                    val n2 = ctx.lazyValue(key = 110) { sharedLoader.load("a2") }
                    listOf(n1, n2).awaitAll()
                }
            }
            val b = async {
                cascadeWithContext { ctx ->
                    val n1 = ctx.lazyValue(key = 111) { sharedLoader.load("b1") }
                    val n2 = ctx.lazyValue(key = 112) { sharedLoader.load("b2") }
                    listOf(n1, n2).awaitAll()
                }
            }
            a.await() to b.await()
        }

        assertEquals(listOf("V-a1", "V-a2"), reqA)
        assertEquals(listOf("V-b1", "V-b2"), reqB)
        assertEquals(2, seenBatches.size, "Each request must flush its own isolated batch")
        assertTrue(seenBatches.contains(listOf("a1", "a2")))
        assertTrue(seenBatches.contains(listOf("b1", "b2")))
    }

    @Test
    fun `batch failure propagates cleanly without leaving RoundCoordinator stuck`() = runBlocking(Dispatchers.Default) {
        val failLoader = BatchLoader<String, String>(groupName = "fail-group", windowMs = 60_000L) {
            throw IllegalStateException("backend down")
        }
        val okLoader = BatchLoader<String, String>(groupName = "ok-group", windowMs = 60_000L) { ids ->
            ids.associateWith { "ok-$it" }
        }

        val recovered = withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val bad = ctx.lazyValue(key = 113) { failLoader.load("bad") }
                assertFailsWith<CascadeExecutionException> { bad.await() }
                // Subsequent wave in the same graph must still reach quiescence immediately
                val g1 = ctx.lazyValue(key = 114) { okLoader.load("g1") }
                val g2 = ctx.lazyValue(key = 115) { okLoader.load("g2") }
                listOf(g1, g2).awaitAll()
            }
        }

        assertEquals(listOf("ok-g1", "ok-g2"), recovered)
    }

    @Test
    fun `cascadeBatchAll handles empty keys without invoking batchFn`() = runBlocking(Dispatchers.Default) {
        val invoked = AtomicBoolean(false)
        val result = cascadeWithContext { ctx ->
            cascadeBatchAll<String, String>("empty-group", emptyList(), windowMs = 60_000L) { keys ->
                invoked.set(true)
                keys.associateWith { it }
            }
        }
        assertEquals(emptyMap(), result)
        assertFalse(invoked.get())
    }

    @Test
    fun `concurrent MemoSlot waiter parks RoundWaitToken so batched owner flushes in 0ms without hitting 60s window`() = runBlocking(Dispatchers.Default) {
        val batchCalls = AtomicInteger(0)
        val fetchCount = AtomicInteger(0)
        val loader = BatchLoader<String, String>(groupName = "memoQuiescentBatch", windowMs = 60_000L) { ids ->
            batchCalls.incrementAndGet()
            delay(15)
            ids.associateWith { id ->
                fetchCount.incrementAndGet()
                "vet-$id"
            }
        }

        val results = withTimeout(1_000L) {
            cascadeWithContext { ctx ->
                val memoKey = MemoizeKey("loadVet", listOf("vet-1"))
                val w1 = ctx.lazyValue(key = 10, location = "vetHistory") {
                    val slot = ctx.acquireMemoSlot(memoKey)
                    if (slot.isOwner) ctx.completeMemoSlot(slot, loader.load("vet-1")) else slot.awaitValue() as String
                }
                val w2 = ctx.lazyValue(key = 11, location = "vetAudit") {
                    val slot = ctx.acquireMemoSlot(memoKey)
                    if (slot.isOwner) ctx.completeMemoSlot(slot, loader.load("vet-1")) else slot.awaitValue() as String
                }
                listOf(w1, w2).awaitAll()
            }
        }

        assertEquals(listOf("vet-vet-1", "vet-vet-1"), results)
        assertEquals(1, batchCalls.get())
        assertEquals(1, fetchCount.get())
    }

    @Test
    fun `batch flushes immediately on quiescence while sibling non-batch leaf is suspended in delay`() = runBlocking(Dispatchers.Default) {
        val slowFinished = AtomicBoolean(false)
        val batchFlushedBeforeSlowFinished = AtomicBoolean(false)
        val batchStartedMs = AtomicInteger(0)
        val batchCalls = AtomicInteger(0)
        val loader = BatchLoader<String, String>(groupName = "quiescent-parallel", windowMs = 60_000L) { ids ->
            batchCalls.incrementAndGet()
            batchFlushedBeforeSlowFinished.set(!slowFinished.get())
            ids.associateWith { "batched-$it" }
        }

        val startNs = System.nanoTime()
        val profiled = withTimeout(2_000L) {
            cascadeProfiledWithContext { ctx ->
                val slow = ctx.lazyValue(key = 201, location = "nonBatchRpc") {
                    delay(200L)
                    slowFinished.set(true)
                    "slow-done"
                }
                val b1 = ctx.lazyValue(key = 202, location = "batched1") {
                    val v = loader.load("k1")
                    batchStartedMs.compareAndSet(0, ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1))
                    v
                }
                val b2 = ctx.lazyValue(key = 203, location = "batched2") {
                    loader.load("k2")
                }
                listOf(slow, b1, b2).awaitAll()
            }
        }

        assertEquals(listOf("slow-done", "batched-k1", "batched-k2"), profiled.value)
        assertEquals(1, batchCalls.get(), "Both keys must coalesce into a single batch")
        assertTrue(
            batchFlushedBeforeSlowFinished.get(),
            "BatchLoader must flush immediately when non-batch leaf suspends, not wait 200ms or 60s",
        )
        assertTrue(
            batchStartedMs.get() < 100,
            "Expected batched leaf to complete well before 200ms slow leaf, took ${batchStartedMs.get()}ms",
        )
        val round = profiled.profile.batchRounds.single()
        assertEquals(BatchFlushReason.QUIESCENT, round.flushReason)
        assertEquals(2, round.keyCount)
    }

    @Test
    fun `Dispatchers Unconfined gracefully falls back to tracked task quiescence`() = runBlocking(Dispatchers.Unconfined) {
        val batchCalls = AtomicInteger(0)
        val loader = BatchLoader<String, String>(groupName = "unconfined-fallback", windowMs = 60_000L) { ids ->
            batchCalls.incrementAndGet()
            ids.associateWith { "u-$it" }
        }
        val result = withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val a = ctx.lazyValue(key = 204) { loader.load("a") }
                val b = ctx.lazyValue(key = 205) { loader.load("b") }
                listOf(a, b).awaitAll()
            }
        }
        assertEquals(listOf("u-a", "u-b"), result)
        assertEquals(1, batchCalls.get())
    }
}
