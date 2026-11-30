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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CascadeDeterministicBatchingIrTest {

    @Test
    fun `compiled @Cascade function with hoisted cascadeValue nodes and BatchLoader flushes in 0ms on quiescence`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.ir

                import com.mindphunk.cascade.runtime.BatchLoader
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue
                import java.util.concurrent.CopyOnWriteArrayList
                import java.util.concurrent.atomic.AtomicInteger

                class SingleKeyBatchSample(
                    val batchInvocations: AtomicInteger,
                    val batchSizes: CopyOnWriteArrayList<Int>,
                ) {
                    private val userLoader = BatchLoader<String, String>(
                        groupName = "compiledUsers",
                        windowMs = 60_000L,
                    ) { ids ->
                        batchInvocations.incrementAndGet()
                        batchSizes.add(ids.size)
                        ids.associateWith { "User-${'$'}it" }
                    }

                    @Cascade
                    suspend fun fetchUser(id: String): String = userLoader.load(id)

                    @Cascade
                    suspend fun loadTeam(): List<String> {
                        val a = cascadeValue { fetchUser("alice") }
                        val b = cascadeValue { fetchUser("bob") }
                        val c = cascadeValue { fetchUser("carol") }
                        return listOf(a.await(), b.await(), c.await())
                    }

                    suspend fun execute(): List<String> = cascade {
                        loadTeam()
                    }
                }
            """.trimIndent(),
            fileName = "SingleKeyBatchSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.SingleKeyBatchSample")
        val batchInvocations = AtomicInteger(0)
        val batchSizes = CopyOnWriteArrayList<Int>()
        val instance = clazz
            .getDeclaredConstructor(AtomicInteger::class.java, CopyOnWriteArrayList::class.java)
            .newInstance(batchInvocations, batchSizes)
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val team = withTimeout(2_000L) {
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<List<String>> { cont ->
                executeMethod.invoke(instance, cont)
            }
        }

        assertEquals(listOf("User-alice", "User-bob", "User-carol"), team)
        assertEquals(1, batchInvocations.get(), "Compiled @Cascade wave must flush deterministically in 1 batch")
        assertEquals(listOf(3), batchSizes.toList())
    }

    @Test
    fun `compiled @Cascade @BatchGroup with 60s windowMs flushes immediately when hoisted wave reaches quiescence`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.ir

                import com.mindphunk.cascade.runtime.BatchGroup
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeValue
                import java.util.concurrent.CopyOnWriteArrayList
                import java.util.concurrent.atomic.AtomicInteger

                class QuiescentBatchGroupSample(
                    val batchInvocations: AtomicInteger,
                    val batchSizes: CopyOnWriteArrayList<Int>,
                ) {
                    @Cascade
                    @BatchGroup(groupName = "quiescentItems", windowMs = 60_000L)
                    suspend fun fetchItems(ids: List<String>): Map<String, String> {
                        batchInvocations.incrementAndGet()
                        batchSizes.add(ids.size)
                        return ids.associateWith { "Item-${'$'}it" }
                    }

                    @Cascade
                    suspend fun loadOrder(): List<String> {
                        val x = cascadeValue { fetchItems(listOf("i1")).getValue("i1") }
                        val y = cascadeValue { fetchItems(listOf("i2")).getValue("i2") }
                        return listOf(x.await(), y.await())
                    }

                    suspend fun execute(): List<String> = cascade {
                        loadOrder()
                    }
                }
            """.trimIndent(),
            fileName = "QuiescentBatchGroupSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.QuiescentBatchGroupSample")
        val batchInvocations = AtomicInteger(0)
        val batchSizes = CopyOnWriteArrayList<Int>()
        val instance = clazz
            .getDeclaredConstructor(AtomicInteger::class.java, CopyOnWriteArrayList::class.java)
            .newInstance(batchInvocations, batchSizes)
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val items = withTimeout(2_000L) {
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<List<String>> { cont ->
                executeMethod.invoke(instance, cont)
            }
        }

        assertEquals(listOf("Item-i1", "Item-i2"), items)
        assertEquals(1, batchInvocations.get(), "@BatchGroup hoisted wave must flush in 1 batch without waiting 60s")
        assertEquals(listOf(2), batchSizes.toList())
    }
}
