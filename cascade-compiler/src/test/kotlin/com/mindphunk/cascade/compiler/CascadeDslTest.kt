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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

class CascadeDslTest {

    @Test
    fun `implicit-context cascade DSL with cascadeValue hoists parallel @Cascade awaits with zero ctx boilerplate`() {
        val source = """
            package test.dsl

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeValue
            import com.mindphunk.cascade.runtime.cascadeRandomAccessStream
            import com.mindphunk.cascade.runtime.collectToList
            import kotlinx.coroutines.delay
            import java.util.concurrent.atomic.AtomicInteger

            class ComposeStyleSample(
                val nodeACalls: AtomicInteger,
                val nodeBCalls: AtomicInteger,
                val streamFetches: AtomicInteger
            ) {
                @Cascade
                suspend fun combine(a: LazyValue<Int>, b: LazyValue<Int>): Int {
                    val x = a.await()
                    val y = b.await()
                    return x + y
                }

                suspend fun runPipeline(): Pair<Int, List<Int>> = cascade {
                    val a = cascadeValue(key = "a") {
                        nodeACalls.incrementAndGet()
                        delay(40)
                        10
                    }
                    val b = cascadeValue(key = "b") {
                        nodeBCalls.incrementAndGet()
                        delay(40)
                        32
                    }
                    // Repeated cascadeValue with same key returns the same memoized LazyValue
                    val aAgain = cascadeValue(key = "a") {
                        nodeACalls.incrementAndGet()
                        999
                    }
                    val stream = cascadeRandomAccessStream(size = 1_000, key = "nums") { idx ->
                        streamFetches.incrementAndGet()
                        idx * 3
                    }
                    val sum = combine(a, b) + aAgain.await()
                    val tail = stream.skip(997).collectToList()
                    sum to tail
                }
            }
        """.trimIndent()

        // Pure user-facing API: optInInternalApi = false, zero GraphContext imports!
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = source,
            fileName = "ComposeStyleSample.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Expected compilation success, got: ${result.errors}")

        val cls = result.loadClass("test.dsl.ComposeStyleSample")
        val aCalls = AtomicInteger(0)
        val bCalls = AtomicInteger(0)
        val fetches = AtomicInteger(0)
        val instance = cls.getDeclaredConstructor(
            AtomicInteger::class.java,
            AtomicInteger::class.java,
            AtomicInteger::class.java,
        ).newInstance(aCalls, bCalls, fetches)
        val runMethod = cls.getMethod("runPipeline", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            lateinit var output: Pair<Int, List<Int>>
            val elapsedMs = measureTimeMillis {
                @Suppress("UNCHECKED_CAST")
                output = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Pair<Int, List<Int>>> { cont ->
                    runMethod.invoke(instance, cont)
                }
            }
            assertEquals(52, output.first) // (10 + 32) + 10 (memoized by key "a")
            assertEquals(listOf(997 * 3, 998 * 3, 999 * 3), output.second)
            assertEquals(1, aCalls.get(), "cascadeValue('a') must memoize within the implicit GraphContext")
            assertEquals(1, bCalls.get())
            assertEquals(3, fetches.get(), "cascadeRandomAccessStream.skip(997) must fetch only 3 items")
            assertTrue(elapsedMs < 75, "Tier-1 hoisted a & b (40ms each) should overlap, took ${elapsedMs}ms")
        }
    }

    @Test
    fun `calling cascadeValue or cascadeStream outside cascade context fails compilation`() {
        val source = """
            package test.dsl

            import com.mindphunk.cascade.runtime.cascadeValue
            import com.mindphunk.cascade.runtime.cascadeStream
            import com.mindphunk.cascade.runtime.warmStream

            suspend fun illegalOutsideCascade() {
                cascadeValue("x") { 1 }
                cascadeStream("s") { warmStream { emit -> emit(1) } }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(
            sourceCode = source,
            fileName = "IllegalRememberOutsideCascade.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Expected compilation failure when calling cascadeValue/cascadeStream outside cascade")
        assertTrue(
            result.errors.size >= 2,
            "Expected errors for both cascadeValue and cascadeStream outside @Cascade, got: ${result.errors}",
        )
    }
}
