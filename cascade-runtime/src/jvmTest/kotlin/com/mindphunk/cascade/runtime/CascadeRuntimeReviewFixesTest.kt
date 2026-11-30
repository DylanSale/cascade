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

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

class CascadeRuntimeReviewFixesTest {

    @Test
    fun `A1 - CascadeTraceElement survives coroutine thread switches across dispatchers`() = runBlocking(Dispatchers.Default) {
        val caught = runCatching {
            cascadeWithContext { ctx ->
                ctx.withTraceFrame("outer") {
                    withContext(Dispatchers.IO) {
                        delay(10)
                        ctx.withTraceFrame("middle") {
                            withContext(Dispatchers.Default) {
                                delay(10)
                                ctx.withTraceFrame("inner") {
                                    throw IllegalArgumentException("switched-thread-boom")
                                }
                            }
                        }
                    }
                }
            }
        }.exceptionOrNull()

        assertTrue(caught is CascadeExecutionException, "Expected CascadeExecutionException, got: $caught")
        val formatted = (caught as CascadeExecutionException).cascadeTrace.format()
        assertTrue(formatted.contains("outer"), "Trace lost 'outer' across thread switch: $formatted")
        assertTrue(formatted.contains("middle"), "Trace lost 'middle' across thread switch: $formatted")
        assertTrue(formatted.contains("inner"), "Trace lost 'inner' across thread switch: $formatted")
    }

    @Test
    fun `A3 - WarmStream collect fallback reuses active CascadeContextElement`() = runBlocking {
        val pricingCalls = AtomicInteger(0)
        val metrics = mutableListOf<Double>()

        val items = cascadeWithContext { ctx ->
            val pricing = ctx.lazyValue(key = 1, location = "price") {
                pricingCalls.incrementAndGet()
                2.5
            }
            val raw = warmStream { emit ->
                emit(10)
                emit(20)
            }
            val (resultStream, tapStream) = raw.tapWith(pricing) { v, _, _, rate -> v * rate }
            coroutineScope {
                val tapJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    tapStream.collect { metrics.add(it) }
                }
                val collected = mutableListOf<Int>()
                resultStream.collect { collected.add(it) }
                tapJob.join()
                collected
            }
        }

        assertEquals(listOf(10, 20), items)
        assertEquals(listOf(25.0, 50.0), metrics)
        assertEquals(1, pricingCalls.get(), "tapWith must share the active GraphContext's LazyValue")
    }

    @Test
    fun `A4 - distinct lazyValue keys do not collide`() = runBlocking {
        val callCount = AtomicInteger(0)
        val result = cascadeWithContext { ctx ->
            val a = ctx.lazyValue(key = 1, location = "a") { 10 }
            val b = ctx.lazyValue(key = 2, location = "b") { 20 }

            fun makeCounter(id: Int): LazyValue<Int> = ctx.lazyValue(key = 10 + id, location = "counter-$id") { callCount.incrementAndGet() }
            val c1 = makeCounter(1)
            val c2 = makeCounter(2)
            a.await() + b.await() + c1.await() + c2.await()
        }
        assertEquals(33, result) // 10 + 20 + 1 + 2
        assertEquals(2, callCount.get(), "Distinct lazyValue keys must not silently collide")
    }

    @Test
    fun `Dynamic fan-out Collection LazyValue awaitAll runs in parallel and preserves order`() = runBlocking(Dispatchers.Default) {
        lateinit var values: List<Int>
        val elapsedMs = measureTimeMillis {
            values = cascadeWithContext { ctx ->
                val nodes = (1..6).map { i ->
                    ctx.lazyValue(key = i, location = "dyn-$i") {
                        delay(40)
                        i * 10
                    }
                }
                nodes.awaitAll()
            }
        }
        assertEquals(listOf(10, 20, 30, 40, 50, 60), values)
        assertTrue(elapsedMs < 130, "6x 40ms nodes should overlap via awaitAll(), took ${elapsedMs}ms")
    }

    @Test
    fun `withTimeoutOrNull around slow LazyValue recovers cleanly without cancelling sibling`() = runBlocking(Dispatchers.Default) {
        val result = cascadeWithContext { ctx ->
            val slow = ctx.lazyValue(key = 1, location = "slow") {
                delay(500)
                "too-slow"
            }
            val fast = ctx.lazyValue(key = 2, location = "fast") {
                delay(10)
                "fast-ok"
            }
            val timedOut = withTimeoutOrNull(30) { slow.await() }
            assertNull(timedOut)
            fast.await()
        }
        assertEquals("fast-ok", result)
    }

    @Test
    fun `E5 - tapWith failure in tapStream does not crash primary resultStream`() = runBlocking(Dispatchers.Default) {
        var tapError: Throwable? = null
        val primaryItems = cascadeWithContext { ctx ->
            val failingDep = ctx.lazyValue<Double>(key = 1, location = "bad-dep") {
                throw IllegalStateException("telemetry-down")
            }
            val source = warmStream { emit ->
                emit("a")
                emit("b")
                emit("c")
            }
            val (resultStream, tapStream) = source.tapWith(failingDep) { item, _, _, rate ->
                "$item:$rate"
            }
            coroutineScope {
                val tapJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    tapError = runCatching {
                        tapStream.collect { /* sink */ }
                    }.exceptionOrNull()
                }
                val collected = mutableListOf<String>()
                resultStream.collect { collected.add(it) }
                tapJob.join()
                collected
            }
        }

        assertEquals(listOf("a", "b", "c"), primaryItems, "Primary resultStream must complete despite tap failure")
        val root = (tapError as? CascadeExecutionException)?.cause ?: tapError
        assertTrue(root is IllegalStateException && root.message == "telemetry-down")
    }

    @Test
    fun `BlueprintCursor close releases ticket so GatedEvictingLog evicts remaining items`() = runBlocking(Dispatchers.Default) {
        lateinit var blueprint: WarmStreamBlueprint<Int>
        val secondItems = cascadeWithContext { ctx ->
            blueprint = ctx.memoizeStream(key = 42, location = "bp-close-test") {
                warmStream { emit ->
                    for (i in 1..10) emit(i)
                }
            }
            val cursor1 = blueprint.openCursor(ctx)
            val cursor2 = blueprint.openCursor(ctx)
            ctx.sealBlueprints()

            // Cursor 1 reads 1 item then closes early (simulating take(1))
            assertEquals(1, cursor1.next().value)
            cursor1.close()

            // Cursor 2 drains all 10 items; log must evict everything once cursor 1's ticket is released
            val collected = mutableListOf<Int>()
            while (true) {
                val res = cursor2.next()
                if (res.isDone) break
                collected.add(res.value)
            }
            cursor2.close()
            collected
        }
        assertEquals((1..10).toList(), secondItems)
        assertEquals(0, blueprint.currentWindowSize, "Closed BlueprintCursor must release its ticket so GatedEvictingLog evicts to 0")
    }

    @Test
    fun `cascadeMapInternal prefetches all element subgraphs in parallel and preserves order`() = runBlocking(Dispatchers.Default) {
        lateinit var mapped: List<Int>
        val elapsedMs = measureTimeMillis {
            mapped = cascadeWithContext { ctx ->
                val node = cascadeMapInternal(
                    items = pureLazyValue(listOf(1, 2, 3, 4, 5)),
                    context = ctx,
                    key = 77,
                    location = "map-parallel-test",
                ) { itemLazy, innerCtx, itemKey ->
                    innerCtx.node(
                        key = itemKey,
                        location = "map-item",
                        prefetch = { listOf(itemLazy) },
                        compute = {
                            val v = itemLazy.await()
                            delay(50)
                            v * 10
                        },
                    )
                }
                node.await()
            }
        }
        assertEquals(listOf(10, 20, 30, 40, 50), mapped)
        assertTrue(elapsedMs < 150, "5x 50ms cascadeMapInternal items should prefetch in parallel, took ${elapsedMs}ms")
    }
}
