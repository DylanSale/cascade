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
import com.mindphunk.cascade.compiler.ir.ExtractedLazyProductObl
import com.mindphunk.cascade.compiler.ir.ExtractedMemoObl
import com.mindphunk.cascade.compiler.ir.ExtractedModuleObl
import com.mindphunk.cascade.compiler.ir.ExtractedNodeObl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CascadeLeanVerifyIrTest {

    private fun newVerifier(): CascadeIrVerifier = CascadeIrVerifier(
        leanBinary = System.getProperty("cascade.lean.binary"),
        leanProofDir = System.getProperty("cascade.lean.proof.dir"),
    )

    private fun validBaseFn(
        name: String = "f",
        origParamCount: Int = 1,
        liftedLazyParamCount: Int = 1,
        numVars: Int = 3,
        varRanks: List<Int> = listOf(1, 2, 3),
        nodes: List<ExtractedNodeObl> = listOf(
            ExtractedNodeObl(
                nodeId = 2,
                prefetchDeps = listOf(0, 1),
                uncondAwaitedDeps = listOf(0, 1),
                condOnlyAwaitedDeps = emptyList(),
            ),
        ),
        lazyProducts: List<ExtractedLazyProductObl> = emptyList(),
        memo: ExtractedMemoObl? = null,
    ): ExtractedFnObl = ExtractedFnObl(
        name = name,
        isNonSuspend = true,
        returnsLazyValue = true,
        hasContextParam = true,
        hasKeyParam = true,
        origParamCount = origParamCount,
        liftedLazyParamCount = liftedLazyParamCount,
        numVars = numVars,
        varRanks = varRanks,
        nodes = nodes,
        lazyProducts = lazyProducts,
        memo = memo,
    )

    @Test
    fun `verifyIr=true invokes Lean 4 pure_dag_verify to machine-check real extracted IR across leaves, LazyProduct, when, and @Memoize`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.lean

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.Memoize
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                data class TripleBox(val a: Int, val b: Int, val c: Int)

                class LeanVerifiedDag {
                    @Cascade
                    @Memoize
                    fun loadA(seed: Int): Int = cascadeLeaf { seed + 10 }

                    private fun loadB(): Int = cascadeLeaf { 22 }
                    private fun loadExpensive(): Int = cascadeLeaf { 999 }

                    @Cascade
                    fun buildBox(seed: Int): TripleBox {
                        val a = loadA(seed)
                        val b = loadB()
                        val c = loadExpensive()
                        return TripleBox(a, b, c)
                    }

                    @Cascade
                    fun compute(seed: Int, useExpensive: Boolean): Int {
                        val box = buildBox(seed)
                        val p = box.a to box.b
                        return if (useExpensive) {
                            box.c
                        } else {
                            p.first + p.second
                        }
                    }

                    suspend fun execute(seed: Int, useExpensive: Boolean): Int = cascade {
                        compute(seed, useExpensive)
                    }
                }
            """.trimIndent(),
            fileName = "LeanVerifiedDag.kt",
            verifyIr = true,
        )

        assertTrue(result.isSuccess, "Lean 4 verifyIr compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.lean.LeanVerifiedDag")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val executeMethod = clazz.getMethod(
            "execute",
            Int::class.java,
            Boolean::class.java,
            kotlin.coroutines.Continuation::class.java,
        )
        val answer = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
            executeMethod.invoke(instance, 10, false, cont)
        }
        assertEquals(42, answer)
    }

    @Test
    fun `Lean 4 pure_dag_verify rejects cyclic module call graph`() {
        val verifier = newVerifier()
        val edges = listOf(0 to 1, 1 to 0)
        val cyclicObl = ExtractedModuleObl(
            numFuncs = 2,
            callEdges = edges,
            funcRanks = verifier.computeTopologicalRanks(2, edges),
            functions = listOf(validBaseFn("f0"), validBaseFn("f1")),
        )
        val err = assertFailsWith<IllegalStateException> {
            verifier.verifyObligations(cyclicObl)
        }
        assertTrue(err.message.orEmpty().contains("pure_dag_verify failed"), "Unexpected error: ${err.message}")
    }

    @Test
    fun `Lean 4 pure_dag_verify rejects speculative prefetch of conditional-only branch dependency`() {
        val verifier = newVerifier()
        val badNode = ExtractedNodeObl(
            nodeId = 3,
            prefetchDeps = listOf(0, 2), // BUG: dep 2 is conditional-only and MUST NOT be prefetched
            uncondAwaitedDeps = listOf(0),
            condOnlyAwaitedDeps = listOf(2),
        )
        val obl = ExtractedModuleObl(
            numFuncs = 1,
            callEdges = emptyList(),
            funcRanks = listOf(1),
            functions = listOf(
                validBaseFn(
                    name = "speculativeBug",
                    numVars = 4,
                    varRanks = listOf(1, 2, 3, 4),
                    nodes = listOf(badNode),
                ),
            ),
        )
        val err = assertFailsWith<IllegalStateException> {
            verifier.verifyObligations(obl)
        }
        assertTrue(err.message.orEmpty().contains("pure_dag_verify failed"), "Unexpected error: ${err.message}")
    }

    @Test
    fun `Lean 4 pure_dag_verify rejects missing prefetch of unconditionally awaited dependency`() {
        val verifier = newVerifier()
        val badNode = ExtractedNodeObl(
            nodeId = 2,
            prefetchDeps = listOf(0), // BUG: dep 1 is unconditionally awaited but omitted from prefetch
            uncondAwaitedDeps = listOf(0, 1),
            condOnlyAwaitedDeps = emptyList(),
        )
        val obl = ExtractedModuleObl(
            numFuncs = 1,
            callEdges = emptyList(),
            funcRanks = listOf(1),
            functions = listOf(validBaseFn(name = "missingPrefetchBug", nodes = listOf(badNode))),
        )
        val err = assertFailsWith<IllegalStateException> {
            verifier.verifyObligations(obl)
        }
        assertTrue(err.message.orEmpty().contains("pure_dag_verify failed"), "Unexpected error: ${err.message}")
    }

    @Test
    fun `Lean 4 pure_dag_verify rejects out-of-bounds LazyProduct field projection`() {
        val verifier = newVerifier()
        val obl = ExtractedModuleObl(
            numFuncs = 1,
            callEdges = emptyList(),
            funcRanks = listOf(1),
            functions = listOf(
                validBaseFn(
                    name = "oobProductBug",
                    lazyProducts = listOf(ExtractedLazyProductObl(arity = 2, projectedIndices = listOf(0, 2))),
                ),
            ),
        )
        val err = assertFailsWith<IllegalStateException> {
            verifier.verifyObligations(obl)
        }
        assertTrue(err.message.orEmpty().contains("pure_dag_verify failed"), "Unexpected error: ${err.message}")
    }

    @Test
    fun `Lean 4 pure_dag_verify rejects incomplete @Memoize key tuple arity`() {
        val verifier = newVerifier()
        val obl = ExtractedModuleObl(
            numFuncs = 1,
            callEdges = emptyList(),
            funcRanks = listOf(1),
            functions = listOf(
                validBaseFn(
                    name = "incompleteMemoBug",
                    origParamCount = 2,
                    liftedLazyParamCount = 2,
                    memo = ExtractedMemoObl(
                        expectedArgCount = 3, // receiver + 2 params
                        allReturnsWrapped = true,
                        actualArgCounts = listOf(2), // BUG: missing receiver or param!
                    ),
                ),
            ),
        )
        val err = assertFailsWith<IllegalStateException> {
            verifier.verifyObligations(obl)
        }
        assertTrue(err.message.orEmpty().contains("pure_dag_verify failed"), "Unexpected error: ${err.message}")
    }

    @Test
    fun `Lean 4 pure_dag_verify rejects intra-function cyclic node dependency`() {
        val verifier = newVerifier()
        val nodes = listOf(
            ExtractedNodeObl(nodeId = 0, prefetchDeps = listOf(1), uncondAwaitedDeps = listOf(1), condOnlyAwaitedDeps = emptyList()),
            ExtractedNodeObl(nodeId = 1, prefetchDeps = listOf(0), uncondAwaitedDeps = listOf(0), condOnlyAwaitedDeps = emptyList()),
        )
        val edges = nodes.flatMap { n -> n.prefetchDeps.map { d -> d to n.nodeId } }
        val obl = ExtractedModuleObl(
            numFuncs = 1,
            callEdges = emptyList(),
            funcRanks = listOf(1),
            functions = listOf(
                validBaseFn(
                    name = "intraCycleBug",
                    numVars = 2,
                    varRanks = verifier.computeTopologicalRanks(2, edges),
                    nodes = nodes,
                ),
            ),
        )
        val err = assertFailsWith<IllegalStateException> {
            verifier.verifyObligations(obl)
        }
        assertTrue(err.message.orEmpty().contains("pure_dag_verify failed"), "Unexpected error: ${err.message}")
    }
}
