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

class CascadeKotlinFeaturesTest {

    @Test
    fun `for-loop calling @Cascade function or cascadeValue fails compilation`() {
        val forLoopCascade = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade

                object ForLoopCascade {
                    @Cascade
                    suspend fun step(i: Int): Int = i * 2

                    @Cascade
                    suspend fun bad(n: Int): Int {
                        var sum = 0
                        for (i in 0 until n) {
                            sum += step(i)
                        }
                        return sum
                    }
                }
            """.trimIndent(),
            fileName = "ForLoopCascade.kt",
            optInInternalApi = false,
        )
        assertFalse(forLoopCascade.isSuccess, "for-loop calling @Cascade function must fail compilation")
        assertTrue(
            forLoopCascade.errors.any {
                it.message.contains("@Cascade functions cannot be called inside data-dependent branches or loops")
            },
            "Expected loop error, got: ${forLoopCascade.errors}",
        )

        val doWhileCascade = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade

                object DoWhileCascade {
                    @Cascade
                    suspend fun step(): Int = 1

                    @Cascade
                    suspend fun bad(limit: Int): Int {
                        var i = 0
                        var sum = 0
                        do {
                            sum += step()
                            i++
                        } while (i < limit)
                        return sum
                    }
                }
            """.trimIndent(),
            fileName = "DoWhileCascade.kt",
            optInInternalApi = false,
        )
        assertFalse(doWhileCascade.isSuccess, "do-while loop calling @Cascade function must fail compilation")
    }

    @Test
    fun `Generic, extension, and operator invoke @Cascade functions compile and execute cleanly`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue

                class Multiplier(private val factor: Int) {
                    @Cascade
                    suspend operator fun invoke(node: LazyValue<Int>): Int = node.await() * factor
                }

                @Cascade
                suspend fun <T> T.pairWith(other: LazyValue<T>): Pair<T, T> = this to other.await()

                object GenericExtOpApp {
                    suspend fun run(): Pair<Int, Int> = cascade {
                        val a = cascadeValue("a") { 7 }
                        val b = cascadeValue("b") { 21 }
                        val mult = Multiplier(3)
                        val scaled = mult(a)
                        scaled.pairWith(b)
                    }
                }
            """.trimIndent(),
            fileName = "GenericExtOpApp.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Generic/extension/operator @Cascade failed: ${result.errors}")

        val cls = result.loadClass("test.features.GenericExtOpApp")
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("run", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            @Suppress("UNCHECKED_CAST")
            val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Pair<Int, Int>> { cont ->
                runMethod.invoke(instance, cont)
            }
            assertEquals(21 to 21, out)
        }
    }

    @Test
    fun `Sealed class when - Tier-2 input subject allowed, Tier-3 data-dependent subject rejected`() {
        val tier2Sealed = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade

                sealed interface Mode {
                    data object Fast : Mode
                    data class Custom(val delta: Int) : Mode
                }

                object SealedTier2App {
                    @Cascade
                    suspend fun fastPath(): Int = 10

                    @Cascade
                    suspend fun customPath(d: Int): Int = 10 + d

                    @Cascade
                    suspend fun dispatch(mode: Mode): Int = when (mode) {
                        Mode.Fast -> fastPath()
                        is Mode.Custom -> customPath(mode.delta)
                    }

                    suspend fun run(): Int = cascade { dispatch(Mode.Custom(32)) }
                }
            """.trimIndent(),
            fileName = "SealedTier2App.kt",
            optInInternalApi = false,
        )
        assertTrue(tier2Sealed.isSuccess, "Tier-2 sealed when failed: ${tier2Sealed.errors}")

        val cls = tier2Sealed.loadClass("test.features.SealedTier2App")
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("run", kotlin.coroutines.Continuation::class.java)
        runBlocking {
            val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                runMethod.invoke(instance, cont)
            }
            assertEquals(42, out)
        }

        val tier3Sealed = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue

                sealed interface Mode2 {
                    data object A : Mode2
                    data object B : Mode2
                }

                object SealedTier3Bad {
                    @Cascade
                    suspend fun pathA(): Int = 1

                    @Cascade
                    suspend fun pathB(): Int = 2

                    @Cascade
                    suspend fun bad(modeNode: LazyValue<Mode2>): Int = when (modeNode.await()) {
                        Mode2.A -> pathA()
                        Mode2.B -> pathB()
                    }
                }
            """.trimIndent(),
            fileName = "SealedTier3Bad.kt",
            optInInternalApi = false,
        )
        assertFalse(tier3Sealed.isSuccess, "Data-dependent sealed when calling @Cascade must fail compilation")
        assertTrue(
            tier3Sealed.errors.any {
                it.message.contains("@Cascade functions cannot be called inside data-dependent branches or loops")
            },
            "Expected Tier-3 dynamic call error, got: ${tier3Sealed.errors}",
        )
    }

    @Test
    fun `Inline scope functions let and run preserve Cascade context and execute cleanly`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue

                object InlineScopeApp {
                    @Cascade
                    suspend fun doubleNode(n: LazyValue<Int>): Int = n.await() * 2

                    @Cascade
                    suspend fun compute(n: LazyValue<Int>): Int {
                        return n.let { node ->
                            run {
                                doubleNode(node)
                            }
                        }
                    }

                    suspend fun runApp(): Int = cascade {
                        val n = cascadeValue("n") { 21 }
                        compute(n)
                    }
                }
            """.trimIndent(),
            fileName = "InlineScopeApp.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Inline scope functions (let/run) failed: ${result.errors}")

        val cls = result.loadClass("test.features.InlineScopeApp")
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("runApp", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                runMethod.invoke(instance, cont)
            }
            assertEquals(42, out)
        }
    }

    @Test
    fun `Named arguments, companion object, and inner class @Cascade calls compile and execute`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue

                class OuterService(private val base: Int) {
                    companion object {
                        @Cascade
                        suspend fun combine(left: Int, right: LazyValue<Int>): Int = left + right.await()
                    }

                    inner class InnerWorker {
                        @Cascade
                        suspend fun work(node: LazyValue<Int>): Int =
                            combine(right = node, left = base)
                    }

                    suspend fun run(): Int = cascade {
                        val n = cascadeValue("n") { 30 }
                        InnerWorker().work(n)
                    }
                }
            """.trimIndent(),
            fileName = "CompanionAndInnerApp.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Named args + companion + inner class @Cascade failed: ${result.errors}")

        val cls = result.loadClass("test.features.OuterService")
        val instance = cls.getDeclaredConstructor(Int::class.javaPrimitiveType).newInstance(12)
        val runMethod = cls.getMethod("run", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                runMethod.invoke(instance, cont)
            }
            assertEquals(42, out)
        }
    }

    @Test
    fun `Default parameter values on @Cascade functions compile and execute when omitted`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue

                object DefaultParamsApp {
                    @Cascade
                    suspend fun addWithDefault(node: LazyValue<Int>, bonus: Int = 10): Int =
                        node.await() + bonus

                    suspend fun run(): Pair<Int, Int> = cascade {
                        val n = cascadeValue("n") { 32 }
                        val withDefault = addWithDefault(n)
                        val withExplicit = addWithDefault(n, 5)
                        withDefault to withExplicit
                    }
                }
            """.trimIndent(),
            fileName = "DefaultParamsApp.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Default parameter values on @Cascade failed: ${result.errors}")

        val cls = result.loadClass("test.features.DefaultParamsApp")
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("run", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            @Suppress("UNCHECKED_CAST")
            val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Pair<Int, Int>> { cont ->
                runMethod.invoke(instance, cont)
            }
            assertEquals(42 to 37, out)
        }
    }

    @Test
    fun `Calling @Cascade inside non-Cascade lambda or property getter fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade

                object EscapedLambdaBad {
                    @Cascade
                    suspend fun secret(): Int = 1

                    fun storeLambda(): suspend () -> Int = {
                        secret()
                    }
                }
            """.trimIndent(),
            fileName = "EscapedLambdaBad.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Calling @Cascade inside a plain suspend lambda outside cascade must fail")
        assertTrue(
            result.errors.any { it.message.contains("@Cascade functions can only be invoked") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT error, got: ${result.errors}",
        )
    }

    @Test
    fun `Local @Cascade recursive function fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade

                object LocalRecBad {
                    @Cascade
                    suspend fun outer(n: Int): Int {
                        @Cascade
                        suspend fun loop(k: Int): Int = if (k <= 0) 0 else loop(k - 1)
                        return loop(n)
                    }
                }
            """.trimIndent(),
            fileName = "LocalRecBad.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Local recursive @Cascade function must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("Recursive or mutually recursive @Cascade calls are not allowed") },
            "Expected RECURSIVE_CASCADE_CALL error, got: ${result.errors}",
        )
    }

    @Test
    fun `Callable reference to @Cascade function fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.features

                import com.mindphunk.cascade.runtime.Cascade

                object CallableRefBad {
                    @Cascade
                    suspend fun helper(): Int = 1

                    fun leakRef(): Any = ::helper
                }
            """.trimIndent(),
            fileName = "CallableRefBad.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Callable reference ::helper to @Cascade function must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("Callable references (::fn) to @Cascade functions are not supported") },
            "Expected CASCADE_CALLABLE_REFERENCE_UNSUPPORTED error, got: ${result.errors}",
        )
    }
}
