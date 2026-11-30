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

import com.mindphunk.cascade.runtime.GraphContext
import com.mindphunk.cascade.runtime.LazyValue
import com.mindphunk.cascade.runtime.cascade
import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.lazyValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation

class CascadeControlFlowAndErrorTest {

    @Suppress("UNCHECKED_CAST")
    private suspend fun invokeSuspendMethod(
        cls: Class<*>,
        instance: Any,
        methodName: String,
        vararg args: Any?,
    ): Any? {
        val method = cls.declaredMethods.first { it.name == methodName }
        return kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont: Continuation<Any?> ->
            try {
                method.invoke(instance, *args, cont)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    @Test
    fun `early return prevents speculative prefetch of subsequent await`() {
        val source = """
            package test.cf

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue

            object EarlyReturnSample {
                @Cascade
                suspend fun fetch(fastExit: Boolean, rpc: LazyValue<Int>): Int {
                    if (fastExit) return -1
                    return rpc.await()
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(source, "EarlyReturnSample.kt")
        assertTrue(result.isSuccess, "Expected compilation success, got: ${result.errors}")

        val cls = result.loadClass("test.cf.EarlyReturnSample")
        val instance = cls.getField("INSTANCE").get(null)

        runBlocking {
            val rpcCalls = AtomicInteger(0)
            cascadeWithContext { ctx ->
                val rpc = ctx.lazyValue(key = 1, location = "rpc") {
                    rpcCalls.incrementAndGet()
                    42
                }
                val fastRes = invokeSuspendMethod(cls, instance, "fetch", true, rpc, ctx, 0) as Int
                assertEquals(-1, fastRes)
                assertEquals(0, rpcCalls.get(), "rpc must NOT be prefetched when fastExit returns early")

                val slowRes = invokeSuspendMethod(cls, instance, "fetch", false, rpc, ctx, 1) as Int
                assertEquals(42, slowRes)
                assertEquals(1, rpcCalls.get())
            }
        }
    }

    @Test
    fun `short-circuit AND and Elvis operators do not speculatively prefetch RHS await`() {
        val source = """
            package test.cf

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue

            object ShortCircuitSample {
                @Cascade
                suspend fun andGuard(cheap: Boolean, expensive: LazyValue<Boolean>): Boolean {
                    return cheap && expensive.await()
                }

                @Cascade
                suspend fun elvisFallback(primary: LazyValue<Int?>, fallback: LazyValue<Int>): Int {
                    return primary.await() ?: fallback.await()
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(source, "ShortCircuitSample.kt")
        assertTrue(result.isSuccess, "Expected compilation success, got: ${result.errors}")

        val cls = result.loadClass("test.cf.ShortCircuitSample")
        val instance = cls.getField("INSTANCE").get(null)

        runBlocking {
            cascadeWithContext { ctx ->
                val expensiveCalls = AtomicInteger(0)
                val expensive = ctx.lazyValue(key = 10, location = "expensive") {
                    expensiveCalls.incrementAndGet()
                    true
                }
                val andRes = invokeSuspendMethod(cls, instance, "andGuard", false, expensive, ctx, 0) as Boolean
                assertEquals(false, andRes)
                assertEquals(0, expensiveCalls.get(), "RHS of && must NOT be speculatively prefetched")

                val fallbackCalls = AtomicInteger(0)
                val primary = ctx.lazyValue<Int?>(key = 11, location = "primary") { 77 }
                val fallback = ctx.lazyValue(key = 12, location = "fallback") {
                    fallbackCalls.incrementAndGet()
                    99
                }
                val elvisRes = invokeSuspendMethod(cls, instance, "elvisFallback", primary, fallback, ctx, 1) as Int
                assertEquals(77, elvisRes)
                assertEquals(0, fallbackCalls.get(), "RHS of ?: must NOT be speculatively prefetched when LHS is non-null")
            }
        }
    }

    @Test
    fun `loops and catch blocks do not speculatively prefetch await`() {
        val source = """
            package test.cf

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue

            object LoopAndTrySample {
                @Cascade
                suspend fun loopSum(count: Int, item: LazyValue<Int>): Int {
                    var total = 0
                    for (i in 0 until count) {
                        total += item.await()
                    }
                    return total
                }

                @Cascade
                suspend fun withFallback(primary: LazyValue<Int>, fallback: LazyValue<Int>): Int {
                    return try {
                        primary.await()
                    } catch (e: IllegalArgumentException) {
                        fallback.await()
                    }
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(source, "LoopAndTrySample.kt")
        assertTrue(result.isSuccess, "Expected compilation success, got: ${result.errors}")

        val cls = result.loadClass("test.cf.LoopAndTrySample")
        val instance = cls.getField("INSTANCE").get(null)

        runBlocking {
            cascadeWithContext { ctx ->
                val loopCalls = AtomicInteger(0)
                val item = ctx.lazyValue(key = 20, location = "loopItem") {
                    loopCalls.incrementAndGet()
                    5
                }
                val zeroSum = invokeSuspendMethod(cls, instance, "loopSum", 0, item, ctx, 0) as Int
                assertEquals(0, zeroSum)
                assertEquals(0, loopCalls.get(), "Zero-iteration loop must NOT prefetch loop-body await")

                val fallbackCalls = AtomicInteger(0)
                val primary = ctx.lazyValue(key = 21, location = "primaryOk") { 123 }
                val fallback = ctx.lazyValue(key = 22, location = "catchFallback") {
                    fallbackCalls.incrementAndGet()
                    -1
                }
                val tryRes = invokeSuspendMethod(cls, instance, "withFallback", primary, fallback, ctx, 1) as Int
                assertEquals(123, tryRes)
                assertEquals(0, fallbackCalls.get(), "catch-block fallback must NOT be speculatively prefetched")
            }
        }
    }

    @Test
    fun `Memoize prevents thundering herd, caches null values, and propagates failures`() {
        val source = """
            package test.cf

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.Memoize
            import kotlinx.coroutines.delay
            import java.util.concurrent.atomic.AtomicInteger

            object MemoizeStressSample {
                val nonNullCount = AtomicInteger(0)
                val nullCount = AtomicInteger(0)
                val failCount = AtomicInteger(0)

                @Cascade
                @Memoize
                suspend fun compute(key: String): Int {
                    delay(15)
                    nonNullCount.incrementAndGet()
                    return key.length * 10
                }

                @Cascade
                @Memoize
                suspend fun computeNullable(key: String): String? {
                    delay(10)
                    nullCount.incrementAndGet()
                    return null
                }

                @Cascade
                @Memoize
                suspend fun computeFail(key: String): Int {
                    delay(10)
                    failCount.incrementAndGet()
                    throw IllegalStateException("boom:${'$'}key")
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(source, "MemoizeStressSample.kt")
        assertTrue(result.isSuccess, "Expected compilation success, got: ${result.errors}")

        val cls = result.loadClass("test.cf.MemoizeStressSample")
        val instance = cls.getField("INSTANCE").get(null)
        val nonNullCount = cls.getMethod("getNonNullCount").invoke(instance) as AtomicInteger
        val nullCount = cls.getMethod("getNullCount").invoke(instance) as AtomicInteger
        val failCount = cls.getMethod("getFailCount").invoke(instance) as AtomicInteger

        runBlocking(Dispatchers.Default) {
            cascadeWithContext { ctx ->
                // 1. Thundering herd: 32 concurrent callers with same key execute body EXACTLY once
                val vals = coroutineScope {
                    List(32) {
                        async(Dispatchers.Default) {
                            invokeSuspendMethod(cls, instance, "compute", "alpha", ctx, 0) as Int
                        }
                    }.awaitAll()
                }
                assertTrue(vals.all { it == 50 })
                assertEquals(1, nonNullCount.get(), "@Memoize must coalesce concurrent thundering herd into 1 execution")

                // 2. Null result caching: 16 concurrent callers + follow-up call execute body EXACTLY once
                val nulls = coroutineScope {
                    List(16) {
                        async(Dispatchers.Default) {
                            invokeSuspendMethod(cls, instance, "computeNullable", "missing", ctx, 1)
                        }
                    }.awaitAll()
                }
                assertTrue(nulls.all { it == null })
                assertNull(invokeSuspendMethod(cls, instance, "computeNullable", "missing", ctx, 2))
                assertEquals(1, nullCount.get(), "@Memoize must cache null results without re-executing")

                // 3. Failure propagation: concurrent waiters all receive the exception and never hang
                val errors = coroutineScope {
                    List(8) {
                        async(Dispatchers.Default) {
                            runCatching {
                                invokeSuspendMethod(cls, instance, "computeFail", "bad", ctx, 3)
                            }.exceptionOrNull()
                        }
                    }.awaitAll()
                }
                assertTrue(errors.all { it is IllegalStateException && it.message == "boom:bad" })
                assertEquals(1, failCount.get(), "@Memoize failure must propagate to all waiters after 1 execution")
            }
        }
    }
}
