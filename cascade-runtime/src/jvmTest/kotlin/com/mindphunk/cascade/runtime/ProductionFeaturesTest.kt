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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProductionFeaturesTest {

    @Test
    fun `memoize caches output per unique input permutation within a GraphContext`() = runTest {
        val executions = AtomicInteger(0)

        val (first, second, third) = cascadeWithContext { context ->
            suspend fun evaluateSafety(text: String, level: Int): String {
                val memoKey = MemoizeKey("evaluateSafety", listOf(text, level))
                val slot = context.acquireMemoSlot(memoKey)
                if (!slot.isOwner) return slot.awaitValue() as String
                executions.incrementAndGet()
                return context.completeMemoSlot(slot, "safe[$level]:$text")
            }

            context.sealBlueprints()
            val a = evaluateSafety("hello", 1)
            val b = evaluateSafety("hello", 1)
            val c = evaluateSafety("world", 1)
            Triple(a, b, c)
        }

        assertEquals("safe[1]:hello", first)
        assertEquals("safe[1]:hello", second)
        assertEquals("safe[1]:world", third)
        assertEquals(2, executions.get(), "Identical (hello, 1) calls must execute only once")
    }

    @Test
    fun `batchGroup coalesces concurrent calls across parallel branches into one batch`() = runTest {
        val batchInvocations = AtomicInteger(0)
        val batchSizes = mutableListOf<Int>()

        val results = cascadeWithContext { context ->
            val batcher = context.batchQueue<String, String>(
                groupName = "spannerProducts",
                windowMs = 5L,
            ) { keys ->
                batchInvocations.incrementAndGet()
                batchSizes.add(keys.size)
                keys.associateWith { k -> "Product-$k" }
            }

            context.sealBlueprints()

            val d1 = context.coroutineScope.async { batcher.request("p1") }
            val d2 = context.coroutineScope.async { batcher.request("p2") }
            val d3 = context.coroutineScope.async { batcher.request("p3") }
            listOf(d1, d2, d3).awaitAll()
        }

        assertEquals(listOf("Product-p1", "Product-p2", "Product-p3"), results)
        assertEquals(1, batchInvocations.get(), "Concurrent requests within windowMs must coalesce into 1 batch")
        assertEquals(listOf(3), batchSizes)
    }

    @Test
    fun `cascade stacktrace captures dependency chain on node failure`() = runTest {
        val error = assertFailsWith<CascadeExecutionException> {
            cascadeWithContext { context ->
                val leaf = context.node(key = 100, location = "LeafRpc.kt:42") {
                    delay(5)
                    error("Downstream timeout")
                }
                val parent = context.node(
                    key = 101,
                    location = "ParentFlow.kt:18",
                    prefetch = { listOf(leaf) },
                ) {
                    leaf.await()
                }
                context.sealBlueprints()
                parent.await()
            }
        }

        val traceText = error.cascadeTrace.format()
        assertTrue(traceText.contains("ParentFlow.kt:18"), "Trace should include parent location: $traceText")
        assertTrue(traceText.contains("LeafRpc.kt:42"), "Trace should include failing leaf location: $traceText")
    }
}
