package io.cascade.compiler

import io.cascade.runtime.GraphContext
import io.cascade.runtime.cascade
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeMemoizeIrIntegrationTest {

    @Test
    fun `IR lowers @Cascade @Memoize function to cache per unique argument permutation in GraphContext`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import io.cascade.runtime.Cascade
            import io.cascade.runtime.GraphContext
            import io.cascade.runtime.Memoize
            import java.util.concurrent.atomic.AtomicInteger

            class MemoizeSample(val counter: AtomicInteger) {
                @Cascade
                @Memoize
                suspend fun evaluateSafety(context: GraphContext, text: String, level: Int): String {
                    counter.incrementAndGet()
                    return "safe[${'$'}level]:${'$'}text"
                }
            }
            """.trimIndent(),
            fileName = "MemoizeSample.kt"
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.MemoizeSample")
        val counter = AtomicInteger(0)
        val instance = clazz.getDeclaredConstructor(AtomicInteger::class.java).newInstance(counter)
        val evalMethod = clazz.getMethod(
            "evaluateSafety",
            GraphContext::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            kotlin.coroutines.Continuation::class.java
        )

        val (r1, r2, r3) = cascade { context ->
            context.sealBlueprints()
            val a = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
                evalMethod.invoke(instance, context, "hello", 2, cont)
            }
            val b = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
                evalMethod.invoke(instance, context, "hello", 2, cont)
            }
            val c = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
                evalMethod.invoke(instance, context, "world", 2, cont)
            }
            Triple(a, b, c)
        }

        assertEquals("safe[2]:hello", r1)
        assertEquals("safe[2]:hello", r2)
        assertEquals("safe[2]:world", r3)
        assertEquals(2, counter.get(), "@Memoize IR lowering must cache identical (hello, 2) calls")
    }
}
