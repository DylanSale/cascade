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

import io.kotest.common.ExperimentalKotest
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.alphanumeric
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.util.BitSet
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalKotest::class)
class CascadeRuntimePropertyTest {

    @Test
    fun `property - WarmStream functor, applicative zip, and skip commutativity laws hold with zero skipped fetches`() = runTest {
        checkAll(
            PropTestConfig(iterations = 100),
            Arb.int(0..150),
            Arb.int(0..180),
            Arb.int(0..180),
            Arb.int(0..80),
        ) { size, skipA, skipB, takeN ->
            val fetchedLeft = BitSet(size)
            val fetchedRight = BitSet(size)
            val transformCalls = AtomicInteger(0)

            val (fused, separate, zippedFused, zippedSeparate) = cascadeWithContext { ctx ->
                val left = randomAccessStream(size) { i ->
                    fetchedLeft.set(i)
                    i
                }
                val right = randomAccessStream(size) { i ->
                    fetchedRight.set(i)
                    i * 3
                }

                // Law 1: s.map(f).skip(a).skip(b).take(n) == s.skip(a + b).map(f).take(n)
                val c1 = left.map { v ->
                    transformCalls.incrementAndGet()
                    v + 7
                }
                    .skip(skipA)
                    .skip(skipB)
                    .take(takeN)
                    .openCursor(ctx)

                val plainLeft = randomAccessStream(size) { i -> i }
                val c2 = plainLeft.skip(skipA + skipB)
                    .map { it + 7 }
                    .take(takeN)
                    .openCursor(ctx)

                // Law 2: a.zip(b, comb).skip(a).take(n) == a.skip(a).zip(b.skip(a), comb).take(n)
                val c3 = left.zip(right) { a, b -> a + b }
                    .skip(skipA)
                    .take(takeN)
                    .openCursor(ctx)

                val c4 = randomAccessStream(size) { it }
                    .skip(skipA)
                    .zip(randomAccessStream(size) { it * 3 }.skip(skipA)) { a, b -> a + b }
                    .take(takeN)
                    .openCursor(ctx)

                ctx.sealBlueprints()
                try {
                    listOf(c1.collectToList(), c2.collectToList(), c3.collectToList(), c4.collectToList())
                } finally {
                    c1.close()
                    c2.close()
                    c3.close()
                    c4.close()
                }
            }

            assertEquals(separate, fused, "Functor + skip composition law violated")
            assertEquals(zippedSeparate, zippedFused, "Applicative zip + skip push-down law violated")
            assertEquals(fused.size, transformCalls.get(), "map lambda must only run on non-skipped elements")

            val minFetchedAllowed = skipA.coerceAtMost(size)
            for (i in 0 until minFetchedAllowed) {
                assertFalse(fetchedLeft.get(i), "Left RandomAccessSource must not fetch skipped index $i")
                assertFalse(fetchedRight.get(i), "Right RandomAccessSource must not fetch skipped index $i")
            }
        }
    }

    @Test
    fun `property - GatedEvictingLog delivers exact suffixes to N consumers, bounds single-consumer window, and leaks 0 items`() = runTest {
        checkAll(
            PropTestConfig(iterations = 50),
            Arb.int(1..40),
            Arb.list(Arb.int(0..4), 1..5),
            Arb.list(Arb.int(0..10), 1..5),
        ) { itemCount, delays, skips ->
            val consumerCount = minOf(delays.size, skips.size)
            var maxWindow = 0
            var finalWindow = -1
            val results = Array<List<Int>>(consumerCount) { emptyList() }

            cascadeWithContext { ctx ->
                val bp = ctx.memoizeStream(key = 1, location = "PropLog.kt:1") {
                    warmStream { emit ->
                        for (i in 0 until itemCount) {
                            emit(i)
                        }
                    }
                }

                val cursors = List(consumerCount) { idx ->
                    bp.skip(skips[idx]).openCursor(ctx)
                }
                ctx.sealBlueprints()

                val jobs = cursors.mapIndexed { idx, cursor ->
                    ctx.coroutineScope.launch {
                        val out = mutableListOf<Int>()
                        try {
                            while (true) {
                                if (delays[idx] > 0) delay(delays[idx].toLong())
                                val res = cursor.next()
                                if (res.isDone) break
                                out.add(res.value)
                            }
                        } finally {
                            cursor.close()
                        }
                        results[idx] = out
                    }
                }
                jobs.forEach { it.join() }
                maxWindow = bp.maxWindowSizeObserved
                finalWindow = bp.currentWindowSize
            }

            for (idx in 0 until consumerCount) {
                val expected = if (skips[idx] >= itemCount) emptyList() else (skips[idx] until itemCount).toList()
                assertEquals(expected, results[idx], "Consumer $idx received wrong suffix")
            }
            if (consumerCount == 1) {
                assertTrue(maxWindow <= 1, "Single consumer maxWindowSizeObserved must be <= 1, got $maxWindow")
            }
            assertEquals(0, finalWindow, "Window must be 0 after all consumers close")
        }
    }

    @Test
    fun `property - ValueGate lifecycle is idempotent, never invokes on false, and always flushes window to 0`() = runTest {
        checkAll(
            PropTestConfig(iterations = 60),
            Arb.int(1..60),
            Arb.int(-1..70),
            Arb.int(1..3),
        ) { streamSize, triggerIdx, extraReleases ->
            val auditCalls = AtomicInteger(0)
            var finalWindow = -1
            var auditOut = -1

            cascadeWithContext { ctx ->
                val bp = ctx.memoizeStream(key = 10, location = "PropGate.kt:1") {
                    warmStream { emit ->
                        for (i in 0 until streamSize) emit(i)
                    }
                }
                val auditNode = ctx.node(
                    key = 11,
                    location = "PropGate.kt:2",
                    onReserveTickets = { listOf(bp.registerConsumer()) },
                ) { tickets ->
                    auditCalls.incrementAndGet()
                    @Suppress("UNCHECKED_CAST")
                    val c = (tickets[0] as StreamTicket<Int>).openCursor(ctx)
                    try {
                        c.collectToList().size
                    } finally {
                        c.close()
                    }
                }

                val cursor = bp.openCursor(ctx)
                val gate = auditNode.reserveGate(ctx)
                ctx.sealBlueprints()

                var triggered = false
                try {
                    cursor.collectInto { item ->
                        if (item == triggerIdx && !triggered) {
                            triggered = true
                            gate.triggerEarlyPrefetch()
                        }
                    }
                    auditOut = if (triggered) {
                        gate.openAndAwait()
                    } else {
                        gate.releaseUnused()
                        0
                    }
                    // Extra idempotent releaseUnused calls must be safe no-ops
                    repeat(extraReleases) { gate.releaseUnused() }
                } finally {
                    gate.releaseUnused()
                }
                finalWindow = bp.currentWindowSize
            }

            if (triggerIdx in 0 until streamSize) {
                assertEquals(streamSize, auditOut)
                assertEquals(1, auditCalls.get())
            } else {
                assertEquals(0, auditOut)
                assertEquals(0, auditCalls.get())
            }
            assertEquals(0, finalWindow, "Buffer must always flush to 0 after gate lifecycle completes")
        }
    }

    @Test
    fun `property - BatchGroupScheduler coalesces concurrent keys, deduplicates duplicates, and matches sequential values`() = runTest {
        checkAll(
            PropTestConfig(iterations = 50),
            Arb.list(Arb.string(1..4, Codepoint.alphanumeric()), 1..25),
        ) { keys ->
            val batchInvocations = AtomicInteger(0)
            val seenBatchKeys = CopyOnWriteArrayList<List<String>>()

            val results = cascadeWithContext { ctx ->
                val batcher = ctx.batchQueue<String, String>(
                    groupName = "propBatch",
                    windowMs = 5L,
                ) { batchKeys ->
                    batchInvocations.incrementAndGet()
                    seenBatchKeys.add(batchKeys)
                    batchKeys.associateWith { k -> "val-$k" }
                }
                ctx.sealBlueprints()

                keys.map { k ->
                    ctx.coroutineScope.async { batcher.request(k) }
                }.awaitAll()
            }

            assertEquals(keys.map { "val-$it" }, results)
            assertEquals(1, batchInvocations.get(), "All concurrent calls within windowMs must coalesce into 1 batch")
            assertEquals(
                keys.distinct().toSet(),
                seenBatchKeys.single().toSet(),
                "Batch must deduplicate duplicate keys in the same window",
            )
            assertEquals(keys.distinct().size, seenBatchKeys.single().size)
        }
    }

    @Test
    fun `property - Memoize executes once per distinct arg including nulls and dead branches execute 0 times`() = runTest {
        checkAll(
            PropTestConfig(iterations = 60),
            Arb.list(Arb.int(-4..4).orNull(0.3), 1..20),
        ) { args ->
            val computeCalls = AtomicInteger(0)
            val deadBranchCalls = AtomicInteger(0)

            val results = cascadeWithContext { ctx ->
                // Unpulled dead node
                ctx.node(key = 999, location = "Dead.kt:1") {
                    deadBranchCalls.incrementAndGet()
                    "never"
                }
                ctx.sealBlueprints()

                args.map { arg ->
                    val slot = ctx.acquireMemoSlot(MemoizeKey("propMemo", listOf(arg)))
                    if (!slot.isOwner) {
                        slot.awaitValue() as Int?
                    } else {
                        computeCalls.incrementAndGet()
                        ctx.completeMemoSlot(slot, arg?.let { it * 2 })
                    }
                }
            }

            assertEquals(args.map { it?.let { v -> v * 2 } }, results)
            assertEquals(args.distinct().size, computeCalls.get(), "Each distinct arg (including null) must compute once")
            assertEquals(0, deadBranchCalls.get(), "Unpulled node must never execute")
        }
    }
}
