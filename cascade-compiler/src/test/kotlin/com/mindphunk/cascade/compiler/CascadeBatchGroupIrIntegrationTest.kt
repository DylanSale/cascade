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
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CascadeBatchGroupIrIntegrationTest {

    @Test
    fun `IR lowers @Cascade @BatchGroup to coalesce concurrent calls into a single batch`() = runTest {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.ir

            import com.mindphunk.cascade.runtime.BatchGroup
            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade
            import com.mindphunk.cascade.runtime.cascadeWithContext
import com.mindphunk.cascade.runtime.cascadeWithContext
            import kotlinx.coroutines.async
            import kotlinx.coroutines.awaitAll
            import java.util.concurrent.CopyOnWriteArrayList
            import java.util.concurrent.atomic.AtomicInteger

            class BatchGroupSample(
                val batchInvocations: AtomicInteger,
                val batchSizes: CopyOnWriteArrayList<Int>
            ) {
                @Cascade
                @BatchGroup(groupName = "spannerProducts", windowMs = 4)
                suspend fun fetchProductBatch(ids: List<String>): Map<String, String> {
                    batchInvocations.incrementAndGet()
                    batchSizes.add(ids.size)
                    return ids.associateWith { id -> "Product-${'$'}id" }
                }

                suspend fun execute(): List<String> = cascadeWithContext { ctx ->
                    val d1 = ctx.coroutineScope.async { fetchProductBatch(listOf("p1")).getValue("p1") }
                    val d2 = ctx.coroutineScope.async { fetchProductBatch(listOf("p2")).getValue("p2") }
                    val d3 = ctx.coroutineScope.async { fetchProductBatch(listOf("p3")).getValue("p3") }
                    listOf(d1, d2, d3).awaitAll()
                }
            }
            """.trimIndent(),
            fileName = "BatchGroupSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.BatchGroupSample")
        val batchInvocations = AtomicInteger(0)
        val batchSizes = CopyOnWriteArrayList<Int>()
        val instance = clazz
            .getDeclaredConstructor(AtomicInteger::class.java, CopyOnWriteArrayList::class.java)
            .newInstance(batchInvocations, batchSizes)
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        val products = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<List<String>> { cont ->
            executeMethod.invoke(instance, cont)
        }

        assertEquals(listOf("Product-p1", "Product-p2", "Product-p3"), products)
        assertEquals(1, batchInvocations.get(), "@BatchGroup IR lowering must coalesce 3 concurrent calls into 1 batch")
        assertEquals(listOf(3), batchSizes.toList())
    }
}
