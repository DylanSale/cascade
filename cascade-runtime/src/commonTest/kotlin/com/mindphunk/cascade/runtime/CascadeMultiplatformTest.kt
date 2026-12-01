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

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Cross-platform runtime test suite executing identically on JVM, JS (Node.js), and Kotlin/Native
 * (Linux x64 / iOS nativeMain).
 */
class CascadeMultiplatformTest {

    @Test
    fun lazyValueMemoizationAndAwaitAllWorkAcrossPlatforms() = runTest {
        var evaluations = 0
        val results = cascadeWithContext { ctx ->
            val shared = ctx.lazyValue(key = 1, location = "sharedNode") {
                evaluations++
                42
            }
            val a = ctx.lazyValue(key = 2, location = "branchA") { shared.await() + 1 }
            val b = ctx.lazyValue(key = 3, location = "branchB") { shared.await() + 2 }
            listOf(a, b).awaitAll()
        }
        assertEquals(listOf(43, 44), results)
        assertEquals(1, evaluations)
    }

    @Test
    fun warmStreamConstantTimeSkipWorksAcrossPlatforms() = runTest {
        var fetches = 0
        val page = cascadeWithContext {
            val stream = randomAccessStream(size = 10_000) { idx ->
                fetches++
                "item-$idx"
            }
            stream.skip(9_990).take(10).collectToList()
        }
        assertEquals(10, page.size)
        assertEquals("item-9990", page.first())
        assertEquals("item-9999", page.last())
        assertEquals(10, fetches)
    }

    @Test
    fun randomAccessStreamWithTakeCoalescesBatchAcrossPlatforms() = runTest {
        var batchCalls = 0
        var lastBatchSize = 0
        val loader = BatchLoader<Int, String>(groupName = "kmpCatalog", windowMs = 60_000L) { indices ->
            batchCalls++
            lastBatchSize = indices.size
            indices.associateWith { "pet-$it" }
        }
        val page = cascadeWithContext {
            randomAccessStream(size = 10_000) { idx ->
                loader.load(idx)
            }.skip(9_990).take(5).collectToList()
        }
        assertEquals(listOf("pet-9990", "pet-9991", "pet-9992", "pet-9993", "pet-9994"), page)
        assertEquals(1, batchCalls, "randomAccessStream.skip().take() must coalesce all 5 fetches into 1 quiescent batch")
        assertEquals(5, lastBatchSize)
    }

    @Test
    fun deterministicQuiescentBatchingAndSingleKeyBatchLoaderWorkAcrossPlatforms() = runTest {
        var batchCalls = 0
        var lastBatchSize = 0
        val loader = BatchLoader<String, String>(groupName = "kmpUsers", windowMs = 60_000L) { ids ->
            batchCalls++
            lastBatchSize = ids.size
            ids.associateWith { "User-$it" }
        }

        val users = cascadeWithContext { ctx ->
            val u1 = ctx.lazyValue(key = 1, location = "u1") { loader.load("alice") }
            val u2 = ctx.lazyValue(key = 2, location = "u2") { loader.load("bob") }
            val u3 = ctx.lazyValue(key = 3, location = "u3") { loader.load("carol") }
            listOf(u1, u2, u3).awaitAll()
        }

        assertEquals(listOf("User-alice", "User-bob", "User-carol"), users)
        assertEquals(1, batchCalls)
        assertEquals(3, lastBatchSize)
    }

    @Test
    fun cascadeProfiledAndPerfettoJsonExportWorkAcrossPlatforms() = runTest {
        val profiled = cascadeProfiledWithContext { ctx ->
            val a = ctx.lazyValue(key = 1, location = "nodeA") {
                delay(10L)
                "A"
            }
            val b = ctx.lazyValue(key = 2, location = "nodeB") {
                val av = a.await()
                "$av-B"
            }
            b.await()
        }

        assertEquals("A-B", profiled.value)
        val nodeB = profiled.profile.nodes.first { it.location == "nodeB" }
        val nodeA = profiled.profile.nodes.first { it.location == "nodeA" }
        assertTrue(nodeA.spanId in nodeB.dependencySpanIds)
        val json = profiled.profile.toPerfettoJson()
        assertTrue(json.startsWith("{\"displayTimeUnit\":\"ms\",\"traceEvents\":["))
        assertTrue(json.contains("\"Cascade DAG Nodes\""))
        assertTrue(json.contains("\"nodeA\""))
        assertTrue(json.contains("\"nodeB\""))
    }

    @Test
    fun cascadeExecutionExceptionPropagatesTraceAcrossPlatforms() = runTest {
        val ex = assertFailsWith<CascadeExecutionException> {
            cascadeWithContext { ctx ->
                val broken = ctx.lazyValue(key = 1, location = "brokenNode") {
                    throw IllegalStateException("kmp-boom")
                }
                broken.await()
            }
        }
        assertTrue(ex.cascadeTrace.frames.any { it.contains("brokenNode") })
        assertEquals("kmp-boom", ex.cause?.message)
    }

    @Test
    fun concurrentMemoSlotWaiterParksRoundWaitTokenSoBatchedOwnerFlushesQuiescently() = runTest {
        var batchCalls = 0
        var fetchCount = 0
        val loader = BatchLoader<String, String>(groupName = "kmpMemoBatch", windowMs = 60_000L) { ids ->
            batchCalls++
            ids.associateWith { id ->
                fetchCount++
                "val-$id"
            }
        }

        val (first, second) = cascadeWithContext { ctx ->
            val memoKey = MemoizeKey("loadShared", listOf("k1"))
            val a = ctx.lazyValue(key = 1, location = "memoCallerA") {
                val slot = ctx.acquireMemoSlot(memoKey)
                if (slot.isOwner) {
                    ctx.completeMemoSlot(slot, loader.load("k1"))
                } else {
                    slot.awaitValue() as String
                }
            }
            val b = ctx.lazyValue(key = 2, location = "memoCallerB") {
                val slot = ctx.acquireMemoSlot(memoKey)
                if (slot.isOwner) {
                    ctx.completeMemoSlot(slot, loader.load("k1"))
                } else {
                    slot.awaitValue() as String
                }
            }
            val results = listOf(a, b).awaitAll()
            results[0] to results[1]
        }

        assertEquals("val-k1", first)
        assertEquals("val-k1", second)
        assertEquals(1, batchCalls, "Concurrent @Memoize waiter must park RoundWaitToken so batched owner flushes in 1 round")
        assertEquals(1, fetchCount, "MemoSlot must deduplicate the underlying BatchLoader fetch")
    }

    @Test
    fun batchFlushesQuiescentlyWhileSiblingNonBatchLeafSuspendsAcrossPlatforms() = runTest {
        var slowFinished = false
        var flushedBeforeSlowFinished = false
        var batchCalls = 0
        val loader = BatchLoader<String, String>(groupName = "kmpParallelSuspend", windowMs = 60_000L) { ids ->
            batchCalls++
            flushedBeforeSlowFinished = !slowFinished
            ids.associateWith { "v-$it" }
        }

        val profiled = cascadeProfiledWithContext { ctx ->
            val slow = ctx.lazyValue(key = 1, location = "slowNonBatch") {
                delay(200L)
                slowFinished = true
                "slow"
            }
            val b1 = ctx.lazyValue(key = 2, location = "batchA") { loader.load("a") }
            val b2 = ctx.lazyValue(key = 3, location = "batchB") { loader.load("b") }
            listOf(slow, b1, b2).awaitAll()
        }

        assertEquals(listOf("slow", "v-a", "v-b"), profiled.value)
        assertEquals(1, batchCalls)
        assertTrue(flushedBeforeSlowFinished, "BatchLoader must flush as soon as sibling non-batch leaf suspends")
        val round = profiled.profile.batchRounds.single()
        assertEquals(BatchFlushReason.QUIESCENT, round.flushReason)
        assertEquals(2, round.keyCount)
    }
}
