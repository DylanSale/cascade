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

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrComposite
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetObjectValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.patchDeclarationParents
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

/**
 * K2 IR lowering for pure, non-suspending `@Cascade` DAG functions:
 *
 * 1. Rewrites every non-suspending `@Cascade` function (and implicit non-public `= cascadeLeaf { ... }`
 *    function) `fun f(a: A, b: B): R` into
 *    `fun f(a: LazyValue<A>, b: LazyValue<B>, $context: GraphContext): LazyValue<R>`.
 * 2. Lowers `cascadeLeaf { suspendBody }` expression bodies into lazy `$context.node(...)` nodes
 *    with automatic enclosing function-name location inference and parallel dependency prefetch.
 * 3. Lowers `Pair`, `to`, `Triple`, and pure `data class` constructors into `LazyProduct<T>` carriers
 *    and field accesses / destructuring (`componentN()`) into `projectLazyField(...)`, so reading
 *    one field never prefetches or evaluates unused sibling fields.
 * 4. Mechanically lifts ordinary expressions and `if`/`when`/`try` branches referencing `LazyValue`s
 *    into `$context.node(prefetch = { listOf(...) }) { ... }` combinator or lazy selector nodes.
 * 5. Lowers `cascade { ... }` and `cascadeProfiled { ... }` entry points into
 *    `cascadeGraphInternal` / `cascadeGraphProfiledInternal`.
 *
 * Lowering responsibilities are cleanly partitioned across:
 * - [CascadeIrSymbols]: runtime symbol lookups and type formatting.
 * - [CascadeIrBuilders]: low-level IR lambda, node-call, temp-var, and `@Memoize` builders.
 * - [CascadeStructLowering]: `LazyProduct` construction and `projectLazyField` projection/hoisting.
 * - [CascadeControlFlowLowering]: `if`/`when`/`try` early-return conversion and lazy branch/catch lowering.
 * - [CascadeLazyReadRewriter]: dependency collection, non-suspend lambda capture hoisting, and `.await()` rewriting.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadePureDagLowering(
    private val pluginContext: IrPluginContext,
) {
    internal val symbols = CascadeIrSymbols(pluginContext)
    internal val builders = CascadeIrBuilders(symbols)
    internal val structLowering = CascadeStructLowering(symbols, builders, this)
    internal val controlFlowLowering = CascadeControlFlowLowering(symbols, builders, this)
    internal val lazyReadRewriter = CascadeLazyReadRewriter(symbols, builders, this)

    fun lower(moduleFragment: IrModuleFragment) {
        val lazyCls = symbols.lazyValueClassSymbol ?: return
        val ctxCls = symbols.graphContextClassSymbol ?: return

        // Pass 1: Rewrite non-suspending @Cascade and implicit `= cascadeLeaf { ... }` signatures
        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
                    if (isPureCascadeFunction(declaration)) {
                        val origReturn = declaration.returnType
                        val origParamTypes = mutableMapOf<Int, IrType>()
                        for ((idx, param) in declaration.parameters.withIndex()) {
                            if ((param.kind == IrParameterKind.Regular || param.kind == IrParameterKind.ExtensionReceiver) &&
                                param.name.asString() != CONTEXT_PARAM_NAME
                            ) {
                                val origType = param.type
                                origParamTypes[idx] = origType
                                if (!symbols.isLazyValueType(origType)) {
                                    param.type = lazyCls.typeWith(origType)
                                }
                            }
                        }
                        if (!symbols.isLazyValueType(origReturn)) {
                            declaration.returnType = lazyCls.typeWith(origReturn)
                        }
                        if (declaration.parameters.none { it.name.asString() == CONTEXT_PARAM_NAME }) {
                            declaration.addValueParameter {
                                name = Name.identifier(CONTEXT_PARAM_NAME)
                                type = ctxCls.typeWith()
                                origin = IrDeclarationOrigin.DEFINED
                                kind = IrParameterKind.Regular
                            }
                        }
                        symbols.pureFns[declaration.symbol] = CascadeIrSymbols.PureFnInfo(
                            originalReturnType = origReturn,
                            originalParamTypes = origParamTypes,
                        )
                    }
                    return super.visitSimpleFunction(declaration)
                }
            },
            null,
        )

        // Pass 2: Lower bodies of non-suspending @Cascade and implicit cascadeLeaf functions
        // (also descends into bodies so nested local @Cascade / cascadeLeaf functions are lowered).
        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
                    val info = symbols.pureFns[declaration.symbol]
                    if (info != null && symbols.loweredPureFns.add(declaration.symbol)) {
                        lowerPureCascadeFunctionBody(declaration, info)
                        declaration.body?.transformChildren(this, null)
                        return declaration
                    }
                    return super.visitSimpleFunction(declaration)
                }
            },
            null,
        )

        // Pass 3: Lower `cascade { ... }` and `cascadeProfiled { ... }` entry points
        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitCall(expression: IrCall): IrExpression {
                    val visited = super.visitCall(expression) as IrCall
                    val fq = visited.symbol.owner.fqNameWhenAvailable
                    if (fq == symbols.cascadeGraphFqName || fq == symbols.cascadeGraphProfiledFqName) {
                        return lowerCascadeGraphEntry(visited, fq == symbols.cascadeGraphProfiledFqName, ctxCls.typeWith())
                    }
                    return visited
                }
            },
            null,
        )
    }

    private fun isPureCascadeFunction(declaration: IrSimpleFunction): Boolean {
        if (declaration.isSuspend) return false
        val isRuntimeBuiltin = declaration.fqNameWhenAvailable?.asString()?.startsWith("com.mindphunk.cascade.runtime.") == true
        if (isRuntimeBuiltin) return false
        if (symbols.hasTransitiveCascadeAnnotation(declaration)) {
            return true
        }
        return symbols.isImplicitCascadeLeafBody(declaration)
    }

    internal fun resolveOrPatchPureFn(symbol: IrSimpleFunctionSymbol): CascadeIrSymbols.PureFnInfo? {
        symbols.pureFns[symbol]?.let { return it }
        val owner = symbol.owner
        if (owner.isSuspend) return null
        val isRuntimeBuiltin = owner.fqNameWhenAvailable?.asString()?.startsWith("com.mindphunk.cascade.runtime.") == true
        if (isRuntimeBuiltin) return null
        if (!symbols.hasTransitiveCascadeAnnotation(owner)) return null
        val lazyCls = symbols.lazyValueClassSymbol ?: return null
        val ctxCls = symbols.graphContextClassSymbol ?: return null
        val origReturn = owner.returnType
        val origParamTypes = mutableMapOf<Int, IrType>()
        for ((idx, param) in owner.parameters.withIndex()) {
            if ((param.kind == IrParameterKind.Regular || param.kind == IrParameterKind.ExtensionReceiver) &&
                param.name.asString() != CONTEXT_PARAM_NAME
            ) {
                origParamTypes[idx] = param.type
                if (!symbols.isLazyValueType(param.type)) {
                    param.type = lazyCls.typeWith(param.type)
                }
            }
        }
        if (!symbols.isLazyValueType(origReturn)) {
            owner.returnType = lazyCls.typeWith(origReturn)
        }
        if (owner.parameters.none { it.name.asString() == CONTEXT_PARAM_NAME }) {
            owner.addValueParameter {
                name = Name.identifier(CONTEXT_PARAM_NAME)
                type = ctxCls.typeWith()
                origin = IrDeclarationOrigin.DEFINED
                kind = IrParameterKind.Regular
            }
        }
        return CascadeIrSymbols.PureFnInfo(
            originalReturnType = origReturn,
            originalParamTypes = origParamTypes,
        ).also { symbols.pureFns[symbol] = it }
    }

    private fun lowerPureCascadeFunctionBody(
        declaration: IrSimpleFunction,
        info: CascadeIrSymbols.PureFnInfo,
        outerLazyVars: Map<IrValueSymbol, IrType> = emptyMap(),
    ) {
        val contextParam = declaration.parameters.firstOrNull {
            it.type.classFqName == symbols.graphContextClassId.asSingleFqName()
        } ?: return

        val lazyVars = outerLazyVars.toMutableMap()
        for (idx in info.originalParamTypes.keys.sorted()) {
            val origType = info.originalParamTypes.getValue(idx)
            val param = declaration.parameters[idx]
            val defBody = param.defaultValue
            if (defBody != null && !symbols.isLazyValueType(defBody.expression.type)) {
                defBody.expression = liftExpressionToLazy(
                    expr = defBody.expression,
                    expectedInnerType = symbols.unwrapLazyType(origType),
                    enclosingFunction = declaration,
                    contextParam = contextParam,
                    lazyVars = lazyVars.toMutableMap(),
                    preStatements = null,
                    locationHint = "${declaration.name.asString()}#default_${param.name.asString()}",
                )
            }
            lazyVars[param.symbol] = symbols.unwrapLazyType(origType)
        }

        val body = declaration.body as? IrBlockBody ?: return

        val isLeafFn = symbols.isImplicitCascadeLeafBody(declaration)
        val returnInnerType = symbols.unwrapLazyType(info.originalReturnType)
        lowerBlockStatements(
            statements = body.statements,
            enclosingFunction = declaration,
            contextParam = contextParam,
            lazyVars = lazyVars,
            expectedReturnInnerType = returnInnerType,
            synthesizeImplicitUnitReturn = true,
        )

        if (declaration.hasAnnotation(symbols.memoizeFqName) || isLeafFn) {
            builders.wrapReturnsWithPureMemoize(declaration, info, contextParam, returnInnerType)
        }
    }

    internal fun lowerBlockStatements(
        statements: MutableList<IrStatement>,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        expectedReturnInnerType: IrType,
        synthesizeImplicitUnitReturn: Boolean = false,
        outPendingEffects: MutableList<Pair<IrValueSymbol, IrType>>? = null,
    ) {
        val newStatements = ArrayList<IrStatement>(statements.size)
        val pendingEffectVars = outPendingEffects ?: mutableListOf()
        var stmtIdx = 0

        fun sequenceEffectsBeforeReturn(retLazyExpr: IrExpression, locationHint: String): IrExpression {
            if (pendingEffectVars.isEmpty()) return retLazyExpr
            val effectsSnapshot = pendingEffectVars.toList()
            val retVar = builders.buildTempVariable(
                namePrefix = "_cascadeRet",
                type = retLazyExpr.type,
                initializer = retLazyExpr,
                parent = enclosingFunction,
                startOffset = retLazyExpr.startOffset,
                endOffset = retLazyExpr.endOffset,
            )
            newStatements.add(retVar)

            val nodeFn = symbols.graphNodeSymbol ?: return retLazyExpr
            val lazyCls = symbols.lazyValueClassSymbol ?: return retLazyExpr
            val seqFn = builders.buildSuspendComputeFn(enclosingFunction, expectedReturnInnerType)
            seqFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
                for ((effSym, effInnerType) in effectsSnapshot) {
                    val effGet = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, lazyCls.typeWith(effInnerType), effSym)
                    this.statements.add(builders.buildLazyAwaitCall(effGet, effInnerType))
                }
                val retGet = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, retVar.type, retVar.symbol)
                this.statements.add(
                    IrReturnImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        pluginContext.irBuiltIns.nothingType,
                        seqFn.symbol,
                        builders.buildLazyAwaitCall(retGet, expectedReturnInnerType),
                    ),
                )
            }
            val prefetchList = effectsSnapshot.map { it.first } + retVar.symbol
            return builders.buildGraphNodeCall(
                contextParam = contextParam,
                innerType = expectedReturnInnerType,
                lazyReturnType = lazyCls.typeWith(expectedReturnInnerType),
                location = locationHint,
                prefetchVars = prefetchList,
                computeFn = seqFn,
                enclosingFunction = enclosingFunction,
                nodeFn = nodeFn,
            )
        }

        while (stmtIdx < statements.size) {
            val rawStmt = statements[stmtIdx]
            stmtIdx++
            val stmt: IrStatement = if (rawStmt is org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall &&
                rawStmt.operator == org.jetbrains.kotlin.ir.expressions.IrTypeOperator.IMPLICIT_COERCION_TO_UNIT &&
                (rawStmt.argument is IrWhen || rawStmt.argument is IrTry)
            ) {
                rawStmt.argument
            } else {
                rawStmt
            }
            when (stmt) {
                is IrSimpleFunction -> {
                    val nestedInfo = symbols.pureFns[stmt.symbol]
                    if (nestedInfo != null && symbols.loweredPureFns.add(stmt.symbol)) {
                        lowerPureCascadeFunctionBody(stmt, nestedInfo, outerLazyVars = lazyVars)
                    }
                    newStatements.add(stmt)
                }

                is IrVariable -> {
                    val init = stmt.initializer
                    if (init == null) {
                        newStatements.add(stmt)
                        continue
                    }
                    val innerType = symbols.unwrapLazyType(stmt.type)
                    val lifted = liftExpressionToLazy(
                        expr = init,
                        expectedInnerType = innerType,
                        enclosingFunction = enclosingFunction,
                        contextParam = contextParam,
                        lazyVars = lazyVars,
                        preStatements = newStatements,
                        locationHint = "${enclosingFunction.name.asString()}.${stmt.name.asString()}",
                    )
                    stmt.type = lifted.type
                    stmt.initializer = lifted
                    lazyVars[stmt.symbol] = innerType
                    newStatements.add(stmt)
                }

                is IrReturn -> {
                    if (stmt.returnTargetSymbol == enclosingFunction.symbol) {
                        val lifted = liftExpressionToLazy(
                            expr = stmt.value,
                            expectedInnerType = expectedReturnInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            preStatements = newStatements,
                            locationHint = "${enclosingFunction.name.asString()}#return",
                        )
                        val sequenced = sequenceEffectsBeforeReturn(lifted, "${enclosingFunction.name.asString()}#seqReturn")
                        newStatements.add(
                            IrReturnImpl(
                                startOffset = stmt.startOffset,
                                endOffset = stmt.endOffset,
                                type = stmt.type,
                                returnTargetSymbol = stmt.returnTargetSymbol,
                                value = sequenced,
                            ),
                        )
                    } else {
                        newStatements.add(stmt)
                    }
                }

                is IrComposite -> {
                    val innerStmts = stmt.statements.toMutableList()
                    lowerBlockStatements(
                        statements = innerStmts,
                        enclosingFunction = enclosingFunction,
                        contextParam = contextParam,
                        lazyVars = lazyVars,
                        expectedReturnInnerType = expectedReturnInnerType,
                        synthesizeImplicitUnitReturn = false,
                        outPendingEffects = pendingEffectVars,
                    )
                    newStatements.addAll(innerStmts)
                }

                is IrTry -> {
                    if (controlFlowLowering.containsReturnFor(stmt, enclosingFunction.symbol)) {
                        val restStmts = statements.subList(stmtIdx, statements.size).toList()
                        val convertedTry = controlFlowLowering.convertReturnTryToExpression(
                            tryStmt = stmt,
                            restStmts = restStmts,
                            enclosingFunction = enclosingFunction,
                            expectedReturnInnerType = expectedReturnInnerType,
                        )
                        val lifted = controlFlowLowering.lowerLazyTry(
                            tryExpr = convertedTry,
                            expectedInnerType = expectedReturnInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            locationHint = "${enclosingFunction.name.asString()}#try",
                        )
                        val sequenced = sequenceEffectsBeforeReturn(lifted, "${enclosingFunction.name.asString()}#seqTry")
                        newStatements.add(
                            IrReturnImpl(
                                startOffset = stmt.startOffset,
                                endOffset = stmt.endOffset,
                                type = pluginContext.irBuiltIns.nothingType,
                                returnTargetSymbol = enclosingFunction.symbol,
                                value = sequenced,
                            ),
                        )
                        break
                    } else if (lazyReadRewriter.collectAllLazyVarRefs(stmt, lazyVars).isNotEmpty() ||
                        lazyReadRewriter.containsPureCascadeOrLeaf(stmt)
                    ) {
                        val effInnerType = symbols.unwrapLazyType(stmt.type)
                        val liftedEff = controlFlowLowering.lowerLazyTry(
                            tryExpr = stmt,
                            expectedInnerType = effInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            locationHint = "${enclosingFunction.name.asString()}#tryEffect",
                        )
                        val effVar = builders.buildTempVariable(
                            namePrefix = "_cascadeEff",
                            type = liftedEff.type,
                            initializer = liftedEff,
                            parent = enclosingFunction,
                            startOffset = stmt.startOffset,
                            endOffset = stmt.endOffset,
                        )
                        newStatements.add(effVar)
                        pendingEffectVars.add(effVar.symbol to effInnerType)
                    } else {
                        newStatements.add(stmt)
                    }
                }

                is IrWhen -> {
                    if (controlFlowLowering.containsReturnFor(stmt, enclosingFunction.symbol)) {
                        val restStmts = statements.subList(stmtIdx, statements.size).toList()
                        val convertedWhen = controlFlowLowering.convertEarlyReturnWhenToExpression(
                            whenStmt = stmt,
                            restStmts = restStmts,
                            enclosingFunction = enclosingFunction,
                            expectedReturnInnerType = expectedReturnInnerType,
                        )
                        val lifted = liftExpressionToLazy(
                            expr = convertedWhen,
                            expectedInnerType = expectedReturnInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            preStatements = newStatements,
                            locationHint = "${enclosingFunction.name.asString()}#earlyReturn",
                        )
                        val sequenced = sequenceEffectsBeforeReturn(lifted, "${enclosingFunction.name.asString()}#seqEarlyReturn")
                        newStatements.add(
                            IrReturnImpl(
                                startOffset = stmt.startOffset,
                                endOffset = stmt.endOffset,
                                type = pluginContext.irBuiltIns.nothingType,
                                returnTargetSymbol = enclosingFunction.symbol,
                                value = sequenced,
                            ),
                        )
                        break
                    } else if (lazyReadRewriter.collectAllLazyVarRefs(stmt, lazyVars).isNotEmpty() ||
                        lazyReadRewriter.containsPureCascadeOrLeaf(stmt)
                    ) {
                        val effInnerType = symbols.unwrapLazyType(stmt.type)
                        val liftedEff = controlFlowLowering.lowerLazyWhen(
                            whenExpr = stmt,
                            expectedInnerType = effInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            locationHint = "${enclosingFunction.name.asString()}#whenEffect",
                        )
                        val effVar = builders.buildTempVariable(
                            namePrefix = "_cascadeEff",
                            type = liftedEff.type,
                            initializer = liftedEff,
                            parent = enclosingFunction,
                            startOffset = stmt.startOffset,
                            endOffset = stmt.endOffset,
                        )
                        newStatements.add(effVar)
                        pendingEffectVars.add(effVar.symbol to effInnerType)
                    } else {
                        newStatements.add(stmt)
                    }
                }

                is IrExpression -> {
                    if (lazyReadRewriter.collectAllLazyVarRefs(stmt, lazyVars).isNotEmpty() ||
                        lazyReadRewriter.containsPureCascadeOrLeaf(stmt)
                    ) {
                        val effInnerType = symbols.unwrapLazyType(stmt.type)
                        val liftedEff = liftExpressionToLazy(
                            expr = stmt,
                            expectedInnerType = effInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            preStatements = newStatements,
                            locationHint = "${enclosingFunction.name.asString()}#effect",
                        )
                        val effVar = builders.buildTempVariable(
                            namePrefix = "_cascadeEff",
                            type = liftedEff.type,
                            initializer = liftedEff,
                            parent = enclosingFunction,
                            startOffset = stmt.startOffset,
                            endOffset = stmt.endOffset,
                        )
                        newStatements.add(effVar)
                        pendingEffectVars.add(effVar.symbol to effInnerType)
                    } else {
                        newStatements.add(stmt)
                    }
                }

                else -> newStatements.add(stmt)
            }
        }

        // Unit-returning @Cascade functions / lambdas without an explicit `return` must return
        // `LazyValue<Unit>` (sequencing any pending lazy side effects before completing).
        if (synthesizeImplicitUnitReturn &&
            newStatements.lastOrNull() !is IrReturn &&
            expectedReturnInnerType == pluginContext.irBuiltIns.unitType
        ) {
            val unitType = pluginContext.irBuiltIns.unitType
            val unitExpr = IrGetObjectValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                unitType,
                pluginContext.irBuiltIns.unitClass,
            )
            val unitLazy = builders.buildPureLazyValueCall(unitExpr, unitType)
            val sequenced = sequenceEffectsBeforeReturn(unitLazy, "${enclosingFunction.name.asString()}#implicitUnitReturn")
            newStatements.add(
                IrReturnImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.nothingType,
                    enclosingFunction.symbol,
                    sequenced,
                ),
            )
        }

        statements.clear()
        statements.addAll(newStatements)
    }

    internal fun liftExpressionToLazy(
        expr: IrExpression,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        // 1. Already a lazy variable reference -> return directly!
        if (expr is IrGetValue && expr.symbol in lazyVars) {
            return IrGetValueImpl(
                expr.startOffset,
                expr.endOffset,
                symbols.lazyValueClassSymbol!!.typeWith(lazyVars.getValue(expr.symbol)),
                expr.symbol,
                expr.origin,
            )
        }

        // 2. `cascadeLeaf(location) { suspendBody }` -> `$context.node(loc, prefetch = ...) { ... }`
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == symbols.cascadeLeafFqName) {
            return lowerCascadeLeafCall(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars)
        }

        // 2b. Built-in `@Cascade` runtime combinators (`cascadeMap`, `tapWithLazy`, `BatchLoader.load`/`loadAll`,
        //     `cascadeBatch`/`cascadeBatchAll`, `WarmStream.collectToList`, `@Cascade randomAccessStream`)
        if (expr is IrCall) {
            tryLowerBuiltinCascadeCall(expr, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)?.let {
                return it
            }
        }

        // 3. Call to another pure `@Cascade` function -> lift each argument and return its LazyValue<T>
        if (expr is IrCall && resolveOrPatchPureFn(expr.symbol) != null) {
            return lowerPureCascadeCall(expr, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        }

        // 4. `Pair(a, b)`, `a to b`, `Triple(a, b, c)`, or pure `data class` constructor -> `LazyProduct<T>`
        structLowering.tryLowerLazyStructConstructor(
            expr = expr,
            expectedInnerType = expectedInnerType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = locationHint,
        )?.let { return it }

        // 5. Property getter / destructuring `componentN()` on a `Pair`/`Triple`/pure `data class` -> `projectLazyField`
        structLowering.tryLowerLazyFieldProjection(
            expr = expr,
            expectedInnerType = expectedInnerType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = locationHint,
        )?.let { return it }

        // 6. `if` / `when` -> lazy selector node (evaluates condition lazily, only pulls taken branch!)
        if (expr is IrWhen) {
            return controlFlowLowering.lowerLazyWhen(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars, locationHint)
        }

        // 6b. `try` / `catch` / `finally` -> lazy try-catch node
        if (expr is IrTry) {
            return controlFlowLowering.lowerLazyTry(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars, locationHint)
        }

        // 7. General expression: first hoist any inline struct field projections (e.g. `"${p.second}"`)
        //    so sibling fields of `p` are never prefetched or evaluated!
        val normalizedExpr = if (preStatements != null) {
            structLowering.hoistInlineFieldProjections(expr, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        } else {
            expr
        }

        val referencedLazy = lazyReadRewriter.collectReferencedLazyVars(normalizedExpr, lazyVars)
        val hasAnyLazyRef = referencedLazy.isNotEmpty() || lazyReadRewriter.collectAllLazyVarRefs(normalizedExpr, lazyVars).isNotEmpty()
        val hasNestedCascade = lazyReadRewriter.containsPureCascadeOrLeaf(normalizedExpr)

        if (!hasAnyLazyRef && !hasNestedCascade) {
            return builders.buildPureLazyValueCall(normalizedExpr, expectedInnerType)
        }

        return buildCombinatorNode(
            innerExpr = normalizedExpr,
            innerType = expectedInnerType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            prefetchVars = referencedLazy,
            location = locationHint,
        )
    }

    internal fun tryLowerBuiltinCascadeCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression? = when (call.symbol.owner.fqNameWhenAvailable) {
        symbols.cascadeMapFqName -> lowerCascadeMapCall(call, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        symbols.tapWithLazyFqName -> lowerTapWithLazyCall(call, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        symbols.batchLoaderLoadFqName -> lowerBatchLoaderLoadCall(call, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        symbols.batchLoaderLoadAllFqName -> lowerBatchLoaderLoadAllCall(call, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        symbols.cascadeBatchFqName -> lowerCascadeBatchCall(call, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        symbols.cascadeBatchAllFqName -> lowerCascadeBatchAllCall(call, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        symbols.collectToListFqName -> lowerCollectToListCall(call, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        symbols.randomAccessStreamFqName -> lowerRandomAccessStreamCall(call, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        else -> null
    }

    private fun extractBatchLoaderKeyValueTypes(
        loaderType: IrType,
        fallbackKeyType: IrType,
        fallbackValueType: IrType,
    ): Pair<IrType, IrType> {
        val simple = symbols.unwrapLazyType(loaderType) as? IrSimpleType
        val kType = simple?.arguments?.getOrNull(0)?.typeOrNull ?: fallbackKeyType
        val vType = simple?.arguments?.getOrNull(1)?.typeOrNull ?: fallbackValueType
        return kType to vType
    }

    private fun inferBatchLoaderLocation(loaderExpr: IrExpression, methodName: String, fallback: String): String {
        val name = when (loaderExpr) {
            is IrCall -> {
                val fnName = loaderExpr.symbol.owner.name.asString()
                if (fnName.startsWith("<get-") && fnName.endsWith(">")) {
                    fnName.removePrefix("<get-").removeSuffix(">")
                } else {
                    fnName
                }
            }

            is IrGetValue -> loaderExpr.symbol.owner.name.asString()

            else -> null
        }
        return if (!name.isNullOrBlank() && !name.startsWith("<")) "$name.$methodName" else fallback
    }

    internal fun lowerBatchLoaderLoadCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val internalFn = symbols.batchLoaderLoadInternalSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call
        val loaderExpr = call.arguments.getOrNull(0) ?: return call
        val keyExpr = call.arguments.getOrNull(1) ?: return call
        val resolvedLocation = inferBatchLoaderLocation(loaderExpr, "load", locationHint)

        val loaderInnerType = symbols.unwrapLazyType(loaderExpr.type)
        val (kType, vType) = extractBatchLoaderKeyValueTypes(
            loaderType = loaderInnerType,
            fallbackKeyType = symbols.unwrapLazyType(keyExpr.type),
            fallbackValueType = symbols.unwrapLazyType(call.type),
        )

        val liftedLoader = liftExpressionToLazy(
            expr = loaderExpr,
            expectedInnerType = loaderInnerType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#loader",
        )
        val liftedKey = liftExpressionToLazy(
            expr = keyExpr,
            expectedInnerType = kType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#key",
        )

        return IrCallImpl(
            call.startOffset,
            call.endOffset,
            lazyCls.typeWith(vType),
            internalFn,
            typeArgumentsCount = 2,
        ).apply {
            typeArguments[0] = kType
            typeArguments[1] = vType
            arguments[0] = liftedLoader
            arguments[1] = liftedKey
            arguments[2] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[3] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, resolvedLocation)
        }
    }

    internal fun lowerBatchLoaderLoadAllCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val internalFn = symbols.batchLoaderLoadAllInternalSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call
        val loaderExpr = call.arguments.getOrNull(0) ?: return call
        val keysExpr = call.arguments.getOrNull(1) ?: return call
        val resolvedLocation = inferBatchLoaderLocation(loaderExpr, "loadAll", locationHint)

        val loaderInnerType = symbols.unwrapLazyType(loaderExpr.type)
        val (kType, vType) = extractBatchLoaderKeyValueTypes(
            loaderType = loaderInnerType,
            fallbackKeyType = pluginContext.irBuiltIns.anyNType,
            fallbackValueType = pluginContext.irBuiltIns.anyNType,
        )
        val keysListType = pluginContext.irBuiltIns.listClass.typeWith(kType)
        val returnMapType = symbols.unwrapLazyType(call.type)

        val liftedLoader = liftExpressionToLazy(
            expr = loaderExpr,
            expectedInnerType = loaderInnerType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#loader",
        )
        val liftedKeys = liftExpressionToLazy(
            expr = keysExpr,
            expectedInnerType = keysListType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#keys",
        )

        return IrCallImpl(
            call.startOffset,
            call.endOffset,
            lazyCls.typeWith(returnMapType),
            internalFn,
            typeArgumentsCount = 2,
        ).apply {
            typeArguments[0] = kType
            typeArguments[1] = vType
            arguments[0] = liftedLoader
            arguments[1] = liftedKeys
            arguments[2] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[3] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, resolvedLocation)
        }
    }

    private fun rewriteSuspendBatchFn(
        batchFnExpr: IrExpression,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
    ): IrExpression {
        if (batchFnExpr is IrFunctionExpression && lazyReadRewriter.collectAllLazyVarRefs(batchFnExpr.function, lazyVars).isNotEmpty()) {
            val fn = batchFnExpr.function
            fn.body?.let { body ->
                lazyReadRewriter.rewriteReturnsAndLazyReads(
                    element = body,
                    oldReturnTarget = fn.symbol,
                    newReturnTarget = fn.symbol,
                    enclosingFunction = fn,
                    contextParam = contextParam,
                    lazyVars = lazyVars,
                )
            }
        }
        return batchFnExpr
    }

    internal fun lowerCascadeBatchCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val internalFn = symbols.cascadeBatchInternalSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call
        val groupExpr = call.arguments.getOrNull(0) ?: return call
        val keyExpr = call.arguments.getOrNull(1) ?: return call
        val windowExpr = call.arguments.getOrNull(2)
        val batchFnExpr = call.arguments.getOrNull(3) ?: return call

        val kType = call.typeArguments.getOrNull(0) ?: symbols.unwrapLazyType(keyExpr.type)
        val vType = call.typeArguments.getOrNull(1) ?: symbols.unwrapLazyType(call.type)

        val liftedGroup = liftExpressionToLazy(
            expr = groupExpr,
            expectedInnerType = pluginContext.irBuiltIns.stringType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#group",
        )
        val liftedKey = liftExpressionToLazy(
            expr = keyExpr,
            expectedInnerType = kType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#key",
        )
        val liftedWindow = if (windowExpr != null) {
            liftExpressionToLazy(
                expr = windowExpr,
                expectedInnerType = pluginContext.irBuiltIns.longType,
                enclosingFunction = enclosingFunction,
                contextParam = contextParam,
                lazyVars = lazyVars,
                preStatements = preStatements,
                locationHint = "$locationHint#windowMs",
            )
        } else {
            builders.buildPureLazyValueCall(
                IrConstImpl.long(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.longType, 2L),
                pluginContext.irBuiltIns.longType,
            )
        }
        val rewrittenBatchFn = rewriteSuspendBatchFn(batchFnExpr, contextParam, lazyVars)

        return IrCallImpl(
            call.startOffset,
            call.endOffset,
            lazyCls.typeWith(vType),
            internalFn,
            typeArgumentsCount = 2,
        ).apply {
            typeArguments[0] = kType
            typeArguments[1] = vType
            arguments[0] = liftedGroup
            arguments[1] = liftedKey
            arguments[2] = liftedWindow
            arguments[3] = rewrittenBatchFn
            arguments[4] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[5] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
        }
    }

    internal fun lowerCascadeBatchAllCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val internalFn = symbols.cascadeBatchAllInternalSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call
        val groupExpr = call.arguments.getOrNull(0) ?: return call
        val keysExpr = call.arguments.getOrNull(1) ?: return call
        val windowExpr = call.arguments.getOrNull(2)
        val batchFnExpr = call.arguments.getOrNull(3) ?: return call

        val kType = call.typeArguments.getOrNull(0) ?: pluginContext.irBuiltIns.anyNType
        val vType = call.typeArguments.getOrNull(1) ?: pluginContext.irBuiltIns.anyNType
        val keysListType = pluginContext.irBuiltIns.listClass.typeWith(kType)
        val returnMapType = symbols.unwrapLazyType(call.type)

        val liftedGroup = liftExpressionToLazy(
            expr = groupExpr,
            expectedInnerType = pluginContext.irBuiltIns.stringType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#group",
        )
        val liftedKeys = liftExpressionToLazy(
            expr = keysExpr,
            expectedInnerType = keysListType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#keys",
        )
        val liftedWindow = if (windowExpr != null) {
            liftExpressionToLazy(
                expr = windowExpr,
                expectedInnerType = pluginContext.irBuiltIns.longType,
                enclosingFunction = enclosingFunction,
                contextParam = contextParam,
                lazyVars = lazyVars,
                preStatements = preStatements,
                locationHint = "$locationHint#windowMs",
            )
        } else {
            builders.buildPureLazyValueCall(
                IrConstImpl.long(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.longType, 2L),
                pluginContext.irBuiltIns.longType,
            )
        }
        val rewrittenBatchFn = rewriteSuspendBatchFn(batchFnExpr, contextParam, lazyVars)

        return IrCallImpl(
            call.startOffset,
            call.endOffset,
            lazyCls.typeWith(returnMapType),
            internalFn,
            typeArgumentsCount = 2,
        ).apply {
            typeArguments[0] = kType
            typeArguments[1] = vType
            arguments[0] = liftedGroup
            arguments[1] = liftedKeys
            arguments[2] = liftedWindow
            arguments[3] = rewrittenBatchFn
            arguments[4] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[5] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
        }
    }

    internal fun lowerCollectToListCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val internalFn = symbols.collectToListInternalSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call
        val streamExpr = call.arguments.getOrNull(0) ?: return call
        val elemType = call.typeArguments.getOrNull(0) ?: pluginContext.irBuiltIns.anyNType
        val returnListType = pluginContext.irBuiltIns.listClass.typeWith(elemType)

        val liftedStream = liftExpressionToLazy(
            expr = streamExpr,
            expectedInnerType = symbols.unwrapLazyType(streamExpr.type),
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#stream",
        )

        return IrCallImpl(
            call.startOffset,
            call.endOffset,
            lazyCls.typeWith(returnListType),
            internalFn,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = elemType
            arguments[0] = liftedStream
            arguments[1] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[2] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
        }
    }

    internal fun lowerRandomAccessStreamCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val internalFn = symbols.randomAccessStreamInternalSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call
        val ctxCls = symbols.graphContextClassSymbol ?: return call

        val sizeExpr = call.arguments.getOrNull(0) ?: return call
        val fetchExpr = call.arguments.getOrNull(1) as? IrFunctionExpression ?: return call
        val elemType = call.typeArguments.getOrNull(0) ?: pluginContext.irBuiltIns.anyNType
        val intType = pluginContext.irBuiltIns.intType
        val lazyIntType = lazyCls.typeWith(intType)
        val lazyElemType = lazyCls.typeWith(elemType)
        val returnStreamType = symbols.unwrapLazyType(call.type)

        val liftedSize = liftExpressionToLazy(
            expr = sizeExpr,
            expectedInnerType = intType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#size",
        )

        val origLambda = fetchExpr.function
        val origBody = origLambda.body as? IrBlockBody ?: return call
        val origParam = origLambda.parameters.firstOrNull { it.kind == IrParameterKind.Regular } ?: return call

        val fetchFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = lazyElemType
            isSuspend = false
        }.apply {
            parent = enclosingFunction
        }

        val idxLazyParam = fetchFn.addValueParameter {
            name = origParam.name
            type = lazyIntType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }
        val innerCtxParam = fetchFn.addValueParameter {
            name = Name.identifier(CONTEXT_PARAM_NAME)
            type = ctxCls.typeWith()
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val newBody = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.addAll(origBody.statements)
        }
        newBody.patchDeclarationParents(fetchFn)

        newBody.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    if (expression.symbol == origParam.symbol) {
                        return IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            intType,
                            idxLazyParam.symbol,
                            expression.origin,
                        )
                    }
                    return super.visitGetValue(expression)
                }

                override fun visitReturn(expression: IrReturn): IrExpression {
                    val visited = super.visitReturn(expression) as IrReturn
                    return if (visited.returnTargetSymbol == origLambda.symbol) {
                        IrReturnImpl(visited.startOffset, visited.endOffset, visited.type, fetchFn.symbol, visited.value)
                    } else {
                        visited
                    }
                }
            },
            null,
        )

        val childLazyVars = lazyVars.toMutableMap()
        childLazyVars[idxLazyParam.symbol] = intType
        lowerBlockStatements(
            statements = newBody.statements,
            enclosingFunction = fetchFn,
            contextParam = innerCtxParam,
            lazyVars = childLazyVars,
            expectedReturnInnerType = elemType,
            synthesizeImplicitUnitReturn = true,
        )
        newBody.patchDeclarationParents(fetchFn)
        fetchFn.body = newBody

        val fnExpr = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.functionN(2).typeWith(
                lazyIntType,
                ctxCls.typeWith(),
                lazyElemType,
            ),
            fetchFn,
            IrStatementOrigin.LAMBDA,
        )

        return IrCallImpl(
            call.startOffset,
            call.endOffset,
            lazyCls.typeWith(returnStreamType),
            internalFn,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = elemType
            arguments[0] = liftedSize
            arguments[1] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[2] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
            arguments[3] = fnExpr
        }
    }

    internal fun lowerCascadeMapCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val mapInternalFn = symbols.cascadeMapInternalSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call
        val ctxCls = symbols.graphContextClassSymbol ?: return call

        val itemsExpr = call.arguments.getOrNull(0) ?: return call
        val transformExpr = call.arguments.getOrNull(1) as? IrFunctionExpression ?: return call
        val elemType = call.typeArguments.getOrNull(0) ?: pluginContext.irBuiltIns.anyNType
        val resultElemType = call.typeArguments.getOrNull(1) ?: pluginContext.irBuiltIns.anyNType

        val listElemType = pluginContext.irBuiltIns.listClass.typeWith(elemType)
        val listResultType = pluginContext.irBuiltIns.listClass.typeWith(resultElemType)
        val lazyElemType = lazyCls.typeWith(elemType)
        val lazyResultElemType = lazyCls.typeWith(resultElemType)

        val liftedItems = liftExpressionToLazy(
            expr = itemsExpr,
            expectedInnerType = listElemType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#items",
        )

        val origLambda = transformExpr.function
        val origBody = origLambda.body as? IrBlockBody ?: return call
        val origParam = origLambda.parameters.firstOrNull { it.kind == IrParameterKind.Regular } ?: return call

        val mapFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = lazyResultElemType
            isSuspend = false
        }.apply {
            parent = enclosingFunction
        }

        val itemLazyParam = mapFn.addValueParameter {
            name = origParam.name
            type = lazyElemType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }
        val innerCtxParam = mapFn.addValueParameter {
            name = Name.identifier(CONTEXT_PARAM_NAME)
            type = ctxCls.typeWith()
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val newBody = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.addAll(origBody.statements)
        }
        newBody.patchDeclarationParents(mapFn)

        newBody.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    if (expression.symbol == origParam.symbol) {
                        return IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            elemType,
                            itemLazyParam.symbol,
                            expression.origin,
                        )
                    }
                    return super.visitGetValue(expression)
                }

                override fun visitReturn(expression: IrReturn): IrExpression {
                    val visited = super.visitReturn(expression) as IrReturn
                    return if (visited.returnTargetSymbol == origLambda.symbol) {
                        IrReturnImpl(visited.startOffset, visited.endOffset, visited.type, mapFn.symbol, visited.value)
                    } else {
                        visited
                    }
                }
            },
            null,
        )

        val childLazyVars = lazyVars.toMutableMap()
        childLazyVars[itemLazyParam.symbol] = elemType
        lowerBlockStatements(
            statements = newBody.statements,
            enclosingFunction = mapFn,
            contextParam = innerCtxParam,
            lazyVars = childLazyVars,
            expectedReturnInnerType = resultElemType,
            synthesizeImplicitUnitReturn = true,
        )
        newBody.patchDeclarationParents(mapFn)
        mapFn.body = newBody

        val fnExpr = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.functionN(2).typeWith(
                lazyElemType,
                ctxCls.typeWith(),
                lazyResultElemType,
            ),
            mapFn,
            IrStatementOrigin.LAMBDA,
        )

        return IrCallImpl(
            call.startOffset,
            call.endOffset,
            lazyCls.typeWith(listResultType),
            mapInternalFn,
            typeArgumentsCount = 2,
        ).apply {
            typeArguments[0] = elemType
            typeArguments[1] = resultElemType
            arguments[0] = liftedItems
            arguments[1] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[2] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
            arguments[3] = fnExpr
        }
    }

    internal fun lowerTapWithLazyCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val tapInternalFn = symbols.tapWithLazyInternalSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call

        val streamExpr = call.arguments.getOrNull(0) ?: return call
        val depExpr = call.arguments.getOrNull(1) ?: return call
        val metricExpr = call.arguments.getOrNull(2) ?: return call

        val tType = call.typeArguments.getOrNull(0) ?: pluginContext.irBuiltIns.anyNType
        val mType = call.typeArguments.getOrNull(1) ?: pluginContext.irBuiltIns.anyNType
        val dType = call.typeArguments.getOrNull(2) ?: pluginContext.irBuiltIns.anyNType

        val liftedStream = liftExpressionToLazy(
            expr = streamExpr,
            expectedInnerType = symbols.unwrapLazyType(streamExpr.type),
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#stream",
        )
        val liftedDep = liftExpressionToLazy(
            expr = depExpr,
            expectedInnerType = dType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#dep",
        )

        val metricLazyRefs = lazyReadRewriter.collectAllLazyVarRefs(metricExpr, lazyVars)
        if (metricLazyRefs.isEmpty()) {
            return IrCallImpl(
                call.startOffset,
                call.endOffset,
                lazyCls.typeWith(call.type),
                tapInternalFn,
                typeArgumentsCount = 3,
            ).apply {
                typeArguments[0] = tType
                typeArguments[1] = mType
                typeArguments[2] = dType
                arguments[0] = liftedStream
                arguments[1] = liftedDep
                arguments[2] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
                arguments[3] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
                arguments[4] = metricExpr
            }
        }

        // `metricExpr` captures outer `lazyVars` (e.g. a @Cascade parameter): hoist `liftedStream`
        // and `liftedDep` into temps, prefetch `liftedStream` + captured `metricLazyRefs` (NEVER
        // prefetching `liftedDep`!), await captured `metricLazyRefs` inside a suspend node, and
        // delegate to `tapWithLazyInternal`.
        val nodeFn = symbols.graphNodeSymbol ?: return call
        val innerReturnType = symbols.unwrapLazyType(call.type)
        val lazyReturnType = lazyCls.typeWith(innerReturnType)

        val streamVar = builders.buildTempVariable(
            namePrefix = "_cascadeTapStream",
            type = liftedStream.type,
            initializer = liftedStream,
            parent = enclosingFunction,
            startOffset = streamExpr.startOffset,
            endOffset = streamExpr.endOffset,
        )
        val depVar = builders.buildTempVariable(
            namePrefix = "_cascadeTapDep",
            type = liftedDep.type,
            initializer = liftedDep,
            parent = enclosingFunction,
            startOffset = depExpr.startOffset,
            endOffset = depExpr.endOffset,
        )

        val computeFn = builders.buildSuspendComputeFn(enclosingFunction, innerReturnType)
        val rewrittenMetricExpr = if (metricExpr is IrFunctionExpression && !metricExpr.function.isSuspend) {
            lazyReadRewriter.hoistLazyCapturesForNonSuspendLambda(metricExpr, metricExpr, computeFn, lazyVars)
        } else {
            lazyReadRewriter.rewriteExprLazyReads(metricExpr, computeFn, contextParam, lazyVars)
        }
        val tapCall = IrCallImpl(
            call.startOffset,
            call.endOffset,
            lazyReturnType,
            tapInternalFn,
            typeArgumentsCount = 3,
        ).apply {
            typeArguments[0] = tType
            typeArguments[1] = mType
            typeArguments[2] = dType
            arguments[0] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, streamVar.type, streamVar.symbol)
            arguments[1] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, depVar.type, depVar.symbol)
            arguments[2] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[3] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
            arguments[4] = rewrittenMetricExpr
        }
        computeFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.nothingType,
                    computeFn.symbol,
                    builders.buildLazyAwaitCall(tapCall, innerReturnType),
                ),
            )
        }
        computeFn.body?.patchDeclarationParents(computeFn)

        val nodeCall = builders.buildGraphNodeCall(
            contextParam = contextParam,
            innerType = innerReturnType,
            lazyReturnType = lazyReturnType,
            location = "$locationHint#capture",
            prefetchVars = (listOf(streamVar.symbol) + metricLazyRefs).distinct(),
            computeFn = computeFn,
            enclosingFunction = enclosingFunction,
            nodeFn = nodeFn,
        )
        val temps = listOf<IrStatement>(streamVar, depVar)
        return if (preStatements != null) {
            preStatements.addAll(temps)
            nodeCall
        } else {
            IrBlockImpl(
                startOffset = call.startOffset,
                endOffset = call.endOffset,
                type = lazyReturnType,
                origin = null,
                statements = temps + nodeCall,
            )
        }
    }

    internal fun lowerCascadeLeafCall(
        call: IrCall,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
    ): IrExpression {
        val explicitLoc = (call.arguments.getOrNull(0) as? IrConst)?.value as? String
        val resolvedLoc = explicitLoc?.takeIf { it.isNotBlank() } ?: symbols.defaultLocationForFunction(enclosingFunction)
        val lambdaExpr = call.arguments.getOrNull(1) as? IrFunctionExpression
            ?: return builders.buildPureLazyValueCall(call, expectedInnerType)

        val origLambdaFn = lambdaExpr.function
        val origBody = origLambdaFn.body as? IrBlockBody ?: return builders.buildPureLazyValueCall(call, expectedInnerType)
        val capturedLazy = lazyReadRewriter.collectReferencedLazyVars(origBody, lazyVars)

        val nodeFn = symbols.graphNodeSymbol ?: return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call
        val computeFn = builders.buildSuspendComputeFn(enclosingFunction, expectedInnerType)

        val newBody = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.addAll(origBody.statements)
        }
        newBody.patchDeclarationParents(computeFn)
        lazyReadRewriter.rewriteReturnsAndLazyReads(
            element = newBody,
            oldReturnTarget = origLambdaFn.symbol,
            newReturnTarget = computeFn.symbol,
            enclosingFunction = computeFn,
            contextParam = contextParam,
            lazyVars = lazyVars,
        )
        newBody.patchDeclarationParents(computeFn)
        computeFn.body = newBody

        return builders.buildGraphNodeCall(
            contextParam = contextParam,
            innerType = expectedInnerType,
            lazyReturnType = lazyCls.typeWith(expectedInnerType),
            location = resolvedLoc,
            prefetchVars = capturedLazy,
            computeFn = computeFn,
            enclosingFunction = enclosingFunction,
            nodeFn = nodeFn,
        )
    }

    internal fun lowerPureCascadeCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val info = symbols.pureFns.getValue(call.symbol)
        val lazyCls = symbols.lazyValueClassSymbol!!
        val targetFn = call.symbol.owner
        val innerReturnType = symbols.unwrapLazyType(call.type)
        val lazyReturnType = lazyCls.typeWith(innerReturnType)

        // Check if the dispatch receiver itself is lazy (e.g., `val g = loadGreeter(); g.format(x)`).
        val dispatchIdx = targetFn.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
        val origDispatch = if (dispatchIdx >= 0) call.arguments.getOrNull(dispatchIdx) else null
        if (origDispatch != null && (
                (origDispatch is IrGetValue && origDispatch.symbol in lazyVars) ||
                    lazyReadRewriter.collectAllLazyVarRefs(origDispatch, lazyVars).isNotEmpty() ||
                    lazyReadRewriter.containsPureCascadeOrLeaf(origDispatch)
                )
        ) {
            val nodeFn = symbols.graphNodeSymbol ?: return call
            val dispatchInnerType = symbols.unwrapLazyType(origDispatch.type)
            val liftedDispatch = liftExpressionToLazy(
                expr = origDispatch,
                expectedInnerType = dispatchInnerType,
                enclosingFunction = enclosingFunction,
                contextParam = contextParam,
                lazyVars = lazyVars,
                preStatements = preStatements,
                locationHint = "$locationHint#recv",
            )
            val blockStmts = mutableListOf<IrStatement>()
            val recvVar = builders.buildTempVariable(
                namePrefix = "_cascadeRecv",
                type = liftedDispatch.type,
                initializer = liftedDispatch,
                parent = enclosingFunction,
                startOffset = origDispatch.startOffset,
                endOffset = origDispatch.endOffset,
            )
            blockStmts.add(recvVar)

            // Only prefetch the dispatch receiver — never eagerly prefetch arguments, because
            // the target @Cascade method may ignore or conditionally use some arguments!
            val prefetchSyms = listOf<IrValueSymbol>(recvVar.symbol)
            val liftedArgSyms = mutableMapOf<Int, IrValueSymbol>()
            val liftedArgTypes = mutableMapOf<Int, IrType>()
            for (idx in call.arguments.indices) {
                if (idx == dispatchIdx) continue
                val origArg = call.arguments[idx] ?: continue
                if (info.originalParamTypes[idx] != null) {
                    val liftedArg = liftExpressionToLazy(
                        expr = origArg,
                        expectedInnerType = symbols.unwrapLazyType(origArg.type),
                        enclosingFunction = enclosingFunction,
                        contextParam = contextParam,
                        lazyVars = lazyVars,
                        preStatements = preStatements,
                        locationHint = "$locationHint#arg$idx",
                    )
                    val argVar = builders.buildTempVariable(
                        namePrefix = "_cascadeArg",
                        type = liftedArg.type,
                        initializer = liftedArg,
                        parent = enclosingFunction,
                        startOffset = origArg.startOffset,
                        endOffset = origArg.endOffset,
                    )
                    blockStmts.add(argVar)
                    liftedArgSyms[idx] = argVar.symbol
                    liftedArgTypes[idx] = liftedArg.type
                }
            }

            val computeFn = builders.buildSuspendComputeFn(enclosingFunction, innerReturnType)
            val innerCall = IrCallImpl(
                startOffset = call.startOffset,
                endOffset = call.endOffset,
                type = lazyReturnType,
                symbol = call.symbol,
                typeArgumentsCount = call.typeArguments.size,
                origin = call.origin,
                superQualifierSymbol = call.superQualifierSymbol,
            )
            for (i in call.typeArguments.indices) {
                innerCall.typeArguments[i] = call.typeArguments[i]
            }
            val awaitedRecv = builders.buildLazyAwaitCall(
                IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, liftedDispatch.type, recvVar.symbol),
                dispatchInnerType,
            )
            innerCall.arguments[dispatchIdx] = awaitedRecv
            for (idx in call.arguments.indices) {
                if (idx == dispatchIdx) continue
                val argSym = liftedArgSyms[idx]
                if (argSym != null) {
                    innerCall.arguments[idx] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, liftedArgTypes.getValue(idx), argSym)
                } else {
                    val origArg = call.arguments[idx]
                    if (origArg != null) innerCall.arguments[idx] = origArg
                }
            }
            for ((idx, param) in targetFn.parameters.withIndex()) {
                if (param.name.asString() == CONTEXT_PARAM_NAME) {
                    innerCall.arguments[idx] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
                }
            }
            computeFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
                statements.add(
                    IrReturnImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        pluginContext.irBuiltIns.nothingType,
                        computeFn.symbol,
                        builders.buildLazyAwaitCall(innerCall, innerReturnType),
                    ),
                )
            }
            val nodeCall = builders.buildGraphNodeCall(
                contextParam = contextParam,
                innerType = innerReturnType,
                lazyReturnType = lazyReturnType,
                location = locationHint,
                prefetchVars = prefetchSyms,
                computeFn = computeFn,
                enclosingFunction = enclosingFunction,
                nodeFn = nodeFn,
            )
            return if (preStatements != null) {
                preStatements.addAll(blockStmts)
                nodeCall
            } else {
                IrBlockImpl(
                    startOffset = call.startOffset,
                    endOffset = call.endOffset,
                    type = lazyReturnType,
                    origin = null,
                    statements = blockStmts + nodeCall,
                )
            }
        }

        val rebuilt = IrCallImpl(
            startOffset = call.startOffset,
            endOffset = call.endOffset,
            type = lazyReturnType,
            symbol = call.symbol,
            typeArgumentsCount = call.typeArguments.size,
            origin = call.origin,
            superQualifierSymbol = call.superQualifierSymbol,
        )
        for (i in call.typeArguments.indices) {
            rebuilt.typeArguments[i] = call.typeArguments[i]
        }

        for (idx in call.arguments.indices) {
            val origArg = call.arguments[idx] ?: continue
            val origParamType = info.originalParamTypes[idx]
            rebuilt.arguments[idx] = if (origParamType != null) {
                liftExpressionToLazy(
                    expr = origArg,
                    expectedInnerType = symbols.unwrapLazyType(origArg.type),
                    enclosingFunction = enclosingFunction,
                    contextParam = contextParam,
                    lazyVars = lazyVars,
                    preStatements = preStatements,
                    locationHint = "$locationHint#arg$idx",
                )
            } else {
                origArg
            }
        }

        for ((idx, param) in targetFn.parameters.withIndex()) {
            if (param.name.asString() == CONTEXT_PARAM_NAME) {
                rebuilt.arguments[idx] = IrGetValueImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    contextParam.type,
                    contextParam.symbol,
                )
            }
        }

        return rebuilt
    }

    private fun buildCombinatorNode(
        innerExpr: IrExpression,
        innerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        prefetchVars: List<IrValueSymbol>,
        location: String,
    ): IrExpression {
        val nodeFn = symbols.graphNodeSymbol ?: return innerExpr
        val lazyCls = symbols.lazyValueClassSymbol ?: return innerExpr
        val computeFn = builders.buildSuspendComputeFn(enclosingFunction, innerType)

        val rewrittenExpr = lazyReadRewriter.rewriteExprLazyReads(innerExpr, computeFn, contextParam, lazyVars)
        computeFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.nothingType,
                    computeFn.symbol,
                    rewrittenExpr,
                ),
            )
        }
        computeFn.body?.patchDeclarationParents(computeFn)

        return builders.buildGraphNodeCall(
            contextParam = contextParam,
            innerType = innerType,
            lazyReturnType = lazyCls.typeWith(innerType),
            location = location,
            prefetchVars = prefetchVars,
            computeFn = computeFn,
            enclosingFunction = enclosingFunction,
            nodeFn = nodeFn,
        )
    }

    private fun lowerCascadeGraphEntry(
        call: IrCall,
        isProfiled: Boolean,
        graphContextType: IrType,
    ): IrExpression {
        val targetSym = if (isProfiled) symbols.cascadeGraphProfiledInternalSymbol else symbols.cascadeGraphInternalSymbol
        if (targetSym == null) return call
        val lazyCls = symbols.lazyValueClassSymbol ?: return call

        val blockArgIndex = if (isProfiled) 2 else 3
        val blockExpr = call.arguments.getOrNull(blockArgIndex) as? IrFunctionExpression ?: return call
        val origLambda = blockExpr.function
        val origBody = origLambda.body as? IrBlockBody ?: return call
        val resultInnerType = origLambda.returnType
        val lazyResultType = lazyCls.typeWith(resultInnerType)

        val builderFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = lazyResultType
            isSuspend = false
        }.apply {
            parent = origLambda.parent
        }

        val ctxParam = builderFn.addValueParameter {
            name = Name.identifier(CONTEXT_PARAM_NAME)
            type = graphContextType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val newBody = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.addAll(origBody.statements)
        }
        newBody.patchDeclarationParents(builderFn)

        newBody.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitReturn(expression: IrReturn): IrExpression {
                    val visited = super.visitReturn(expression) as IrReturn
                    return if (visited.returnTargetSymbol == origLambda.symbol) {
                        IrReturnImpl(visited.startOffset, visited.endOffset, visited.type, builderFn.symbol, visited.value)
                    } else {
                        visited
                    }
                }
            },
            null,
        )

        val lazyVars = mutableMapOf<IrValueSymbol, IrType>()
        lowerBlockStatements(
            statements = newBody.statements,
            enclosingFunction = builderFn,
            contextParam = ctxParam,
            lazyVars = lazyVars,
            expectedReturnInnerType = resultInnerType,
            synthesizeImplicitUnitReturn = true,
        )
        newBody.patchDeclarationParents(builderFn)
        builderFn.body = newBody

        val builderExpr = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.functionN(1).typeWith(graphContextType, lazyResultType),
            builderFn,
            IrStatementOrigin.LAMBDA,
        )

        return IrCallImpl(
            call.startOffset,
            call.endOffset,
            call.type,
            targetSym,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = resultInnerType
            for (i in 0 until blockArgIndex) {
                arguments[i] = call.arguments[i]
            }
            arguments[blockArgIndex] = builderExpr
        }
    }

    companion object {
        const val CONTEXT_PARAM_NAME = "\$context"
    }
}
