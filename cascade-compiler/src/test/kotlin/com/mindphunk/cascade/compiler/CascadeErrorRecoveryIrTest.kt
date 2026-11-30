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

import com.mindphunk.cascade.runtime.GatedEvictingLog
import com.mindphunk.cascade.runtime.GraphContext
import com.mindphunk.cascade.runtime.StreamCursor
import com.mindphunk.cascade.runtime.StreamTicket
import com.mindphunk.cascade.runtime.cascade
import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.lazyValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation

class CascadeErrorRecoveryIrTest {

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
    fun `compiled Cascade try-catch recovers cleanly even when sibling hoisted prefetch also fails`() {
        val source = """
            package test.recovery

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.CascadeExecutionException
            import com.mindphunk.cascade.runtime.LazyValue

            object RecoverySample {
                @Cascade
                suspend fun recoverWithFailingSibling(
                    primary: LazyValue<Int>,
                    sibling: LazyValue<Int>,
                    fallback: LazyValue<Int>
                ): Int {
                    val v = try {
                        primary.await()
                    } catch (e: CascadeExecutionException) {
                        if (e.cause !is IllegalArgumentException) throw e
                        return fallback.await()
                    }
                    return v + sibling.await()
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(source, "RecoverySample.kt")
        assertTrue(result.isSuccess, "Expected compilation success, got: ${result.errors}")

        val cls = result.loadClass("test.recovery.RecoverySample")
        val instance = cls.getField("INSTANCE").get(null)

        runBlocking {
            val recovered = cascadeWithContext { ctx ->
                val primary = ctx.lazyValue<Int>(1, "primary") {
                    delay(20)
                    throw IllegalArgumentException("primary-bad")
                }
                val sibling = ctx.lazyValue<Int>(2, "sibling") {
                    delay(5)
                    throw IllegalStateException("sibling-unobserved-boom")
                }
                val fallback = ctx.lazyValue(3, "fallback") { 777 }

                invokeSuspendMethod(cls, instance, "recoverWithFailingSibling", primary, sibling, fallback, ctx, 0) as Int
            }
            assertEquals(777, recovered)
        }
    }

    @Test
    fun `compiled Cascade Tier-3 ValueGate flushes pinned stream tickets when exception occurs before branch`() {
        val source = """
            package test.recovery

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.CascadeExecutionException
            import com.mindphunk.cascade.runtime.LazyValue

            object GateExceptionSample {
                @Cascade
                suspend fun failBeforeGate(
                    trigger: LazyValue<Int>,
                    gated: LazyValue<Int>
                ): Int {
                    val v = trigger.await()
                    return if (v > 0) {
                        gated.await()
                    } else {
                        0
                    }
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(source, "GateExceptionSample.kt")
        assertTrue(result.isSuccess, "Expected compilation success, got: ${result.errors}")

        val cls = result.loadClass("test.recovery.GateExceptionSample")
        val instance = cls.getField("INSTANCE").get(null)

        runBlocking {
            val log = GatedEvictingLog<Int>()
            val released = AtomicBoolean(false)
            val err = runCatching {
                cascadeWithContext { ctx ->
                    val tid = log.registerTicket(0)
                    log.append(10)
                    val ticket = object : StreamTicket<Int> {
                        override fun openCursor(context: GraphContext): StreamCursor<Int> = error("unused")
                        override fun release() {
                            released.set(true)
                            log.releaseTicket(tid)
                        }
                    }
                    val trigger = ctx.lazyValue<Int>(1, "trigger") {
                        throw IllegalArgumentException("trigger-failed")
                    }
                    val gated = ctx.node(
                        key = 2,
                        location = "gated",
                        onReserveTickets = { listOf(ticket) },
                    ) { 99 }
                    invokeSuspendMethod(cls, instance, "failBeforeGate", trigger, gated, ctx, 0)
                }
            }.exceptionOrNull()

            assertTrue(err != null, "Expected trigger failure to propagate")
            assertTrue(released.get(), "Reserved ValueGate ticket must be released via finally when trigger fails")
            assertEquals(0, log.currentWindowSize, "GatedEvictingLog buffer must flush to 0 on pre-branch exception")
        }
    }
}
