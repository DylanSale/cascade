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
import kotlin.test.Test
import kotlin.test.assertEquals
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
                    @Cascade
                    fun loadUser(userId: String): String = cascadeLeaf("loadUser") {
                        userCalls.incrementAndGet()
                        delay(80L)
                        "User(${'$'}userId)"
                    }

                    @Cascade
                    fun loadFeed(userId: String): String = cascadeLeaf("loadFeed") {
                        feedCalls.incrementAndGet()
                        delay(80L)
                        "Feed(${'$'}userId)"
                    }

                    @Cascade
                    fun loadUnusedDebug(userId: String): String = cascadeLeaf("unusedDebug") {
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
        val userCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val feedCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val unusedCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val instance = clazz
            .getDeclaredConstructor(
                java.util.concurrent.atomic.AtomicInteger::class.java,
                java.util.concurrent.atomic.AtomicInteger::class.java,
                java.util.concurrent.atomic.AtomicInteger::class.java,
            )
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
    fun `lazy if selector in non-suspending @Cascade prunes untaken branch and supports BatchLoader profiling`() = runBlocking(Dispatchers.Default) {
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
                    fun loadPet(id: String): String = cascadeLeaf("loadPet") {
                        petLoader.load(id)
                    }

                    @Cascade
                    fun loadAudit(id: String): String = cascadeLeaf("loadAudit") {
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
        val batchCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val auditCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val instance = clazz
            .getDeclaredConstructor(
                java.util.concurrent.atomic.AtomicInteger::class.java,
                java.util.concurrent.atomic.AtomicInteger::class.java,
            )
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

        @Suppress("UNCHECKED_CAST")
        val withAudit = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<CascadeProfiledResult<String>> { cont ->
            executeMethod.invoke(instance, true, cont)
        }
        assertEquals("Pet(a)|Pet(b)|Audit(a)", withAudit.value)
        assertEquals(2, batchCalls.get(), "Second graph run coalesces into 1 additional batch")
        assertEquals(1, auditCalls.get(), "Taken branch of lazy if must execute once")
    }
}
