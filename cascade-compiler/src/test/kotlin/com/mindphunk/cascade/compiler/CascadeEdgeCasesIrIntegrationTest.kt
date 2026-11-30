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
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeEdgeCasesIrIntegrationTest {

    @Test
    fun `Tier-2 impure condition is evaluated exactly once via synthetic condition val`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir.edge

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import kotlinx.coroutines.delay
            import java.util.concurrent.atomic.AtomicInteger

            class ImpureConditionSample(val condCalls: AtomicInteger) {
                private fun checkQuota(limit: Int): Boolean {
                    condCalls.incrementAndGet()
                    return limit > 0
                }

                @Cascade
                suspend fun handle(limit: Int, footerNode: LazyValue<String>): String {
                    delay(200)
                    return if (checkQuota(limit)) {
                        footerNode.await()
                    } else {
                        "skipped"
                    }
                }

                suspend fun execute(limit: Int): String = cascadeWithContext { ctx ->
                    val footer = ctx.node(key = 1, location = "Impure.kt:1") {
                        delay(150)
                        "footer-ok"
                    }
                    handle(limit, footer)
                }
            }
            """.trimIndent(),
            fileName = "ImpureConditionSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.ir.edge.ImpureConditionSample")
        val condCalls = AtomicInteger(0)
        val instance = clazz.getDeclaredConstructor(AtomicInteger::class.java).newInstance(condCalls)
        val exec = clazz.getMethod("execute", Int::class.javaPrimitiveType, kotlin.coroutines.Continuation::class.java)

        val start = currentTime
        val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            exec.invoke(instance, 5, cont)
        }

        assertEquals("footer-ok", out)
        assertEquals(200L, currentTime - start, "Tier-2 hoisted footerNode must overlap with 200ms delay")
        assertEquals(1, condCalls.get(), "Hoisted Tier-2 condition must evaluate checkQuota() exactly ONCE, not twice")
    }

    @Test
    fun `Tier-3 negated condition does not prematurely trigger early prefetch when var flips true`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir.edge

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.StreamTicket
            import com.mindphunk.cascade.runtime.WarmStreamBlueprint
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import com.mindphunk.cascade.runtime.warmStream
            import java.util.concurrent.atomic.AtomicInteger

            class NegatedTier3Sample(val auditCalls: AtomicInteger) {
                @Cascade
                suspend fun handle(
                    blueprint: WarmStreamBlueprint<Int>,
                    auditNode: LazyValue<Int>
                ): Int {
                    var sawError = false
                    blueprint.collect { item ->
                        if (item == 10) sawError = true
                    }
                    return if (!sawError) {
                        auditNode.await()
                    } else {
                        -1
                    }
                }

                suspend fun execute(): Int = cascadeWithContext { ctx ->
                    val bp = ctx.memoizeStream(key = 10, location = "Neg.kt:1") {
                        warmStream { emit -> for (i in 0 until 50) emit(i) }
                    }
                    val audit = ctx.node(
                        key = 11,
                        location = "Neg.kt:2",
                        onReserveTickets = { listOf(bp.registerConsumer()) }
                    ) { tickets ->
                        auditCalls.incrementAndGet()
                        @Suppress("UNCHECKED_CAST")
                        val c = (tickets[0] as StreamTicket<Int>).openCursor(ctx)
                        try { c.collectToList().size } finally { c.close() }
                    }
                    handle(bp, audit)
                }
            }
            """.trimIndent(),
            fileName = "NegatedTier3Sample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.ir.edge.NegatedTier3Sample")
        val auditCalls = AtomicInteger(0)
        val instance = clazz.getDeclaredConstructor(AtomicInteger::class.java).newInstance(auditCalls)
        val exec = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
            exec.invoke(instance, cont)
        }

        assertEquals(-1, out)
        assertEquals(0, auditCalls.get(), "Negated condition (!sawError) must NOT trigger early prefetch when sawError = true")
    }

    @Test
    fun `Tier-3 compound latch (a && b) only triggers early prefetch when BOTH latches are true`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir.edge

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.StreamTicket
            import com.mindphunk.cascade.runtime.WarmStreamBlueprint
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import com.mindphunk.cascade.runtime.warmStream
            import kotlinx.coroutines.delay
            import java.util.concurrent.atomic.AtomicInteger

            class CompoundLatchSample(
                val auditStartTime: AtomicInteger,
                val clock: () -> Long
            ) {
                @Cascade
                suspend fun handle(
                    blueprint: WarmStreamBlueprint<Int>,
                    auditNode: LazyValue<Int>
                ): Int {
                    var a = false
                    var b = false
                    blueprint.collect { item ->
                        if (item == 5) a = true
                        if (item == 20) b = true
                    }
                    return if (a && b) {
                        auditNode.await()
                    } else {
                        0
                    }
                }

                suspend fun execute(): Int = cascadeWithContext { ctx ->
                    val bp = ctx.memoizeStream(key = 20, location = "Comp.kt:1") {
                        warmStream { emit ->
                            for (i in 0 until 100) {
                                delay(1)
                                emit(i)
                            }
                        }
                    }
                    val audit = ctx.node(
                        key = 21,
                        location = "Comp.kt:2",
                        onReserveTickets = { listOf(bp.registerConsumer()) }
                    ) { tickets ->
                        auditStartTime.compareAndSet(-1, clock().toInt())
                        @Suppress("UNCHECKED_CAST")
                        val c = (tickets[0] as StreamTicket<Int>).openCursor(ctx)
                        try { c.collectToList().size } finally { c.close() }
                    }
                    handle(bp, audit)
                }
            }
            """.trimIndent(),
            fileName = "CompoundLatchSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.ir.edge.CompoundLatchSample")
        val auditStartTime = AtomicInteger(-1)
        val start = currentTime
        val clock: () -> Long = { currentTime - start }
        val instance = clazz
            .getDeclaredConstructor(AtomicInteger::class.java, Function0::class.java)
            .newInstance(auditStartTime, clock)
        val exec = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
            exec.invoke(instance, cont)
        }

        assertEquals(100, out)
        assertEquals(21, auditStartTime.get(), "Compound (a && b) latch must fire at item #20 (T=21ms), not at item #5 (T=6ms)")
    }

    @Test
    fun `if-else branches only prefetch the taken branch via negated guard`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir.edge

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import kotlinx.coroutines.delay
            import java.util.concurrent.atomic.AtomicInteger

            class IfElseBranchSample(
                val primaryCalls: AtomicInteger,
                val fallbackCalls: AtomicInteger
            ) {
                @Cascade
                suspend fun choose(
                    usePrimary: Boolean,
                    primary: LazyValue<String>,
                    fallback: LazyValue<String>
                ): String {
                    delay(100)
                    return if (usePrimary) {
                        primary.await()
                    } else {
                        fallback.await()
                    }
                }

                suspend fun execute(usePrimary: Boolean): String = cascadeWithContext { ctx ->
                    val p = ctx.node(key = 30, location = "Branch.kt:1") {
                        primaryCalls.incrementAndGet()
                        delay(80)
                        "primary"
                    }
                    val f = ctx.node(key = 31, location = "Branch.kt:2") {
                        fallbackCalls.incrementAndGet()
                        delay(80)
                        "fallback"
                    }
                    choose(usePrimary, p, f)
                }
            }
            """.trimIndent(),
            fileName = "IfElseBranchSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.ir.edge.IfElseBranchSample")
        val exec = clazz.getMethod("execute", Boolean::class.javaPrimitiveType, kotlin.coroutines.Continuation::class.java)

        // Case 1: usePrimary = true
        val p1 = AtomicInteger(0)
        val f1 = AtomicInteger(0)
        val inst1 = clazz.getDeclaredConstructor(AtomicInteger::class.java, AtomicInteger::class.java).newInstance(p1, f1)
        val t1 = currentTime
        val r1 = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            exec.invoke(inst1, true, cont)
        }
        assertEquals("primary", r1)
        assertEquals(100L, currentTime - t1, "Primary branch should overlap 80ms RPC with 100ms delay")
        assertEquals(1, p1.get())
        assertEquals(0, f1.get(), "Fallback branch must NOT be prefetched when usePrimary = true")

        // Case 2: usePrimary = false
        val p2 = AtomicInteger(0)
        val f2 = AtomicInteger(0)
        val inst2 = clazz.getDeclaredConstructor(AtomicInteger::class.java, AtomicInteger::class.java).newInstance(p2, f2)
        val t2 = currentTime
        val r2 = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            exec.invoke(inst2, false, cont)
        }
        assertEquals("fallback", r2)
        assertEquals(100L, currentTime - t2, "Fallback branch should overlap 80ms RPC with 100ms delay")
        assertEquals(0, p2.get(), "Primary branch must NOT be prefetched when usePrimary = false")
        assertEquals(1, f2.get())
    }

    @Test
    fun `pre-suspension local val is recognized as Tier-2 loop-invariant and hoisted in parallel`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir.edge

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import kotlinx.coroutines.delay

            class LocalValTier2Sample {
                @Cascade
                suspend fun handle(mode: Int, footerNode: LazyValue<String>): String {
                    val shouldFetch = mode > 0
                    delay(200)
                    return if (shouldFetch) {
                        footerNode.await()
                    } else {
                        "none"
                    }
                }

                suspend fun execute(mode: Int): String = cascadeWithContext { ctx ->
                    val footer = ctx.node(key = 40, location = "LocalVal.kt:1") {
                        delay(150)
                        "local-val-ok"
                    }
                    handle(mode, footer)
                }
            }
            """.trimIndent(),
            fileName = "LocalValTier2Sample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.ir.edge.LocalValTier2Sample")
        val inst = clazz.getDeclaredConstructor().newInstance()
        val exec = clazz.getMethod("execute", Int::class.javaPrimitiveType, kotlin.coroutines.Continuation::class.java)

        val start = currentTime
        val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            exec.invoke(inst, 1, cont)
        }
        assertEquals("local-val-ok", out)
        assertEquals(200L, currentTime - start, "Pre-suspension local val should hoist as Tier-2 (200ms, not 350ms)")
    }
}
