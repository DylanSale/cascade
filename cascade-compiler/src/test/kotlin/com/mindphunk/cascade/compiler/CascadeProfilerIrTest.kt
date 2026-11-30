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

class CascadeProfilerIrTest {

    @Test
    fun `compiled cascadeProfiled captures @Memoize hits and misses, quiescent batch rounds, and Perfetto JSON`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            """
                package test.ir

                import com.mindphunk.cascade.runtime.BatchLoader
                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.CascadeProfiledResult
                import com.mindphunk.cascade.runtime.Memoize
                import com.mindphunk.cascade.runtime.cascadeProfiled
                import com.mindphunk.cascade.runtime.cascadeValue
                import kotlinx.coroutines.delay

                class ProfiledPipelineSample {
                    private val itemLoader = BatchLoader<String, String>(
                        groupName = "profiledItems",
                        windowMs = 60_000L,
                    ) { ids ->
                        delay(15L)
                        ids.associateWith { "Item-${'$'}it" }
                    }

                    @Cascade
                    @Memoize
                    suspend fun computeConfig(env: String): String {
                        delay(10L)
                        return "cfg-${'$'}env"
                    }

                    @Cascade
                    suspend fun runGraph(): String {
                        val c1 = cascadeValue(location = "cfg1") { computeConfig("prod") }
                        val c2 = cascadeValue(location = "cfg2") { computeConfig("prod") }
                        val i1 = cascadeValue(location = "item1") { itemLoader.load("k1") }
                        val i2 = cascadeValue(location = "item2") { itemLoader.load("k2") }
                        return "${'$'}{c1.await()}|${'$'}{c2.await()}|${'$'}{i1.await()}|${'$'}{i2.await()}"
                    }

                    suspend fun execute(): CascadeProfiledResult<String> = cascadeProfiled {
                        runGraph()
                    }
                }
            """.trimIndent(),
            fileName = "ProfiledPipelineSample.kt",
        )

        assertTrue(result.isSuccess, "Compilation failed: ${result.errors}")

        val clazz = result.loadClass("test.ir.ProfiledPipelineSample")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)

        @Suppress("UNCHECKED_CAST")
        val profiled = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<CascadeProfiledResult<String>> { cont ->
            executeMethod.invoke(instance, cont)
        }

        assertEquals("cfg-prod|cfg-prod|Item-k1|Item-k2", profiled.value)
        val report = profiled.profile
        assertEquals(1, report.totalMemoMisses, "computeConfig('prod') must compute once (1 miss)")
        assertEquals(1, report.totalMemoHits, "Second concurrent computeConfig('prod') must hit memo cache")
        assertEquals(1, report.totalBatchRounds, "Both itemLoader calls must coalesce into 1 quiescent batch")
        assertEquals(BatchFlushReason.QUIESCENT, report.batchRounds.single().flushReason)
        assertEquals(2, report.batchRounds.single().keyCount)
        assertTrue(report.criticalPathSpanIds.isNotEmpty(), "Critical path must be non-empty")

        val json = report.toPerfettoJson()
        assertTrue(json.contains("\"cat\":\"cascade.memo\""))
        assertTrue(json.contains("\"cat\":\"cascade.batch\""))
        assertTrue(json.contains("\"cat\":\"cascade.critical\""))
    }
}
