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

package com.mindphunk.cascade.compiler

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class CascadeStreamSideTapIrTest {

    @Test
    fun `compiled @Cascade function transforms stream with tapWith side-effect sink only when enabled`() {
        val source = """
            package test.sidetap

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.WarmStream
            import com.mindphunk.cascade.runtime.cascade
import com.mindphunk.cascade.runtime.cascadeWithContext
            import com.mindphunk.cascade.runtime.cascadeValue
            import com.mindphunk.cascade.runtime.warmStream
            import kotlinx.coroutines.CoroutineStart
            import kotlinx.coroutines.coroutineScope
            import kotlinx.coroutines.delay
            import kotlinx.coroutines.launch
            import java.util.concurrent.CopyOnWriteArrayList
            import java.util.concurrent.atomic.AtomicInteger

            class OrderSideTapPipeline(
                val pricingCalls: AtomicInteger,
                val metricComputeCalls: AtomicInteger,
                val metricsSink: CopyOnWriteArrayList<Double>
            ) {
                @Cascade
                suspend fun processOrders(
                    orders: WarmStream<Int>,
                    pricing: LazyValue<Double>,
                    emitMetrics: Boolean,
                    skipMetrics: Int
                ): List<String> = coroutineScope {
                    val (resultStream, tapStream) = orders
                        .map { amount -> amount * 2 }
                        .tapWith(pricing) { doubled, idx, _, rate ->
                            metricComputeCalls.incrementAndGet()
                            (doubled + idx) * rate
                        }

                    val tapJob = if (emitMetrics) {
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            tapStream.skip(skipMetrics).collect { metric ->
                                metricsSink.add(metric)
                            }
                        }
                    } else null

                    val out = mutableListOf<String>()
                    resultStream.collect { doubled ->
                        out.add("order:${'$'}doubled")
                    }
                    tapJob?.join()
                    out
                }

                suspend fun run(emitMetrics: Boolean, skipMetrics: Int = 0): List<String> = cascade {
                    val orders = warmStream { emit ->
                        for (i in 1..5) {
                            delay(2)
                            emit(i * 10)
                        }
                    }
                    val pricing = cascadeValue(key = 1, location = "OrderSideTap.pricing") {
                        pricingCalls.incrementAndGet()
                        delay(5)
                        0.1
                    }
                    processOrders(orders, pricing, emitMetrics, skipMetrics)
                }
            }
        """.trimIndent()

        // Compile with optInInternalApi = false to verify pure public user-facing API
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = source,
            fileName = "OrderSideTapPipeline.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Expected compilation success, got: ${result.errors}")

        val cls = result.loadClass("test.sidetap.OrderSideTapPipeline")
        val ctor = cls.getDeclaredConstructor(
            AtomicInteger::class.java,
            AtomicInteger::class.java,
            CopyOnWriteArrayList::class.java,
        )
        val runMethod = cls.getMethod(
            "run",
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            kotlin.coroutines.Continuation::class.java,
        )

        runBlocking {
            // Case 1: emitMetrics = true, skipMetrics = 2
            // Input amounts: [10, 20, 30, 40, 50] -> doubled: [20, 40, 60, 80, 100]
            // Indices 2, 3, 4 -> (60+2)*0.1 = 6.2, (80+3)*0.1 = 8.3, (100+4)*0.1 = 10.4
            val pricingOn = AtomicInteger(0)
            val metricCallsOn = AtomicInteger(0)
            val sinkOn = CopyOnWriteArrayList<Double>()
            val instOn = ctor.newInstance(pricingOn, metricCallsOn, sinkOn)

            @Suppress("UNCHECKED_CAST")
            val resultsOn = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<List<String>> { cont ->
                runMethod.invoke(instOn, true, 2, cont)
            }

            assertEquals(listOf("order:20", "order:40", "order:60", "order:80", "order:100"), resultsOn)
            assertEquals(1, pricingOn.get(), "Pricing LazyValue must execute once when tapStream is consumed")
            assertEquals(3, metricCallsOn.get(), "Metric lambda must skip first 2 items and compute only last 3")
            assertEquals(3, sinkOn.size)
            assertEquals(6.2, sinkOn[0], 1e-6)
            assertEquals(8.3, sinkOn[1], 1e-6)
            assertEquals(10.4, sinkOn[2], 1e-6)

            // Case 2: emitMetrics = false -> pricing and metric sink must never run
            val pricingOff = AtomicInteger(0)
            val metricCallsOff = AtomicInteger(0)
            val sinkOff = CopyOnWriteArrayList<Double>()
            val instOff = ctor.newInstance(pricingOff, metricCallsOff, sinkOff)

            @Suppress("UNCHECKED_CAST")
            val resultsOff = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<List<String>> { cont ->
                runMethod.invoke(instOff, false, 0, cont)
            }

            assertEquals(listOf("order:20", "order:40", "order:60", "order:80", "order:100"), resultsOff)
            assertEquals(0, pricingOff.get(), "Pricing LazyValue must NOT execute when tapStream is unused")
            assertEquals(0, metricCallsOff.get(), "Metric lambda must NOT execute when tapStream is unused")
            assertTrue(sinkOff.isEmpty(), "Metrics sink must remain empty when emitMetrics = false")
        }
    }
}
