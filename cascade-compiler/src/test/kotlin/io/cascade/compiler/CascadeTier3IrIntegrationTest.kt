package io.cascade.compiler

import io.cascade.runtime.GraphContext
import io.cascade.runtime.LazyValue
import io.cascade.runtime.StreamTicket
import io.cascade.runtime.WarmStreamBlueprint
import io.cascade.runtime.cascade
import io.cascade.runtime.warmStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeTier3IrIntegrationTest {

    @Test
    fun `IR Tier-3 gate pins buffer while pending and flushes immediately on false resolution`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import io.cascade.runtime.Cascade
            import io.cascade.runtime.GraphContext
            import io.cascade.runtime.LazyValue
            import io.cascade.runtime.WarmStreamBlueprint

            class Tier3FalseSample {
                var peakWindowDuringLoop: Int = 0
                var windowAfterBranch: Int = -1

                @Cascade
                suspend fun handle(
                    context: GraphContext,
                    blueprint: WarmStreamBlueprint<Int>,
                    auditNode: LazyValue<Int>
                ): Int {
                    val primaryCursor = blueprint.openCursor(context)
                    context.sealBlueprints()
                    var triggered = false
                    try {
                        while (true) {
                            val res = primaryCursor.next()
                            if (res.isDone) break
                            if (res.value == -1) {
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
                    } finally {
                        primaryCursor.close()
                    }
                }
            }
            """.trimIndent(),
            fileName = "Tier3FalseSample.kt"
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.Tier3FalseSample")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val handleMethod = clazz.getMethod(
            "handle",
            GraphContext::class.java,
            WarmStreamBlueprint::class.java,
            LazyValue::class.java,
            kotlin.coroutines.Continuation::class.java
        )

        val auditCalls = AtomicInteger(0)
        val out = cascade { context ->
            val blueprint = context.memoizeStream(key = 100, location = "Tier3False.kt:1") {
                warmStream { emit ->
                    for (i in 0 until 500) emit(i)
                }
            }
            val auditNode = context.node(
                key = 101,
                location = "Tier3False.kt:2",
                onReserveTickets = { listOf(blueprint.registerConsumer()) }
            ) { tickets ->
                auditCalls.incrementAndGet()
                @Suppress("UNCHECKED_CAST")
                val c = (tickets[0] as StreamTicket<Int>).openCursor(context)
                try {
                    c.collectToList().size
                } finally {
                    c.close()
                }
            }

            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                handleMethod.invoke(instance, context, blueprint, auditNode, cont)
            }
        }

        val peakWindow = clazz.getMethod("getPeakWindowDuringLoop").invoke(instance) as Int
        val afterBranch = clazz.getMethod("getWindowAfterBranch").invoke(instance) as Int

        assertEquals(0, out)
        assertEquals(0, auditCalls.get(), "auditNode must not run when triggered is false")
        assertEquals(500, peakWindow, "IR Tier-3 gate must pin all 500 items while pending")
        assertEquals(0, afterBranch, "IR synthesized else branch must flush window immediately to 0")
    }

    @Test
    fun `IR Tier-3 monotonic latch triggers early prefetch at item 10 mid-stream`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import io.cascade.runtime.Cascade
            import io.cascade.runtime.GraphContext
            import io.cascade.runtime.LazyValue
            import io.cascade.runtime.WarmStreamBlueprint

            class Tier3TrueSample {
                var finalWindowSize: Int = -1

                @Cascade
                suspend fun handle(
                    context: GraphContext,
                    blueprint: WarmStreamBlueprint<Int>,
                    auditNode: LazyValue<Int>
                ): Int {
                    val primaryCursor = blueprint.openCursor(context)
                    context.sealBlueprints()
                    var triggered = false
                    try {
                        while (true) {
                            val res = primaryCursor.next()
                            if (res.isDone) break
                            if (res.value == 10) {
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
                    } finally {
                        primaryCursor.close()
                    }
                }
            }
            """.trimIndent(),
            fileName = "Tier3TrueSample.kt"
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.Tier3TrueSample")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val handleMethod = clazz.getMethod(
            "handle",
            GraphContext::class.java,
            WarmStreamBlueprint::class.java,
            LazyValue::class.java,
            kotlin.coroutines.Continuation::class.java
        )

        val auditStartTime = AtomicInteger(-1)
        val startTime = currentTime

        val out = cascade { context ->
            val blueprint = context.memoizeStream(key = 200, location = "Tier3True.kt:1") {
                warmStream { emit ->
                    for (i in 0 until 200) {
                        delay(1)
                        emit(i)
                    }
                }
            }
            val auditNode = context.node(
                key = 201,
                location = "Tier3True.kt:2",
                onReserveTickets = { listOf(blueprint.registerConsumer()) }
            ) { tickets ->
                auditStartTime.compareAndSet(-1, (currentTime - startTime).toInt())
                delay(20)
                @Suppress("UNCHECKED_CAST")
                val c = (tickets[0] as StreamTicket<Int>).openCursor(context)
                try {
                    c.collectToList().size
                } finally {
                    c.close()
                }
            }

            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                handleMethod.invoke(instance, context, blueprint, auditNode, cont)
            }
        }

        val finalWindow = clazz.getMethod("getFinalWindowSize").invoke(instance) as Int

        assertEquals(200, out)
        assertEquals(11, auditStartTime.get(), "IR monotonic latch must trigger early prefetch at item #10 (T=11ms)")
        assertEquals(0, finalWindow, "Window must evict completely once auditNode catches up")
    }
}
