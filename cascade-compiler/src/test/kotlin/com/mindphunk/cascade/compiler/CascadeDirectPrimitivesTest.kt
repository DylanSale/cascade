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

import com.mindphunk.cascade.runtime.CascadeProfiledResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies that GraphContext-backed Cascade primitives (`BatchLoader.load`, `BatchLoader.loadAll`,
 * `cascadeBatch`, `cascadeBatchAll`, `WarmStream.collectToList`, and `@Cascade randomAccessStream`)
 * are first-class `@Cascade` functions callable directly inside `@Cascade` DAGs without
 * `cascadeLeaf { ... }` wrappers, and are rejected by FIR outside a Cascade context.
 */
class CascadeDirectPrimitivesTest {

    @Test
    fun `BatchLoader load and loadAll work directly in @Cascade with coalescing, memoization, and pruning`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.direct

                import com.mindphunk.cascade.runtime.BatchLoader
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.CascadeProfiledResult
                import com.mindphunk.cascade.runtime.cascadeMap
                import com.mindphunk.cascade.runtime.cascadeProfiled
                import java.util.concurrent.atomic.AtomicInteger

                class DirectBatchLoaderSample(
                    val batchCalls: AtomicInteger,
                    val keyFetches: AtomicInteger,
                ) {
                    private val userLoader = BatchLoader<String, String>(
                        groupName = "directUsers",
                        windowMs = 60_000L,
                    ) { ids ->
                        batchCalls.incrementAndGet()
                        ids.associateWith { id ->
                            keyFetches.incrementAndGet()
                            "User(${'$'}id)"
                        }
                    }

                    @Cascade
                    fun hydratePair(id1: String, id2: String, includeExtra: Boolean): String {
                        val a = userLoader.load(id1)
                        val b = userLoader.load(id2)
                        val dup = userLoader.load(id1)
                        val extra = if (includeExtra) userLoader.load("extra") else "pruned"
                        return "${'$'}a|${'$'}b|${'$'}dup|${'$'}extra"
                    }

                    @Cascade
                    fun hydrateList(ids: List<String>): List<String> = ids.cascadeMap { id ->
                        userLoader.load(id)
                    }

                    @Cascade
                    fun hydrateAll(ids: List<String>): Map<String, String> = userLoader.loadAll(ids)

                    suspend fun runPair(includeExtra: Boolean): CascadeProfiledResult<String> = cascadeProfiled {
                        hydratePair("u1", "u2", includeExtra)
                    }

                    suspend fun runAll(ids: List<String>): Map<String, String> = cascadeProfiled {
                        hydrateAll(ids)
                    }.value
                }
            """.trimIndent(),
            fileName = "DirectBatchLoaderSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val batchCalls = AtomicInteger(0)
        val keyFetches = AtomicInteger(0)
        val cls = result.loadClass("test.direct.DirectBatchLoaderSample")
        val instance = cls.getConstructor(AtomicInteger::class.java, AtomicInteger::class.java)
            .newInstance(batchCalls, keyFetches)

        val runPair = cls.getMethod("runPair", Boolean::class.javaPrimitiveType, kotlin.coroutines.Continuation::class.java)

        @Suppress("UNCHECKED_CAST")
        val profiled = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<CascadeProfiledResult<String>> { cont ->
            runPair.invoke(instance, false, cont)
        }

        assertEquals("User(u1)|User(u2)|User(u1)|pruned", profiled.value)
        assertEquals(1, batchCalls.get(), "Direct BatchLoader.load calls must coalesce into 1 batch RPC")
        assertEquals(2, keyFetches.get(), "Duplicate key 'u1' must be memoized and pruned 'extra' must not run")
        assertTrue(profiled.profile.totalMemoHits >= 1, "Expected at least 1 memo hit for duplicate BatchLoader.load(u1)")

        val runAll = cls.getMethod("runAll", List::class.java, kotlin.coroutines.Continuation::class.java)

        @Suppress("UNCHECKED_CAST")
        val mapRes = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Map<String, String>> { cont ->
            runAll.invoke(instance, listOf("x", "y"), cont)
        }
        assertEquals(mapOf("x" to "User(x)", "y" to "User(y)"), mapRes)
    }

    @Test
    fun `cascadeBatch and cascadeBatchAll work directly in @Cascade without cascadeLeaf`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.direct

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeBatch
                import com.mindphunk.cascade.runtime.cascadeBatchAll
                import java.util.concurrent.atomic.AtomicInteger

                class DirectCascadeBatchSample(
                    val batchCalls: AtomicInteger,
                ) {
                    @Cascade
                    fun fetchItem(key: String): String = cascadeBatch("items", key, windowMs = 60_000L) { keys ->
                        batchCalls.incrementAndGet()
                        keys.associateWith { "Item(${'$'}it)" }
                    }

                    @Cascade
                    fun fetchAll(keys: List<String>): Map<String, String> = cascadeBatchAll("itemsAll", keys, windowMs = 60_000L) { ks ->
                        ks.associateWith { "All(${'$'}it)" }
                    }

                    suspend fun runSingle(): String = cascade {
                        val a = fetchItem("k1")
                        val b = fetchItem("k2")
                        val dup = fetchItem("k1")
                        "${'$'}a|${'$'}b|${'$'}dup"
                    }

                    suspend fun runAll(): Map<String, String> = cascade {
                        fetchAll(listOf("m1", "m2"))
                    }
                }
            """.trimIndent(),
            fileName = "DirectCascadeBatchSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val batchCalls = AtomicInteger(0)
        val cls = result.loadClass("test.direct.DirectCascadeBatchSample")
        val instance = cls.getConstructor(AtomicInteger::class.java).newInstance(batchCalls)

        val runSingle = cls.getMethod("runSingle", kotlin.coroutines.Continuation::class.java)
        val singleOut = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            runSingle.invoke(instance, cont)
        }
        assertEquals("Item(k1)|Item(k2)|Item(k1)", singleOut)
        assertEquals(1, batchCalls.get(), "Direct cascadeBatch calls must coalesce into 1 batch")

        val runAll = cls.getMethod("runAll", kotlin.coroutines.Continuation::class.java)

        @Suppress("UNCHECKED_CAST")
        val allOut = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Map<String, String>> { cont ->
            runAll.invoke(instance, cont)
        }
        assertEquals(mapOf("m1" to "All(m1)", "m2" to "All(m2)"), allOut)
    }

    @Test
    fun `WarmStream collectToList and @Cascade randomAccessStream work directly without cascadeLeaf`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.direct

                import com.mindphunk.cascade.runtime.BatchLoader
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.WarmStream
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.collectToList
                import com.mindphunk.cascade.runtime.randomAccessStream
                import com.mindphunk.cascade.runtime.tapWithLazy
                import java.util.concurrent.atomic.AtomicInteger

                class DirectStreamSample(
                    val batchCalls: AtomicInteger,
                    val fetchCount: AtomicInteger,
                ) {
                    private val catalogLoader = BatchLoader<Int, String>(
                        groupName = "directCatalog",
                        windowMs = 60_000L,
                    ) { indices ->
                        batchCalls.incrementAndGet()
                        indices.associateWith { idx ->
                            fetchCount.incrementAndGet()
                            "item-${'$'}idx"
                        }
                    }

                    @Cascade
                    fun openPage(offset: Int, limit: Int): WarmStream<String> =
                        randomAccessStream(size = 1_000) { idx ->
                            catalogLoader.load(idx)
                        }.skip(offset).take(limit)

                    suspend fun runPage(offset: Int, limit: Int): List<String> = cascade {
                        openPage(offset, limit).collectToList()
                    }
                }
            """.trimIndent(),
            fileName = "DirectStreamSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val batchCalls = AtomicInteger(0)
        val fetchCount = AtomicInteger(0)
        val cls = result.loadClass("test.direct.DirectStreamSample")
        val instance = cls.getConstructor(AtomicInteger::class.java, AtomicInteger::class.java)
            .newInstance(batchCalls, fetchCount)

        val runPage = cls.getMethod("runPage", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, kotlin.coroutines.Continuation::class.java)

        @Suppress("UNCHECKED_CAST")
        val page = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<List<String>> { cont ->
            runPage.invoke(instance, 990, 5, cont)
        }
        assertEquals(listOf("item-990", "item-991", "item-992", "item-993", "item-994"), page)
        assertEquals(1, batchCalls.get(), "Direct @Cascade randomAccessStream must coalesce into 1 batch RPC")
        assertEquals(5, fetchCount.get(), "O(1) skip(990).take(5) must only fetch 5 items")
    }

    @Test
    fun `FIR rejects direct BatchLoader load, cascadeBatch, and collectToList outside @Cascade context`() {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.direct

                import com.mindphunk.cascade.runtime.BatchLoader
                import com.mindphunk.cascade.runtime.WarmStream
                import com.mindphunk.cascade.runtime.cascadeBatch
                import com.mindphunk.cascade.runtime.collectToList

                class OutsideContextSample {
                    private val loader = BatchLoader<String, String>("outside") { keys -> keys.associateWith { it } }

                    fun badLoad(): String = loader.load("a")
                    fun badBatch(): String = cascadeBatch("g", "a") { keys -> keys.associateWith { it } }
                    fun badCollect(s: WarmStream<Int>): List<Int> = s.collectToList()
                }
            """.trimIndent(),
            fileName = "OutsideContextSample.kt",
        )

        assertFalse(result.isSuccess, "Expected FIR to reject direct @Cascade primitive calls outside Cascade context")
        assertTrue(
            result.errors.count { it.message.contains("@Cascade") } >= 3,
            "Expected 3 CASCADE_CALL_OUTSIDE_CONTEXT errors, got: ${result.errors}",
        )
    }

    @Test
    fun `randomAccessStreamSuspend works with external suspend RPCs and skip-take`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.direct

                import com.mindphunk.cascade.runtime.WarmStream
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.collectToList
                import com.mindphunk.cascade.runtime.randomAccessStreamSuspend
                import kotlinx.coroutines.delay
                import java.util.concurrent.atomic.AtomicInteger

                class SuspendStreamSample(
                    val fetchCount: AtomicInteger,
                ) {
                    private suspend fun fetchExternalRpc(idx: Int): String {
                        fetchCount.incrementAndGet()
                        delay(1L)
                        return "rpc-${'$'}idx"
                    }

                    private fun openStream(offset: Int, limit: Int): WarmStream<String> =
                        randomAccessStreamSuspend(size = 1_000) { idx ->
                            fetchExternalRpc(idx)
                        }.skip(offset).take(limit)

                    suspend fun runPage(offset: Int, limit: Int): List<String> = cascade {
                        openStream(offset, limit).collectToList()
                    }
                }
            """.trimIndent(),
            fileName = "SuspendStreamSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val fetchCount = AtomicInteger(0)
        val cls = result.loadClass("test.direct.SuspendStreamSample")
        val instance = cls.getConstructor(AtomicInteger::class.java).newInstance(fetchCount)
        val runPage = cls.getMethod("runPage", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, kotlin.coroutines.Continuation::class.java)

        @Suppress("UNCHECKED_CAST")
        val page = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<List<String>> { cont ->
            runPage.invoke(instance, 500, 3, cont)
        }
        assertEquals(listOf("rpc-500", "rpc-501", "rpc-502"), page)
        assertEquals(3, fetchCount.get(), "randomAccessStreamSuspend.skip(500).take(3) must only fetch 3 items")
    }

    @Test
    fun `Lean 4 verifyIr machine-checks direct BatchLoader, cascadeBatch, collectToList, and @Cascade randomAccessStream`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.direct

                import com.mindphunk.cascade.runtime.BatchLoader
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeBatch
                import com.mindphunk.cascade.runtime.collectToList
                import com.mindphunk.cascade.runtime.randomAccessStream

                class VerifiedDirectPrimitives {
                    private val loader = BatchLoader<Int, String>("verified", windowMs = 60_000L) { ids ->
                        ids.associateWith { "v${'$'}it" }
                    }

                    @Cascade
                    fun pipeline(offset: Int, limit: Int): Pair<List<String>, String> {
                        val page = randomAccessStream(size = 100) { idx ->
                            loader.load(idx)
                        }.skip(offset).take(limit).collectToList()
                        val tag = cascadeBatch("tags", "t1", windowMs = 60_000L) { ks ->
                            ks.associateWith { "tag:${'$'}it" }
                        }
                        return page to tag
                    }

                    suspend fun execute(): Pair<List<String>, String> = cascade {
                        pipeline(10, 2)
                    }
                }
            """.trimIndent(),
            fileName = "VerifiedDirectPrimitives.kt",
            verifyIr = true,
        )

        assertTrue(result.isSuccess, "Expected Lean 4 verifyIr=true to succeed, errors: ${result.errors}")
        val cls = result.loadClass("test.direct.VerifiedDirectPrimitives")
        val instance = cls.getDeclaredConstructor().newInstance()
        val execute = cls.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        @Suppress("UNCHECKED_CAST")
        val out = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Pair<List<String>, String>> { cont ->
            execute.invoke(instance, cont)
        }
        assertEquals(listOf("v10", "v11") to "tag:t1", out)
    }
}
