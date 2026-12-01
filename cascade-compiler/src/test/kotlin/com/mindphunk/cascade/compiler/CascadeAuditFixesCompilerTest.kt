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

/**
 * Red/Green TDD compiler test suite covering all FIR & IR audit findings.
 */
class CascadeAuditFixesCompilerTest {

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
    fun `1 - bare expression statement and non-returning if referencing lazyVar inside @Cascade`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "SideEffectStmtService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.CopyOnWriteArrayList

                class SideEffectStmtService(val log: CopyOnWriteArrayList<Int>) {
                    private fun loadNum(): Int = cascadeLeaf { 7 }

                    @Cascade
                    fun runWithStmts(flag: Boolean): Int {
                        val a = loadNum()
                        log.add(a)
                        if (flag) {
                            log.add(a * 10)
                        }
                        return a + 1
                    }

                    suspend fun execute(flag: Boolean): Int = cascade { runWithStmts(flag) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.SideEffectStmtService")
        val log = CopyOnWriteArrayList<Int>()
        val instance = cls.getDeclaredConstructor(CopyOnWriteArrayList::class.java).newInstance(log)
        assertEquals(8, invokeSuspendMethod(instance, "execute", Boolean::class.java to true))
        assertEquals(listOf(7, 70), log.toList())
    }

    @Test
    fun `2 - try-catch inside pure @Cascade recovers from domain error cleanly`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "TryCatchPureDagService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.CascadeExecutionException
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class TryCatchPureDagService {
                    private fun loadPrimary(fail: Boolean): String = cascadeLeaf {
                        if (fail) throw IllegalArgumentException("bad")
                        "primary"
                    }

                    private fun loadFallback(): String = cascadeLeaf { "fallback" }

                    @Cascade
                    fun fetchWithFallback(fail: Boolean): String {
                        try {
                            return loadPrimary(fail)
                        } catch (e: CascadeExecutionException) {
                            return loadFallback()
                        }
                    }

                    suspend fun execute(fail: Boolean): String = cascade { fetchWithFallback(fail) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected try-catch in @Cascade to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.TryCatchPureDagService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("primary", invokeSuspendMethod(instance, "execute", Boolean::class.java to false))
        assertEquals("fallback", invokeSuspendMethod(instance, "execute", Boolean::class.java to true))
    }

    @Test
    fun `3 - @Cascade extension function called on a lazy receiver value`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "ExtensionReceiverService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                data class AuditUser(val name: String)

                @Cascade
                fun AuditUser.greeting(suffix: String): String = "Hello, ${'$'}name${'$'}suffix"

                class ExtensionReceiverService {
                    private fun loadUser(): AuditUser = cascadeLeaf { AuditUser("Ada") }
                    private fun loadSuffix(): String = cascadeLeaf { "!" }

                    @Cascade
                    fun greet(): String = loadUser().greeting(loadSuffix())

                    suspend fun execute(): String = cascade { greet() }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected @Cascade extension function to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.ExtensionReceiverService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("Hello, Ada!", invokeSuspendMethod(instance, "execute"))
    }

    @Test
    fun `4 - @Cascade member function called on a lazy dispatch receiver`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "LazyDispatchReceiverService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class Greeter(private val prefix: String) {
                    @Cascade
                    fun format(target: String): String = "${'$'}prefix:${'$'}target"
                }

                class LazyDispatchReceiverService {
                    private fun loadGreeter(): Greeter = cascadeLeaf { Greeter("Hi") }
                    private fun loadTarget(): String = cascadeLeaf { "Cascade" }

                    @Cascade
                    fun run(): String {
                        val g = loadGreeter()
                        return g.format(loadTarget())
                    }

                    suspend fun execute(): String = cascade { run() }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected lazy dispatch receiver call to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.LazyDispatchReceiverService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("Hi:Cascade", invokeSuspendMethod(instance, "execute"))
    }

    @Test
    fun `5 - default parameter expression referencing an earlier parameter compiles and runs cleanly`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "DependentDefaultParamService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class DependentDefaultParamService {
                    private fun loadBase(): Int = cascadeLeaf { 20 }

                    @Cascade
                    fun addWithDependentDefault(a: Int, b: Int = a + 2): Int = a + b

                    suspend fun runDefault(): Int = cascade { addWithDependentDefault(loadBase()) }
                    suspend fun runExplicit(): Int = cascade { addWithDependentDefault(loadBase(), 5) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected dependent default param to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.DependentDefaultParamService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(42, invokeSuspendMethod(instance, "runDefault"))
        assertEquals(25, invokeSuspendMethod(instance, "runExplicit"))
    }

    @Test
    fun `6 - 2-hop transitive override of @Cascade interface method compiles and dispatches polymorphically`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "TransitiveOverrideService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                interface BaseApi {
                    @Cascade
                    fun compute(x: Int): Int
                }

                abstract class MidApi : BaseApi {
                    override fun compute(x: Int): Int = x + 1
                }

                class LeafImpl : MidApi() {
                    private fun loadBonus(): Int = cascadeLeaf { 40 }

                    override fun compute(x: Int): Int = x + loadBonus()
                }

                class TransitiveCaller {
                    suspend fun run(): Int {
                        val api: BaseApi = LeafImpl()
                        return cascade { api.compute(2) }
                    }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected 2-hop transitive override to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.TransitiveCaller")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(42, invokeSuspendMethod(instance, "run"))
    }

    @Test
    fun `7a - inline field projection inside nested if does not evaluate untaken sibling field`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "NestedIfProjectionService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.atomic.AtomicInteger

                class NestedIfProjectionService(val firstCalls: AtomicInteger) {
                    private fun loadFirst(): Int = cascadeLeaf {
                        firstCalls.incrementAndGet()
                        100
                    }

                    private fun loadSecond(): Int = cascadeLeaf { 41 }

                    @Cascade
                    fun run(useFirst: Boolean): Int {
                        val p = loadFirst() to loadSecond()
                        return 1 + (if (useFirst) p.first else p.second)
                    }

                    suspend fun execute(useFirst: Boolean): Int = cascade { run(useFirst) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.NestedIfProjectionService")
        val firstCalls = AtomicInteger(0)
        val instance = cls.getDeclaredConstructor(AtomicInteger::class.java).newInstance(firstCalls)
        assertEquals(42, invokeSuspendMethod(instance, "execute", Boolean::class.java to false))
        assertEquals(0, firstCalls.get(), "Untaken branch field p.first must NOT be prefetched or evaluated")
    }

    @Test
    fun `7b - field projection inside nested lambda compiles without hoisting lambda-local vars out of scope`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "LambdaProjectionService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class LambdaProjectionService {
                    private fun loadBase(): Int = cascadeLeaf { 10 }

                    @Cascade
                    fun transform(xs: List<Int>): List<Int> {
                        val base = loadBase()
                        return xs.map { x -> (base to (x + base)).second }
                    }

                    suspend fun execute(): List<Int> = cascade { transform(listOf(1, 2, 3)) }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected lambda-scoped projection to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.LambdaProjectionService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(listOf(11, 12, 13), invokeSuspendMethod(instance, "execute"))
    }

    @Test
    fun `8 - multi-branch when short-circuits later branch conditions when earlier condition is true`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "ShortCircuitWhenService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.atomic.AtomicInteger

                class ShortCircuitWhenService(val secondCondCalls: AtomicInteger) {
                    private fun loadFirstCond(): Boolean = cascadeLeaf { true }
                    private fun loadSecondCond(): Boolean = cascadeLeaf {
                        secondCondCalls.incrementAndGet()
                        true
                    }

                    @Cascade
                    fun choose(): String {
                        val c1 = loadFirstCond()
                        val c2 = loadSecondCond()
                        return when {
                            c1 -> "first"
                            c2 -> "second"
                            else -> "other"
                        }
                    }

                    suspend fun execute(): String = cascade { choose() }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.ShortCircuitWhenService")
        val secondCondCalls = AtomicInteger(0)
        val instance = cls.getDeclaredConstructor(AtomicInteger::class.java).newInstance(secondCondCalls)
        assertEquals("first", invokeSuspendMethod(instance, "execute"))
        assertEquals(0, secondCondCalls.get(), "Second when condition must not be prefetched when first condition is true")
    }

    @Test
    fun `9 - overloaded @Memoize and cascadeLeaf functions with null args do not collide in cache`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "OverloadMemoService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.Memoize
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class OverloadMemoService {
                    @JvmName("loadInt")
                    @Cascade
                    @Memoize
                    fun load(x: Int?): String = cascadeLeaf { "int:${'$'}x" }

                    @JvmName("loadString")
                    @Cascade
                    @Memoize
                    fun load(x: String?): Int = cascadeLeaf { x?.length ?: 99 }

                    @Cascade
                    fun runBoth(): Pair<String, Int> {
                        val a: String = load(null as Int?)
                        val b: Int = load(null as String?)
                        return a to b
                    }

                    suspend fun execute(): Pair<String, Int> = cascade { runBoth() }
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Expected overloaded @Memoize functions to compile, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.OverloadMemoService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals("int:null" to 99, invokeSuspendMethod(instance, "execute"))
    }

    @Test
    fun `10 - FIR rejects broad catch throwing a different exception without rethrowing CancellationException`() {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "BadWrapCatchLeaf.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class BadWrapCatchLeaf {
                    @Cascade
                    fun load(): String = cascadeLeaf {
                        try {
                            "ok"
                        } catch (e: Exception) {
                            throw IllegalArgumentException("wrapped", e)
                        }
                    }
                }
            """.trimIndent(),
        )
        assertFalse(result.isSuccess, "Catching Exception and throwing a different exception swallows CancellationException")
        assertTrue(
            result.errors.any { it.message.contains("CancellationException") },
            "Expected CANCELLATION_SWALLOWED_IN_CASCADE, got: ${result.errors}",
        )
    }

    @Test
    fun `11 - FIR accepts out-of-order named arguments to cascade()`() = runBlocking {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "NamedArgsOrderService.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class NamedArgsOrderService {
                    private fun loadNum(): Int = cascadeLeaf { 42 }

                    suspend fun execute(): Int = cascade(
                        block = { loadNum() },
                        stallThresholdMs = 5_000L,
                    )
                }
            """.trimIndent(),
        )
        assertTrue(result.isSuccess, "Out-of-order named args with lambda literal block must succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.audit.NamedArgsOrderService")
        val instance = cls.getDeclaredConstructor().newInstance()
        assertEquals(42, invokeSuspendMethod(instance, "execute"))
    }

    @Test
    fun `12 - FIR rejects calling @Cascade function in non-lambda argument of cascade()`() {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "CascadeInNonLambdaArg.kt",
            sourceCode = """
                package test.audit

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade

                class CascadeInNonLambdaArg {
                    @Cascade
                    fun threshold(): Long = 100L

                    suspend fun bad(): Int = cascade(stallThresholdMs = threshold()) { 1 }
                }
            """.trimIndent(),
        )
        assertFalse(result.isSuccess, "Calling @Cascade inside non-lambda arg of cascade() must be rejected in FIR")
        assertTrue(
            result.errors.any { it.message.contains("can only be invoked from another @Cascade") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT, got: ${result.errors}",
        )
    }
}
