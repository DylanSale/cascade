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
import kotlin.system.measureTimeMillis

class CascadeCompilerReviewFixesTest {

    @Test
    fun `A2 - cross-module @Cascade function call compiles and executes cleanly`() {
        // Module A: defines a @Cascade library function
        val modA = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.moda

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue

                object LibModuleA {
                    @Cascade
                    suspend fun addNodes(a: LazyValue<Int>, b: LazyValue<Int>): Int {
                        return a.await() + b.await()
                    }
                }
            """.trimIndent(),
            fileName = "LibModuleA.kt",
            optInInternalApi = false,
        )
        assertTrue(modA.isSuccess, "Module A failed: ${modA.errors}")

        // Module B: compiled separately against Module A's output dir
        val modB = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.modb

                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue
                import test.moda.LibModuleA

                object AppModuleB {
                    suspend fun run(): Int = cascade {
                        val x = cascadeValue("x") { 17 }
                        val y = cascadeValue("y") { 25 }
                        LibModuleA.addNodes(x, y)
                    }
                }
            """.trimIndent(),
            fileName = "AppModuleB.kt",
            optInInternalApi = false,
            extraClasspath = listOf(modA.outputDir.absolutePath),
        )
        assertTrue(modB.isSuccess, "Module B failed: ${modB.errors}")

        val cls = modB.loadClass("test.modb.AppModuleB", extraClasspath = listOf(modA.outputDir.absolutePath))
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("run", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            val res = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                runMethod.invoke(instance, cont)
            }
            assertEquals(42, res)
        }
    }

    @Test
    fun `A5 - direct LazyValue awaits inside cascade lambda hoist in parallel`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.hoistlambda

                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue
                import kotlinx.coroutines.delay

                object DirectLambdaHoist {
                    suspend fun run(): Int = cascade {
                        val a = cascadeValue("a") {
                            delay(50)
                            10
                        }
                        val b = cascadeValue("b") {
                            delay(50)
                            32
                        }
                        a.await() + b.await()
                    }
                }
            """.trimIndent(),
            fileName = "DirectLambdaHoist.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val cls = result.loadClass("test.hoistlambda.DirectLambdaHoist")
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("run", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            var sum = 0
            val elapsedMs = measureTimeMillis {
                sum = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                    runMethod.invoke(instance, cont)
                }
            }
            assertEquals(42, sum)
            assertTrue(elapsedMs < 90, "Two 50ms awaits directly inside cascade { ... } should overlap, took ${elapsedMs}ms")
        }
    }

    @Test
    fun `A6 - two unnamed @BatchGroup functions do not collide on empty groupName`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.batchnames

                import com.mindphunk.cascade.runtime.BatchGroup
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade

                object TwoUnnamedBatches {
                    @Cascade
                    @BatchGroup(windowMs = 2)
                    suspend fun fetchInts(ids: List<Int>): Map<Int, Int> =
                        ids.associateWith { it * 10 }

                    @Cascade
                    @BatchGroup(windowMs = 2)
                    suspend fun fetchStrings(ids: List<String>): Map<String, String> =
                        ids.associateWith { it.uppercase() }

                    suspend fun run(): Pair<Int, String> = cascade {
                        val a = fetchInts(listOf(3)).getValue(3)
                        val b = fetchStrings(listOf("hi")).getValue("hi")
                        a to b
                    }
                }
            """.trimIndent(),
            fileName = "TwoUnnamedBatches.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val cls = result.loadClass("test.batchnames.TwoUnnamedBatches")
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("run", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            @Suppress("UNCHECKED_CAST")
            val res = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Pair<Int, String>> { cont ->
                runMethod.invoke(instance, cont)
            }
            assertEquals(30 to "HI", res)
        }
    }

    @Test
    fun `A7 - safety checker runs inside cascade lambda and allows rethrowing CancellationException`() {
        val badLambda = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.safety

                import com.mindphunk.cascade.runtime.cascade
                import kotlinx.coroutines.withTimeout

                suspend fun bad(): Int = cascade {
                    withTimeout(100) { 1 }
                }
            """.trimIndent(),
            fileName = "BadLambdaSafety.kt",
            optInInternalApi = false,
        )
        assertFalse(badLambda.isSuccess, "withTimeout inside cascade { ... } lambda must fail compilation")

        val goodRethrow = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.safety

                import com.mindphunk.cascade.runtime.Cascade
                import kotlinx.coroutines.CancellationException

                @Cascade
                suspend fun safeCatch(): Int {
                    return try {
                        42
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        -1
                    }
                }
            """.trimIndent(),
            fileName = "GoodRethrowCatch.kt",
            optInInternalApi = false,
        )
        assertTrue(goodRethrow.isSuccess, "Catching Exception while rethrowing CancellationException should compile: ${goodRethrow.errors}")
    }

    @Test
    fun `E3 - FIR rejects non-suspend @Cascade and malformed @BatchGroup signatures`() {
        val nonSuspend = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.sig

                import com.mindphunk.cascade.runtime.Cascade

                @Cascade
                fun notSuspend(): Int = 1
            """.trimIndent(),
            fileName = "NonSuspendCascade.kt",
            optInInternalApi = false,
        )
        assertFalse(nonSuspend.isSuccess, "Non-suspend @Cascade must be rejected by FIR")
        assertTrue(nonSuspend.errors.any { it.message.contains("suspend") })

        val badBatch = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.sig

                import com.mindphunk.cascade.runtime.BatchGroup
                import com.mindphunk.cascade.runtime.Cascade

                @Cascade
                @BatchGroup
                suspend fun wrongShape(id: Int): String = id.toString()
            """.trimIndent(),
            fileName = "BadBatchShape.kt",
            optInInternalApi = false,
        )
        assertFalse(badBatch.isSuccess, "Malformed @BatchGroup signature must be rejected by FIR")
        assertTrue(badBatch.errors.any { it.message.contains("BatchGroup") })
    }

    @Test
    fun `Custom @Cascade higher-order helper and polymorphic interface override compile and execute`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.poly

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue

                interface UserRepo {
                    @Cascade
                    suspend fun loadScore(node: LazyValue<Int>): Int
                }

                class DefaultUserRepo : UserRepo {
                    @Cascade
                    override suspend fun loadScore(node: LazyValue<Int>): Int = node.await() * 2
                }

                object PolyAndHelperApp {
                    suspend fun <T> withAudit(block: @Cascade suspend () -> T): T = block()

                    suspend fun run(): Int = cascade {
                        withAudit {
                            val repo: UserRepo = DefaultUserRepo()
                            val n = cascadeValue("score") { 21 }
                            repo.loadScore(n)
                        }
                    }
                }
            """.trimIndent(),
            fileName = "PolyAndHelperApp.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Polymorphic @Cascade + custom helper failed: ${result.errors}")

        val cls = result.loadClass("test.poly.PolyAndHelperApp")
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("run", kotlin.coroutines.Continuation::class.java)

        runBlocking {
            val res = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                runMethod.invoke(instance, cont)
            }
            assertEquals(42, res)
        }
    }
}
