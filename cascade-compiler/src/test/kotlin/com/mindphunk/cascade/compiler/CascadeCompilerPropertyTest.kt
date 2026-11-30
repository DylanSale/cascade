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

import io.kotest.common.ExperimentalKotest
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalKotest::class)
class CascadeCompilerPropertyTest {

    @Test
    fun `property - IR lowering preserves semantic equivalence, bounds latency, evaluates Tier-2 guards once, and skips untaken branches`() = runTest {
        val compiled = CascadeCompilerTestHarness.compile(
            """
            package test.ir.prop

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import kotlinx.coroutines.delay
            import java.util.concurrent.atomic.AtomicInteger

            class PropOracleSample(
                val condCalls: AtomicInteger,
                val primaryCalls: AtomicInteger,
                val fallbackCalls: AtomicInteger
            ) {
                private fun checkMode(mode: Int): Boolean {
                    condCalls.incrementAndGet()
                    return mode > 0
                }

                @Cascade
                suspend fun evaluate(
                    flagA: Boolean,
                    mode: Int,
                    baseDelay: Long,
                    nodeA: LazyValue<Int>,
                    nodeB: LazyValue<Int>,
                    primary: LazyValue<Int>,
                    fallback: LazyValue<Int>
                ): Int {
                    val isPositive = mode > 0
                    val a = nodeA.await()
                    val b = nodeB.await()
                    delay(baseDelay)
                    val branchVal = if (flagA && checkMode(mode)) {
                        primary.await()
                    } else if (!isPositive) {
                        fallback.await()
                    } else {
                        0
                    }
                    return a + b + branchVal
                }

                suspend fun execute(
                    flagA: Boolean,
                    mode: Int,
                    baseDelay: Long,
                    delayA: Long,
                    delayB: Long,
                    branchDelay: Long
                ): Int = cascadeWithContext { ctx ->
                    val nA = ctx.node(key = 1, location = "Prop.kt:1") { delay(delayA); 10 }
                    val nB = ctx.node(key = 2, location = "Prop.kt:2") { delay(delayB); 20 }
                    val p = ctx.node(key = 3, location = "Prop.kt:3") {
                        primaryCalls.incrementAndGet()
                        delay(branchDelay)
                        100
                    }
                    val f = ctx.node(key = 4, location = "Prop.kt:4") {
                        fallbackCalls.incrementAndGet()
                        delay(branchDelay)
                        200
                    }
                    evaluate(flagA, mode, baseDelay, nA, nB, p, f)
                }
            }
            """.trimIndent(),
            fileName = "PropOracleSample.kt",
        )

        assertTrue(compiled.isSuccess, "Compilation failed: ${compiled.errors}")
        val clazz = compiled.loadClass("test.ir.prop.PropOracleSample")
        val ctor = clazz.getDeclaredConstructor(
            AtomicInteger::class.java,
            AtomicInteger::class.java,
            AtomicInteger::class.java,
        )
        val exec = clazz.getMethod(
            "execute",
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            kotlin.coroutines.Continuation::class.java,
        )

        checkAll(
            PropTestConfig(iterations = 100),
            Arb.boolean(),
            Arb.int(-5..5),
            Arb.long(10L..60L),
            Arb.long(10L..60L),
            Arb.long(10L..60L),
            Arb.long(10L..60L),
        ) { flagA, mode, baseDelay, delayA, delayB, branchDelay ->
            val condCalls = AtomicInteger(0)
            val primaryCalls = AtomicInteger(0)
            val fallbackCalls = AtomicInteger(0)
            val instance = ctor.newInstance(condCalls, primaryCalls, fallbackCalls)

            val start = currentTime
            val actual = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                exec.invoke(instance, flagA, mode, baseDelay, delayA, delayB, branchDelay, cont)
            }
            val elapsed = currentTime - start

            // Reference sequential oracle
            val takePrimary = flagA && (mode > 0)
            val takeFallback = !takePrimary && !(mode > 0)
            val expectedValue = 10 + 20 + when {
                takePrimary -> 100
                takeFallback -> 200
                else -> 0
            }
            val sequentialTime = delayA + delayB + baseDelay + if (takePrimary || takeFallback) branchDelay else 0L

            assertEquals(expectedValue, actual, "Semantic equivalence failed for flagA=$flagA, mode=$mode")
            assertTrue(
                elapsed <= sequentialTime,
                "Lowered virtual time ($elapsed) must never exceed sequential time ($sequentialTime)",
            )
            assertTrue(condCalls.get() <= 1, "checkMode must evaluate at most once (got ${condCalls.get()})")
            assertEquals(if (takePrimary) 1 else 0, primaryCalls.get(), "primaryCalls mismatch")
            assertEquals(if (takeFallback) 1 else 0, fallbackCalls.get(), "fallbackCalls mismatch")
        }
    }
}
