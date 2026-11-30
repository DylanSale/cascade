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

import com.mindphunk.cascade.compiler.ir.CascadeIrVerifier
import com.mindphunk.cascade.compiler.ir.LeanProg
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.system.measureTimeMillis

class CascadeApplicativeEnforcementTest {

    private val leanBinary: String
        get() = System.getProperty("cascade.lean.binary") ?: "lean"

    private val leanProofDir: String
        get() = System.getProperty("cascade.lean.proof.dir")
            ?: File("../cascade-proof").canonicalPath

    @Test
    fun `Tier-1 local cascadeValue declarations inside @Cascade method auto-hoist in parallel and pass verifyIr`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue
                import kotlinx.coroutines.delay

                object LocalCascadeValueHoist {
                    @Cascade
                    suspend fun computeParallel(): Int {
                        val a = cascadeValue("a") {
                            delay(50)
                            15
                        }
                        val b = cascadeValue("b") {
                            delay(50)
                            27
                        }
                        return a.await() + b.await()
                    }

                    suspend fun run(): Int = cascade {
                        computeParallel()
                    }
                }
            """.trimIndent(),
            fileName = "LocalCascadeValueHoist.kt",
            verifyIr = true,
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Expected Tier-1 local cascadeValue to compile & pass verifyIr, got: ${result.errors}")

        val cls = result.loadClass("test.app.LocalCascadeValueHoist")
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
            assertTrue(elapsedMs < 90, "Local cascadeValue nodes inside @Cascade method must hoist in parallel, took ${elapsedMs}ms")
        }
    }

    @Test
    fun `Tier-2 input-parameterized conditional cascadeValue declaration compiles cleanly`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeValue

                object Tier2StaticDecl {
                    @Cascade
                    suspend fun load(includeExtra: Boolean): Int {
                        return if (includeExtra) {
                            val extra = cascadeValue("extra") { 99 }
                            extra.await()
                        } else {
                            0
                        }
                    }
                }
            """.trimIndent(),
            fileName = "Tier2StaticDecl.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Tier-2 input-parameterized cascadeValue must compile cleanly: ${result.errors}")
    }

    @Test
    fun `Monadic cascadeValue declared after await fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue
                import com.mindphunk.cascade.runtime.cascadeValue

                object MonadicPostAwait {
                    @Cascade
                    suspend fun bad(first: LazyValue<Int>): Int {
                        val v = first.await()
                        val second = cascadeValue("dyn") { v + 1 }
                        return second.await()
                    }
                }
            """.trimIndent(),
            fileName = "MonadicPostAwait.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Declaring cascadeValue after .await() must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("must be defined at the top of the function or have no dependencies on dynamic values") },
            "Expected MONADIC_NODE_DECLARATION_IN_CASCADE error, got: ${result.errors}",
        )
    }

    @Test
    fun `Monadic cascadeStream declared inside data-dependent branch fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue
                import com.mindphunk.cascade.runtime.cascadeStream
                import com.mindphunk.cascade.runtime.collectToList
                import com.mindphunk.cascade.runtime.warmStream

                object MonadicDataDependentBranch {
                    @Cascade
                    suspend fun bad(flagNode: LazyValue<Boolean>): List<Boolean> {
                        val flag = flagNode.await()
                        if (flag) {
                            val s = cascadeStream("dyn-s") { warmStream { emit -> emit(flag) } }
                            return s.collectToList()
                        }
                        return emptyList()
                    }
                }
            """.trimIndent(),
            fileName = "MonadicDataDependentBranch.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Declaring cascadeStream inside data-dependent branch must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("must be defined at the top of the function or have no dependencies on dynamic values") },
            "Expected MONADIC_NODE_DECLARATION_IN_CASCADE error, got: ${result.errors}",
        )
    }

    @Test
    fun `Monadic cascadeValue inside while loop fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeValue

                object MonadicWhileLoop {
                    @Cascade
                    suspend fun bad(limit: Int): Int {
                        var i = 0
                        var sum = 0
                        while (i < limit) {
                            val n = cascadeValue("loop") { i }
                            sum += n.await()
                            i++
                        }
                        return sum
                    }
                }
            """.trimIndent(),
            fileName = "MonadicWhileLoop.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Declaring cascadeValue inside while loop must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("must be defined at the top of the function or have no dependencies on dynamic values") },
            "Expected MONADIC_NODE_DECLARATION_IN_CASCADE error, got: ${result.errors}",
        )
    }

    @Test
    fun `Lean 4 verifyIr rejects silent fallback to monadic sequential execution and post-suspend node creation`() {
        val verifier = CascadeIrVerifier(leanBinary, leanProofDir)
        val prog = LeanProg.AwaitNode(0)

        // 1. Reject unhoisted / un-gated monadic fallback (`allDemandsAccounted = false`)
        val monadicFallbackCert = verifier.emitCertificate(
            fnName = "monadicFallback",
            numVars = 0,
            beforeProg = prog,
            phase1 = emptyList(),
            afterProg = prog,
            latchGuards = emptyList(),
            allDemandsAccounted = false,
        )
        val ex1 = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("monadicFallback", monadicFallbackCert)
        }
        assertTrue(ex1.message?.contains("Lean 4 verifyIr failed") == true)

        // 2. Reject dynamic node creation after suspension (`dynamicNodesAfterSuspend = [1]`)
        val dynamicDeclCert = verifier.emitCertificate(
            fnName = "dynamicNodeAfterSuspend",
            numVars = 0,
            beforeProg = prog,
            phase1 = emptyList(),
            afterProg = prog,
            latchGuards = emptyList(),
            dynamicNodesAfterSuspend = listOf(1),
            allDemandsAccounted = true,
        )
        val ex2 = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("dynamicNodeAfterSuspend", dynamicDeclCert)
        }
        assertTrue(ex2.message?.contains("Lean 4 verifyIr failed") == true)
    }

    @Test
    fun `Dynamic @Cascade call inside data-dependent Tier-3 branch fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue

                object DynamicTier3Call {
                    @Cascade
                    suspend fun childSubgraph(): Int = 42

                    @Cascade
                    suspend fun bad(flagNode: LazyValue<Boolean>): Int {
                        val flag = flagNode.await()
                        return if (flag) {
                            childSubgraph()
                        } else {
                            0
                        }
                    }
                }
            """.trimIndent(),
            fileName = "DynamicTier3Call.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Calling @Cascade function inside data-dependent Tier-3 branch must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("@Cascade functions cannot be called inside data-dependent branches or loops") },
            "Expected DYNAMIC_CASCADE_CALL_IN_TIER3 error, got: ${result.errors}",
        )
    }

    @Test
    fun `Dynamic @Cascade call inside while loop fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade

                object DynamicLoopCall {
                    @Cascade
                    suspend fun childSubgraph(): Int = 1

                    @Cascade
                    suspend fun bad(limit: Int): Int {
                        var i = 0
                        var sum = 0
                        while (i < limit) {
                            sum += childSubgraph()
                            i++
                        }
                        return sum
                    }
                }
            """.trimIndent(),
            fileName = "DynamicLoopCall.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Calling @Cascade function inside while loop must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("@Cascade functions cannot be called inside data-dependent branches or loops") },
            "Expected DYNAMIC_CASCADE_CALL_IN_TIER3 error, got: ${result.errors}",
        )
    }

    @Test
    fun `Static Tier-2 input-parameterized @Cascade call compiles cleanly`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade

                object StaticTier2Call {
                    @Cascade
                    suspend fun childSubgraph(): Int = 42

                    @Cascade
                    suspend fun good(includeChild: Boolean): Int {
                        return if (includeChild) {
                            childSubgraph()
                        } else {
                            0
                        }
                    }
                }
            """.trimIndent(),
            fileName = "StaticTier2Call.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Static Tier-2 @Cascade call must compile cleanly, got: ${result.errors}")
    }

    @Test
    fun `Lean 4 verifyIr rejects dynamic @Cascade calls in Tier-3`() {
        val verifier = CascadeIrVerifier(leanBinary, leanProofDir)
        val prog = LeanProg.AwaitNode(0)
        val cert = verifier.emitCertificate(
            fnName = "dynamicTier3CascadeCall",
            numVars = 0,
            beforeProg = prog,
            phase1 = emptyList(),
            afterProg = prog,
            latchGuards = emptyList(),
            dynamicCascadeCalls = listOf(0),
            allDemandsAccounted = true,
        )
        val ex = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("dynamicTier3CascadeCall", cert)
        }
        assertTrue(ex.message?.contains("Lean 4 verifyIr failed") == true)
    }

    @Test
    fun `Dynamic @Cascade call inside else branch of data-dependent Tier-3 if fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue

                object DynamicElseBranchCall {
                    @Cascade
                    suspend fun fallbackSubgraph(): Int = 99

                    @Cascade
                    suspend fun bad(flagNode: LazyValue<Boolean>): Int {
                        val flag = flagNode.await()
                        return if (flag) {
                            1
                        } else {
                            fallbackSubgraph()
                        }
                    }
                }
            """.trimIndent(),
            fileName = "DynamicElseBranchCall.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Dynamic @Cascade call in else branch of data-dependent if must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("@Cascade functions cannot be called inside data-dependent branches or loops") },
            "Expected DYNAMIC_CASCADE_CALL_IN_TIER3 error, got: ${result.errors}",
        )
    }

    @Test
    fun `Tier-2 conditional await inside direct cascade lambda hoists in parallel`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue
                import kotlinx.coroutines.delay

                object LambdaTier2Hoist {
                    suspend fun run(includeB: Boolean): Int = cascade {
                        val a = cascadeValue("a") {
                            delay(50)
                            10
                        }
                        val b = cascadeValue("b") {
                            delay(50)
                            32
                        }
                        val first = a.await()
                        val second = if (includeB) b.await() else 0
                        first + second
                    }
                }
            """.trimIndent(),
            fileName = "LambdaTier2Hoist.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Tier-2 inside direct cascade lambda failed: ${result.errors}")

        val cls = result.loadClass("test.app.LambdaTier2Hoist")
        val instance = cls.getField("INSTANCE").get(null)
        val runMethod = cls.getMethod("run", Boolean::class.javaPrimitiveType, kotlin.coroutines.Continuation::class.java)

        runBlocking {
            var sum = 0
            val elapsedMs = measureTimeMillis {
                sum = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
                    runMethod.invoke(instance, true, cont)
                }
            }
            assertEquals(42, sum)
            assertTrue(elapsedMs < 90, "Tier-2 b.await() inside cascade lambda should overlap with a.await(), took ${elapsedMs}ms")
        }
    }

    @Test
    fun `Data-independent cascadeValue declared after await hoists to Phase 1, runs in parallel, and passes verifyIr`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.LazyValue
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue
                import kotlinx.coroutines.delay

                object IndependentPostAwaitHoist {
                    @Cascade
                    suspend fun compute(first: LazyValue<Int>, offset: Int): Int {
                        val v = first.await()
                        // Declared syntactically AFTER first.await(), but only depends on immutable `offset`!
                        val second = cascadeValue("second") {
                            delay(50)
                            offset + 27
                        }
                        return v + second.await()
                    }

                    suspend fun run(): Int = cascade {
                        val first = cascadeValue("first") {
                            delay(50)
                            10
                        }
                        compute(first, 5)
                    }
                }
            """.trimIndent(),
            fileName = "IndependentPostAwaitHoist.kt",
            verifyIr = true,
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Data-independent post-await cascadeValue must hoist & pass verifyIr, got: ${result.errors}")

        val cls = result.loadClass("test.app.IndependentPostAwaitHoist")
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
            assertTrue(elapsedMs < 90, "Hoisted post-await cascadeValue (50ms) must overlap with first (50ms), took ${elapsedMs}ms")
        }
    }

    @Test
    fun `Data-independent post-await cascadeValue inside cascade and cascadeValue lambdas hoists in parallel`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue
                import kotlinx.coroutines.delay

                object NestedLambdaHoist {
                    suspend fun run(): Int = cascade {
                        val outer = cascadeValue("outer") {
                            val a = cascadeValue("inner-a") {
                                delay(50)
                                12
                            }
                            val v = a.await()
                            // Data-independent node declared after a.await() INSIDE cascadeValue lambda!
                            val b = cascadeValue("inner-b") {
                                delay(50)
                                30
                            }
                            v + b.await()
                        }
                        outer.await()
                    }
                }
            """.trimIndent(),
            fileName = "NestedLambdaHoist.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Expected nested cascadeValue lambda hoisting to compile, got: ${result.errors}")

        val cls = result.loadClass("test.app.NestedLambdaHoist")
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
            assertTrue(elapsedMs < 90, "inner-a & inner-b (50ms each) inside cascadeValue lambda must hoist in parallel, took ${elapsedMs}ms")
        }
    }

    @Test
    fun `Data-dependent cascadeValue inside cascadeValue and cascadeRandomAccessStream lambdas fails compilation`() {
        val badInValue = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue

                object BadInsideCascadeValue {
                    suspend fun bad(): Int = cascade {
                        val outer = cascadeValue("outer") {
                            val a = cascadeValue("a") { 10 }
                            val v = a.await()
                            val dyn = cascadeValue("dyn") { v + 1 }
                            dyn.await()
                        }
                        outer.await()
                    }
                }
            """.trimIndent(),
            fileName = "BadInsideCascadeValue.kt",
            optInInternalApi = false,
        )
        assertFalse(badInValue.isSuccess, "Data-dependent cascadeValue inside cascadeValue lambda must fail compilation")
        assertTrue(
            badInValue.errors.any {
                it.message.contains("must be defined at the top of the function or have no dependencies on dynamic values")
            },
            "Expected node dependency error, got: ${badInValue.errors}",
        )

        val badInStream = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.app

                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeRandomAccessStream
                import com.mindphunk.cascade.runtime.cascadeValue
                import com.mindphunk.cascade.runtime.collectToList

                object BadInsideCascadeStream {
                    suspend fun bad(): List<Int> = cascade {
                        val s = cascadeRandomAccessStream(size = 3, key = "s") { idx ->
                            val a = cascadeValue("a") { idx }
                            val v = a.await()
                            val dyn = cascadeValue("dyn") { v * 2 }
                            dyn.await()
                        }
                        s.collectToList()
                    }
                }
            """.trimIndent(),
            fileName = "BadInsideCascadeStream.kt",
            optInInternalApi = false,
        )
        assertFalse(badInStream.isSuccess, "Data-dependent cascadeValue inside cascadeRandomAccessStream lambda must fail compilation")
        assertTrue(
            badInStream.errors.any {
                it.message.contains("must be defined at the top of the function or have no dependencies on dynamic values")
            },
            "Expected node dependency error, got: ${badInStream.errors}",
        )
    }

    @Test
    fun `Direct recursive @Cascade function fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.rec

                import com.mindphunk.cascade.runtime.Cascade

                object DirectRec {
                    @Cascade
                    suspend fun fact(n: Int): Int {
                        if (n <= 1) return 1
                        return n * fact(n - 1)
                    }
                }
            """.trimIndent(),
            fileName = "DirectRec.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Direct recursive @Cascade call must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("Recursive or mutually recursive @Cascade calls are not allowed") },
            "Expected RECURSIVE_CASCADE_CALL error, got: ${result.errors}",
        )
    }

    @Test
    fun `Mutually recursive @Cascade functions in same file fail compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.rec

                import com.mindphunk.cascade.runtime.Cascade

                object MutualRec {
                    @Cascade
                    suspend fun a(n: Int): Int = if (n <= 0) 0 else b(n - 1)

                    @Cascade
                    suspend fun b(n: Int): Int = if (n <= 0) 1 else c(n - 1)

                    @Cascade
                    suspend fun c(n: Int): Int = if (n <= 0) 2 else a(n - 1)
                }
            """.trimIndent(),
            fileName = "MutualRec.kt",
            optInInternalApi = false,
        )
        assertFalse(result.isSuccess, "Mutually recursive @Cascade calls must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("Recursive or mutually recursive @Cascade calls are not allowed") },
            "Expected RECURSIVE_CASCADE_CALL error, got: ${result.errors}",
        )
    }

    @Test
    fun `Cross-file mutually recursive @Cascade functions fail compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.rec

                import com.mindphunk.cascade.runtime.Cascade

                object FileAlpha {
                    @Cascade
                    suspend fun alpha(n: Int): Int = if (n <= 0) 0 else FileBeta.beta(n - 1)
                }
            """.trimIndent(),
            fileName = "FileAlpha.kt",
            optInInternalApi = false,
            extraSources = mapOf(
                "FileBeta.kt" to """
                    package test.rec

                    import com.mindphunk.cascade.runtime.Cascade

                    object FileBeta {
                        @Cascade
                        suspend fun beta(n: Int): Int = if (n <= 0) 1 else FileAlpha.alpha(n - 1)
                    }
                """.trimIndent(),
            ),
        )
        assertFalse(result.isSuccess, "Cross-file mutually recursive @Cascade calls must fail compilation")
        assertTrue(
            result.errors.any { it.message.contains("Recursive or mutually recursive @Cascade calls are not allowed") },
            "Expected cross-file cycle error, got: ${result.errors}",
        )
    }

    @Test
    fun `Acyclic diamond @Cascade call graph compiles cleanly`() {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.rec

                import com.mindphunk.cascade.runtime.Cascade

                object AcyclicDiamond {
                    @Cascade
                    suspend fun sharedLeaf(): Int = 10

                    @Cascade
                    suspend fun left(): Int = sharedLeaf() + 1

                    @Cascade
                    suspend fun right(): Int = sharedLeaf() + 2

                    @Cascade
                    suspend fun root(): Int = left() + right()
                }
            """.trimIndent(),
            fileName = "AcyclicDiamond.kt",
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Acyclic diamond DAG must NOT be flagged as recursive: ${result.errors}")
    }

    @Test
    fun `Lean 4 verifyIr rejects cyclic @Cascade call graph`() {
        val verifier = CascadeIrVerifier(leanBinary, leanProofDir)
        val prog = LeanProg.AwaitNode(0)
        val cert = verifier.emitCertificate(
            fnName = "cyclicCallGraph",
            numVars = 0,
            beforeProg = prog,
            phase1 = emptyList(),
            afterProg = prog,
            latchGuards = emptyList(),
            acyclicCallGraph = false,
        )
        val ex = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("cyclicCallGraph", cert)
        }
        assertTrue(ex.message?.contains("Lean 4 verifyIr failed") == true)
    }
}
