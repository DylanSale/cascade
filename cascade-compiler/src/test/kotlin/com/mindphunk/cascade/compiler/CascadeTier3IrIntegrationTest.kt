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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeTier3IrIntegrationTest {

    @Test
    fun `IR Tier-3 hoists collect cursor, seals blueprints, pins buffer, and flushes on false resolution`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.StreamTicket
            import com.mindphunk.cascade.runtime.WarmStreamBlueprint
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import com.mindphunk.cascade.runtime.warmStream
            import java.util.concurrent.atomic.AtomicInteger

            class Tier3FalseSample(val auditCalls: AtomicInteger) {
                var peakWindowDuringLoop: Int = 0
                var windowAfterBranch: Int = -1

                @Cascade
                suspend fun handle(
                    blueprint: WarmStreamBlueprint<Int>,
                    auditNode: LazyValue<Int>
                ): Int {
                    var triggered = false
                    blueprint.collect { item ->
                        if (item == -1) {
                            triggered = true
                        }
                    }
                    peakWindowDuringLoop = blueprint.currentWindowSize
                    val auditResult = if (triggered) {
                        auditNode.await()
                    } else {
                        0
                    }
                    windowAfterBranch = blueprint.currentWindowSize
                    return auditResult
                }

                suspend fun execute(): Int = cascadeWithContext { ctx ->
                    val blueprint = ctx.memoizeStream(key = 100, location = "Tier3False.kt:1") {
                        warmStream { emit ->
                            for (i in 0 until 500) emit(i)
                        }
                    }
                    val auditNode = ctx.node(
                        key = 101,
                        location = "Tier3False.kt:2",
                        onReserveTickets = { listOf(blueprint.registerConsumer()) }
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
                    handle(blueprint, auditNode)
                }
            }
            """.trimIndent(),
            fileName = "Tier3FalseSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.Tier3FalseSample")
        val auditCalls = AtomicInteger(0)
        val instance = clazz.getDeclaredConstructor(AtomicInteger::class.java).newInstance(auditCalls)
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
            executeMethod.invoke(instance, cont)
        }

        val peakWindow = clazz.getMethod("getPeakWindowDuringLoop").invoke(instance) as Int
        val afterBranch = clazz.getMethod("getWindowAfterBranch").invoke(instance) as Int

        assertEquals(0, out)
        assertEquals(0, auditCalls.get(), "auditNode must not run when triggered is false")
        assertEquals(500, peakWindow, "IR Tier-3 gate must pin all 500 items while pending")
        assertEquals(0, afterBranch, "IR synthesized else branch must flush window immediately to 0")
    }

    @Test
    fun `IR Tier-3 monotonic latch triggers early prefetch at item 10 mid-stream without manual boilerplate`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.StreamTicket
            import com.mindphunk.cascade.runtime.WarmStreamBlueprint
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import com.mindphunk.cascade.runtime.warmStream
            import kotlinx.coroutines.delay
            import java.util.concurrent.atomic.AtomicInteger

            class Tier3TrueSample(
                val auditStartTime: AtomicInteger,
                val clock: () -> Long
            ) {
                var finalWindowSize: Int = -1

                @Cascade
                suspend fun handle(
                    blueprint: WarmStreamBlueprint<Int>,
                    auditNode: LazyValue<Int>
                ): Int {
                    var triggered = false
                    blueprint.collect { item ->
                        if (item == 10) {
                            triggered = true
                        }
                    }
                    val auditResult = if (triggered) {
                        auditNode.await()
                    } else {
                        0
                    }
                    finalWindowSize = blueprint.currentWindowSize
                    return auditResult
                }

                suspend fun execute(): Int = cascadeWithContext { ctx ->
                    val blueprint = ctx.memoizeStream(key = 200, location = "Tier3True.kt:1") {
                        warmStream { emit ->
                            for (i in 0 until 200) {
                                delay(1)
                                emit(i)
                            }
                        }
                    }
                    val auditNode = ctx.node(
                        key = 201,
                        location = "Tier3True.kt:2",
                        onReserveTickets = { listOf(blueprint.registerConsumer()) }
                    ) { tickets ->
                        auditStartTime.compareAndSet(-1, clock().toInt())
                        delay(20)
                        @Suppress("UNCHECKED_CAST")
                        val c = (tickets[0] as StreamTicket<Int>).openCursor(ctx)
                        try {
                            c.collectToList().size
                        } finally {
                            c.close()
                        }
                    }
                    handle(blueprint, auditNode)
                }
            }
            """.trimIndent(),
            fileName = "Tier3TrueSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.Tier3TrueSample")
        val auditStartTime = AtomicInteger(-1)
        val startTime = currentTime
        val clock: () -> Long = { currentTime - startTime }
        val instance = clazz
            .getDeclaredConstructor(AtomicInteger::class.java, Function0::class.java)
            .newInstance(auditStartTime, clock)
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
            executeMethod.invoke(instance, cont)
        }

        val finalWindow = clazz.getMethod("getFinalWindowSize").invoke(instance) as Int

        assertEquals(200, out)
        assertEquals(11, auditStartTime.get(), "IR monotonic latch must trigger early prefetch at item #10 (T=11ms)")
        assertEquals(0, finalWindow, "Window must evict completely once auditNode catches up")
    }
}
