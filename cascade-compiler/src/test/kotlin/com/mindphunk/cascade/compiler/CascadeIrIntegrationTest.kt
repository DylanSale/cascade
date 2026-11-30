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

import com.mindphunk.cascade.runtime.LazyValue
import com.mindphunk.cascade.runtime.cascade
import com.mindphunk.cascade.runtime.cascadeWithContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeIrIntegrationTest {

    @Test
    fun `IR injects intrinsic GraphContext and hoists sequential LazyValue await calls for parallel execution`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import kotlinx.coroutines.delay

            class ParallelHoistSample {
                @Cascade
                suspend fun combineSequential(
                    rpcA: LazyValue<String>,
                    rpcB: LazyValue<String>
                ): String {
                    val a = rpcA.await()
                    val b = rpcB.await()
                    return "${'$'}a+${'$'}b"
                }

                suspend fun execute(): String = cascadeWithContext { ctx ->
                    val rpcA = ctx.node(key = 1, location = "IrTest.kt:1") {
                        delay(100)
                        "A"
                    }
                    val rpcB = ctx.node(key = 2, location = "IrTest.kt:2") {
                        delay(100)
                        "B"
                    }
                    combineSequential(rpcA, rpcB)
                }
            }
            """.trimIndent(),
            fileName = "ParallelHoistSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.ParallelHoistSample")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val startTime = currentTime
        val combined = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            executeMethod.invoke(instance, cont)
        }

        val elapsed = currentTime - startTime
        assertEquals("A+B", combined)
        assertEquals(
            100L,
            elapsed,
            "IR must inject intrinsic \$context and hoist rpcA.prefetch(\$context) & rpcB.prefetch(\$context) so virtual time is 100ms",
        )
    }

    @Test
    fun `IR hoists Tier-2 loop-invariant conditional prefetch above earlier delay with intrinsic context`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import kotlinx.coroutines.delay
            import java.util.concurrent.atomic.AtomicInteger

            class Tier2HoistSample(val footerCalls: AtomicInteger) {
                @Cascade
                suspend fun handle(
                    includeFooter: Boolean,
                    primaryWorkMs: Long,
                    footerNode: LazyValue<String>
                ): String {
                    delay(primaryWorkMs)
                    val footer = if (includeFooter) {
                        footerNode.await()
                    } else {
                        "none"
                    }
                    return footer
                }

                suspend fun execute(includeFooter: Boolean): String = cascadeWithContext { ctx ->
                    val footerNode = ctx.node(key = 10, location = "Tier2.kt:1") {
                        footerCalls.incrementAndGet()
                        delay(150)
                        "footer-ok"
                    }
                    handle(includeFooter, 200L, footerNode)
                }
            }
            """.trimIndent(),
            fileName = "Tier2HoistSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.Tier2HoistSample")
        val executeMethod = clazz.getMethod(
            "execute",
            Boolean::class.javaPrimitiveType,
            kotlin.coroutines.Continuation::class.java,
        )

        // Case A: includeFooter = true -> footerNode (150ms) overlaps with 200ms primary work
        val callsTrue = AtomicInteger(0)
        val instanceTrue = clazz.getDeclaredConstructor(AtomicInteger::class.java).newInstance(callsTrue)
        val startTrue = currentTime
        val outTrue = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            executeMethod.invoke(instanceTrue, true, cont)
        }
        assertEquals("footer-ok", outTrue)
        assertEquals(1, callsTrue.get())
        assertEquals(200L, currentTime - startTrue)

        // Case B: includeFooter = false -> footerNode never runs
        val callsFalse = AtomicInteger(0)
        val instanceFalse = clazz.getDeclaredConstructor(AtomicInteger::class.java).newInstance(callsFalse)
        val outFalse = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            executeMethod.invoke(instanceFalse, false, cont)
        }
        assertEquals("none", outFalse)
        assertEquals(0, callsFalse.get())
    }
}
