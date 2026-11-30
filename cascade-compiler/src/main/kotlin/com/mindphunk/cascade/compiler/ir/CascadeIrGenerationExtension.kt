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
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.FqName

/**
 * K2 IR lowering pipeline for `@Cascade` functions:
 * 1. [CascadeSignatureLowering]: injects intrinsic `$context: GraphContext` and `$key: Int`
 *    parameters and threads them at all call sites.
 * 2. [CascadeDemandHoister]: hoists `WarmStream.collect`, Tier-1/2/3 `LazyValue.await()` demands,
 *    monotonic latches, `else`/`finally` gate flushes, and the `$context.sealBlueprints()` barrier.
 *    When [verifyIr] is enabled, [CascadeIrVerifier] snapshots each function before and after
 *    hoisting and runs Lean 4's `cascade_verify` tactic to machine-check equivalence.
 * 3. [CascadeMemoizeLowering]: lowers `@Memoize` functions to per-request `GraphContext` slot caches.
 * 4. [CascadeBatchGroupLowering]: lowers `@BatchGroup` functions to micro-windowed `BatchGroupScheduler` calls.
 */
internal class CascadeIrGenerationExtension(
    private val verifyIr: Boolean = false,
    private val leanBinary: String? = null,
    private val leanProofDir: String? = null,
) : IrGenerationExtension {

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        checkAcyclicCascadeCallGraph(moduleFragment)
        CascadeSignatureLowering(pluginContext).lower(moduleFragment)
        CascadePureDagLowering(pluginContext).lower(moduleFragment)

        val verifier = if (verifyIr) CascadeIrVerifier(leanBinary, leanProofDir) else null
        if (verifier != null) {
            moduleFragment.transform(
                object : IrElementTransformerVoid() {
                    override fun visitFunction(declaration: IrFunction): IrStatement {
                        verifier.snapshotBefore(declaration)
                        return super.visitFunction(declaration)
                    }
                },
                null,
            )
        }

        moduleFragment.transform(CascadeDemandHoister(pluginContext), null)

        if (verifier != null) {
            moduleFragment.transform(
                object : IrElementTransformerVoid() {
                    override fun visitFunction(declaration: IrFunction): IrStatement {
                        verifier.verifyAfter(declaration)
                        return super.visitFunction(declaration)
                    }
                },
                null,
            )
        }

        moduleFragment.transform(CascadeMemoizeLowering(pluginContext), null)
        moduleFragment.transform(CascadeBatchGroupLowering(pluginContext), null)
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun checkAcyclicCascadeCallGraph(moduleFragment: IrModuleFragment) {
        val cascadeFq = FqName("com.mindphunk.cascade.runtime.Cascade")
        val cascadeFns = mutableMapOf<IrSimpleFunctionSymbol, IrSimpleFunction>()

        moduleFragment.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                if (declaration.hasAnnotation(cascadeFq)) {
                    cascadeFns[declaration.symbol] = declaration
                }
                super.visitSimpleFunction(declaration)
            }
        })
        if (cascadeFns.isEmpty()) return

        val edges = mutableMapOf<IrSimpleFunctionSymbol, MutableSet<IrSimpleFunctionSymbol>>()
        for ((sym, fn) in cascadeFns) {
            val callees = mutableSetOf<IrSimpleFunctionSymbol>()
            fn.body?.acceptChildrenVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    // Local nested functions are checked as their own nodes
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
    }
}
