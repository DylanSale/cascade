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
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeMemoizeIrIntegrationTest {

    @Test
    fun `IR lowers @Cascade @Memoize function using intrinsic GraphContext`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.Memoize
            import com.mindphunk.cascade.runtime.cascade
            import java.util.concurrent.atomic.AtomicInteger

            class MemoizeSample(val counter: AtomicInteger) {
                @Cascade
                @Memoize
                suspend fun evaluateSafety(text: String, level: Int): String {
                    counter.incrementAndGet()
                    return "safe[${'$'}level]:${'$'}text"
                }

                suspend fun execute(): Triple<String, String, String> = cascade {
                    val a = evaluateSafety("hello", 2)
                    val b = evaluateSafety("hello", 2)
                    val c = evaluateSafety("world", 2)
                    Triple(a, b, c)
                }
            }
            """.trimIndent(),
            fileName = "MemoizeSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.MemoizeSample")
        val counter = AtomicInteger(0)
        val instance = clazz.getDeclaredConstructor(AtomicInteger::class.java).newInstance(counter)
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val (r1, r2, r3) = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Triple<String, String, String>> { cont ->
            executeMethod.invoke(instance, cont)
        }

        assertEquals("safe[2]:hello", r1)
        assertEquals("safe[2]:hello", r2)
        assertEquals("safe[2]:world", r3)
        assertEquals(2, counter.get(), "@Memoize IR lowering must cache identical (hello, 2) calls via intrinsic \$context")
    }
}
