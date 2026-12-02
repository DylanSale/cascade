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
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CascadeCompilerSoundnessTest {

    private suspend fun invokeSuspendMethod(
        instance: Any,
        methodName: String,
        vararg args: Pair<Class<*>, Any?>,
    ): Any? {
        val paramTypes = args.map { it.first }.toTypedArray() + Continuation::class.java
        val method = instance.javaClass.getMethod(methodName, *paramTypes)
        return suspendCoroutine { cont ->
            val rawCont = object : Continuation<Any?> {
                override val context: CoroutineContext = cont.context
                override fun resumeWith(result: Result<Any?>) {
                    result.fold(
                        onSuccess = { cont.resume(it) },
                        onFailure = { cont.resumeWithException(it) },
                    )
                }
            }
            val invokeArgs = args.map { it.second }.toTypedArray() + rawCont
            val res = method.invoke(instance, *invokeArgs)
            if (res !== COROUTINE_SUSPENDED) {
                cont.resume(res)
            }
        }
    }

    @Test
    fun `FIR rejects calling @Cascade inside non-inline lambda or non-@Cascade sibling lambda param`() {
        val nonInlineLeak = CascadeCompilerTestHarness.compile(
            fileName = "NonInlineLeak.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class NonInlineLeak {
                    private fun leaf(): Int = cascadeLeaf { 1 }
                    private fun runLater(f: () -> Int): Int = f()

                    @Cascade
                    fun bad(): Int = runLater { leaf() }
                }
            """.trimIndent(),
        )
        assertFalse(nonInlineLeak.isSuccess, "Calling @Cascade inside non-inline lambda must be rejected by FIR")
        assertTrue(
            nonInlineLeak.errors.any { it.message.contains("can only be invoked from another @Cascade") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT, got: ${nonInlineLeak.errors}",
        )

        val siblingParamLeak = CascadeCompilerTestHarness.compile(
            fileName = "SiblingParamLeak.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class SiblingParamLeak {
                    @Cascade
                    fun leaf(): Int = cascadeLeaf { 1 }

                    fun helper(a: @Cascade () -> Int, b: () -> Int): Int = b()

                    fun bad(): Int = helper(a = { 1 }, b = { leaf() })
                }
            """.trimIndent(),
        )
        assertFalse(siblingParamLeak.isSuccess, "Calling @Cascade inside non-@Cascade sibling lambda param must fail FIR")
        assertTrue(
            siblingParamLeak.errors.any { it.message.contains("can only be invoked from another @Cascade") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT, got: ${siblingParamLeak.errors}",
        )
    }

    @Test
    fun `FIR rejects swallowed CancellationException, dead-branch rethrow, and typealiased Exception catch`() {
        val emptyCancelCatch = CascadeCompilerTestHarness.compile(
            fileName = "EmptyCancelCatch.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import kotlinx.coroutines.CancellationException

                class EmptyCancelCatch {
                    @Cascade
                    fun bad(): String = cascadeLeaf {
                        try {
                            "ok"
                        } catch (e: CancellationException) {
                            "swallowed"
                        } catch (e: Exception) {
                            "fallback"
                        }
                    }
                }
            """.trimIndent(),
        )
        assertFalse(emptyCancelCatch.isSuccess, "Swallowing CancellationException in explicit catch must fail FIR")
        assertTrue(
            emptyCancelCatch.errors.any { it.message.contains("CancellationException") },
            "Expected CANCELLATION_SWALLOWED_IN_CASCADE, got: ${emptyCancelCatch.errors}",
        )

        val typeAliasCatch = CascadeCompilerTestHarness.compile(
            fileName = "TypeAliasCatch.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                typealias MyBroadEx = Exception

                class TypeAliasCatch {
                    @Cascade
                    fun bad(): String = cascadeLeaf {
                        try {
                            "ok"
                        } catch (e: MyBroadEx) {
                            "swallowed"
                        }
                    }
                }
            """.trimIndent(),
        )
        assertFalse(typeAliasCatch.isSuccess, "Catching typealiased Exception without rethrow must fail FIR")
        assertTrue(
            typeAliasCatch.errors.any { it.message.contains("CancellationException") },
            "Expected CANCELLATION_SWALLOWED_IN_CASCADE, got: ${typeAliasCatch.errors}",
        )

        val validRethrow = CascadeCompilerTestHarness.compile(
            fileName = "ValidCancelRethrow.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import kotlinx.coroutines.CancellationException

                class ValidCancelRethrow {
                    @Cascade
                    fun good1(): String = cascadeLeaf {
                        try {
                            "ok"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            "fallback"
                        }
                    }

                    @Cascade
                    fun good2(): String = cascadeLeaf {
                        try {
                            "ok"
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            "fallback"
                        }
                    }
                }
            """.trimIndent(),
        )
        assertTrue(validRethrow.isSuccess, "Valid CancellationException rethrows must pass FIR, errors: ${validRethrow.errors}")
    }

    @Test
    fun `FIR rejects transitive override callable ref, @Cascade override of non-@Cascade super, vararg, inline, and Flow toList`() {
        val transitiveRef = CascadeCompilerTestHarness.compile(
            fileName = "TransitiveRef.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade

                interface Api {
                    @Cascade
                    fun compute(x: Int): Int
                }

                class Impl : Api {
                    override fun compute(x: Int): Int = x + 1
                    fun ref() = ::compute
                }
            """.trimIndent(),
        )
        assertFalse(transitiveRef.isSuccess, "Callable ref to transitive @Cascade override must fail FIR")
        assertTrue(transitiveRef.errors.any { it.message.contains("Callable references") })

        val overrideMismatch = CascadeCompilerTestHarness.compile(
            fileName = "OverrideMismatch.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade

                interface PlainApi {
                    fun compute(x: Int): Int
                }

                class BadCascadeImpl : PlainApi {
                    @Cascade
                    override fun compute(x: Int): Int = x + 1
                }
            """.trimIndent(),
        )
        assertFalse(overrideMismatch.isSuccess, "@Cascade override of non-@Cascade super method must fail FIR")

        val varargBad = CascadeCompilerTestHarness.compile(
            fileName = "VarargBad.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade

                class VarargBad {
                    @Cascade
                    fun sum(vararg xs: Int): Int = xs.sum()
                }
            """.trimIndent(),
        )
        assertFalse(varargBad.isSuccess, "vararg parameter on @Cascade function must fail FIR")

        val inlineBad = CascadeCompilerTestHarness.compile(
            fileName = "InlineBad.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade

                class InlineBad {
                    @Cascade
                    inline fun badInline(x: Int): Int = x + 1
                }
            """.trimIndent(),
        )
        assertFalse(inlineBad.isSuccess, "inline @Cascade function must fail FIR")

        val blockingToList = CascadeCompilerTestHarness.compile(
            fileName = "BlockingToList.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import kotlinx.coroutines.flow.flowOf
                import kotlinx.coroutines.flow.toList

                class BlockingToList {
                    @Cascade
                    fun bad(): List<Int> = cascadeLeaf {
                        flowOf(1, 2, 3).toList()
                    }
                }
            """.trimIndent(),
        )
        assertFalse(blockingToList.isSuccess, "Flow.toList() inside cascadeLeaf must fail FIR")
        assertTrue(blockingToList.errors.any { it.message.contains("collectToList()") })

        val varInLeaf = CascadeCompilerTestHarness.compile(
            fileName = "VarInLeaf.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class VarInLeaf {
                    @Cascade
                    fun ok(): Int = cascadeLeaf {
                        var sum = 0
                        for (i in 1..3) sum += i
                        sum
                    }
                }
            """.trimIndent(),
        )
        assertTrue(varInLeaf.isSuccess, "Mutable var inside cascadeLeaf must be allowed, errors: ${varInLeaf.errors}")
    }

    @Test
    fun `Unit-returning @Cascade function without explicit return compiles and runs cleanly`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "UnitCascadeService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.CopyOnWriteArrayList

                class UnitCascadeService(val log: CopyOnWriteArrayList<Int>) {
                    private fun loadVal(): Int = cascadeLeaf { 42 }

                    @Cascade
                    fun record() {
                        val v = loadVal()
                        log.add(v)
                    }

                    suspend fun execute() = cascade { record() }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected Unit @Cascade without return to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.UnitCascadeService")
        val log = CopyOnWriteArrayList<Int>()
        val instance = cls.getDeclaredConstructor(CopyOnWriteArrayList::class.java).newInstance(log)
        invokeSuspendMethod(instance, "execute")
        assertEquals(listOf(42), log.toList())
    }

    @Test
    fun `Local nested @Cascade leaf function inside another @Cascade function compiles and runs`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "LocalNestedCascade.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class LocalNestedCascade {
                    @Cascade
                    fun compute(seed: Int): Int {
                        fun localLeaf(x: Int): Int = cascadeLeaf { x * 3 }
                        return localLeaf(seed) + 1
                    }

                    suspend fun execute(seed: Int): Int = cascade { compute(seed) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected local nested cascadeLeaf to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.LocalNestedCascade")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(13, invokeSuspendMethod(instance, "execute", Int::class.java to 4))
    }

    @Test
    fun `Non-inline lambda and SAM Comparator capturing lazyVars compile and run without suspend VerifyError`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "NonInlineCaptureService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class NonInlineCaptureService {
                    private fun loadOffset(): Int = cascadeLeaf { 10 }

                    private fun applyNonInline(xs: List<Int>, fn: (Int) -> Int): List<Int> = xs.map(fn)

                    @Cascade
                    fun run(xs: List<Int>): List<Int> {
                        val offset = loadOffset()
                        val shifted = applyNonInline(xs) { x -> x + offset }
                        return shifted.sortedWith(Comparator { a, b -> (a - offset).compareTo(b - offset) })
                    }

                    suspend fun execute(): List<Int> = cascade { run(listOf(3, 1, 2)) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected non-inline lambda capturing lazyVar to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.NonInlineCaptureService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(listOf(11, 12, 13), invokeSuspendMethod(instance, "execute"))
    }

    @Test
    fun `try-catch inside pure @Cascade catches domain exception directly and supports fallthrough after try`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "DomainTryCatchService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class DomainTryCatchService {
                    private fun loadPrimary(fail: Boolean): String = cascadeLeaf {
                        if (fail) throw IllegalArgumentException("bad-arg")
                        "primary"
                    }

                    private fun loadFallback(): String = cascadeLeaf { "fallback" }

                    @Cascade
                    fun catchDomainDirect(fail: Boolean): String {
                        return try {
                            loadPrimary(fail)
                        } catch (e: IllegalArgumentException) {
                            "${'$'}{loadFallback()}:${'$'}{e.message}"
                        }
                    }

                    @Cascade
                    fun tryFallthrough(fail: Boolean): String {
                        try {
                            val check = loadPrimary(fail)
                            if (check.isEmpty()) return "empty"
                        } catch (e: IllegalArgumentException) {
                            return "caught-fallthrough"
                        }
                        return "after-try"
                    }

                    suspend fun runDirect(fail: Boolean): String = cascade { catchDomainDirect(fail) }
                    suspend fun runFallthrough(fail: Boolean): String = cascade { tryFallthrough(fail) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected domain try-catch to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.DomainTryCatchService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("primary", invokeSuspendMethod(instance, "runDirect", Boolean::class.java to false))
        assertEquals("fallback:bad-arg", invokeSuspendMethod(instance, "runDirect", Boolean::class.java to true))
        assertEquals("after-try", invokeSuspendMethod(instance, "runFallthrough", Boolean::class.java to false))
        assertEquals("caught-fallthrough", invokeSuspendMethod(instance, "runFallthrough", Boolean::class.java to true))
    }

    @Test
    fun `if-else with non-returning branch and nested early return executes trailing statements cleanly`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "NestedEarlyReturnService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.CopyOnWriteArrayList

                class NestedEarlyReturnService(val log: CopyOnWriteArrayList<String>) {
                    private fun loadFlag(v: Boolean): Boolean = cascadeLeaf { v }
                    private fun loadTail(): String = cascadeLeaf { "tail" }

                    @Cascade
                    fun choose(a: Boolean, b: Boolean): String {
                        val fa = loadFlag(a)
                        val fb = loadFlag(b)
                        if (fa) {
                            if (fb) return "both"
                            log.add("only-a")
                        } else {
                            log.add("not-a")
                        }
                        return loadTail()
                    }

                    suspend fun execute(a: Boolean, b: Boolean): String = cascade { choose(a, b) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected nested early return to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.NestedEarlyReturnService")
        val log = CopyOnWriteArrayList<String>()
        val instance = cls.getDeclaredConstructor(CopyOnWriteArrayList::class.java).newInstance(log)
        assertEquals("both", invokeSuspendMethod(instance, "execute", Boolean::class.java to true, Boolean::class.java to true))
        assertEquals("tail", invokeSuspendMethod(instance, "execute", Boolean::class.java to true, Boolean::class.java to false))
        assertEquals("tail", invokeSuspendMethod(instance, "execute", Boolean::class.java to false, Boolean::class.java to false))
        assertEquals(listOf("only-a", "not-a"), log.toList())
    }

    @Test
    fun `tapWithLazy computeMetric capturing lazyVar parameter compiles and evaluates correctly`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "TapCaptureService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.WarmStream
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import com.mindphunk.cascade.runtime.collectToList
                import com.mindphunk.cascade.runtime.tapWithLazy
                import com.mindphunk.cascade.runtime.warmStream

                class TapCaptureService {
                    private fun loadDep(): String = cascadeLeaf { "D" }
                    private fun collectItems(s: WarmStream<Int>): List<Int> = cascadeLeaf { s.collectToList() }
                    private fun collectMetrics(s: WarmStream<String>): List<String> = cascadeLeaf { s.collectToList() }

                    @Cascade
                    fun run(prefix: String): Pair<List<String>, List<Int>> {
                        val s = warmStream { emit ->
                            emit(1)
                            emit(2)
                        }
                        val (res, met) = s.tapWithLazy(loadDep()) { item, _, _, d -> "${'$'}prefix:${'$'}d:${'$'}item" }
                        return collectMetrics(met) to collectItems(res)
                    }

                    suspend fun execute(prefix: String): Pair<List<String>, List<Int>> = cascade { run(prefix) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected tapWithLazy capturing lazyVar to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.TapCaptureService")
        val instance = cls.getDeclaredConstructor().newInstance()
        val out = invokeSuspendMethod(instance, "execute", String::class.java to "P")
        assertEquals(listOf("P:D:1", "P:D:2") to listOf(1, 2), out)
    }

    @Test
    fun `Lazy dispatch receiver does not eagerly prefetch unused arguments`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "LazyRecvUnusedArgService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.atomic.AtomicInteger

                class Picker {
                    @Cascade
                    fun pickFirst(used: String, unused: String): String = used
                }

                class LazyRecvUnusedArgService(val unusedCalls: AtomicInteger) {
                    private fun loadPicker(): Picker = cascadeLeaf { Picker() }
                    private fun loadUsed(): String = cascadeLeaf { "OK" }
                    private fun loadUnused(): String = cascadeLeaf {
                        unusedCalls.incrementAndGet()
                        "NEVER"
                    }

                    @Cascade
                    fun run(): String {
                        val p = loadPicker()
                        return p.pickFirst(loadUsed(), loadUnused())
                    }

                    suspend fun execute(): String = cascade { run() }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected lazy dispatch receiver call to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.LazyRecvUnusedArgService")
        val unusedCalls = AtomicInteger(0)
        val instance = cls.getDeclaredConstructor(AtomicInteger::class.java).newInstance(unusedCalls)
        assertEquals("OK", invokeSuspendMethod(instance, "execute"))
        assertEquals(0, unusedCalls.get(), "Lazy dispatch receiver must NOT eagerly prefetch unused arguments")
    }

    @Test
    fun `Data class with init validation and dependent constructor default work cleanly`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "DataClassEdgeService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                data class ValidatedBox(val x: Int, val y: Int) {
                    init {
                        require(x > 0) { "x must be positive" }
                    }
                }

                data class DependentSpan(val start: Int, val end: Int = start + 5)

                class DataClassEdgeService {
                    private fun loadNum(n: Int): Int = cascadeLeaf { n }

                    @Cascade
                    fun buildInvalid(): Int = ValidatedBox(loadNum(-1), loadNum(2)).y

                    @Cascade
                    fun buildSpan(s: Int): Pair<Int, Int> {
                        val span = DependentSpan(start = loadNum(s))
                        return span.start to span.end
                    }

                    suspend fun runInvalid(): Int = cascade { buildInvalid() }
                    suspend fun runSpan(s: Int): Pair<Int, Int> = cascade { buildSpan(s) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected data class init/dependent-default to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.DataClassEdgeService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(10 to 15, invokeSuspendMethod(instance, "runSpan", Int::class.java to 10))
        val err = runCatching { invokeSuspendMethod(instance, "runInvalid") }.exceptionOrNull()
        assertTrue(err != null, "Data class init { require(...) } must not be bypassed by LazyProduct projection")
    }

    @Test
    fun `for loop and List map calling @Cascade function do not collide on static node key`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "LoopKeyIsolationService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import com.mindphunk.cascade.runtime.cascadeMap

                class LoopKeyIsolationService {
                    private fun computeLeaf(n: Int): Int = cascadeLeaf { n * 10 }

                    @Cascade
                    fun doubleViaHelper(n: Int): Int = computeLeaf(n) + 1

                    @Cascade
                    fun viaStdMap(xs: List<Int>): List<Int> = xs.map { x -> doubleViaHelper(x) }

                    @Cascade
                    fun viaDestructuredCascadeMap(pairs: List<Pair<Int, Int>>): List<Int> =
                        pairs.cascadeMap { (a, b) -> computeLeaf(a) + b }

                    suspend fun runStdMap(): List<Int> = cascade { viaStdMap(listOf(1, 2, 3)) }
                    suspend fun runDestructured(): List<Int> = cascade { viaDestructuredCascadeMap(listOf(1 to 2, 3 to 4)) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected std map and destructured cascadeMap to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.LoopKeyIsolationService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(listOf(11, 21, 31), invokeSuspendMethod(instance, "runStdMap"))
        assertEquals(listOf(12, 34), invokeSuspendMethod(instance, "runDestructured"))
    }

    @Test
    fun `Memoize supports multiple return sites and distinct generic parameter type signatures`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "MemoizeMultiReturnGenericService.kt",
            sourceCode = """
                package test.soundness

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.Memoize
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.atomic.AtomicInteger

                class MemoizeMultiReturnGenericService(
                    val intCalls: AtomicInteger,
                    val strCalls: AtomicInteger,
                ) {
                    private fun loadFlag(v: Boolean): Boolean = cascadeLeaf { v }
                    private fun computeIntSum(xs: List<Int>): Int = cascadeLeaf {
                        intCalls.incrementAndGet()
                        xs.sum()
                    }
                    private fun computeStrLen(xs: List<String>): Int = cascadeLeaf {
                        strCalls.incrementAndGet()
                        xs.sumOf { it.length }
                    }

                    @Memoize
                    @Cascade
                    fun multiReturn(flag: Boolean, x: Int): Int {
                        if (loadFlag(flag)) return x * 2
                        return x * 3
                    }

                    @JvmName("measureInts")
                    @Memoize
                    @Cascade
                    fun measure(xs: List<Int>): Int = computeIntSum(xs)

                    @JvmName("measureStrings")
                    @Memoize
                    @Cascade
                    fun measure(xs: List<String>): Int = computeStrLen(xs)

                    suspend fun execute(): Triple<Int, Int, Int> = cascade {
                        val a = multiReturn(true, 5) + multiReturn(true, 5)
                        val b = multiReturn(false, 5) + multiReturn(false, 5)
                        val c = measure(listOf(1, 2)) + measure(listOf("ab", "cde"))
                        Triple(a, b, c)
                    }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected multi-return & generic overloaded @Memoize to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.soundness.MemoizeMultiReturnGenericService")
        val intCalls = AtomicInteger(0)
        val strCalls = AtomicInteger(0)
        val instance = cls.getDeclaredConstructor(AtomicInteger::class.java, AtomicInteger::class.java)
            .newInstance(intCalls, strCalls)
        assertEquals(Triple(20, 30, 8), invokeSuspendMethod(instance, "execute"))
        assertEquals(1, intCalls.get())
        assertEquals(1, strCalls.get())
    }
}
