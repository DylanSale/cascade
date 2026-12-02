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

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrDoWhileLoop
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.IrWhileLoop
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeLazyReadRewriter(
    private val symbols: CascadeIrSymbols,
    private val builders: CascadeIrBuilders,
    private val lowering: CascadePureDagLowering,
) {
    /**
     * Collects unconditionally evaluated `lazyVars` safe to prefetch at entry of [element]:
     * - For nested `IrWhen`, only inspects the first branch's condition (never branch bodies or
     *   subsequent short-circuited conditions).
     * - For nested `IrTry`, does not eagerly prefetch try/catch internals.
     */
    fun collectReferencedLazyVars(element: IrElement, lazyVars: Map<IrValueSymbol, IrType>): List<IrValueSymbol> {
        val found = linkedSetOf<IrValueSymbol>()
        val visitor = object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitWhen(expression: IrWhen) {
                expression.branches.firstOrNull()?.condition?.accept(this, null)
            }

            override fun visitTry(aTry: IrTry) {
                // Do not prefetch try/catch bodies outside the try node
            }

            override fun visitGetValue(expression: IrGetValue) {
                if (expression.symbol in lazyVars) {
                    found.add(expression.symbol)
                }
                super.visitGetValue(expression)
            }
        }
        element.accept(visitor, null)
        return found.toList()
    }

    /**
     * Collects ALL `lazyVars` referenced anywhere inside [element] (including inside nested
     * `IrWhen` branches, `IrTry`, and lambdas) to detect whether [element] must be lifted.
     */
    fun collectAllLazyVarRefs(element: IrElement, lazyVars: Map<IrValueSymbol, IrType>): List<IrValueSymbol> {
        val found = linkedSetOf<IrValueSymbol>()
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitGetValue(expression: IrGetValue) {
                    if (expression.symbol in lazyVars) {
                        found.add(expression.symbol)
                    }
                    super.visitGetValue(expression)
                }
            },
            null,
        )
        return found.toList()
    }

    fun containsPureCascadeOrLeaf(element: IrElement): Boolean {
        var found = false
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }

            override fun visitCall(expression: IrCall) {
                if (lowering.resolveOrPatchPureFn(expression.symbol) != null ||
                    expression.symbol.owner.fqNameWhenAvailable == symbols.cascadeLeafFqName ||
                    expression.symbol.owner.fqNameWhenAvailable == symbols.cascadeMapFqName ||
                    expression.symbol.owner.fqNameWhenAvailable == symbols.tapWithLazyFqName
                ) {
                    found = true
                    return
                }
                super.visitCall(expression)
            }
        })
        if (element is IrCall && (
                lowering.resolveOrPatchPureFn(element.symbol) != null ||
                    element.symbol.owner.fqNameWhenAvailable == symbols.cascadeLeafFqName ||
                    element.symbol.owner.fqNameWhenAvailable == symbols.cascadeMapFqName ||
                    element.symbol.owner.fqNameWhenAvailable == symbols.tapWithLazyFqName
                )
        ) {
            found = true
        }
        return found
    }

    /**
     * Hoists outer `lazyVars` captured by a non-inline, non-suspend [fnExpr] (or a [wrapperExpr]
     * such as `SAM_CONVERSION` wrapping [fnExpr]) into eager `val _cascadeEager_N = lazy.await()`
     * declarations right before the lambda in the enclosing suspend function, preventing illegal
     * suspend calls inside non-suspend lambda/SAM bodies.
     */
    fun hoistLazyCapturesForNonSuspendLambda(
        wrapperExpr: IrExpression,
        fnExpr: IrFunctionExpression,
        enclosingFunction: IrFunction,
        lazyVars: Map<IrValueSymbol, IrType>,
    ): IrExpression {
        val captured = collectAllLazyVarRefs(fnExpr.function, lazyVars)
        if (captured.isEmpty()) return wrapperExpr

        val lazyCls = symbols.lazyValueClassSymbol ?: return wrapperExpr
        val eagerVars = mutableListOf<IrStatement>()
        val remapped = mutableMapOf<IrValueSymbol, Pair<IrValueSymbol, IrType>>()
        for (sym in captured) {
            val innerType = lazyVars[sym] ?: continue
            val lazyRef = IrGetValueImpl(
                wrapperExpr.startOffset,
                wrapperExpr.endOffset,
                lazyCls.typeWith(innerType),
                sym,
            )
            val awaited = builders.buildLazyAwaitCall(lazyRef, innerType)
            val eagerVar = builders.buildTempVariable(
                namePrefix = "_cascadeEager",
                type = innerType,
                initializer = awaited,
                parent = enclosingFunction,
                startOffset = wrapperExpr.startOffset,
                endOffset = wrapperExpr.endOffset,
            )
            eagerVars.add(eagerVar)
            remapped[sym] = eagerVar.symbol to innerType
        }

        fnExpr.function.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    val target = remapped[expression.symbol]
                    if (target != null) {
                        return IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            target.second,
                            target.first,
                            expression.origin,
                        )
                    }
                    return super.visitGetValue(expression)
                }
            },
            null,
        )

        return IrBlockImpl(
            startOffset = wrapperExpr.startOffset,
            endOffset = wrapperExpr.endOffset,
            type = wrapperExpr.type,
            origin = null,
            statements = eagerVars + wrapperExpr,
        )
    }

    private fun markInlineLambdasForCall(call: IrCall, inlineLambdas: MutableSet<IrFunctionExpression>) {
        val callee = call.symbol.owner
        if (!callee.isInline) return
        for ((idx, param) in callee.parameters.withIndex()) {
            if (param.isNoinline || param.isCrossinline) continue
            val arg = call.arguments.getOrNull(idx)
            if (arg is IrFunctionExpression) {
                inlineLambdas.add(arg)
            }
        }
    }

    fun rewriteReturnsAndLazyReads(
        element: IrElement,
        oldReturnTarget: IrSimpleFunctionSymbol,
        newReturnTarget: IrSimpleFunctionSymbol,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
        isDynamic: Boolean = false,
    ) {
        val mutableLazy = lazyVars.toMutableMap()
        val inlineLambdas = mutableSetOf<IrFunctionExpression>()
        var dynamicDepth = if (isDynamic) 1 else 0

        element.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitReturn(expression: IrReturn): IrExpression {
                    val visited = super.visitReturn(expression) as IrReturn
                    return if (visited.returnTargetSymbol == oldReturnTarget) {
                        IrReturnImpl(visited.startOffset, visited.endOffset, visited.type, newReturnTarget, visited.value)
                    } else {
                        visited
                    }
                }

                override fun visitWhileLoop(loop: IrWhileLoop): IrExpression {
                    dynamicDepth++
                    return try {
                        super.visitWhileLoop(loop)
                    } finally {
                        dynamicDepth--
                    }
                }

                override fun visitDoWhileLoop(loop: IrDoWhileLoop): IrExpression {
                    dynamicDepth++
                    return try {
                        super.visitDoWhileLoop(loop)
                    } finally {
                        dynamicDepth--
                    }
                }

                override fun visitTypeOperator(expression: IrTypeOperatorCall): IrExpression {
                    if (expression.operator == IrTypeOperator.SAM_CONVERSION) {
                        val fnExpr = expression.argument as? IrFunctionExpression
                        if (fnExpr != null && !fnExpr.function.isSuspend) {
                            return hoistLazyCapturesForNonSuspendLambda(expression, fnExpr, enclosingFunction, lazyVars)
                        }
                    }
                    return super.visitTypeOperator(expression)
                }

                override fun visitFunctionExpression(expression: IrFunctionExpression): IrExpression {
                    if (!expression.function.isSuspend && expression !in inlineLambdas) {
                        return hoistLazyCapturesForNonSuspendLambda(expression, expression, enclosingFunction, lazyVars)
                    }
                    dynamicDepth++
                    return try {
                        super.visitFunctionExpression(expression)
                    } finally {
                        dynamicDepth--
                    }
                }

                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    val innerType = lazyVars[expression.symbol]
                    if (innerType != null) {
                        val lazyRef = IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            symbols.lazyValueClassSymbol!!.typeWith(innerType),
                            expression.symbol,
                            expression.origin,
                        )
                        return builders.buildLazyAwaitCall(lazyRef, innerType)
                    }
                    return super.visitGetValue(expression)
                }

                override fun visitCall(expression: IrCall): IrExpression {
                    val dyn = dynamicDepth > 0
                    val fq = expression.symbol.owner.fqNameWhenAvailable
                    if (fq == symbols.cascadeMapFqName) {
                        val innerType = symbols.unwrapLazyType(expression.type)
                        val lifted = lowering.lowerCascadeMapCall(expression, enclosingFunction, contextParam, mutableLazy, null, "nestedMap", dyn)
                        return builders.buildLazyAwaitCall(lifted, innerType)
                    }
                    if (fq == symbols.tapWithLazyFqName) {
                        val innerType = symbols.unwrapLazyType(expression.type)
                        val lifted = lowering.lowerTapWithLazyCall(expression, enclosingFunction, contextParam, mutableLazy, null, "nestedTap", dyn)
                        return builders.buildLazyAwaitCall(lifted, innerType)
                    }
                    if (lowering.resolveOrPatchPureFn(expression.symbol) != null) {
                        val innerType = symbols.unwrapLazyType(expression.type)
                        val liftedCall = lowering.lowerPureCascadeCall(expression, enclosingFunction, contextParam, mutableLazy, null, "nested", dyn)
                        return builders.buildLazyAwaitCall(liftedCall, innerType)
                    }
                    if (fq == symbols.cascadeLeafFqName) {
                        val innerType = expression.type
                        val liftedLeaf = lowering.lowerCascadeLeafCall(expression, innerType, enclosingFunction, contextParam, lazyVars, dyn)
                        return builders.buildLazyAwaitCall(liftedLeaf, innerType)
                    }
                    markInlineLambdasForCall(expression, inlineLambdas)
                    return super.visitCall(expression)
                }
            },
            null,
        )
    }

    fun rewriteExprLazyReads(
        expr: IrExpression,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        isDynamic: Boolean = false,
    ): IrExpression {
        if (expr is IrGetValue) {
            val innerType = lazyVars[expr.symbol]
            if (innerType != null) {
                val lazyRef = IrGetValueImpl(
                    expr.startOffset,
                    expr.endOffset,
                    symbols.lazyValueClassSymbol!!.typeWith(innerType),
                    expr.symbol,
                    expr.origin,
                )
                return builders.buildLazyAwaitCall(lazyRef, innerType)
            }
            return expr
        }
        if (expr is IrTypeOperatorCall && expr.operator == IrTypeOperator.SAM_CONVERSION) {
            val fnExpr = expr.argument as? IrFunctionExpression
            if (fnExpr != null && !fnExpr.function.isSuspend) {
                return hoistLazyCapturesForNonSuspendLambda(expr, fnExpr, enclosingFunction, lazyVars)
            }
        }
        if (expr is IrFunctionExpression && !expr.function.isSuspend) {
            return hoistLazyCapturesForNonSuspendLambda(expr, expr, enclosingFunction, lazyVars)
        }
        if (expr is IrWhen && (collectAllLazyVarRefs(expr, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(expr))) {
            val innerType = symbols.unwrapLazyType(expr.type)
            val lifted = lowering.controlFlowLowering.lowerLazyWhen(expr, innerType, enclosingFunction, contextParam, lazyVars, "inlineWhen", isDynamic)
            return builders.buildLazyAwaitCall(lifted, innerType)
        }
        if (expr is IrTry && (collectAllLazyVarRefs(expr, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(expr))) {
            val innerType = symbols.unwrapLazyType(expr.type)
            val lifted = lowering.controlFlowLowering.lowerLazyTry(expr, innerType, enclosingFunction, contextParam, lazyVars, "inlineTry", isDynamic)
            return builders.buildLazyAwaitCall(lifted, innerType)
        }
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == symbols.cascadeMapFqName) {
            val innerType = symbols.unwrapLazyType(expr.type)
            val lifted = lowering.lowerCascadeMapCall(expr, enclosingFunction, contextParam, lazyVars, null, "inlineMap", isDynamic)
            return builders.buildLazyAwaitCall(lifted, innerType)
        }
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == symbols.tapWithLazyFqName) {
            val innerType = symbols.unwrapLazyType(expr.type)
            val lifted = lowering.lowerTapWithLazyCall(expr, enclosingFunction, contextParam, lazyVars, null, "inlineTap", isDynamic)
            return builders.buildLazyAwaitCall(lifted, innerType)
        }
        if (expr is IrCall && lowering.resolveOrPatchPureFn(expr.symbol) != null) {
            val innerType = symbols.unwrapLazyType(expr.type)
            val liftedCall = lowering.lowerPureCascadeCall(expr, enclosingFunction, contextParam, lazyVars, null, "inlineCall", isDynamic)
            return builders.buildLazyAwaitCall(liftedCall, innerType)
        }
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == symbols.cascadeLeafFqName) {
            val innerType = expr.type
            val liftedLeaf = lowering.lowerCascadeLeafCall(expr, innerType, enclosingFunction, contextParam, lazyVars, isDynamic)
            return builders.buildLazyAwaitCall(liftedLeaf, innerType)
        }

        val inlineLambdas = mutableSetOf<IrFunctionExpression>()
        if (expr is IrCall) {
            markInlineLambdasForCall(expr, inlineLambdas)
        }
        var dynamicDepth = if (isDynamic || expr is IrWhileLoop || expr is IrDoWhileLoop) 1 else 0

        expr.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitWhileLoop(loop: IrWhileLoop): IrExpression {
                    dynamicDepth++
                    return try {
                        super.visitWhileLoop(loop)
                    } finally {
                        dynamicDepth--
                    }
                }

                override fun visitDoWhileLoop(loop: IrDoWhileLoop): IrExpression {
                    dynamicDepth++
                    return try {
                        super.visitDoWhileLoop(loop)
                    } finally {
                        dynamicDepth--
                    }
                }

                override fun visitTypeOperator(expression: IrTypeOperatorCall): IrExpression {
                    if (expression.operator == IrTypeOperator.SAM_CONVERSION) {
                        val fnExpr = expression.argument as? IrFunctionExpression
                        if (fnExpr != null && !fnExpr.function.isSuspend) {
                            return hoistLazyCapturesForNonSuspendLambda(expression, fnExpr, enclosingFunction, lazyVars)
                        }
                    }
                    return super.visitTypeOperator(expression)
                }

                override fun visitFunctionExpression(expression: IrFunctionExpression): IrExpression {
                    if (!expression.function.isSuspend && expression !in inlineLambdas) {
                        return hoistLazyCapturesForNonSuspendLambda(expression, expression, enclosingFunction, lazyVars)
                    }
                    dynamicDepth++
                    return try {
                        super.visitFunctionExpression(expression)
                    } finally {
                        dynamicDepth--
                    }
                }

                override fun visitWhen(expression: IrWhen): IrExpression {
                    if (collectAllLazyVarRefs(expression, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(expression)) {
                        val innerType = symbols.unwrapLazyType(expression.type)
                        val lifted = lowering.controlFlowLowering.lowerLazyWhen(
                            expression,
                            innerType,
                            enclosingFunction,
                            contextParam,
                            lazyVars,
                            "inlineWhen",
                            dynamicDepth > 0,
                        )
                        return builders.buildLazyAwaitCall(lifted, innerType)
                    }
                    return super.visitWhen(expression)
                }

                override fun visitTry(aTry: IrTry): IrExpression {
                    if (collectAllLazyVarRefs(aTry, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(aTry)) {
                        val innerType = symbols.unwrapLazyType(aTry.type)
                        val lifted = lowering.controlFlowLowering.lowerLazyTry(
                            aTry,
                            innerType,
                            enclosingFunction,
                            contextParam,
                            lazyVars,
                            "inlineTry",
                            dynamicDepth > 0,
                        )
                        return builders.buildLazyAwaitCall(lifted, innerType)
                    }
                    return super.visitTry(aTry)
                }

                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    val innerType = lazyVars[expression.symbol]
                    if (innerType != null) {
                        val lazyRef = IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            symbols.lazyValueClassSymbol!!.typeWith(innerType),
                            expression.symbol,
                            expression.origin,
                        )
                        return builders.buildLazyAwaitCall(lazyRef, innerType)
                    }
                    return super.visitGetValue(expression)
                }

                override fun visitCall(expression: IrCall): IrExpression {
                    val dyn = dynamicDepth > 0
                    val fq = expression.symbol.owner.fqNameWhenAvailable
                    if (fq == symbols.cascadeMapFqName) {
                        val innerType = symbols.unwrapLazyType(expression.type)
                        val lifted = lowering.lowerCascadeMapCall(expression, enclosingFunction, contextParam, lazyVars, null, "inlineMap", dyn)
                        return builders.buildLazyAwaitCall(lifted, innerType)
                    }
                    if (fq == symbols.tapWithLazyFqName) {
                        val innerType = symbols.unwrapLazyType(expression.type)
                        val lifted = lowering.lowerTapWithLazyCall(expression, enclosingFunction, contextParam, lazyVars, null, "inlineTap", dyn)
                        return builders.buildLazyAwaitCall(lifted, innerType)
                    }
                    if (lowering.resolveOrPatchPureFn(expression.symbol) != null) {
                        val innerType = symbols.unwrapLazyType(expression.type)
                        val liftedCall = lowering.lowerPureCascadeCall(expression, enclosingFunction, contextParam, lazyVars, null, "inlineCall", dyn)
                        return builders.buildLazyAwaitCall(liftedCall, innerType)
                    }
                    if (fq == symbols.cascadeLeafFqName) {
                        val innerType = expression.type
                        val liftedLeaf = lowering.lowerCascadeLeafCall(expression, innerType, enclosingFunction, contextParam, lazyVars, dyn)
                        return builders.buildLazyAwaitCall(liftedLeaf, innerType)
                    }
                    markInlineLambdasForCall(expression, inlineLambdas)
                    return super.visitCall(expression)
                }
            },
            null,
        )
        return expr
    }
}
