package io.cascade.compiler

import io.cascade.runtime.GraphContext
import io.cascade.runtime.LazyValue
import io.cascade.runtime.cascade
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
    fun `IR hoists sequential LazyValue await calls in @Cascade function for parallel execution`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import io.cascade.runtime.Cascade
            import io.cascade.runtime.GraphContext
            import io.cascade.runtime.LazyValue
            import io.cascade.runtime.cascade

            class ParallelHoistSample {
                @Cascade
                suspend fun combineSequential(
                    context: GraphContext,
                    rpcA: LazyValue<String>,
                    rpcB: LazyValue<String>
                ): String {
                    val a = rpcA.await()
                    val b = rpcB.await()
                    return "${'$'}a+${'$'}b"
                }

                suspend fun run(
                    rpcA: LazyValue<String>,
                    rpcB: LazyValue<String>,
                    context: GraphContext
                ): String = cascade {
                    combineSequential(context, rpcA, rpcB)
                }
            }
            """.trimIndent(),
            fileName = "ParallelHoistSample.kt"
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.ParallelHoistSample")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val combineMethod = clazz.getMethod(
            "combineSequential",
            GraphContext::class.java,
            LazyValue::class.java,
            LazyValue::class.java,
            kotlin.coroutines.Continuation::class.java
        )

        val startTime = currentTime
        val combined = cascade { context ->
            val rpcA = context.node(key = 1, location = "IrTest.kt:1") {
                delay(100)
                "A"
            }
            val rpcB = context.node(key = 2, location = "IrTest.kt:2") {
                delay(100)
                "B"
            }
            context.sealBlueprints()

            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
                combineMethod.invoke(instance, context, rpcA, rpcB, cont)
            }
        }

        val elapsed = currentTime - startTime
        assertEquals("A+B", combined)
        assertEquals(
            100L,
            elapsed,
            "IR CascadeDemandHoister must hoist rpcA.prefetch(context) and rpcB.prefetch(context) so total virtual time is 100ms, not 200ms"
        )
    }

    @Test
    fun `IR hoists Tier-2 loop-invariant conditional prefetch above earlier delay`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import io.cascade.runtime.Cascade
            import io.cascade.runtime.GraphContext
            import io.cascade.runtime.LazyValue
            import kotlinx.coroutines.delay

            class Tier2HoistSample {
                @Cascade
                suspend fun handle(
                    context: GraphContext,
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
            }
            """.trimIndent(),
            fileName = "Tier2HoistSample.kt"
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.Tier2HoistSample")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val handleMethod = clazz.getMethod(
            "handle",
            GraphContext::class.java,
            Boolean::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            LazyValue::class.java,
            kotlin.coroutines.Continuation::class.java
        )

        // Case A: includeFooter = true -> footerNode (150ms) overlaps with primaryWorkMs (200ms) -> 200ms total
        val footerCallsTrue = AtomicInteger(0)
        val startTrue = currentTime
        val outTrue = cascade { context ->
            val footerNode = context.node(key = 10, location = "Tier2.kt:1") {
                footerCallsTrue.incrementAndGet()
                delay(150)
                "footer-ok"
            }
            context.sealBlueprints()
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
                handleMethod.invoke(instance, context, true, 200L, footerNode, cont)
            }
        }
        assertEquals("footer-ok", outTrue)
        assertEquals(1, footerCallsTrue.get())
        assertEquals(
            200L,
            currentTime - startTrue,
            "Tier-2 hoisted footerNode (150ms) should overlap with 200ms primary work"
        )

        // Case B: includeFooter = false -> footerNode is never prefetched or invoked
        val footerCallsFalse = AtomicInteger(0)
        val outFalse = cascade { context ->
            val footerNode = context.node(key = 11, location = "Tier2.kt:2") {
                footerCallsFalse.incrementAndGet()
                delay(150)
                "footer-ok"
            }
            context.sealBlueprints()
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
                handleMethod.invoke(instance, context, false, 200L, footerNode, cont)
            }
        }
        assertEquals("none", outFalse)
        assertEquals(0, footerCallsFalse.get(), "When includeFooter is false, footerNode must not run")
    }
}
