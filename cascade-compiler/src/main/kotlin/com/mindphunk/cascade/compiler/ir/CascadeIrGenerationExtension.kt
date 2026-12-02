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

package com.mindphunk.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.FqName

/**
 * K2 IR lowering pipeline for pure non-suspending `@Cascade` DAGs:
 * 1. Module-wide acyclic call-graph check & pre-lowering IR snapshot across all `@Cascade`
 *    (including transitive overrides) and implicit `= cascadeLeaf { ... }` functions.
 * 2. Optional [CascadeDagExporter]: when [dagOutputDir] is configured (automatically by the Gradle
 *    plugin), exports static DAG nodes, edges, and source file/line metadata to JSON for diagram generation.
 * 3. [CascadePureDagLowering]: rewrites pure `@Cascade` functions to implicit `LazyValue<T>`
 *    signatures with hidden `$context`/`$key`, lowers `cascadeLeaf`, `LazyProduct` (`Pair`/`Triple`/`data class`),
 *    `cascadeMap`, `tapWithLazy`, `@Memoize`, lazy `if`/`when`/`try`, and `cascade { ... }` / `cascadeProfiled { ... }` roots.
 * 4. Optional [CascadeIrVerifier]: when [verifyIr] is enabled, extracts real lowered IR facts
 *    (call graph, signatures, node prefetch/await dependencies, `LazyProduct` projections, `@Memoize`
 *    key tuples) and invokes Lean 4's `pure_dag_verify` tactic to machine-check them.
 */
internal class CascadeIrGenerationExtension(
    private val verifyIr: Boolean = false,
    private val leanBinary: String? = null,
    private val leanProofDir: String? = null,
    private val dagOutputDir: String? = null,
) : IrGenerationExtension {

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val snapshot = checkAcyclicCascadeCallGraphAndSnapshot(moduleFragment)
        if (!dagOutputDir.isNullOrBlank()) {
            CascadeDagExporter(dagOutputDir).export(moduleFragment)
        }
        CascadePureDagLowering(pluginContext).lower(moduleFragment)

        if (verifyIr) {
            CascadeIrVerifier(leanBinary, leanProofDir).verifyModule(moduleFragment, snapshot)
        }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun hasTransitiveCascadeAnnotation(
        fn: IrSimpleFunction,
        cascadeFq: FqName,
        visited: MutableSet<IrSimpleFunctionSymbol> = mutableSetOf(),
    ): Boolean {
        if (!visited.add(fn.symbol)) return false
        if (fn.hasAnnotation(cascadeFq)) return true
        return fn.overriddenSymbols.any { superSym ->
            superSym.isBound && hasTransitiveCascadeAnnotation(superSym.owner, cascadeFq, visited)
        }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun checkAcyclicCascadeCallGraphAndSnapshot(
        moduleFragment: IrModuleFragment,
    ): PreLoweringModuleSnapshot {
        val cascadeFq = FqName("com.mindphunk.cascade.runtime.Cascade")
        val cascadeLeafFq = FqName("com.mindphunk.cascade.runtime.cascadeLeaf")
        val memoizeFq = FqName("com.mindphunk.cascade.runtime.Memoize")
        val cascadeFns = linkedMapOf<IrSimpleFunctionSymbol, IrSimpleFunction>()

        fun isImplicitLeaf(fn: IrSimpleFunction): Boolean = (fn.body as? IrBlockBody)?.statements?.singleOrNull()
            ?.let { (it as? IrReturn)?.value as? IrCall }
            ?.symbol?.owner?.fqNameWhenAvailable == cascadeLeafFq

        moduleFragment.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                if (hasTransitiveCascadeAnnotation(declaration, cascadeFq) || isImplicitLeaf(declaration)) {
                    cascadeFns[declaration.symbol] = declaration
                }
                super.visitSimpleFunction(declaration)
            }
        })
        if (cascadeFns.isEmpty()) {
            return PreLoweringModuleSnapshot(emptyList(), emptyList())
        }

        val edges = linkedMapOf<IrSimpleFunctionSymbol, MutableSet<IrSimpleFunctionSymbol>>()
        for ((sym, fn) in cascadeFns) {
            val callees = linkedSetOf<IrSimpleFunctionSymbol>()
            fn.body?.acceptChildrenVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    // Stop only at nested @Cascade functions tracked as separate nodes;
                    // descend into lambdas (e.g., cascadeMap { ... }) so cycles through lambdas are caught.
                    if (declaration.symbol in cascadeFns) return
                    super.visitSimpleFunction(declaration)
                }

                override fun visitCall(expression: IrCall) {
                    if (expression.symbol in cascadeFns) {
                        callees.add(expression.symbol)
                    }
                    super.visitCall(expression)
                }
            })
            edges[sym] = callees
        }

        val color = mutableMapOf<IrSimpleFunctionSymbol, Int>()
        val stack = mutableListOf<IrSimpleFunctionSymbol>()

        fun dfs(node: IrSimpleFunctionSymbol) {
            color[node] = 1
            stack.add(node)
            for (callee in edges[node].orEmpty()) {
                when (color[callee] ?: 0) {
                    1 -> {
                        val cycleStart = stack.indexOf(callee)
                        val cycleNames = (stack.subList(cycleStart, stack.size) + callee)
                            .map { it.owner.name.asString() }
                        throw IllegalStateException(
                            "Recursive or mutually recursive @Cascade calls are not allowed: " +
                                "cycle detected (${cycleNames.joinToString(" -> ")}).",
                        )
                    }

                    0 -> dfs(callee)
                }
            }
            stack.removeAt(stack.lastIndex)
            color[node] = 2
        }

        for (sym in cascadeFns.keys) {
            if ((color[sym] ?: 0) == 0) {
                dfs(sym)
            }
        }

        val orderedSyms = cascadeFns.keys.toList()
        val symToIdx = orderedSyms.withIndex().associate { (i, s) -> s to i }
        val fnSnapshots = orderedSyms.map { sym ->
            val fn = cascadeFns.getValue(sym)
            val origParamCount = fn.parameters.count {
                it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.ExtensionReceiver
            }
            val hasDispatch = fn.parameters.any { it.kind == IrParameterKind.DispatchReceiver }
            PreLoweringFnSnapshot(
                symbol = sym,
                name = fn.name.asString(),
                origParamCount = origParamCount,
                hasDispatchReceiver = hasDispatch,
                isMemoized = fn.hasAnnotation(memoizeFq) || isImplicitLeaf(fn),
            )
        }
        val indexedEdges = mutableListOf<Pair<Int, Int>>()
        for ((caller, callees) in edges) {
            val u = symToIdx.getValue(caller)
            for (callee in callees) {
                val v = symToIdx.getValue(callee)
                indexedEdges.add(u to v)
            }
        }
        return PreLoweringModuleSnapshot(fnSnapshots, indexedEdges)
    }
}
