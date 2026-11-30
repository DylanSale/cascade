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

        val items = cascade {
            val pricing = cascadeValue(key = "price") {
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
    fun `A4 - unkeyed non-capturing cascadeValue lambdas do not collide`() = runBlocking {
        val callCount = AtomicInteger(0)
        val result = cascade {
            // Non-capturing lambdas in Kotlin compile to singleton instances;
            // omitting `key` must allocate distinct keys instead of colliding on identityHashCode.
            val a = cascadeValue { 10 }
            val b = cascadeValue { 20 }

            // Helper invoked twice with the exact same non-capturing lambda
            suspend fun makeCounter(): LazyValue<Int> = cascadeValue { callCount.incrementAndGet() }
            val c1 = makeCounter()
            val c2 = makeCounter()
            a.await() + b.await() + c1.await() + c2.await()
        }
        assertEquals(33, result) // 10 + 20 + 1 + 2
        assertEquals(2, callCount.get(), "Unkeyed cascadeValue calls must not silently collide")
    }

    @Test
    fun `Dynamic fan-out Collection LazyValue awaitAll runs in parallel and preserves order`() = runBlocking(Dispatchers.Default) {
        lateinit var values: List<Int>
        val elapsedMs = measureTimeMillis {
            values = cascade {
                val nodes = (1..6).map { i ->
                    cascadeValue(key = "dyn-$i") {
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
        val result = cascade {
            val slow = cascadeValue(key = "slow") {
                delay(500)
                "too-slow"
            }
            val fast = cascadeValue(key = "fast") {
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
        val primaryItems = cascade {
            val failingDep = cascadeValue<Double>(key = "bad-dep") {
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
}
