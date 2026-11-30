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

import com.mindphunk.cascade.runtime.BatchFlushReason
import com.mindphunk.cascade.runtime.CascadeProfiledResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CascadePureDagIrTest {

    @Test
    fun `non-suspending @Cascade functions run independent leaves in parallel without cascadeValue or await`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.puredag

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeGraph
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import kotlinx.coroutines.delay
                import java.util.concurrent.atomic.AtomicInteger

                class PureDashboardSample(
                    val userCalls: AtomicInteger,
                    val feedCalls: AtomicInteger,
                    val unusedCalls: AtomicInteger,
                ) {
                    // Private leaf functions are implicitly @Cascade and auto-inferred location!
                    private fun loadUser(userId: String): String = cascadeLeaf {
                        userCalls.incrementAndGet()
                        delay(80L)
                        "User(${'$'}userId)"
                    }

                    private fun loadFeed(userId: String): String = cascadeLeaf {
                        feedCalls.incrementAndGet()
                        delay(80L)
                        "Feed(${'$'}userId)"
                    }

                    private fun loadUnusedDebug(userId: String): String = cascadeLeaf {
                        unusedCalls.incrementAndGet()
                        "Debug(${'$'}userId)"
                    }

                    @Cascade
                    fun buildDashboard(userId: String): String {
                        val user = loadUser(userId)
                        val feed = loadFeed(userId)
                        val unused = loadUnusedDebug(userId)
                        return "${'$'}user + ${'$'}feed"
                    }

                    suspend fun execute(userId: String): String = cascadeGraph {
                        buildDashboard(userId)
                    }
                }
            """.trimIndent(),
            fileName = "PureDashboardSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.puredag.PureDashboardSample")
        val userCalls = AtomicInteger(0)
        val feedCalls = AtomicInteger(0)
        val unusedCalls = AtomicInteger(0)
        val instance = clazz
            .getDeclaredConstructor(AtomicInteger::class.java, AtomicInteger::class.java, AtomicInteger::class.java)
            .newInstance(userCalls, feedCalls, unusedCalls)

        val executeMethod = clazz.getMethod("execute", String::class.java, kotlin.coroutines.Continuation::class.java)
        val startMs = System.currentTimeMillis()
        val output = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            executeMethod.invoke(instance, "dylan", cont)
        }
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals("User(dylan) + Feed(dylan)", output)
        assertEquals(1, userCalls.get())
        assertEquals(1, feedCalls.get())
        assertEquals(0, unusedCalls.get(), "Unused binding in pure @Cascade function must be lazily pruned")
        assertTrue(elapsedMs < 150L, "Expected parallel execution (<150ms for two 80ms leaves), took ${elapsedMs}ms")
    }

    @Test
    fun `lazy if selector in non-suspending @Cascade prunes untaken branch and auto-populates Perfetto location`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.puredag

                import com.mindphunk.cascade.runtime.BatchLoader
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.CascadeProfiledResult
                import com.mindphunk.cascade.runtime.cascadeGraphProfiled
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.atomic.AtomicInteger

                class PureBranchAndBatchSample(
                    val batchCalls: AtomicInteger,
                    val auditCalls: AtomicInteger,
                ) {
                    private val petLoader = BatchLoader<String, String>(
                        groupName = "purePets",
                        windowMs = 60_000L,
                    ) { ids ->
                        batchCalls.incrementAndGet()
                        ids.associateWith { "Pet(${'$'}it)" }
                    }

                    @Cascade
                    fun loadPet(id: String): String = cascadeLeaf {
                        petLoader.load(id)
                    }

                    private fun loadAudit(id: String): String = cascadeLeaf {
                        auditCalls.incrementAndGet()
                        "Audit(${'$'}id)"
                    }

                    @Cascade
                    fun summarize(id1: String, id2: String, includeAudit: Boolean): String {
                        val p1 = loadPet(id1)
                        val p2 = loadPet(id2)
                        val audit = if (includeAudit) loadAudit(id1) else "no-audit"
                        return "${'$'}p1|${'$'}p2|${'$'}audit"
                    }

                    suspend fun execute(includeAudit: Boolean): CascadeProfiledResult<String> = cascadeGraphProfiled {
                        summarize("a", "b", includeAudit)
                    }
                }
            """.trimIndent(),
            fileName = "PureBranchAndBatchSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.puredag.PureBranchAndBatchSample")
        val batchCalls = AtomicInteger(0)
        val auditCalls = AtomicInteger(0)
        val instance = clazz
            .getDeclaredConstructor(AtomicInteger::class.java, AtomicInteger::class.java)
            .newInstance(batchCalls, auditCalls)
        val executeMethod = clazz.getMethod("execute", Boolean::class.javaPrimitiveType, kotlin.coroutines.Continuation::class.java)

        @Suppress("UNCHECKED_CAST")
        val withoutAudit = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<CascadeProfiledResult<String>> { cont ->
            executeMethod.invoke(instance, false, cont)
        }
        assertEquals("Pet(a)|Pet(b)|no-audit", withoutAudit.value)
        assertEquals(1, batchCalls.get(), "Both pure loadPet leaves must coalesce into 1 quiescent batch")
        assertEquals(0, auditCalls.get(), "Untaken branch of lazy if must never execute")
        assertEquals(1, withoutAudit.profile.totalBatchRounds)
        assertEquals(BatchFlushReason.QUIESCENT, withoutAudit.profile.batchRounds.single().flushReason)
        assertTrue(
            withoutAudit.profile.nodes.any { it.location == "PureBranchAndBatchSample.loadPet" },
            "cascadeLeaf must auto-infer ClassName.funName location, got: ${withoutAudit.profile.nodes.map { it.location }}",
        )

        @Suppress("UNCHECKED_CAST")
        val withAudit = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<CascadeProfiledResult<String>> { cont ->
            executeMethod.invoke(instance, true, cont)
        }
        assertEquals("Pet(a)|Pet(b)|Audit(a)", withAudit.value)
        assertEquals(2, batchCalls.get())
        assertEquals(1, auditCalls.get())
    }

    @Test
    fun `Pair, Triple, and data class projections stay lazy per-field and never evaluate unread sibling fields`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.puredag

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeGraph
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import java.util.concurrent.atomic.AtomicInteger

                data class SearchOutput(
                    val response: String,
                    val expensiveDebug: String,
                )

                class LazyStructSample(
                    val firstCalls: AtomicInteger,
                    val secondCalls: AtomicInteger,
                    val thirdCalls: AtomicInteger,
                    val debugCalls: AtomicInteger,
                ) {
                    private fun loadFirst(): String = cascadeLeaf {
                        firstCalls.incrementAndGet()
                        "FIRST"
                    }

                    private fun loadSecond(): String = cascadeLeaf {
                        secondCalls.incrementAndGet()
                        "SECOND"
                    }

                    private fun loadThird(): String = cascadeLeaf {
                        thirdCalls.incrementAndGet()
                        "THIRD"
                    }

                    private fun loadDebug(): String = cascadeLeaf {
                        debugCalls.incrementAndGet()
                        "EXPENSIVE_DEBUG"
                    }

                    @Cascade
                    fun makePair(): Pair<String, String> = loadFirst() to loadSecond()

                    @Cascade
                    fun makeTriple(): Triple<String, String, String> = Triple(loadFirst(), loadSecond(), loadThird())

                    @Cascade
                    fun runSearch(): SearchOutput = SearchOutput(
                        response = loadSecond(),
                        expensiveDebug = loadDebug(),
                    )

                    @Cascade
                    fun readOnlyPairSecond(): String {
                        val p = makePair()
                        return "got:${'$'}{p.second}"
                    }

                    @Cascade
                    fun readOnlyTripleThirdViaDestructuring(): String {
                        val (_, _, third) = makeTriple()
                        return third
                    }

                    @Cascade
                    fun readOnlySearchResponse(): String {
                        val out = runSearch()
                        return out.response
                    }

                    suspend fun execPairSecond(): String = cascadeGraph { readOnlyPairSecond() }
                    suspend fun execTripleThird(): String = cascadeGraph { readOnlyTripleThirdViaDestructuring() }
                    suspend fun execDataClassField(): String = cascadeGraph { readOnlySearchResponse() }
                }
            """.trimIndent(),
            fileName = "LazyStructSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.puredag.LazyStructSample")
        val firstCalls = AtomicInteger(0)
        val secondCalls = AtomicInteger(0)
        val thirdCalls = AtomicInteger(0)
        val debugCalls = AtomicInteger(0)
        val instance = clazz
            .getDeclaredConstructor(
                AtomicInteger::class.java,
                AtomicInteger::class.java,
                AtomicInteger::class.java,
                AtomicInteger::class.java,
            )
            .newInstance(firstCalls, secondCalls, thirdCalls, debugCalls)

        // 1. Pair: reading only `.second` must never evaluate `.first`!
        val pairMethod = clazz.getMethod("execPairSecond", kotlin.coroutines.Continuation::class.java)
        val pairOut = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            pairMethod.invoke(instance, cont)
        }
        assertEquals("got:SECOND", pairOut)
        assertEquals(0, firstCalls.get(), "Unread Pair.first must NEVER be evaluated")
        assertEquals(1, secondCalls.get())

        // 2. Triple destructuring: reading only `third` must never evaluate `first` or `second`!
        val tripleMethod = clazz.getMethod("execTripleThird", kotlin.coroutines.Continuation::class.java)
        val tripleOut = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            tripleMethod.invoke(instance, cont)
        }
        assertEquals("THIRD", tripleOut)
        assertEquals(0, firstCalls.get(), "Unread Triple.first must NEVER be evaluated")
        assertEquals(1, secondCalls.get(), "Unread Triple.second must NEVER be evaluated")
        assertEquals(1, thirdCalls.get())

        // 3. Data class multi-output pruning: reading only `out.response` must never evaluate `out.expensiveDebug`!
        val dcMethod = clazz.getMethod("execDataClassField", kotlin.coroutines.Continuation::class.java)
        val dcOut = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<String> { cont ->
            dcMethod.invoke(instance, cont)
        }
        assertEquals("SECOND", dcOut)
        assertEquals(0, debugCalls.get(), "Unread data class field expensiveDebug must NEVER be evaluated")
    }

    @Test
    fun `FIR enforces explicit @Cascade on public cascadeLeaf APIs and expression-body-only placement`() {
        val publicWithoutAnnotation = CascadeCompilerTestHarness.compile(
            """
            package test.puredag.fir

            import com.mindphunk.cascade.runtime.cascadeLeaf

            class BadPublicLeaf {
                fun loadPublic(): String = cascadeLeaf { "nope" }
            }
            """.trimIndent(),
            fileName = "BadPublicLeaf.kt",
        )
        assertFalse(publicWithoutAnnotation.isSuccess, "Public '= cascadeLeaf { ... }' without @Cascade must fail FIR")
        assertTrue(
            publicWithoutAnnotation.errors.any { it.message.contains("explicitly annotated with @Cascade") },
            "Expected PUBLIC_CASCADE_LEAF_REQUIRES_ANNOTATION, got: ${publicWithoutAnnotation.errors}",
        )

        val nestedInBlock = CascadeCompilerTestHarness.compile(
            """
            package test.puredag.fir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf

            class BadNestedLeaf {
                @Cascade
                fun loadNested(): String {
                    val x = cascadeLeaf { "nope" }
                    return x
                }
            }
            """.trimIndent(),
            fileName = "BadNestedLeaf.kt",
        )
        assertFalse(nestedInBlock.isSuccess, "cascadeLeaf inside block statement must fail FIR")
        assertTrue(
            nestedInBlock.errors.any { it.message.contains("single top-level expression body") },
            "Expected CASCADE_LEAF_MUST_BE_EXPRESSION_BODY, got: ${nestedInBlock.errors}",
        )
    }
}
