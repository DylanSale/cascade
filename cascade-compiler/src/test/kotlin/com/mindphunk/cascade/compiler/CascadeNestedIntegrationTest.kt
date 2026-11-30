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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeNestedIntegrationTest {

    @Test
    fun `nested @Cascade functions thread intrinsic context across @BatchGroup, @Memoize, and Tier-2 hoisting`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir.nested

            import com.mindphunk.cascade.runtime.BatchGroup
            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue
            import com.mindphunk.cascade.runtime.Memoize
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import kotlinx.coroutines.async
            import kotlinx.coroutines.awaitAll
            import kotlinx.coroutines.coroutineScope
            import kotlinx.coroutines.delay
            import java.util.concurrent.CopyOnWriteArrayList
            import java.util.concurrent.atomic.AtomicInteger

            class NestedPipelineSample(
                val batchCalls: AtomicInteger,
                val batchSizes: CopyOnWriteArrayList<Int>,
                val normalizeCalls: AtomicInteger,
                val summaryCalls: AtomicInteger
            ) {
                @Cascade
                @BatchGroup(groupName = "nestedCatalog", windowMs = 4)
                suspend fun fetchCatalogBatch(ids: List<String>): Map<String, String> {
                    batchCalls.incrementAndGet()
                    batchSizes.add(ids.size)
                    delay(30)
                    return ids.associateWith { id -> "raw-item" }
                }

                @Cascade
                @Memoize
                suspend fun normalizeLabel(raw: String, locale: String): String {
                    normalizeCalls.incrementAndGet()
                    return "[${'$'}locale] ${'$'}{raw.uppercase()}"
                }

                @Cascade
                suspend fun enrichSingle(id: String, locale: String): String {
                    val raw = fetchCatalogBatch(listOf(id)).getValue(id)
                    return normalizeLabel(raw, locale)
                }

                @Cascade
                suspend fun buildDashboard(
                    ids: List<String>,
                    locale: String,
                    includeSummary: Boolean,
                    summaryNode: LazyValue<String>
                ): Pair<List<String>, String> {
                    val items = coroutineScope {
                        ids.map { id -> async { enrichSingle(id, locale) } }.awaitAll()
                    }
                    val summary = if (includeSummary) {
                        summaryNode.await()
                    } else {
                        "disabled"
                    }
                    return items to summary
                }

                suspend fun execute(
                    ids: List<String>,
                    includeSummary: Boolean
                ): Pair<List<String>, String> = cascadeWithContext { ctx ->
                    val summaryNode = ctx.node(key = 500, location = "Nested.kt:1") {
                        summaryCalls.incrementAndGet()
                        delay(30)
                        "summary-ok"
                    }
                    buildDashboard(ids, "en-AU", includeSummary, summaryNode)
                }
            }
            """.trimIndent(),
            fileName = "NestedPipelineSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.ir.nested.NestedPipelineSample")
        val ctor = clazz.getDeclaredConstructor(
            AtomicInteger::class.java,
            CopyOnWriteArrayList::class.java,
            AtomicInteger::class.java,
            AtomicInteger::class.java,
        )
        val exec = clazz.getMethod(
            "execute",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            kotlin.coroutines.Continuation::class.java,
        )

        // Case 1: includeSummary = true
        val batchCalls = AtomicInteger(0)
        val batchSizes = CopyOnWriteArrayList<Int>()
        val normalizeCalls = AtomicInteger(0)
        val summaryCalls = AtomicInteger(0)
        val instance = ctor.newInstance(batchCalls, batchSizes, normalizeCalls, summaryCalls)

        val start = currentTime
        val (items, summary) = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Pair<List<String>, String>> { cont ->
            exec.invoke(instance, listOf("p1", "p2", "p3"), true, cont)
        }
        val elapsed = currentTime - start

        assertEquals(listOf("[en-AU] RAW-ITEM", "[en-AU] RAW-ITEM", "[en-AU] RAW-ITEM"), items)
        assertEquals("summary-ok", summary)
        assertEquals(1, batchCalls.get(), "Nested @BatchGroup must coalesce all 3 calls into 1 batch")
        assertEquals(listOf(3), batchSizes.toList())
        assertEquals(1, normalizeCalls.get(), "Nested @Memoize must compute ('raw-item', 'en-AU') once across all 3 items")
        assertEquals(1, summaryCalls.get())
        // 4ms batch window + 30ms batch delay = 34ms; summaryNode (30ms) ran in parallel via Tier-2 hoist (not 64ms)
        assertEquals(34L, elapsed, "Tier-2 hoisted summaryNode (30ms) must overlap with nested batch pipeline (34ms)")

        // Case 2: includeSummary = false -> summaryNode never runs
        val b2 = AtomicInteger(0)
        val bs2 = CopyOnWriteArrayList<Int>()
        val n2 = AtomicInteger(0)
        val s2 = AtomicInteger(0)
        val inst2 = ctor.newInstance(b2, bs2, n2, s2)
        val (_, summaryOff) = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Pair<List<String>, String>> { cont ->
            exec.invoke(inst2, listOf("p1", "p2"), false, cont)
        }
        assertEquals("disabled", summaryOff)
        assertEquals(0, s2.get(), "Untaken Tier-2 summaryNode must not execute when includeSummary = false")
    }

    @Test
    fun `outer @Cascade function delegates to nested @Cascade function with Tier-3 ValueGate and monotonic latch`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir.nested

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

            class NestedTier3Sample(
                val auditStartTime: AtomicInteger,
                val clock: () -> Long
            ) {
                var finalWindow: Int = -1

                @Cascade
                suspend fun innerStreamProcessor(
                    blueprint: WarmStreamBlueprint<Int>,
                    auditNode: LazyValue<Int>
                ): Int {
                    var triggered = false
                    blueprint.collect { item ->
                        if (item == 5) triggered = true
                    }
                    val out = if (triggered) auditNode.await() else 0
                    finalWindow = blueprint.currentWindowSize
                    return out
                }

                @Cascade
                suspend fun outerOrchestrator(
                    blueprint: WarmStreamBlueprint<Int>,
                    auditNode: LazyValue<Int>
                ): Int {
                    return innerStreamProcessor(blueprint, auditNode)
                }

                suspend fun execute(): Int = cascadeWithContext { ctx ->
                    val bp = ctx.memoizeStream(key = 600, location = "NestedTier3.kt:1") {
                        warmStream { emit ->
                            for (i in 0 until 80) {
                                delay(1)
                                emit(i)
                            }
                        }
                    }
                    val audit = ctx.node(
                        key = 601,
                        location = "NestedTier3.kt:2",
                        onReserveTickets = { listOf(bp.registerConsumer()) }
                    ) { tickets ->
                        auditStartTime.compareAndSet(-1, clock().toInt())
                        delay(10)
                        @Suppress("UNCHECKED_CAST")
                        val c = (tickets[0] as StreamTicket<Int>).openCursor(ctx)
                        try { c.collectToList().size } finally { c.close() }
                    }
                    outerOrchestrator(bp, audit)
                }
            }
            """.trimIndent(),
            fileName = "NestedTier3Sample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.ir.nested.NestedTier3Sample")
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
        val finalWindow = clazz.getMethod("getFinalWindow").invoke(instance) as Int

        assertEquals(80, out)
        assertEquals(6, auditStartTime.get(), "Nested @Cascade Tier-3 latch must fire at item #5 (T=6ms)")
        assertEquals(0, finalWindow, "Buffer must flush to 0 after nested @Cascade completes")
    }
}
