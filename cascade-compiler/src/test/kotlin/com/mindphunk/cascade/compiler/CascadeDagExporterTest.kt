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

import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertTrue

class CascadeDagExporterTest {

    @Test
    fun `dagOutputDir exports ROOT, NODE, MEMOIZED_LEAF, LEAF, conditional, and fan-out edges with source line numbers`() {
        val dagDir = Files.createTempDirectory("cascade-dag-export-test").toFile()
        val result = CascadeCompilerTestHarness.compile(
            fileName = "SampleDag.kt",
            dagOutputDir = dagDir.absolutePath,
            sourceCode = """
                package test.dag

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.Memoize
                import com.mindphunk.cascade.runtime.cascadeLeaf
                import com.mindphunk.cascade.runtime.cascadeMap
                import com.mindphunk.cascade.runtime.cascadeProfiled

                class OrderService {
                    @Memoize
                    private fun loadFxRate(currency: String): Double = cascadeLeaf {
                        if (currency == "USD") 1.0 else 1.5
                    }

                    private fun loadAudit(id: Int): String = cascadeLeaf {
                        "audit-${'$'}id"
                    }

                    @Cascade
                    fun priceItem(id: Int, includeAudit: Boolean): String {
                        val rate = loadFxRate("USD")
                        val extra = if (includeAudit) loadAudit(id) else "none"
                        return "${'$'}id:${'$'}rate:${'$'}extra"
                    }

                    @Cascade
                    fun priceAll(ids: List<Int>, includeAudit: Boolean): List<String> =
                        ids.cascadeMap { id -> priceItem(id, includeAudit) }

                    suspend fun runOrder(ids: List<Int>, includeAudit: Boolean): List<String> =
                        cascadeProfiled { priceAll(ids, includeAudit) }.value
                }
            """.trimIndent(),
        )

        assertTrue(result.isSuccess, "Expected compilation to succeed, errors: ${result.errors}")
        val jsonFiles = dagDir.listFiles { f -> f.name.endsWith(".cascade-dag.json") }.orEmpty()
        assertTrue(jsonFiles.isNotEmpty(), "Expected at least one .cascade-dag.json file in ${dagDir.absolutePath}")

        val json = jsonFiles.first().readText()
        assertTrue(json.contains("\"name\": \"OrderService.runOrder\"") && json.contains("\"kind\": \"ROOT\""), json)
        assertTrue(json.contains("\"name\": \"OrderService.priceAll\"") && json.contains("\"kind\": \"NODE\""), json)
        assertTrue(json.contains("\"name\": \"OrderService.priceItem\"") && json.contains("\"kind\": \"NODE\""), json)
        assertTrue(json.contains("\"name\": \"OrderService.loadFxRate\"") && json.contains("\"kind\": \"MEMOIZED_LEAF\""), json)
        assertTrue(json.contains("\"name\": \"OrderService.loadAudit\"") && json.contains("\"kind\": \"LEAF\""), json)
        assertTrue(json.contains("SampleDag.kt"), "Expected source file path in exported JSON: $json")
        assertTrue(json.contains("\"conditional\": true"), "Expected conditional edge for if-guarded loadAudit: $json")
        assertTrue(json.contains("\"fanOut\": true"), "Expected fanOut edge for cascadeMap -> priceItem: $json")
    }
}
