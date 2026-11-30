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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.util.BitSet
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeAcceptanceTest {

    // Test 1 — Dead-Branch Pruning (Multi-Return Laziness)
    @Test
    fun `test 1 - dead branch pruning skips unpulled secondary return values`() = runTest {
        val expensiveCalls = AtomicInteger(0)

        val result = cascadeWithContext { context ->
            val primaryNode = context.node(key = 1, location = "Test1.kt:1") {
                delay(10)
                "primary-ok"
            }
            val debugNode = context.node(key = 2, location = "Test1.kt:2") {
                expensiveCalls.incrementAndGet()
                delay(100)
                "debug-summary"
            }

            val (primary, _) = Pair(primaryNode, debugNode)
            context.sealBlueprints()
            primary.await()
        }

        assertEquals("primary-ok", result)
        assertEquals(0, expensiveCalls.get(), "Unpulled debugNode must not execute expensiveRpc")
    }

    // Test 2 — Applicative Parallel Hoisting of Sequential .await() Calls
    @Test
    fun `test 2 - applicative parallel hoisting executes independent prefetches concurrently`() = runTest {
        val startTime = currentTime
        val result = cascadeWithContext { context ->
            val rpcA = context.node(key = 10, location = "Test2.kt:1") {
                delay(100)
                "A"
            }
            val rpcB = context.node(key = 11, location = "Test2.kt:2") {
                delay(100)
                "B"
            }

            // Lowered @Cascade body hoists prefetch() of both nodes before first suspension
            val joined = context.node(
                key = 12,
                location = "Test2.kt:3",
                prefetch = { listOf(rpcA, rpcB) },
            ) {
                val a = rpcA.await()
                val b = rpcB.await()
                "$a+$b"
            }

            context.sealBlueprints()
            joined.await()
        }

        val elapsed = currentTime - startTime
        assertEquals("A+B", result)
        assertEquals(100L, elapsed, "Hoisted prefetches should complete in 100ms, not 200ms")
    }

    // Test 3 — Single-Consumer Zero-Retention Pass-Through
    @Test
    fun `test 3 - single consumer zero retention pass-through keeps window size at most 1`() = runTest {
        val itemCount = 10_000
        var maxWindowObserved = 0
        var receivedCount = 0

        cascadeWithContext { context ->
            val blueprint = context.memoizeStream(key = 20, location = "Test3.kt:1") {
                warmStream { emit ->
                    for (i in 0 until itemCount) {
                        emit(i)
                    }
                }
            }

            val cursor = blueprint.openCursor(context)
            context.sealBlueprints()

            try {
                while (true) {
                    val res = cursor.next()
                    if (res.isDone) break
                    receivedCount++
                }
                maxWindowObserved = blueprint.maxWindowSizeObserved
            } finally {
                cursor.close()
            }
        }

        assertEquals(itemCount, receivedCount)
        assertTrue(
            maxWindowObserved <= 1,
            "Expected maxWindowSizeObserved <= 1 for single consumer, got $maxWindowObserved",
        )
    }

    // Test 4 — Tier-2 Loop-Invariant Conditional Hoisting
    @Test
    fun `test 4 - tier 2 loop invariant conditional hoisting runs footerRpc in parallel and upstream once`() = runTest {
        val streamExecutions = AtomicInteger(0)
        val includeFooter = true
        val startTime = currentTime

        val (itemsCount, footer) = cascadeWithContext { context ->
            val blueprint = context.memoizeStream(key = 30, location = "Test4.kt:1") {
                warmStream { emit ->
                    streamExecutions.incrementAndGet()
                    for (i in 0 until 100) {
                        delay(2) // 100 * 2ms = 200ms total
                        emit(i)
                    }
                }
            }

            val footerNode = context.node(
                key = 31,
                location = "Test4.kt:2",
                onReserveTickets = { listOf(blueprint.registerConsumer()) },
            ) { tickets ->
                @Suppress("UNCHECKED_CAST")
                val footerCursor = (tickets[0] as StreamTicket<Int>).openCursor(context)
                try {
                    delay(150) // Footer RPC work runs concurrently with stream collection
                    footerCursor.collectToList().size
                } finally {
                    footerCursor.close()
                }
            }

            // Phase 1: Tier 1 primary cursor + Tier 2 hoisted conditional prefetch
            val primaryCursor = blueprint.openCursor(context)
            val hoistedFooter = if (includeFooter) {
                footerNode.prefetch(context)
            } else {
                null
            }

            context.sealBlueprints()

            val collected = primaryCursor.collectToList()
            primaryCursor.close()

            val footerVal = hoistedFooter?.await()
            Pair(collected.size, footerVal)
        }

        val elapsed = currentTime - startTime
        assertEquals(100, itemsCount)
        assertEquals(100, footer)
        assertEquals(1, streamExecutions.get(), "Upstream stream must execute only once")
        assertEquals(200L, elapsed, "Hoisted footerRpc (150ms) should overlap with 200ms stream")
    }

    // Test 5 — Tier-3 Data-Dependent Gate Flush (false Resolution)
    @Test
    fun `test 5 - tier 3 gate pins buffer while pending and flushes immediately on releaseUnused`() = runTest {
        val auditCalls = AtomicInteger(0)
        var peakWindowDuringLoop = 0
        var windowAfterRelease = -1

        cascadeWithContext { context ->
            val blueprint = context.memoizeStream(key = 40, location = "Test5.kt:1") {
                warmStream { emit ->
                    for (i in 0 until 1_000) {
                        emit(i)
                    }
                }
            }

            val auditNode = context.node(
                key = 41,
                location = "Test5.kt:2",
                onReserveTickets = { listOf(blueprint.registerConsumer()) },
            ) { tickets ->
                auditCalls.incrementAndGet()
                @Suppress("UNCHECKED_CAST")
                val auditCursor = (tickets[0] as StreamTicket<Int>).openCursor(context)
                try {
                    auditCursor.collectToList().size
                } finally {
                    auditCursor.close()
                }
            }

            // Phase 1: Open primary cursor & reserve Tier 3 gate
            val primaryCursor = blueprint.openCursor(context)
            val gate = auditNode.reserveGate(context)
            context.sealBlueprints()

            var triggered = false
            try {
                while (true) {
                    val res = primaryCursor.next()
                    if (res.isDone) break
                    // Never sets triggered = true
                }
                peakWindowDuringLoop = blueprint.currentWindowSize

                if (triggered) {
                    gate.openAndAwait()
                } else {
                    gate.releaseUnused()
                }
                windowAfterRelease = blueprint.currentWindowSize
            } finally {
                gate.releaseUnused()
                primaryCursor.close()
            }
        }

        assertEquals(1_000, peakWindowDuringLoop, "Gate ticket must pin all 1000 items while pending")
        assertEquals(0, windowAfterRelease, "releaseUnused() must flush window immediately to 0")
        assertEquals(0, auditCalls.get(), "auditRpc must not be invoked when gate resolves false")
    }

    // Test 6 — Tier-3 Early Monotonic Latch Trigger (true Resolution Mid-Stream)
    @Test
    fun `test 6 - tier 3 monotonic latch triggers early prefetch at item 10 and evicts as audit catches up`() = runTest {
        val auditStartTime = AtomicInteger(-1)
        val startTime = currentTime
        var auditCount = 0
        var finalWindowSize = -1

        cascadeWithContext { context ->
            val blueprint = context.memoizeStream(key = 50, location = "Test6.kt:1") {
                warmStream { emit ->
                    for (i in 0 until 1_000) {
                        delay(1) // 1ms per item -> 1000ms total
                        emit(i)
                    }
                }
            }

            val auditNode = context.node(
                key = 51,
                location = "Test6.kt:2",
                onReserveTickets = { listOf(blueprint.registerConsumer()) },
            ) { tickets ->
                auditStartTime.compareAndSet(-1, (currentTime - startTime).toInt())
                delay(50) // Audit RPC setup takes 50ms
                @Suppress("UNCHECKED_CAST")
                val auditCursor = (tickets[0] as StreamTicket<Int>).openCursor(context)
                try {
                    auditCursor.collectToList().size
                } finally {
                    auditCursor.close()
                }
            }

            val primaryCursor = blueprint.openCursor(context)
            val gate = auditNode.reserveGate(context)
            context.sealBlueprints()

            var triggered = false
            try {
                while (true) {
                    val res = primaryCursor.next()
                    if (res.isDone) break
                    if (res.value == 10 && !triggered) {
                        triggered = true
                        gate.triggerEarlyPrefetch()
                    }
                }

                if (triggered) {
                    auditCount = gate.openAndAwait()
                } else {
                    gate.releaseUnused()
                }
                finalWindowSize = blueprint.currentWindowSize
            } finally {
                gate.releaseUnused()
                primaryCursor.close()
            }
        }

        assertEquals(11, auditStartTime.get(), "Early prefetch must trigger at item #10 (T=11ms with 1ms/item 0..10)")
        assertEquals(1_000, auditCount)
        assertEquals(0, finalWindowSize, "Window must evict completely once auditNode catches up")
    }

    // Test 7 — O(1) .skip(N) Push-Down Across map and zip
    @Test
    fun `test 7 - O(1) skip push-down across map and zip avoids fetching or transforming skipped indices`() = runTest {
        val fetchedA = BitSet(10_000)
        val fetchedB = BitSet(10_000)
        val transformCalls = AtomicInteger(0)

        val collected = cascadeWithContext { context ->
            val streamA = randomAccessStream(10_000) { index ->
                fetchedA.set(index)
                index
            }
            val streamB = randomAccessStream(10_000) { index ->
                fetchedB.set(index)
                index * 10
            }

            val pipeline = streamA
                .map { v ->
                    transformCalls.incrementAndGet()
                    v + 1
                }
                .zip(streamB) { a, b -> a + b }
                .skip(5_000)
                .take(2)

            val cursor = pipeline.openCursor(context)
            context.sealBlueprints()
            try {
                cursor.collectToList()
            } finally {
                cursor.close()
            }
        }

        assertEquals(listOf(5001 + 50_000, 5002 + 50_010), collected)
        assertEquals(2, transformCalls.get(), "transformA must only be invoked 2 times (indices 5000 and 5001)")
        for (i in 0 until 5_000) {
            assertFalse(fetchedA.get(i), "streamA index $i should never be fetched")
            assertFalse(fetchedB.get(i), "streamB index $i should never be fetched")
        }
        assertTrue(fetchedA.get(5_000) && fetchedA.get(5_001))
        assertTrue(fetchedB.get(5_000) && fetchedB.get(5_001))
    }

    // Test 8 — Piggybacked Side-Channel Activation (SideTap)
    @Test
    fun `test 8a - unpulled SideTap incurs zero pricingRpc or metric lambda calls`() = runTest {
        val pricingCalls = AtomicInteger(0)
        val metricCalls = AtomicInteger(0)

        val results = cascadeWithContext { context ->
            val rawTokens = context.memoizeStream(key = 60, location = "Test8a.kt:1") {
                warmStream { emit ->
                    for (i in 0 until 10) emit("t$i")
                }
            }
            val pricingNode = context.node(key = 61, location = "Test8a.kt:2") {
                pricingCalls.incrementAndGet()
                2.0
            }

            val (resultStream, _) = rawTokens.tapWith(pricingNode) { token, idx, _, price ->
                metricCalls.incrementAndGet()
                idx * price
            }

            val cursor = resultStream.openCursor(context)
            context.sealBlueprints()
            try {
                cursor.collectToList()
            } finally {
                cursor.close()
            }
        }

        assertEquals(10, results.size)
        assertEquals(0, pricingCalls.get(), "Unpulled SideTap must not invoke pricingRpc")
        assertEquals(0, metricCalls.get(), "Unpulled SideTap must not invoke metric lambda")
    }

    @Test
    fun `test 8b - pulled SideTap with skip(5) prefetches pricingRpc at T=0 and emits metrics 5 to N`() = runTest {
        val pricingCalls = AtomicInteger(0)
        val pricingStartTime = AtomicInteger(-1)
        val startTime = currentTime

        val (results, metrics) = cascadeWithContext { context ->
            val rawTokens = context.memoizeStream(key = 70, location = "Test8b.kt:1") {
                warmStream { emit ->
                    for (i in 0 until 10) {
                        delay(10)
                        emit("t$i")
                    }
                }
            }
            val pricingNode = context.node(key = 71, location = "Test8b.kt:2") {
                pricingStartTime.set((currentTime - startTime).toInt())
                pricingCalls.incrementAndGet()
                delay(20)
                2.5
            }

            val (resultStream, tapStream) = rawTokens.tapWith(pricingNode) { _, idx, _, price ->
                idx to (idx * price)
            }

            val resultCursor = resultStream.openCursor(context)
            val tapCursor = tapStream.skip(5).openCursor(context)
            context.sealBlueprints()

            val collectedResults = mutableListOf<String>()
            val collectedMetrics = mutableListOf<Pair<Int, Double>>()

            val tapJob = context.coroutineScope.launch {
                try {
                    collectedMetrics.addAll(tapCursor.collectToList())
                } finally {
                    tapCursor.close()
                }
            }
            try {
                collectedResults.addAll(resultCursor.collectToList())
            } finally {
                resultCursor.close()
            }
            tapJob.join()
            collectedResults to collectedMetrics
        }

        assertEquals(10, results.size)
        assertEquals(1, pricingCalls.get(), "pricingRpc must be prefetched exactly once")
        assertEquals(0, pricingStartTime.get(), "pricingRpc must start at T=0")
        assertEquals(listOf(5 to 12.5, 6 to 15.0, 7 to 17.5, 8 to 20.0, 9 to 22.5), metrics)
    }
}
