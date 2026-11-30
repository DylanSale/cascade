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
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrElseBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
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
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

/**
 * Prototype K2 IR lowering for pure, non-suspending `@Cascade` DAG functions:
 *
 * 1. Rewrites every non-suspending `@Cascade` function `fun f(a: A, b: B): R` into
 *    `fun f(a: LazyValue<A>, b: LazyValue<B>, $context: GraphContext, $key: Int): LazyValue<R>`.
 * 2. Lowers `cascadeLeaf(location) { suspendBody }` calls into lazy `$context.node(...)` nodes
 *    that automatically prefetch and `.await()` any captured `LazyValue` variables.
 * 3. Mechanically lifts ordinary expressions and `if`/`when` branches referencing `LazyValue`s
 *    into `$context.node(prefetch = { listOf(...) }) { ... }` combinator or lazy selector nodes.
 * 4. Lowers `cascadeGraph { ... }` and `cascadeGraphProfiled { ... }` entry points into
 *    `cascadeGraphInternal { $context -> ... }` / `cascadeGraphProfiledInternal { $context -> ... }`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadePureDagLowering(
    private val pluginContext: IrPluginContext,
) {
    private val runtimePkg = FqName("com.mindphunk.cascade.runtime")
    private val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val graphContextClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.GraphContext"))
    private val lazyValueClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.LazyValue"))
    private val streamTicketClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.StreamTicket"))

    private val cascadeLeafFqName = FqName("com.mindphunk.cascade.runtime.cascadeLeaf")
    private val cascadeGraphFqName = FqName("com.mindphunk.cascade.runtime.cascadeGraph")
    private val cascadeGraphProfiledFqName = FqName("com.mindphunk.cascade.runtime.cascadeGraphProfiled")

    private val builtinsFinder by lazy { pluginContext.finderForBuiltins() }

    private val graphContextClassSymbol by lazy { builtinsFinder.findClass(graphContextClassId) }
    private val lazyValueClassSymbol by lazy { builtinsFinder.findClass(lazyValueClassId) }
    private val streamTicketClassSymbol by lazy { builtinsFinder.findClass(streamTicketClassId) }

    private val pureLazyValueSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("pureLazyValue"))).firstOrNull()
    }
    private val cascadeGraphInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("cascadeGraphInternal"))).firstOrNull()
    }
    private val cascadeGraphProfiledInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("cascadeGraphProfiledInternal"))).firstOrNull()
    }
    private val graphNodeSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("node"))).firstOrNull()
    }
    private val intXorSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(ClassId.topLevel(FqName("kotlin.Int")), Name.identifier("xor")))
            .firstOrNull { it.owner.parameters.size == 2 }
    }
    private val lazyAwaitSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(lazyValueClassId, Name.identifier("await"))).firstOrNull()
    }
    private val emptyListSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(FqName("kotlin.collections"), Name.identifier("emptyList")))
            .firstOrNull { it.owner.parameters.isEmpty() }
    }
    private val listOfVarargSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(FqName("kotlin.collections"), Name.identifier("listOf")))
            .firstOrNull { fn ->
                fn.owner.parameters.size == 1 && fn.owner.parameters[0].varargElementType != null
            }
    }

    private var nodeKeySeq: Int = 0x2000_0000

    private data class PureFnInfo(
        val originalReturnType: IrType,
        val originalParamTypes: Map<Int, IrType>, // parameter index -> unwrapped T
    )

    private val pureFns = mutableMapOf<IrSimpleFunctionSymbol, PureFnInfo>()

    fun lower(moduleFragment: IrModuleFragment) {
        val lazyCls = lazyValueClassSymbol ?: return
        val ctxCls = graphContextClassSymbol ?: return

        // Pass 1: Rewrite non-suspending @Cascade function signatures (params & return type -> LazyValue<T>)
        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
                    if (isPureCascadeFunction(declaration)) {
                        val origReturn = declaration.returnType
                        val origParamTypes = mutableMapOf<Int, IrType>()
                        for ((idx, param) in declaration.parameters.withIndex()) {
                            if (param.kind == IrParameterKind.Regular &&
                                param.name.asString() != CascadeSignatureLowering.CONTEXT_PARAM_NAME &&
                                param.name.asString() != CascadeSignatureLowering.KEY_PARAM_NAME
                            ) {
                                origParamTypes[idx] = param.type
                                if (!isLazyValueType(param.type)) {
                                    param.type = lazyCls.typeWith(param.type)
                                }
                            }
                        }
                        if (!isLazyValueType(origReturn)) {
                            declaration.returnType = lazyCls.typeWith(origReturn)
                        }
                        if (declaration.parameters.none { it.name.asString() == CascadeSignatureLowering.CONTEXT_PARAM_NAME }) {
                            declaration.addValueParameter {
                                name = Name.identifier(CascadeSignatureLowering.CONTEXT_PARAM_NAME)
                                type = ctxCls.typeWith()
                                origin = IrDeclarationOrigin.DEFINED
                                kind = IrParameterKind.Regular
                            }
                            declaration.addValueParameter {
                                name = Name.identifier(CascadeSignatureLowering.KEY_PARAM_NAME)
                                type = pluginContext.irBuiltIns.intType
                                origin = IrDeclarationOrigin.DEFINED
                                kind = IrParameterKind.Regular
                            }
                        }
                        pureFns[declaration.symbol] = PureFnInfo(
                            originalReturnType = origReturn,
                            originalParamTypes = origParamTypes,
                        )
                    }
                    return super.visitSimpleFunction(declaration)
                }
            },
            null,
        )

        // Pass 2: Lower bodies of non-suspending @Cascade functions
        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
                    val info = pureFns[declaration.symbol]
                    if (info != null) {
                        lowerPureCascadeFunctionBody(declaration, info)
                        return declaration
                    }
                    return super.visitSimpleFunction(declaration)
                }
            },
            null,
        )

        // Pass 3: Lower `cascadeGraph { ... }` and `cascadeGraphProfiled { ... }` entry points
        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitCall(expression: IrCall): IrExpression {
                    val visited = super.visitCall(expression) as IrCall
                    val fq = visited.symbol.owner.fqNameWhenAvailable
                    if (fq == cascadeGraphFqName || fq == cascadeGraphProfiledFqName) {
                        return lowerCascadeGraphEntry(visited, fq == cascadeGraphProfiledFqName, ctxCls.typeWith())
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
        return declaration.hasAnnotation(cascadeFqName) ||
            declaration.overriddenSymbols.any { it.owner.hasAnnotation(cascadeFqName) }
    }

    private fun isLazyValueType(type: IrType): Boolean = type.classFqName == lazyValueClassId.asSingleFqName()

    private fun unwrapLazyType(type: IrType): IrType = if (isLazyValueType(type)) {
        (type as? IrSimpleType)?.arguments?.firstOrNull()?.typeOrNull ?: pluginContext.irBuiltIns.anyNType
    } else {
        type
    }

    private fun lowerPureCascadeFunctionBody(declaration: IrSimpleFunction, info: PureFnInfo) {
        val body = declaration.body as? IrBlockBody ?: return
        val contextParam = declaration.parameters.firstOrNull {
            it.type.classFqName == graphContextClassId.asSingleFqName()
        } ?: return

        val lazyVars = mutableMapOf<IrValueSymbol, IrType>() // symbol -> unwrapped T
        for ((idx, origType) in info.originalParamTypes) {
            val param = declaration.parameters[idx]
            lazyVars[param.symbol] = unwrapLazyType(origType)
        }

        lowerBlockStatements(
            statements = body.statements,
            enclosingFunction = declaration,
            contextParam = contextParam,
            lazyVars = lazyVars,
            expectedReturnInnerType = unwrapLazyType(info.originalReturnType),
        )
    }

    private fun lowerBlockStatements(
        statements: MutableList<IrStatement>,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        expectedReturnInnerType: IrType,
    ) {
        for (i in statements.indices) {
            val stmt = statements[i]
            when (stmt) {
                is IrVariable -> {
                    val init = stmt.initializer ?: continue
                    val innerType = unwrapLazyType(stmt.type)
                    val lifted = liftExpressionToLazy(
                        expr = init,
                        expectedInnerType = innerType,
                        enclosingFunction = enclosingFunction,
                        contextParam = contextParam,
                        lazyVars = lazyVars,
                        locationHint = "${enclosingFunction.name.asString()}.${stmt.name.asString()}",
                    )
                    stmt.type = lifted.type
                    stmt.initializer = lifted
                    lazyVars[stmt.symbol] = innerType
                }

                is IrReturn -> {
                    if (stmt.returnTargetSymbol == enclosingFunction.symbol) {
                        val lifted = liftExpressionToLazy(
                            expr = stmt.value,
                            expectedInnerType = expectedReturnInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            locationHint = "${enclosingFunction.name.asString()}#return",
                        )
                        statements[i] = IrReturnImpl(
                            startOffset = stmt.startOffset,
                            endOffset = stmt.endOffset,
                            type = stmt.type,
                            returnTargetSymbol = stmt.returnTargetSymbol,
                            value = lifted,
                        )
                    }
                }
            }
        }
    }

    /**
     * Lifts any expression of type `T` inside a pure `@Cascade` body into an expression of type
     * `LazyValue<T>` with automatic dependency prefetching and lazy conditional evaluation.
     */
    private fun liftExpressionToLazy(
        expr: IrExpression,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
        locationHint: String,
    ): IrExpression {
        // 1. Already a lazy variable reference -> return directly!
        if (expr is IrGetValue && expr.symbol in lazyVars) {
            return IrGetValueImpl(
                expr.startOffset,
                expr.endOffset,
                lazyValueClassSymbol!!.typeWith(lazyVars.getValue(expr.symbol)),
                expr.symbol,
                expr.origin,
            )
        }

        // 2. `cascadeLeaf(location) { suspendBody }` -> `$context.node(key, loc, prefetch = ...) { ... }`
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName) {
            return lowerCascadeLeafCall(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars, locationHint)
        }

        // 3. Call to another pure `@Cascade` function -> lift each argument and return its LazyValue<T>
        if (expr is IrCall && expr.symbol in pureFns) {
            return lowerPureCascadeCall(expr, enclosingFunction, contextParam, lazyVars, locationHint)
        }

        // 4. `if` / `when` -> lazy selector node (evaluates condition lazily, only pulls taken branch!)
        if (expr is IrWhen) {
            return lowerLazyWhen(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars, locationHint)
        }

        // 5. General expression: check if it references any lazyVars or pure @Cascade calls
        val referencedLazy = collectReferencedLazyVars(expr, lazyVars)
        val hasNestedCascade = containsPureCascadeOrLeaf(expr)

        if (referencedLazy.isEmpty() && !hasNestedCascade) {
            return buildPureLazyValueCall(expr, expectedInnerType)
        }

        // Lift general expression into `$context.node(prefetch = { listOf(referencedLazy...) }) { expr[v -> v.await()] }`
        return buildCombinatorNode(
            innerExpr = expr,
            innerType = expectedInnerType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            prefetchVars = referencedLazy,
            location = locationHint,
        )
    }

    private fun lowerCascadeLeafCall(
        call: IrCall,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
        locationHint: String,
    ): IrExpression {
        val locArg = (call.arguments.getOrNull(0) as? IrConst)?.value as? String ?: locationHint
        val lambdaExpr = call.arguments.getOrNull(1) as? IrFunctionExpression
            ?: return buildPureLazyValueCall(call, expectedInnerType)

        val origLambdaFn = lambdaExpr.function
        val origBody = origLambdaFn.body as? IrBlockBody ?: return buildPureLazyValueCall(call, expectedInnerType)
        val capturedLazy = collectReferencedLazyVars(origBody, lazyVars)

        val nodeFn = graphNodeSymbol ?: return call
        val lazyCls = lazyValueClassSymbol ?: return call
        val ticketListType = pluginContext.irBuiltIns.listClass.typeWith(
            streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
        )

        val computeFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = expectedInnerType
            isSuspend = true
        }.apply {
            parent = enclosingFunction
        }
        computeFn.addValueParameter {
            name = Name.identifier("reservedTickets")
            type = ticketListType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val newBody = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.addAll(origBody.statements)
        }
        newBody.statements.forEach { if (it is IrDeclaration) it.parent = computeFn }
        rewriteReturnsAndLazyReads(
            element = newBody,
            oldReturnTarget = origLambdaFn.symbol,
            newReturnTarget = computeFn.symbol,
            enclosingFunction = computeFn,
            contextParam = contextParam,
            lazyVars = lazyVars,
        )
        computeFn.body = newBody

        return buildGraphNodeCall(
            contextParam = contextParam,
            innerType = expectedInnerType,
            lazyReturnType = lazyCls.typeWith(expectedInnerType),
            location = locArg,
            prefetchVars = capturedLazy,
            computeFn = computeFn,
            enclosingFunction = enclosingFunction,
            nodeFn = nodeFn,
        )
    }

    private fun lowerPureCascadeCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
        locationHint: String,
    ): IrExpression {
        val info = pureFns.getValue(call.symbol)
        val lazyCls = lazyValueClassSymbol!!
        val targetFn = call.symbol.owner
        val lazyReturnType = lazyCls.typeWith(unwrapLazyType(info.originalReturnType))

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

        // Copy existing arguments (dispatch/extension receivers + lifted regular user args)
        for (idx in call.arguments.indices) {
            val origArg = call.arguments[idx] ?: continue
            val origParamType = info.originalParamTypes[idx]
            rebuilt.arguments[idx] = if (origParamType != null) {
                liftExpressionToLazy(
                    expr = origArg,
                    expectedInnerType = unwrapLazyType(origParamType),
                    enclosingFunction = enclosingFunction,
                    contextParam = contextParam,
                    lazyVars = lazyVars,
                    locationHint = "$locationHint#arg$idx",
                )
            } else {
                origArg
            }
        }

        // Thread hidden `$context` and `$key` on the rebuilt call
        for ((idx, param) in targetFn.parameters.withIndex()) {
            if (param.name.asString() == CascadeSignatureLowering.CONTEXT_PARAM_NAME) {
                rebuilt.arguments[idx] = IrGetValueImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    contextParam.type,
                    contextParam.symbol,
                )
            } else if (param.name.asString() == CascadeSignatureLowering.KEY_PARAM_NAME) {
                rebuilt.arguments[idx] = IrConstImpl.int(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.intType,
                    nextNodeKey(),
                )
            }
        }

        return rebuilt
    }

    private fun lowerLazyWhen(
        whenExpr: IrWhen,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
        locationHint: String,
    ): IrExpression {
        // Collect ONLY lazyVars referenced in branch conditions (never speculatively prefetch untaken branches!)
        val condLazyVars = linkedSetOf<IrValueSymbol>()
        for (branch in whenExpr.branches) {
            condLazyVars.addAll(collectReferencedLazyVars(branch.condition, lazyVars))
        }

        val nodeFn = graphNodeSymbol ?: return whenExpr
        val lazyCls = lazyValueClassSymbol ?: return whenExpr
        val ticketListType = pluginContext.irBuiltIns.listClass.typeWith(
            streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
        )

        val computeFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = expectedInnerType
            isSuspend = true
        }.apply {
            parent = enclosingFunction
        }
        computeFn.addValueParameter {
            name = Name.identifier("reservedTickets")
            type = ticketListType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        // Build rewritten IrWhen inside computeFn:
        // - Each condition replaces lazyVars with `.await()`
        // - Each branch result is lifted to LazyValue<T> and `.await()`ed ONLY when that branch is taken!
        val newBranches = mutableListOf<IrBranch>()
        for (branch in whenExpr.branches) {
            val newCond = rewriteExprLazyReads(branch.condition, computeFn, contextParam, lazyVars)
            val liftedBranchResult = liftExpressionToLazy(
                expr = branch.result,
                expectedInnerType = expectedInnerType,
                enclosingFunction = computeFn,
                contextParam = contextParam,
                lazyVars = lazyVars,
                locationHint = "$locationHint#branch",
            )
            val awaitedBranchResult = buildLazyAwaitCall(liftedBranchResult, expectedInnerType)
            val isElse = branch.condition is IrConst && (branch.condition as IrConst).value == true
            if (isElse) {
                newBranches.add(IrElseBranchImpl(branch.startOffset, branch.endOffset, newCond, awaitedBranchResult))
            } else {
                newBranches.add(IrBranchImpl(branch.startOffset, branch.endOffset, newCond, awaitedBranchResult))
            }
        }

        val rewrittenWhen = IrWhenImpl(
            startOffset = whenExpr.startOffset,
            endOffset = whenExpr.endOffset,
            type = expectedInnerType,
            origin = whenExpr.origin,
            branches = newBranches,
        )

        computeFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.nothingType,
                    computeFn.symbol,
                    rewrittenWhen,
                ),
            )
        }

        return buildGraphNodeCall(
            contextParam = contextParam,
            innerType = expectedInnerType,
            lazyReturnType = lazyCls.typeWith(expectedInnerType),
            location = locationHint,
            prefetchVars = condLazyVars.toList(),
            computeFn = computeFn,
            enclosingFunction = enclosingFunction,
            nodeFn = nodeFn,
        )
    }

    private fun buildCombinatorNode(
        innerExpr: IrExpression,
        innerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
        prefetchVars: List<IrValueSymbol>,
        location: String,
    ): IrExpression {
        val nodeFn = graphNodeSymbol ?: return innerExpr
        val lazyCls = lazyValueClassSymbol ?: return innerExpr
        val ticketListType = pluginContext.irBuiltIns.listClass.typeWith(
            streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
        )

        val computeFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = innerType
            isSuspend = true
        }.apply {
            parent = enclosingFunction
        }
        computeFn.addValueParameter {
            name = Name.identifier("reservedTickets")
            type = ticketListType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val rewrittenExpr = rewriteExprLazyReads(innerExpr, computeFn, contextParam, lazyVars)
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

        return buildGraphNodeCall(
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

    private fun buildGraphNodeCall(
        contextParam: IrValueParameter,
        innerType: IrType,
        lazyReturnType: IrType,
        location: String,
        prefetchVars: List<IrValueSymbol>,
        computeFn: IrSimpleFunction,
        enclosingFunction: IrFunction,
        nodeFn: IrSimpleFunctionSymbol,
    ): IrExpression {
        val lazyAnyType = lazyValueClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType)
        val lazyListType = pluginContext.irBuiltIns.listClass.typeWith(lazyAnyType)
        val ticketListType = pluginContext.irBuiltIns.listClass.typeWith(
            streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
        )

        // onReserveTickets = { emptyList() }
        val reserveFn = buildEmptyListLambda(enclosingFunction, ticketListType, streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType))
        // prefetch = { listOf(v1, v2, ...) }
        val prefetchFn = buildPrefetchLambda(enclosingFunction, prefetchVars, lazyListType, lazyAnyType)

        val computeExpr = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.suspendFunctionN(1).typeWith(ticketListType, innerType),
            computeFn,
            IrStatementOrigin.LAMBDA,
        )

        return IrCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            lazyReturnType,
            nodeFn,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = innerType
            dispatchReceiver = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                contextParam.type,
                contextParam.symbol,
            )
            val localKey = IrConstImpl.int(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.intType, nextNodeKey())
            val keyParam = findKeyParam(enclosingFunction)
            val xorSym = intXorSymbol
            arguments[1] = if (keyParam != null && xorSym != null) {
                IrCallImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.intType,
                    xorSym,
                    typeArgumentsCount = 0,
                ).apply {
                    dispatchReceiver = IrGetValueImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        keyParam.type,
                        keyParam.symbol,
                    )
                    arguments[1] = localKey
                }
            } else {
                localKey
            }
            arguments[2] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, location)
            arguments[3] = reserveFn
            arguments[4] = prefetchFn
            arguments[5] = computeExpr
        }
    }

    private fun buildEmptyListLambda(
        parentFn: IrFunction,
        listType: IrType,
        elementType: IrType,
    ): IrFunctionExpression {
        val fn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = listType
            isSuspend = false
        }.apply {
            parent = parentFn
        }
        val emptyCall = IrCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            listType,
            emptyListSymbol!!,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = elementType
        }
        fn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.nothingType, fn.symbol, emptyCall),
            )
        }
        return IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.functionN(0).typeWith(listType),
            fn,
            IrStatementOrigin.LAMBDA,
        )
    }

    private fun buildPrefetchLambda(
        parentFn: IrFunction,
        prefetchVars: List<IrValueSymbol>,
        lazyListType: IrType,
        lazyAnyType: IrType,
    ): IrFunctionExpression {
        if (prefetchVars.isEmpty()) {
            return buildEmptyListLambda(parentFn, lazyListType, lazyAnyType)
        }
        val fn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = lazyListType
            isSuspend = false
        }.apply {
            parent = parentFn
        }
        val varargElements = prefetchVars.map { sym ->
            IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, lazyAnyType, sym)
        }
        val varargExpr = IrVarargImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.arrayClass.typeWith(lazyAnyType),
            lazyAnyType,
            varargElements,
        )
        val listCall = IrCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            lazyListType,
            listOfVarargSymbol!!,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = lazyAnyType
            arguments[0] = varargExpr
        }
        fn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.nothingType, fn.symbol, listCall),
            )
        }
        return IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.functionN(0).typeWith(lazyListType),
            fn,
            IrStatementOrigin.LAMBDA,
        )
    }

    private fun lowerCascadeGraphEntry(
        call: IrCall,
        isProfiled: Boolean,
        graphContextType: IrType,
    ): IrExpression {
        val targetSym = if (isProfiled) cascadeGraphProfiledInternalSymbol else cascadeGraphInternalSymbol
        if (targetSym == null) return call
        val lazyCls = lazyValueClassSymbol ?: return call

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
            name = Name.identifier(CascadeSignatureLowering.CONTEXT_PARAM_NAME)
            type = graphContextType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val newBody = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.addAll(origBody.statements)
        }
        newBody.statements.forEach { if (it is IrDeclaration) it.parent = builderFn }

        // Retarget returns from origLambda -> builderFn first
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
        )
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

    private fun buildPureLazyValueCall(expr: IrExpression, innerType: IrType): IrExpression {
        val pureFn = pureLazyValueSymbol ?: return expr
        val lazyCls = lazyValueClassSymbol ?: return expr
        return IrCallImpl(
            expr.startOffset,
            expr.endOffset,
            lazyCls.typeWith(innerType),
            pureFn,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = innerType
            arguments[0] = expr
        }
    }

    private fun buildLazyAwaitCall(lazyExpr: IrExpression, innerType: IrType): IrExpression {
        val awaitFn = lazyAwaitSymbol ?: return lazyExpr
        return IrCallImpl(
            lazyExpr.startOffset,
            lazyExpr.endOffset,
            innerType,
            awaitFn,
            typeArgumentsCount = 0,
        ).apply {
            dispatchReceiver = lazyExpr
        }
    }

    private fun collectReferencedLazyVars(element: IrElement, lazyVars: Map<IrValueSymbol, IrType>): List<IrValueSymbol> {
        val found = linkedSetOf<IrValueSymbol>()
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitGetValue(expression: IrGetValue) {
                if (expression.symbol in lazyVars) {
                    found.add(expression.symbol)
                }
                super.visitGetValue(expression)
            }
        })
        if (element is IrGetValue && element.symbol in lazyVars) {
            found.add(element.symbol)
        }
        return found.toList()
    }

    private fun containsPureCascadeOrLeaf(element: IrElement): Boolean {
        var found = false
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }

            override fun visitCall(expression: IrCall) {
                if (expression.symbol in pureFns || expression.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName) {
                    found = true
                    return
                }
                super.visitCall(expression)
            }
        })
        if (element is IrCall && (element.symbol in pureFns || element.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName)) {
            found = true
        }
        return found
    }

    private fun rewriteReturnsAndLazyReads(
        element: IrElement,
        oldReturnTarget: IrSimpleFunctionSymbol,
        newReturnTarget: IrSimpleFunctionSymbol,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
    ) {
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

                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    val innerType = lazyVars[expression.symbol]
                    if (innerType != null) {
                        val lazyRef = IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            lazyValueClassSymbol!!.typeWith(innerType),
                            expression.symbol,
                            expression.origin,
                        )
                        return buildLazyAwaitCall(lazyRef, innerType)
                    }
                    return super.visitGetValue(expression)
                }

                override fun visitCall(expression: IrCall): IrExpression {
                    if (expression.symbol in pureFns) {
                        val innerType = unwrapLazyType(pureFns.getValue(expression.symbol).originalReturnType)
                        val liftedCall = lowerPureCascadeCall(expression, enclosingFunction, contextParam, lazyVars, "nested")
                        return buildLazyAwaitCall(liftedCall, innerType)
                    }
                    if (expression.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName) {
                        val innerType = expression.type
                        val liftedLeaf = lowerCascadeLeafCall(expression, innerType, enclosingFunction, contextParam, lazyVars, "nestedLeaf")
                        return buildLazyAwaitCall(liftedLeaf, innerType)
                    }
                    return super.visitCall(expression)
                }
            },
            null,
        )
    }

    private fun rewriteExprLazyReads(
        expr: IrExpression,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
    ): IrExpression {
        if (expr is IrGetValue) {
            val innerType = lazyVars[expr.symbol]
            if (innerType != null) {
                val lazyRef = IrGetValueImpl(
                    expr.startOffset,
                    expr.endOffset,
                    lazyValueClassSymbol!!.typeWith(innerType),
                    expr.symbol,
                    expr.origin,
                )
                return buildLazyAwaitCall(lazyRef, innerType)
            }
            return expr
        }
        if (expr is IrCall && expr.symbol in pureFns) {
            val innerType = unwrapLazyType(pureFns.getValue(expr.symbol).originalReturnType)
            val liftedCall = lowerPureCascadeCall(expr, enclosingFunction, contextParam, lazyVars, "inlineCall")
            return buildLazyAwaitCall(liftedCall, innerType)
        }
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName) {
            val innerType = expr.type
            val liftedLeaf = lowerCascadeLeafCall(expr, innerType, enclosingFunction, contextParam, lazyVars, "inlineLeaf")
            return buildLazyAwaitCall(liftedLeaf, innerType)
        }

        expr.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    val innerType = lazyVars[expression.symbol]
                    if (innerType != null) {
                        val lazyRef = IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            lazyValueClassSymbol!!.typeWith(innerType),
                            expression.symbol,
                            expression.origin,
                        )
                        return buildLazyAwaitCall(lazyRef, innerType)
                    }
                    return super.visitGetValue(expression)
                }

                override fun visitCall(expression: IrCall): IrExpression {
                    if (expression.symbol in pureFns) {
                        val innerType = unwrapLazyType(pureFns.getValue(expression.symbol).originalReturnType)
                        val liftedCall = lowerPureCascadeCall(expression, enclosingFunction, contextParam, lazyVars, "inlineCall")
                        return buildLazyAwaitCall(liftedCall, innerType)
                    }
                    if (expression.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName) {
                        val innerType = expression.type
                        val liftedLeaf = lowerCascadeLeafCall(expression, innerType, enclosingFunction, contextParam, lazyVars, "inlineLeaf")
                        return buildLazyAwaitCall(liftedLeaf, innerType)
                    }
                    return super.visitCall(expression)
                }
            },
            null,
        )
        return expr
    }

    private fun findKeyParam(fn: IrFunction): IrValueParameter? {
        var current: IrElement? = fn
        while (current != null) {
            if (current is IrFunction) {
                val found = current.parameters.firstOrNull {
                    it.name.asString() == CascadeSignatureLowering.KEY_PARAM_NAME
                }
                if (found != null) return found
            }
            current = (current as? IrDeclaration)?.parent
        }
        return null
    }

    private fun nextNodeKey(): Int = ++nodeKeySeq
}
