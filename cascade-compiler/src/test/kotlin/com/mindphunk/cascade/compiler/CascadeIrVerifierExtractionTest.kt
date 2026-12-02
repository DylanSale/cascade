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

import com.mindphunk.cascade.compiler.ir.CascadeIrVerifier
import com.mindphunk.cascade.compiler.ir.ExtractedFnObl
import com.mindphunk.cascade.compiler.ir.ExtractedModuleObl
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CascadeIrVerifierExtractionTest {

    @Test
    fun `IR cycle detector rejects cross-file mutual recursion through cascadeMap lambda`() {
        val result = CascadeCompilerTestHarness.compile(
            fileName = "CycleA.kt",
            sourceCode = """
                package test.cycle

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascadeMap

                @Cascade
                fun cycleA(xs: List<Int>): List<Int> = xs.cascadeMap { x -> cycleB(x) }
            """.trimIndent(),
            extraSources = mapOf(
                "CycleB.kt" to """
                    package test.cycle

                    import com.mindphunk.cascade.runtime.Cascade

                    @Cascade
                    fun cycleB(x: Int): Int = cycleA(listOf(x)).first()
                """.trimIndent(),
            ),
        )
        assertFalse(result.isSuccess, "Cross-file mutual recursion through cascadeMap lambda must be rejected")
        assertTrue(
            result.errors.any { it.message.contains("Recursive") || it.message.contains("cycle") },
            "Expected cycle error, got: ${result.errors}",
        )
    }

    @Test
    fun `renderLeanCertificate sanitizes newlines in function names`() {
        val verifier = CascadeIrVerifier(leanBinary = null, leanProofDir = null)
        val obl = ExtractedModuleObl(
            numFuncs = 1,
            callEdges = emptyList(),
            funcRanks = listOf(1),
            functions = listOf(
                ExtractedFnObl(
                    name = "bad\naxiom cheat : False",
                    isNonSuspend = true,
                    returnsLazyValue = true,
                    hasContextParam = true,
                    hasKeyParam = true,
                    origParamCount = 0,
                    liftedLazyParamCount = 0,
                    numVars = 0,
                    varRanks = emptyList(),
                    nodes = emptyList(),
                    lazyProducts = emptyList(),
                    memo = null,
                ),
            ),
        )
        val rendered = verifier.renderLeanCertificate(obl)
        assertFalse(
            rendered.lines().any { it.trimStart().startsWith("axiom cheat") },
            "Newline in function name must not inject Lean top-level syntax:\n$rendered",
        )
    }

    @Test
    fun `verifyIr extracts non-empty LazyProduct projectedIndices, nested branch nodes, and implicit cascadeLeaf memo obligations`() {
        val dumpFile = Files.createTempFile("cascade_cert_dump_", ".lean").toFile()
        dumpFile.delete()
        val prevDump = System.getProperty("cascade.verifyIr.dumpFile")
        System.setProperty("cascade.verifyIr.dumpFile", dumpFile.absolutePath)
        try {
            val result = CascadeCompilerTestHarness.compile(
                fileName = "VerifyExtractionSample.kt",
                verifyIr = true,
                sourceCode = """
                    package test.verifyextract

                    import com.mindphunk.cascade.runtime.Cascade
                    import com.mindphunk.cascade.runtime.cascade
                    import com.mindphunk.cascade.runtime.cascadeLeaf

                    data class Tri(val a: Int, val b: Int, val c: Int)

                    class ExtractionSample {
                        private fun leafA(x: Int): Int = cascadeLeaf { x + 1 }
                        private fun leafB(): Int = cascadeLeaf { 2 }
                        private fun leafC(): Int = cascadeLeaf { 3 }

                        @Cascade
                        fun makeTri(x: Int): Tri = Tri(leafA(x), leafB(), leafC())

                        @Cascade
                        fun pick(x: Int, flag: Boolean): Int {
                            val tri = makeTri(x)
                            val picked = if (flag) {
                                tri.c + 10
                            } else {
                                tri.a + 20
                            }
                            return picked
                        }

                        suspend fun run(x: Int, flag: Boolean): Int = cascade { pick(x, flag) }
                    }
                """.trimIndent(),
            )
            assertTrue(result.isSuccess, "Expected verifyIr=true compilation to succeed, errors: ${result.errors}")
            assertTrue(dumpFile.isFile, "Expected Lean certificate dump file to be written at ${dumpFile.absolutePath}")
            val cert = dumpFile.readText()

            // 1. projectLazyField extraction must capture real indices 0 (tri.a) and 2 (tri.c), NOT empty []!
            assertTrue(
                cert.contains("projectedIndices := [0]") ||
                    cert.contains("projectedIndices := [2]") ||
                    cert.contains("projectedIndices := [0, 2]") ||
                    cert.contains("projectedIndices := [2, 0]"),
                "Expected non-empty projectedIndices extracted from tri.a / tri.c, got:\n$cert",
            )
            // 2. Implicit private cascadeLeaf functions are auto-memoized and must emit `memo := some ...`
            assertTrue(
                cert.contains("memo := some { expectedArgCount := 2, allReturnsWrapped := true, actualArgCounts := [2] }"),
                "Expected implicit cascadeLeaf leafA(x) to emit receiver+param memo obligation, got:\n$cert",
            )
            // 3. Nested branch nodes inside `if` must be extracted (not skipped by visitSimpleFunction)
            assertTrue(
                cert.contains("condOnlyAwaitedDeps := ["),
                "Expected conditional-only awaits extracted for `pick`, got:\n$cert",
            )
        } finally {
            if (prevDump == null) {
                System.clearProperty("cascade.verifyIr.dumpFile")
            } else {
                System.setProperty("cascade.verifyIr.dumpFile", prevDump)
            }
            dumpFile.delete()
        }
    }
}
