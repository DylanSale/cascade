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
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrCatch
import org.jetbrains.kotlin.ir.expressions.IrComposite
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCatchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrElseBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTryImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.IrFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

/**
 * K2 IR lowering for pure, non-suspending `@Cascade` DAG functions:
 *
 * 1. Rewrites every non-suspending `@Cascade` function (and implicit non-public `= cascadeLeaf { ... }`
 *    function) `fun f(a: A, b: B): R` into
 *    `fun f(a: LazyValue<A>, b: LazyValue<B>, $context: GraphContext, $key: Int): LazyValue<R>`.
 * 2. Lowers `cascadeLeaf { suspendBody }` expression bodies into lazy `$context.node(...)` nodes
 *    with automatic enclosing function-name location inference and parallel dependency prefetch.
 * 3. Lowers `Pair`, `to`, `Triple`, and `data class` constructors into `LazyProduct<T>` carriers
 *    and field accesses / destructuring (`componentN()`) into `projectLazyField(...)`, so reading
 *    one field never prefetches or evaluates unused sibling fields.
 * 4. Mechanically lifts ordinary expressions and `if`/`when` branches referencing `LazyValue`s
 *    into `$context.node(prefetch = { listOf(...) }) { ... }` combinator or lazy selector nodes.
 * 5. Lowers `cascade { ... }` and `cascadeProfiled { ... }` entry points into
 *    `cascadeGraphInternal` / `cascadeGraphProfiledInternal`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadePureDagLowering(
    private val pluginContext: IrPluginContext,
) {
    private val runtimePkg = FqName("com.mindphunk.cascade.runtime")
    private val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val memoizeFqName = FqName("com.mindphunk.cascade.runtime.Memoize")
    private val graphContextClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.GraphContext"))
    private val lazyValueClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.LazyValue"))
    private val streamTicketClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.StreamTicket"))
    private val pairClassId = ClassId.topLevel(FqName("kotlin.Pair"))
    private val tripleClassId = ClassId.topLevel(FqName("kotlin.Triple"))
    private val kotlinToFqName = FqName("kotlin.to")

    private val cascadeLeafFqName = FqName("com.mindphunk.cascade.runtime.cascadeLeaf")
    private val cascadeMapFqName = FqName("com.mindphunk.cascade.runtime.cascadeMap")
    private val tapWithLazyFqName = FqName("com.mindphunk.cascade.runtime.tapWithLazy")
    private val cascadeGraphFqName = FqName("com.mindphunk.cascade.runtime.cascade")
    private val cascadeGraphProfiledFqName = FqName("com.mindphunk.cascade.runtime.cascadeProfiled")

    private val builtinsFinder by lazy { pluginContext.finderForBuiltins() }

    private val graphContextClassSymbol by lazy { builtinsFinder.findClass(graphContextClassId) }
    private val lazyValueClassSymbol by lazy { builtinsFinder.findClass(lazyValueClassId) }
    private val streamTicketClassSymbol by lazy { builtinsFinder.findClass(streamTicketClassId) }
    private val pairClassSymbol by lazy { builtinsFinder.findClass(pairClassId) }

    private val cascadeMapInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("cascadeMapInternal"))).firstOrNull()
    }
    private val tapWithLazyInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("tapWithLazyInternal"))).firstOrNull()
    }
    private val memoizeLazyValueSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("memoizeLazyValue"))).firstOrNull()
    }
    private val pureLazyValueSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("pureLazyValue"))).firstOrNull()
    }
    private val lazyProductSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("lazyProduct"))).firstOrNull()
    }
    private val projectLazyFieldSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("projectLazyField"))).firstOrNull()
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
    private val intTimesSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(ClassId.topLevel(FqName("kotlin.Int")), Name.identifier("times")))
            .firstOrNull { fn ->
                fn.owner.parameters.size == 2 && fn.owner.parameters[1].type == pluginContext.irBuiltIns.intType
            }
    }
    private val lazyAwaitSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(lazyValueClassId, Name.identifier("await"))).firstOrNull()
    }
    private val arrayGetSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(ClassId.topLevel(FqName("kotlin.Array")), Name.identifier("get")))
            .firstOrNull { it.owner.parameters.size == 2 }
    }
    private val arrayOfSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(FqName("kotlin"), Name.identifier("arrayOf")))
            .firstOrNull { it.owner.parameters.size == 1 && it.owner.parameters[0].varargElementType != null }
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

    private var moduleKeySalt: Int = 0x2000_0000
    private var nodeKeySeq: Int = 0
    private var projVarSeq: Int = 0

    private data class PureFnInfo(
        val originalReturnType: IrType,
        val originalParamTypes: Map<Int, IrType>, // parameter index -> unwrapped T
    )

    private val pureFns = mutableMapOf<IrSimpleFunctionSymbol, PureFnInfo>()

    fun lower(moduleFragment: IrModuleFragment) {
        moduleKeySalt = moduleFragment.name.asString().hashCode() * 0x45D9F3B
        val lazyCls = lazyValueClassSymbol ?: return
        val ctxCls = graphContextClassSymbol ?: return

        // Pass 1: Rewrite non-suspending @Cascade and implicit `= cascadeLeaf { ... }` signatures
        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
                    if (isPureCascadeFunction(declaration)) {
                        val origReturn = declaration.returnType
                        val origParamTypes = mutableMapOf<Int, IrType>()
                        for ((idx, param) in declaration.parameters.withIndex()) {
                            if ((param.kind == IrParameterKind.Regular || param.kind == IrParameterKind.ExtensionReceiver) &&
                                param.name.asString() != CONTEXT_PARAM_NAME &&
                                param.name.asString() != KEY_PARAM_NAME
                            ) {
                                val origType = param.type
                                origParamTypes[idx] = origType
                                if (!isLazyValueType(origType)) {
                                    param.type = lazyCls.typeWith(origType)
                                }
                            }
                        }
                        if (!isLazyValueType(origReturn)) {
                            declaration.returnType = lazyCls.typeWith(origReturn)
                        }
                        if (declaration.parameters.none { it.name.asString() == CONTEXT_PARAM_NAME }) {
                            declaration.addValueParameter {
                                name = Name.identifier(CONTEXT_PARAM_NAME)
                                type = ctxCls.typeWith()
                                origin = IrDeclarationOrigin.DEFINED
                                kind = IrParameterKind.Regular
                            }
                            declaration.addValueParameter {
                                name = Name.identifier(KEY_PARAM_NAME)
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

        // Pass 2: Lower bodies of non-suspending @Cascade and implicit cascadeLeaf functions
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

        // Pass 3: Lower `cascade { ... }` and `cascadeProfiled { ... }` entry points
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

    private fun hasTransitiveCascadeAnnotation(
        fn: IrSimpleFunction,
        visited: MutableSet<IrSimpleFunctionSymbol> = mutableSetOf(),
    ): Boolean {
        if (!visited.add(fn.symbol)) return false
        if (fn.hasAnnotation(cascadeFqName)) return true
        return fn.overriddenSymbols.any { hasTransitiveCascadeAnnotation(it.owner, visited) }
    }

    private fun isPureCascadeFunction(declaration: IrSimpleFunction): Boolean {
        if (declaration.isSuspend) return false
        val isRuntimeBuiltin = declaration.fqNameWhenAvailable?.asString()?.startsWith("com.mindphunk.cascade.runtime.") == true
        if (isRuntimeBuiltin) return false
        if (hasTransitiveCascadeAnnotation(declaration)) {
            return true
        }
        return isImplicitCascadeLeafBody(declaration)
    }

    private fun resolveOrPatchPureFn(symbol: IrSimpleFunctionSymbol): PureFnInfo? {
        pureFns[symbol]?.let { return it }
        val owner = symbol.owner
        if (owner.isSuspend) return null
        val isRuntimeBuiltin = owner.fqNameWhenAvailable?.asString()?.startsWith("com.mindphunk.cascade.runtime.") == true
        if (isRuntimeBuiltin) return null
        val isExternalPureCascade = hasTransitiveCascadeAnnotation(owner)
        if (!isExternalPureCascade) return null
        val lazyCls = lazyValueClassSymbol ?: return null
        val ctxCls = graphContextClassSymbol ?: return null
        val origReturn = owner.returnType
        val origParamTypes = mutableMapOf<Int, IrType>()
        for ((idx, param) in owner.parameters.withIndex()) {
            if ((param.kind == IrParameterKind.Regular || param.kind == IrParameterKind.ExtensionReceiver) &&
                param.name.asString() != CONTEXT_PARAM_NAME &&
                param.name.asString() != KEY_PARAM_NAME
            ) {
                origParamTypes[idx] = param.type
                if (!isLazyValueType(param.type)) {
                    param.type = lazyCls.typeWith(param.type)
                }
            }
        }
        if (!isLazyValueType(origReturn)) {
            owner.returnType = lazyCls.typeWith(origReturn)
        }
        if (owner.parameters.none { it.name.asString() == CONTEXT_PARAM_NAME }) {
            owner.addValueParameter {
                name = Name.identifier(CONTEXT_PARAM_NAME)
                type = ctxCls.typeWith()
                origin = IrDeclarationOrigin.DEFINED
                kind = IrParameterKind.Regular
            }
            owner.addValueParameter {
                name = Name.identifier(KEY_PARAM_NAME)
                type = pluginContext.irBuiltIns.intType
                origin = IrDeclarationOrigin.DEFINED
                kind = IrParameterKind.Regular
            }
        }
        return PureFnInfo(
            originalReturnType = origReturn,
            originalParamTypes = origParamTypes,
        ).also { pureFns[symbol] = it }
    }

    private fun isImplicitCascadeLeafBody(declaration: IrSimpleFunction): Boolean {
        val body = declaration.body as? IrBlockBody ?: return false
        if (body.statements.size != 1) return false
        val ret = body.statements.single() as? IrReturn ?: return false
        val call = ret.value as? IrCall ?: return false
        return call.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName
    }

    private fun isLazyValueType(type: IrType): Boolean = type.classFqName == lazyValueClassId.asSingleFqName()

    private fun unwrapLazyType(type: IrType): IrType = if (isLazyValueType(type)) {
        (type as? IrSimpleType)?.arguments?.firstOrNull()?.typeOrNull ?: pluginContext.irBuiltIns.anyNType
    } else {
        type
    }

    private fun isLazyStructClass(cls: IrClass): Boolean {
        val fq = cls.fqNameWhenAvailable
        if (fq == pairClassId.asSingleFqName() || fq == tripleClassId.asSingleFqName()) return true
        return cls.isData && cls.primaryConstructor != null
    }

    private fun defaultLocationForFunction(fn: IrFunction): String {
        val fnName = fn.name.asString()
        val parentClass = fn.parent as? IrClass
        val className = parentClass?.name?.asString()?.takeIf { !it.startsWith("<") }
        return if (className != null) "$className.$fnName" else fnName
    }

    private fun lowerPureCascadeFunctionBody(declaration: IrSimpleFunction, info: PureFnInfo) {
        val contextParam = declaration.parameters.firstOrNull {
            it.type.classFqName == graphContextClassId.asSingleFqName()
        } ?: return

        val lazyVars = mutableMapOf<IrValueSymbol, IrType>() // symbol -> unwrapped T
        for (idx in info.originalParamTypes.keys.sorted()) {
            val origType = info.originalParamTypes.getValue(idx)
            val param = declaration.parameters[idx]
            val defBody = param.defaultValue
            if (defBody != null && !isLazyValueType(defBody.expression.type)) {
                // Earlier parameters are already in lazyVars so dependent defaults (e.g. `b: Int = a + 1`) lift cleanly
                defBody.expression = liftExpressionToLazy(
                    expr = defBody.expression,
                    expectedInnerType = unwrapLazyType(origType),
                    enclosingFunction = declaration,
                    contextParam = contextParam,
                    lazyVars = lazyVars.toMutableMap(),
                    preStatements = null,
                    locationHint = "${declaration.name.asString()}#default_${param.name.asString()}",
                )
            }
            lazyVars[param.symbol] = unwrapLazyType(origType)
        }

        val body = declaration.body as? IrBlockBody ?: return

        val isLeafFn = isImplicitCascadeLeafBody(declaration)
        val returnInnerType = unwrapLazyType(info.originalReturnType)
        lowerBlockStatements(
            statements = body.statements,
            enclosingFunction = declaration,
            contextParam = contextParam,
            lazyVars = lazyVars,
            expectedReturnInnerType = returnInnerType,
        )

        if (declaration.hasAnnotation(memoizeFqName) || isLeafFn) {
            wrapReturnsWithPureMemoize(declaration, info, contextParam, returnInnerType)
        }
    }

    private fun buildUniqueMemoFunctionId(declaration: IrSimpleFunction, info: PureFnInfo): String {
        val base = declaration.fqNameWhenAvailable?.asString() ?: run {
            val parentName = when (val p = declaration.parent) {
                is IrFunction -> p.name.asString()
                is IrClass -> p.name.asString()
                else -> "local"
            }
            "$parentName.${declaration.name.asString()}"
        }
        val paramSig = info.originalParamTypes.entries
            .sortedBy { it.key }
            .joinToString(",") { (_, t) -> t.classFqName?.asString() ?: t.toString() }
        val retSig = info.originalReturnType.classFqName?.asString() ?: info.originalReturnType.toString()
        return "$base($paramSig)->$retSig"
    }

    private fun wrapReturnsWithPureMemoize(
        declaration: IrSimpleFunction,
        info: PureFnInfo,
        contextParam: IrValueParameter,
        returnInnerType: IrType,
    ) {
        val memoFn = memoizeLazyValueSymbol ?: return
        val lazyCls = lazyValueClassSymbol ?: return
        val arrayOfFn = arrayOfSymbol ?: return
        val body = declaration.body as? IrBlockBody ?: return
        val lazyAnyType = lazyCls.typeWith(pluginContext.irBuiltIns.anyNType)
        val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(lazyAnyType)
        val fnId = buildUniqueMemoFunctionId(declaration, info)

        // DispatchReceiver stays eager so wrap it in pureLazyValue; ExtensionReceiver & Regular params are already LazyValue
        val receiverExprs = declaration.parameters
            .filter { it.kind == IrParameterKind.DispatchReceiver }
            .map { recv ->
                buildPureLazyValueCall(
                    IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, recv.type, recv.symbol),
                    recv.type,
                )
            }
        val paramExprs = receiverExprs + info.originalParamTypes.keys.sorted().map { idx ->
            val p = declaration.parameters[idx]
            IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, lazyAnyType, p.symbol)
        }

        body.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitReturn(expression: IrReturn): IrExpression {
                    val visited = super.visitReturn(expression) as IrReturn
                    if (visited.returnTargetSymbol != declaration.symbol) return visited
                    val argsArray = IrCallImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        argsArrayType,
                        arrayOfFn,
                        typeArgumentsCount = 1,
                    ).apply {
                        typeArguments[0] = lazyAnyType
                        arguments[0] = IrVarargImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            argsArrayType,
                            lazyAnyType,
                            paramExprs,
                        )
                    }
                    val memoCall = IrCallImpl(
                        visited.startOffset,
                        visited.endOffset,
                        lazyCls.typeWith(returnInnerType),
                        memoFn,
                        typeArgumentsCount = 1,
                    ).apply {
                        typeArguments[0] = returnInnerType
                        arguments[0] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
                        arguments[1] = buildNodeKeyExpr(declaration)
                        arguments[2] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, fnId)
                        arguments[3] = argsArray
                        arguments[4] = visited.value
                    }
                    return IrReturnImpl(
                        visited.startOffset,
                        visited.endOffset,
                        visited.type,
                        visited.returnTargetSymbol,
                        memoCall,
                    )
                }
            },
            null,
        )
    }

    private fun lowerBlockStatements(
        statements: MutableList<IrStatement>,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        expectedReturnInnerType: IrType,
    ) {
        val newStatements = ArrayList<IrStatement>(statements.size)
        val pendingEffectVars = mutableListOf<Pair<IrValueSymbol, IrType>>()
        var stmtIdx = 0

        fun sequenceEffectsBeforeReturn(retLazyExpr: IrExpression, locationHint: String): IrExpression {
            if (pendingEffectVars.isEmpty()) return retLazyExpr
            val effectsSnapshot = pendingEffectVars.toList()
            val retSym = IrVariableSymbolImpl()
            val retVar = IrVariableImpl(
                startOffset = retLazyExpr.startOffset,
                endOffset = retLazyExpr.endOffset,
                origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                symbol = retSym,
                name = Name.identifier("_cascadeRet_${++projVarSeq}"),
                type = retLazyExpr.type,
                isVar = false,
                isConst = false,
                isLateinit = false,
            ).apply {
                parent = enclosingFunction
                initializer = retLazyExpr
            }
            newStatements.add(retVar)

            val nodeFn = graphNodeSymbol ?: return retLazyExpr
            val lazyCls = lazyValueClassSymbol ?: return retLazyExpr
            val ticketListType = pluginContext.irBuiltIns.listClass.typeWith(
                streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
            )
            val seqFn = pluginContext.irFactory.buildFun {
                startOffset = UNDEFINED_OFFSET
                endOffset = UNDEFINED_OFFSET
                origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                name = SpecialNames.ANONYMOUS
                visibility = DescriptorVisibilities.LOCAL
                modality = Modality.FINAL
                returnType = expectedReturnInnerType
                isSuspend = true
            }.apply {
                parent = enclosingFunction
            }
            seqFn.addValueParameter {
                name = Name.identifier("reservedTickets")
                type = ticketListType
                origin = IrDeclarationOrigin.DEFINED
                kind = IrParameterKind.Regular
            }
            seqFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
                for ((effSym, effInnerType) in effectsSnapshot) {
                    val effGet = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, lazyCls.typeWith(effInnerType), effSym)
                    this.statements.add(buildLazyAwaitCall(effGet, effInnerType))
                }
                val retGet = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, retVar.type, retSym)
                this.statements.add(
                    IrReturnImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        pluginContext.irBuiltIns.nothingType,
                        seqFn.symbol,
                        buildLazyAwaitCall(retGet, expectedReturnInnerType),
                    ),
                )
            }
            val prefetchList = effectsSnapshot.map { it.first } + retSym
            return buildGraphNodeCall(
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
            val stmt = statements[stmtIdx]
            stmtIdx++
            when (stmt) {
                is IrVariable -> {
                    val init = stmt.initializer
                    if (init == null) {
                        newStatements.add(stmt)
                        continue
                    }
                    val innerType = unwrapLazyType(stmt.type)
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
                    )
                    newStatements.addAll(innerStmts)
                }

                is IrTry -> {
                    if (containsReturnFor(stmt, enclosingFunction.symbol)) {
                        val restStmts = statements.subList(stmtIdx, statements.size).toList()
                        val convertedTry = convertReturnTryToExpression(
                            tryStmt = stmt,
                            restStmts = restStmts,
                            enclosingFunction = enclosingFunction,
                            expectedReturnInnerType = expectedReturnInnerType,
                        )
                        val lifted = lowerLazyTry(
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
                    } else if (collectAllLazyVarRefs(stmt, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(stmt)) {
                        val effInnerType = unwrapLazyType(stmt.type)
                        val liftedEff = lowerLazyTry(
                            tryExpr = stmt,
                            expectedInnerType = effInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            locationHint = "${enclosingFunction.name.asString()}#tryEffect",
                        )
                        val effSym = IrVariableSymbolImpl()
                        val effVar = IrVariableImpl(
                            startOffset = stmt.startOffset,
                            endOffset = stmt.endOffset,
                            origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                            symbol = effSym,
                            name = Name.identifier("_cascadeEff_${++projVarSeq}"),
                            type = liftedEff.type,
                            isVar = false,
                            isConst = false,
                            isLateinit = false,
                        ).apply {
                            parent = enclosingFunction
                            initializer = liftedEff
                        }
                        newStatements.add(effVar)
                        pendingEffectVars.add(effSym to effInnerType)
                    } else {
                        newStatements.add(stmt)
                    }
                }

                is IrWhen -> {
                    if (containsReturnFor(stmt, enclosingFunction.symbol)) {
                        val restStmts = statements.subList(stmtIdx, statements.size).toList()
                        val convertedWhen = convertEarlyReturnWhenToExpression(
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
                    } else if (collectAllLazyVarRefs(stmt, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(stmt)) {
                        val effInnerType = unwrapLazyType(stmt.type)
                        val liftedEff = lowerLazyWhen(
                            whenExpr = stmt,
                            expectedInnerType = effInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            locationHint = "${enclosingFunction.name.asString()}#whenEffect",
                        )
                        val effSym = IrVariableSymbolImpl()
                        val effVar = IrVariableImpl(
                            startOffset = stmt.startOffset,
                            endOffset = stmt.endOffset,
                            origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                            symbol = effSym,
                            name = Name.identifier("_cascadeEff_${++projVarSeq}"),
                            type = liftedEff.type,
                            isVar = false,
                            isConst = false,
                            isLateinit = false,
                        ).apply {
                            parent = enclosingFunction
                            initializer = liftedEff
                        }
                        newStatements.add(effVar)
                        pendingEffectVars.add(effSym to effInnerType)
                    } else {
                        newStatements.add(stmt)
                    }
                }

                is IrExpression -> {
                    if (collectAllLazyVarRefs(stmt, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(stmt)) {
                        val effInnerType = unwrapLazyType(stmt.type)
                        val liftedEff = liftExpressionToLazy(
                            expr = stmt,
                            expectedInnerType = effInnerType,
                            enclosingFunction = enclosingFunction,
                            contextParam = contextParam,
                            lazyVars = lazyVars,
                            preStatements = newStatements,
                            locationHint = "${enclosingFunction.name.asString()}#effect",
                        )
                        val effSym = IrVariableSymbolImpl()
                        val effVar = IrVariableImpl(
                            startOffset = stmt.startOffset,
                            endOffset = stmt.endOffset,
                            origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                            symbol = effSym,
                            name = Name.identifier("_cascadeEff_${++projVarSeq}"),
                            type = liftedEff.type,
                            isVar = false,
                            isConst = false,
                            isLateinit = false,
                        ).apply {
                            parent = enclosingFunction
                            initializer = liftedEff
                        }
                        newStatements.add(effVar)
                        pendingEffectVars.add(effSym to effInnerType)
                    } else {
                        newStatements.add(stmt)
                    }
                }

                else -> newStatements.add(stmt)
            }
        }
        statements.clear()
        statements.addAll(newStatements)
    }

    private fun convertReturnTryToExpression(
        tryStmt: IrTry,
        restStmts: List<IrStatement>,
        enclosingFunction: IrFunction,
        expectedReturnInnerType: IrType,
    ): IrTry {
        val targetSym = enclosingFunction.symbol
        val newTryResult = unwrapReturnBranchResult(tryStmt.tryResult, targetSym, expectedReturnInnerType)
        val newCatches = tryStmt.catches.map { c ->
            val unwrappedCatch = unwrapReturnBranchResult(c.result, targetSym, expectedReturnInnerType)
            val finalCatchResult = if (!containsReturnFor(c.result, targetSym) && restStmts.isNotEmpty()) {
                val tail = restStmts.map { st ->
                    if (st is IrReturn && st.returnTargetSymbol == targetSym) st.value else st
                }
                IrBlockImpl(c.result.startOffset, c.result.endOffset, expectedReturnInnerType, null, listOf(unwrappedCatch) + tail)
            } else {
                unwrappedCatch
            }
            IrCatchImpl(c.startOffset, c.endOffset, c.catchParameter, finalCatchResult)
        }
        return IrTryImpl(
            startOffset = tryStmt.startOffset,
            endOffset = tryStmt.endOffset,
            type = expectedReturnInnerType,
            tryResult = newTryResult,
            catches = newCatches,
            finallyExpression = tryStmt.finallyExpression,
        )
    }

    private fun containsReturnFor(element: IrElement, target: IrFunctionSymbol): Boolean {
        if (element is IrReturn && element.returnTargetSymbol == target) return true
        var found = false
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }

            override fun visitReturn(expression: IrReturn) {
                if (expression.returnTargetSymbol == target) {
                    found = true
                    return
                }
                super.visitReturn(expression)
            }
        })
        return found
    }

    private fun unwrapReturnBranchResult(
        result: IrExpression,
        target: IrFunctionSymbol,
        expectedType: IrType,
    ): IrExpression {
        if (result is IrReturn && result.returnTargetSymbol == target) {
            return result.value
        }
        if (result is IrBlock && result.statements.isNotEmpty()) {
            val last = result.statements.last()
            if (last is IrReturn && last.returnTargetSymbol == target) {
                if (result.statements.size == 1) return last.value
                val newStmts = result.statements.dropLast(1) + last.value
                return IrBlockImpl(result.startOffset, result.endOffset, expectedType, result.origin, newStmts)
            }
        }
        return result
    }

    private fun convertEarlyReturnWhenToExpression(
        whenStmt: IrWhen,
        restStmts: List<IrStatement>,
        enclosingFunction: IrFunction,
        expectedReturnInnerType: IrType,
    ): IrWhen {
        val targetSym = enclosingFunction.symbol
        val branches = mutableListOf<IrBranch>()
        var hasElse = false
        for (b in whenStmt.branches) {
            val isElse = b.condition is IrConst && (b.condition as IrConst).value == true
            if (isElse) hasElse = true
            val exprResult = unwrapReturnBranchResult(b.result, targetSym, expectedReturnInnerType)
            if (isElse) {
                branches.add(IrElseBranchImpl(b.startOffset, b.endOffset, b.condition, exprResult))
            } else {
                branches.add(IrBranchImpl(b.startOffset, b.endOffset, b.condition, exprResult))
            }
        }
        if (!hasElse && restStmts.isNotEmpty()) {
            val elseBlock = if (restStmts.size == 1 && restStmts[0] is IrReturn && (restStmts[0] as IrReturn).returnTargetSymbol == targetSym) {
                (restStmts[0] as IrReturn).value
            } else {
                val unwrapped = restStmts.map { st ->
                    if (st is IrReturn && st.returnTargetSymbol == targetSym) st.value else st
                }
                IrBlockImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    expectedReturnInnerType,
                    null,
                    unwrapped,
                )
            }
            branches.add(
                IrElseBranchImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    IrConstImpl.boolean(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.booleanType, true),
                    elseBlock,
                ),
            )
        }
        return IrWhenImpl(
            startOffset = whenStmt.startOffset,
            endOffset = whenStmt.endOffset,
            type = expectedReturnInnerType,
            origin = whenStmt.origin,
            branches = branches,
        )
    }

    /**
     * Lifts any expression of type `T` inside a pure `@Cascade` body into an expression of type
     * `LazyValue<T>` with automatic dependency prefetching, per-field lazy struct projection,
     * and lazy conditional evaluation.
     */
    private fun liftExpressionToLazy(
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
                lazyValueClassSymbol!!.typeWith(lazyVars.getValue(expr.symbol)),
                expr.symbol,
                expr.origin,
            )
        }

        // 2. `cascadeLeaf(location) { suspendBody }` -> `$context.node(key, loc, prefetch = ...) { ... }`
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName) {
            return lowerCascadeLeafCall(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars)
        }

        // 2b. `list.cascadeMap { item -> ... }` -> `cascadeMapInternal(...)`
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == cascadeMapFqName) {
            return lowerCascadeMapCall(expr, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        }

        // 2c. `stream.tapWithLazy(dep) { ... }` -> `tapWithLazyInternal(...)`
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == tapWithLazyFqName) {
            return lowerTapWithLazyCall(expr, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        }

        // 3. Call to another pure `@Cascade` function -> lift each argument and return its LazyValue<T>
        if (expr is IrCall && resolveOrPatchPureFn(expr.symbol) != null) {
            return lowerPureCascadeCall(expr, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        }

        // 4. `Pair(a, b)`, `a to b`, `Triple(a, b, c)`, or `data class` constructor -> `LazyProduct<T>`
        tryLowerLazyStructConstructor(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
            ?.let { return it }

        // 5. Property getter / destructuring `componentN()` on a `Pair`/`Triple`/`data class` -> `projectLazyField`
        tryLowerLazyFieldProjection(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
            ?.let { return it }

        // 6. `if` / `when` -> lazy selector node (evaluates condition lazily, only pulls taken branch!)
        if (expr is IrWhen) {
            return lowerLazyWhen(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars, locationHint)
        }

        // 6b. `try` / `catch` / `finally` -> lazy try-catch node
        if (expr is IrTry) {
            return lowerLazyTry(expr, expectedInnerType, enclosingFunction, contextParam, lazyVars, locationHint)
        }

        // 7. General expression: first hoist any inline struct field projections (e.g. `"${p.second}"`)
        //    so sibling fields of `p` are never prefetched or evaluated!
        val normalizedExpr = if (preStatements != null) {
            hoistInlineFieldProjections(expr, enclosingFunction, contextParam, lazyVars, preStatements, locationHint)
        } else {
            expr
        }

        val referencedLazy = collectReferencedLazyVars(normalizedExpr, lazyVars)
        val hasAnyLazyRef = referencedLazy.isNotEmpty() || collectAllLazyVarRefs(normalizedExpr, lazyVars).isNotEmpty()
        val hasNestedCascade = containsPureCascadeOrLeaf(normalizedExpr)

        if (!hasAnyLazyRef && !hasNestedCascade) {
            return buildPureLazyValueCall(normalizedExpr, expectedInnerType)
        }

        // Lift general expression into `$context.node(prefetch = { listOf(referencedLazy...) }) { expr[v -> v.await()] }`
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

    /**
     * Lowers `Pair(a, b)`, `a to b`, `Triple(a, b, c)`, or any `data class` constructor call
     * into a [com.mindphunk.cascade.runtime.LazyProduct] so individual fields stay lazy until read.
     */
    private fun tryLowerLazyStructConstructor(
        expr: IrExpression,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression? {
        val lpSym = lazyProductSymbol ?: return null
        val lazyCls = lazyValueClassSymbol ?: return null
        val arrayOfFn = arrayOfSymbol ?: return null
        val arrayGetFn = arrayGetSymbol ?: return null

        // Case 1: `a to b` infix helper -> Pair(a, b)
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == kotlinToFqName) {
            val pairCls = pairClassSymbol?.owner ?: return null
            val pairCtor = pairCls.primaryConstructor ?: return null
            val leftArg = expr.arguments.getOrNull(0) ?: return null
            val rightArg = expr.arguments.getOrNull(1) ?: return null
            val leftType = expr.typeArguments.getOrNull(0) ?: leftArg.type
            val rightType = expr.typeArguments.getOrNull(1) ?: rightArg.type
            val fieldArgs = listOf(leftArg to leftType, rightArg to rightType)
            return buildLazyProductNode(
                targetCtor = pairCtor.symbol,
                typeArgs = listOf(leftType, rightType),
                fieldArgs = fieldArgs,
                resultType = expectedInnerType,
                enclosingFunction = enclosingFunction,
                contextParam = contextParam,
                lazyVars = lazyVars,
                preStatements = preStatements,
                locationHint = locationHint,
                lpSym = lpSym,
                lazyCls = lazyCls,
                arrayOfFn = arrayOfFn,
                arrayGetFn = arrayGetFn,
            )
        }

        // Case 2: Direct constructor call to Pair, Triple, or any `data class`
        if (expr is IrConstructorCall) {
            val ctor = expr.symbol.owner
            val targetClass = ctor.parentAsClass
            if (!isLazyStructClass(targetClass)) return null
            if (targetClass.primaryConstructor?.symbol != ctor.symbol) return null
            val regularParams = ctor.parameters.filter { it.kind == IrParameterKind.Regular }
            if (regularParams.isEmpty()) return null
            val fieldArgs = mutableListOf<Pair<IrExpression, IrType>>()
            for ((idx, param) in ctor.parameters.withIndex()) {
                if (param.kind != IrParameterKind.Regular) continue
                val arg = expr.arguments.getOrNull(idx)
                    ?: param.defaultValue?.expression?.deepCopyWithSymbols(enclosingFunction)
                    ?: return null
                fieldArgs.add(arg to arg.type)
            }
            val typeArgs = expr.typeArguments.map { it ?: pluginContext.irBuiltIns.anyNType }
            return buildLazyProductNode(
                targetCtor = ctor.symbol,
                typeArgs = typeArgs,
                fieldArgs = fieldArgs,
                resultType = expectedInnerType,
                enclosingFunction = enclosingFunction,
                contextParam = contextParam,
                lazyVars = lazyVars,
                preStatements = preStatements,
                locationHint = locationHint,
                lpSym = lpSym,
                lazyCls = lazyCls,
                arrayOfFn = arrayOfFn,
                arrayGetFn = arrayGetFn,
            )
        }

        return null
    }

    private fun buildLazyProductNode(
        targetCtor: org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol,
        typeArgs: List<IrType>,
        fieldArgs: List<Pair<IrExpression, IrType>>,
        resultType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
        lpSym: IrSimpleFunctionSymbol,
        lazyCls: org.jetbrains.kotlin.ir.symbols.IrClassSymbol,
        arrayOfFn: IrSimpleFunctionSymbol,
        arrayGetFn: IrSimpleFunctionSymbol,
    ): IrExpression {
        val lazyAnyType = lazyCls.typeWith(pluginContext.irBuiltIns.anyNType)
        val fieldsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(lazyAnyType)

        // Lift each field argument into its own LazyValue<F_i>
        val liftedFields = fieldArgs.mapIndexed { idx, (argExpr, argType) ->
            liftExpressionToLazy(
                expr = argExpr,
                expectedInnerType = unwrapLazyType(argType),
                enclosingFunction = enclosingFunction,
                contextParam = contextParam,
                lazyVars = lazyVars,
                preStatements = preStatements,
                locationHint = "$locationHint#field$idx",
            )
        }

        val fieldsArrayExpr = IrCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            fieldsArrayType,
            arrayOfFn,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = lazyAnyType
            arguments[0] = IrVarargImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                fieldsArrayType,
                lazyAnyType,
                liftedFields,
            )
        }

        // Build `materialize: suspend (fields: Array<LazyValue<*>>) -> T`
        val matFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = resultType
            isSuspend = true
        }.apply {
            parent = enclosingFunction
        }
        val fieldsParam = matFn.addValueParameter {
            name = Name.identifier("fields")
            type = fieldsArrayType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val ctorCall = IrConstructorCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            resultType,
            targetCtor,
            typeArgumentsCount = typeArgs.size,
            constructorTypeArgumentsCount = 0,
        ).apply {
            for (i in typeArgs.indices) {
                typeArguments[i] = typeArgs[i]
            }
            for ((idx, pair) in fieldArgs.withIndex()) {
                val fieldInnerType = unwrapLazyType(pair.second)
                val typedLazyType = lazyCls.typeWith(fieldInnerType)
                val rawElem = IrCallImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    lazyAnyType,
                    arrayGetFn,
                    typeArgumentsCount = 0,
                ).apply {
                    dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, fieldsArrayType, fieldsParam.symbol)
                    arguments[1] = IrConstImpl.int(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.intType, idx)
                }
                val castElem = IrTypeOperatorCallImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    typedLazyType,
                    IrTypeOperator.CAST,
                    typedLazyType,
                    rawElem,
                )
                arguments[idx] = buildLazyAwaitCall(castElem, fieldInnerType)
            }
        }

        matFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.nothingType, matFn.symbol, ctorCall),
            )
        }

        val matExpr = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.suspendFunctionN(1).typeWith(fieldsArrayType, resultType),
            matFn,
            IrStatementOrigin.LAMBDA,
        )

        return IrCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            lazyCls.typeWith(resultType),
            lpSym,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = resultType
            arguments[0] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[1] = buildNodeKeyExpr(enclosingFunction)
            arguments[2] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
            arguments[3] = fieldsArrayExpr
            arguments[4] = matExpr
        }
    }

    /**
     * Resolves a property getter or `componentN()` call on a `Pair`, `Triple`, or `data class`
     * into its primary constructor field index, returning `null` if not a struct field projection.
     */
    private fun resolveStructFieldIndex(call: IrCall): Int? {
        val receiver = call.dispatchReceiver ?: return null
        if (call.arguments.size != 1) return null
        val receiverType = unwrapLazyType(receiver.type)
        val cls = receiverType.classOrNull?.owner ?: return null
        if (!isLazyStructClass(cls)) return null
        val primaryCtor = cls.primaryConstructor ?: return null
        val regularParams = primaryCtor.parameters.filter { it.kind == IrParameterKind.Regular }

        val fn = call.symbol.owner
        val fnName = fn.name.asString()

        // Destructuring `component1()`, `component2()`, ...
        if (fnName.startsWith("component")) {
            val compNum = fnName.removePrefix("component").toIntOrNull()
            if (compNum != null && compNum in 1..regularParams.size) {
                return compNum - 1
            }
        }

        // Property getter (`p.first`, `p.second`, `dataObj.field`)
        val propName = fn.correspondingPropertySymbol?.owner?.name?.asString() ?: return null
        val idx = regularParams.indexOfFirst { it.name.asString() == propName }
        return if (idx >= 0) idx else null
    }

    /**
     * Lowers `p.second` / `val (_, b) = p` / `output.result` into `projectLazyField(...)` so
     * sibling fields on a `LazyProduct` are never evaluated.
     */
    private fun tryLowerLazyFieldProjection(
        expr: IrExpression,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression? {
        if (expr !is IrCall) return null
        val fieldIndex = resolveStructFieldIndex(expr) ?: return null
        val receiver = expr.dispatchReceiver ?: return null
        // Only lift if receiver involves a lazyVar or pure @Cascade call (avoid wrapping pure constants unnecessarily)
        val receiverHasLazy = (receiver is IrGetValue && receiver.symbol in lazyVars) ||
            collectReferencedLazyVars(receiver, lazyVars).isNotEmpty() ||
            containsPureCascadeOrLeaf(receiver)
        if (!receiverHasLazy) return null

        val projSym = projectLazyFieldSymbol ?: return null
        val lazyCls = lazyValueClassSymbol ?: return null
        val receiverInnerType = unwrapLazyType(receiver.type)

        val liftedReceiver = liftExpressionToLazy(
            expr = receiver,
            expectedInnerType = receiverInnerType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#recv",
        )

        // Build `fallbackExtract: (S) -> F = { s -> s.<getter>() }`
        val extractFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = expectedInnerType
            isSuspend = false
        }.apply {
            parent = enclosingFunction
        }
        val sParam = extractFn.addValueParameter {
            name = Name.identifier("s")
            type = receiverInnerType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }
        val getterCall = IrCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            expectedInnerType,
            expr.symbol,
            typeArgumentsCount = expr.typeArguments.size,
        ).apply {
            for (i in expr.typeArguments.indices) {
                typeArguments[i] = expr.typeArguments[i]
            }
            dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, receiverInnerType, sParam.symbol)
        }
        extractFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.nothingType, extractFn.symbol, getterCall),
            )
        }
        val extractExpr = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.functionN(1).typeWith(receiverInnerType, expectedInnerType),
            extractFn,
            IrStatementOrigin.LAMBDA,
        )

        return IrCallImpl(
            expr.startOffset,
            expr.endOffset,
            lazyCls.typeWith(expectedInnerType),
            projSym,
            typeArgumentsCount = 2,
        ).apply {
            typeArguments[0] = receiverInnerType
            typeArguments[1] = expectedInnerType
            arguments[0] = liftedReceiver
            arguments[1] = IrConstImpl.int(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.intType, fieldIndex)
            arguments[2] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[3] = buildNodeKeyExpr(enclosingFunction)
            arguments[4] = IrConstImpl.string(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                pluginContext.irBuiltIns.stringType,
                "$locationHint.${expr.symbol.owner.name.asString()}",
            )
            arguments[5] = extractExpr
        }
    }

    /**
     * Hoists inline struct field projections (such as `"${pair.second}"` or `foo(out.result)`) into
     * local projected `LazyValue` variables BEFORE the combinator node so sibling fields of the
     * parent `LazyProduct` are never prefetched or evaluated.
     */
    private fun hoistInlineFieldProjections(
        expr: IrExpression,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>,
        locationHint: String,
    ): IrExpression = expr.transform(
        object : IrElementTransformerVoid() {
            override fun visitWhen(expression: IrWhen): IrExpression = expression

            override fun visitTry(aTry: IrTry): IrExpression = aTry

            override fun visitFunctionExpression(expression: IrFunctionExpression): IrExpression = expression

            override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement = declaration

            override fun visitCall(expression: IrCall): IrExpression {
                val fieldIndex = resolveStructFieldIndex(expression)
                if (fieldIndex != null) {
                    val innerType = unwrapLazyType(expression.type)
                    val projected = tryLowerLazyFieldProjection(
                        expr = expression,
                        expectedInnerType = innerType,
                        enclosingFunction = enclosingFunction,
                        contextParam = contextParam,
                        lazyVars = lazyVars,
                        preStatements = preStatements,
                        locationHint = locationHint,
                    )
                    if (projected != null) {
                        val tmpSym = IrVariableSymbolImpl()
                        val tmpVar = IrVariableImpl(
                            startOffset = expression.startOffset,
                            endOffset = expression.endOffset,
                            origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                            symbol = tmpSym,
                            name = Name.identifier("_cascadeProj_${++projVarSeq}"),
                            type = projected.type,
                            isVar = false,
                            isConst = false,
                            isLateinit = false,
                        ).apply {
                            parent = enclosingFunction
                            initializer = projected
                        }
                        preStatements.add(tmpVar)
                        lazyVars[tmpSym] = innerType
                        return IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            innerType,
                            tmpSym,
                        )
                    }
                }
                return super.visitCall(expression)
            }
        },
        null,
    )

    private fun lowerCascadeMapCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val mapInternalFn = cascadeMapInternalSymbol ?: return call
        val lazyCls = lazyValueClassSymbol ?: return call
        val ctxCls = graphContextClassSymbol ?: return call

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
        mapFn.addValueParameter {
            name = Name.identifier(KEY_PARAM_NAME)
            type = pluginContext.irBuiltIns.intType
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val newBody = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.addAll(origBody.statements)
        }
        newBody.statements.forEach { if (it is IrDeclaration) it.parent = mapFn }

        // Remap origParam -> itemLazyParam and retarget returns origLambda -> mapFn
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
        )
        mapFn.body = newBody

        val fnExpr = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            pluginContext.irBuiltIns.functionN(3).typeWith(
                lazyElemType,
                ctxCls.typeWith(),
                pluginContext.irBuiltIns.intType,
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
            arguments[2] = buildNodeKeyExpr(enclosingFunction)
            arguments[3] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
            arguments[4] = fnExpr
        }
    }

    private fun lowerTapWithLazyCall(
        call: IrCall,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val tapInternalFn = tapWithLazyInternalSymbol ?: return call
        val lazyCls = lazyValueClassSymbol ?: return call

        val streamExpr = call.arguments.getOrNull(0) ?: return call
        val depExpr = call.arguments.getOrNull(1) ?: return call
        val metricExpr = call.arguments.getOrNull(2) ?: return call

        val tType = call.typeArguments.getOrNull(0) ?: pluginContext.irBuiltIns.anyNType
        val mType = call.typeArguments.getOrNull(1) ?: pluginContext.irBuiltIns.anyNType
        val dType = call.typeArguments.getOrNull(2) ?: pluginContext.irBuiltIns.anyNType

        val liftedStream = liftExpressionToLazy(
            expr = streamExpr,
            expectedInnerType = unwrapLazyType(streamExpr.type),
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
            arguments[3] = buildNodeKeyExpr(enclosingFunction)
            arguments[4] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
            arguments[5] = metricExpr
        }
    }

    private fun lowerCascadeLeafCall(
        call: IrCall,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: Map<IrValueSymbol, IrType>,
    ): IrExpression {
        val explicitLoc = (call.arguments.getOrNull(0) as? IrConst)?.value as? String
        val resolvedLoc = explicitLoc?.takeIf { it.isNotBlank() } ?: defaultLocationForFunction(enclosingFunction)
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
            location = resolvedLoc,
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
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
    ): IrExpression {
        val info = pureFns.getValue(call.symbol)
        val lazyCls = lazyValueClassSymbol!!
        val targetFn = call.symbol.owner
        val innerReturnType = unwrapLazyType(call.type)
        val lazyReturnType = lazyCls.typeWith(innerReturnType)

        // Check if the dispatch receiver itself is lazy (e.g., `val g = loadGreeter(); g.format(x)`).
        val dispatchIdx = targetFn.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
        val origDispatch = if (dispatchIdx >= 0) call.arguments.getOrNull(dispatchIdx) else null
        if (origDispatch != null && (
                (origDispatch is IrGetValue && origDispatch.symbol in lazyVars) ||
                    collectAllLazyVarRefs(origDispatch, lazyVars).isNotEmpty() ||
                    containsPureCascadeOrLeaf(origDispatch)
                )
        ) {
            val nodeFn = graphNodeSymbol ?: return call
            val dispatchInnerType = unwrapLazyType(origDispatch.type)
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
            val recvSym = IrVariableSymbolImpl()
            val recvVar = IrVariableImpl(
                startOffset = origDispatch.startOffset,
                endOffset = origDispatch.endOffset,
                origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                symbol = recvSym,
                name = Name.identifier("_cascadeRecv_${++projVarSeq}"),
                type = liftedDispatch.type,
                isVar = false,
                isConst = false,
                isLateinit = false,
            ).apply {
                parent = enclosingFunction
                initializer = liftedDispatch
            }
            blockStmts.add(recvVar)

            val prefetchSyms = mutableListOf<IrValueSymbol>(recvSym)
            val liftedArgSyms = mutableMapOf<Int, IrValueSymbol>()
            val liftedArgTypes = mutableMapOf<Int, IrType>()
            for (idx in call.arguments.indices) {
                if (idx == dispatchIdx) continue
                val origArg = call.arguments[idx] ?: continue
                if (info.originalParamTypes[idx] != null) {
                    val liftedArg = liftExpressionToLazy(
                        expr = origArg,
                        expectedInnerType = unwrapLazyType(origArg.type),
                        enclosingFunction = enclosingFunction,
                        contextParam = contextParam,
                        lazyVars = lazyVars,
                        preStatements = preStatements,
                        locationHint = "$locationHint#arg$idx",
                    )
                    val argSym = IrVariableSymbolImpl()
                    val argVar = IrVariableImpl(
                        startOffset = origArg.startOffset,
                        endOffset = origArg.endOffset,
                        origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                        symbol = argSym,
                        name = Name.identifier("_cascadeArg_${++projVarSeq}"),
                        type = liftedArg.type,
                        isVar = false,
                        isConst = false,
                        isLateinit = false,
                    ).apply {
                        parent = enclosingFunction
                        initializer = liftedArg
                    }
                    blockStmts.add(argVar)
                    prefetchSyms.add(argSym)
                    liftedArgSyms[idx] = argSym
                    liftedArgTypes[idx] = liftedArg.type
                }
            }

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
                returnType = innerReturnType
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
            val awaitedRecv = buildLazyAwaitCall(
                IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, liftedDispatch.type, recvSym),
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
                } else if (param.name.asString() == KEY_PARAM_NAME) {
                    innerCall.arguments[idx] = buildNodeKeyExpr(enclosingFunction)
                }
            }
            computeFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
                statements.add(
                    IrReturnImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        pluginContext.irBuiltIns.nothingType,
                        computeFn.symbol,
                        buildLazyAwaitCall(innerCall, innerReturnType),
                    ),
                )
            }
            val nodeCall = buildGraphNodeCall(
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

        // Copy existing arguments (dispatch receiver + lifted extension/regular user args)
        for (idx in call.arguments.indices) {
            val origArg = call.arguments[idx] ?: continue
            val origParamType = info.originalParamTypes[idx]
            rebuilt.arguments[idx] = if (origParamType != null) {
                liftExpressionToLazy(
                    expr = origArg,
                    expectedInnerType = unwrapLazyType(origArg.type),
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

        // Thread hidden `$context` and `$key` on the rebuilt call
        for ((idx, param) in targetFn.parameters.withIndex()) {
            if (param.name.asString() == CONTEXT_PARAM_NAME) {
                rebuilt.arguments[idx] = IrGetValueImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    contextParam.type,
                    contextParam.symbol,
                )
            } else if (param.name.asString() == KEY_PARAM_NAME) {
                rebuilt.arguments[idx] = buildNodeKeyExpr(enclosingFunction)
            }
        }

        return rebuilt
    }

    private fun lowerLazyWhen(
        whenExpr: IrWhen,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        locationHint: String,
    ): IrExpression {
        // Collect ONLY lazyVars referenced in the FIRST branch condition to preserve short-circuit
        // `when` / `else if` semantics and never speculatively prefetch later conditions or untaken branches!
        val condLazyVars = linkedSetOf<IrValueSymbol>()
        whenExpr.branches.firstOrNull()?.let { firstBranch ->
            condLazyVars.addAll(collectReferencedLazyVars(firstBranch.condition, lazyVars))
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
            val finalBranchExpr = lowerNestedBranchExpr(
                rawResult = branch.result,
                expectedInnerType = expectedInnerType,
                computeFn = computeFn,
                contextParam = contextParam,
                lazyVars = lazyVars,
                locationHint = "$locationHint#branch",
            )
            val isElse = branch.condition is IrConst && (branch.condition as IrConst).value == true
            if (isElse) {
                newBranches.add(IrElseBranchImpl(branch.startOffset, branch.endOffset, newCond, finalBranchExpr))
            } else {
                newBranches.add(IrBranchImpl(branch.startOffset, branch.endOffset, newCond, finalBranchExpr))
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

    private fun lowerNestedBranchExpr(
        rawResult: IrExpression,
        expectedInnerType: IrType,
        computeFn: IrSimpleFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        locationHint: String,
    ): IrExpression {
        val branchStmts = mutableListOf<IrStatement>()
        val branchLazyVars = lazyVars.toMutableMap()
        val liftedBranchResult = if (rawResult is IrBlock && rawResult.statements.isNotEmpty()) {
            val leadStmts = rawResult.statements.dropLast(1).toMutableList()
            leadStmts.forEach { if (it is IrDeclaration) it.parent = computeFn }
            if (leadStmts.isNotEmpty()) {
                lowerBlockStatements(
                    statements = leadStmts,
                    enclosingFunction = computeFn,
                    contextParam = contextParam,
                    lazyVars = branchLazyVars,
                    expectedReturnInnerType = expectedInnerType,
                )
                branchStmts.addAll(leadStmts)
            }
            val tailExpr = rawResult.statements.last() as? IrExpression ?: rawResult
            liftExpressionToLazy(
                expr = tailExpr,
                expectedInnerType = expectedInnerType,
                enclosingFunction = computeFn,
                contextParam = contextParam,
                lazyVars = branchLazyVars,
                preStatements = branchStmts,
                locationHint = locationHint,
            )
        } else {
            liftExpressionToLazy(
                expr = rawResult,
                expectedInnerType = expectedInnerType,
                enclosingFunction = computeFn,
                contextParam = contextParam,
                lazyVars = branchLazyVars,
                preStatements = branchStmts,
                locationHint = locationHint,
            )
        }
        val awaitedBranchResult = buildLazyAwaitCall(liftedBranchResult, expectedInnerType)
        return if (branchStmts.isEmpty()) {
            awaitedBranchResult
        } else {
            IrBlockImpl(
                startOffset = rawResult.startOffset,
                endOffset = rawResult.endOffset,
                type = expectedInnerType,
                origin = null,
                statements = branchStmts + awaitedBranchResult,
            )
        }
    }

    private fun lowerLazyTry(
        tryExpr: IrTry,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        locationHint: String,
    ): IrExpression {
        val nodeFn = graphNodeSymbol ?: return tryExpr
        val lazyCls = lazyValueClassSymbol ?: return tryExpr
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

        val loweredTryBody = lowerNestedBranchExpr(
            rawResult = tryExpr.tryResult,
            expectedInnerType = expectedInnerType,
            computeFn = computeFn,
            contextParam = contextParam,
            lazyVars = lazyVars,
            locationHint = "$locationHint#tryBody",
        )
        val loweredCatches: List<IrCatch> = tryExpr.catches.map { c ->
            c.catchParameter.parent = computeFn
            val loweredCatchBody = lowerNestedBranchExpr(
                rawResult = c.result,
                expectedInnerType = expectedInnerType,
                computeFn = computeFn,
                contextParam = contextParam,
                lazyVars = lazyVars,
                locationHint = "$locationHint#catch",
            )
            IrCatchImpl(c.startOffset, c.endOffset, c.catchParameter, loweredCatchBody)
        }
        val loweredFinally = tryExpr.finallyExpression?.let { fin ->
            lowerNestedBranchExpr(
                rawResult = fin,
                expectedInnerType = unwrapLazyType(fin.type),
                computeFn = computeFn,
                contextParam = contextParam,
                lazyVars = lazyVars,
                locationHint = "$locationHint#finally",
            )
        }

        val rewrittenTry = IrTryImpl(
            startOffset = tryExpr.startOffset,
            endOffset = tryExpr.endOffset,
            type = expectedInnerType,
            tryResult = loweredTryBody,
            catches = loweredCatches,
            finallyExpression = loweredFinally,
        )

        computeFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.nothingType,
                    computeFn.symbol,
                    rewrittenTry,
                ),
            )
        }

        return buildGraphNodeCall(
            contextParam = contextParam,
            innerType = expectedInnerType,
            lazyReturnType = lazyCls.typeWith(expectedInnerType),
            location = locationHint,
            prefetchVars = emptyList(),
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
        lazyVars: MutableMap<IrValueSymbol, IrType>,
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

    private fun buildNodeKeyExpr(enclosingFunction: IrFunction): IrExpression {
        val fnSalt = (enclosingFunction.fqNameWhenAvailable?.asString() ?: enclosingFunction.name.asString()).hashCode()
        val localKey = IrConstImpl.int(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.intType, nextNodeKey(fnSalt))
        val keyParam = findKeyParam(enclosingFunction)
        val xorSym = intXorSymbol
        val timesSym = intTimesSymbol
        return if (keyParam != null && xorSym != null) {
            val keyGet = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                keyParam.type,
                keyParam.symbol,
            )
            // Non-commutative mix: (keyParam * 31) xor localKey so (K, A, B) never collides with (K, B, A)
            val mixedParent: IrExpression = if (timesSym != null) {
                IrCallImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.intType,
                    timesSym,
                    typeArgumentsCount = 0,
                ).apply {
                    dispatchReceiver = keyGet
                    arguments[1] = IrConstImpl.int(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.intType, 31)
                }
            } else {
                keyGet
            }
            IrCallImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                pluginContext.irBuiltIns.intType,
                xorSym,
                typeArgumentsCount = 0,
            ).apply {
                dispatchReceiver = mixedParent
                arguments[1] = localKey
            }
        } else {
            localKey
        }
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

        val reserveFn = buildEmptyListLambda(
            enclosingFunction,
            ticketListType,
            streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
        )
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
            arguments[1] = buildNodeKeyExpr(enclosingFunction)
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
            name = Name.identifier(CONTEXT_PARAM_NAME)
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

    /**
     * Collects unconditionally evaluated `lazyVars` safe to prefetch at entry of [element]:
     * - For nested `IrWhen`, only inspects the first branch's condition (never branch bodies or
     *   subsequent short-circuited conditions).
     * - For nested `IrTry`, does not eagerly prefetch try/catch internals.
     */
    private fun collectReferencedLazyVars(element: IrElement, lazyVars: Map<IrValueSymbol, IrType>): List<IrValueSymbol> {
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
    private fun collectAllLazyVarRefs(element: IrElement, lazyVars: Map<IrValueSymbol, IrType>): List<IrValueSymbol> {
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

    private fun containsPureCascadeOrLeaf(element: IrElement): Boolean {
        var found = false
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }

            override fun visitCall(expression: IrCall) {
                if (resolveOrPatchPureFn(expression.symbol) != null || expression.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName) {
                    found = true
                    return
                }
                super.visitCall(expression)
            }
        })
        if (element is IrCall && (resolveOrPatchPureFn(element.symbol) != null || element.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName)) {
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
        val mutableLazy = lazyVars.toMutableMap()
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
                    val fq = expression.symbol.owner.fqNameWhenAvailable
                    if (fq == cascadeMapFqName) {
                        val innerType = unwrapLazyType(expression.type)
                        val lifted = lowerCascadeMapCall(expression, enclosingFunction, contextParam, mutableLazy, null, "nestedMap")
                        return buildLazyAwaitCall(lifted, innerType)
                    }
                    if (fq == tapWithLazyFqName) {
                        val innerType = unwrapLazyType(expression.type)
                        val lifted = lowerTapWithLazyCall(expression, enclosingFunction, contextParam, mutableLazy, null, "nestedTap")
                        return buildLazyAwaitCall(lifted, innerType)
                    }
                    if (resolveOrPatchPureFn(expression.symbol) != null) {
                        val innerType = unwrapLazyType(expression.type)
                        val liftedCall = lowerPureCascadeCall(expression, enclosingFunction, contextParam, mutableLazy, null, "nested")
                        return buildLazyAwaitCall(liftedCall, innerType)
                    }
                    if (fq == cascadeLeafFqName) {
                        val innerType = expression.type
                        val liftedLeaf = lowerCascadeLeafCall(expression, innerType, enclosingFunction, contextParam, lazyVars)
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
        lazyVars: MutableMap<IrValueSymbol, IrType>,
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
        if (expr is IrWhen && (collectAllLazyVarRefs(expr, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(expr))) {
            val innerType = unwrapLazyType(expr.type)
            val lifted = lowerLazyWhen(expr, innerType, enclosingFunction, contextParam, lazyVars, "inlineWhen")
            return buildLazyAwaitCall(lifted, innerType)
        }
        if (expr is IrTry && (collectAllLazyVarRefs(expr, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(expr))) {
            val innerType = unwrapLazyType(expr.type)
            val lifted = lowerLazyTry(expr, innerType, enclosingFunction, contextParam, lazyVars, "inlineTry")
            return buildLazyAwaitCall(lifted, innerType)
        }
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == cascadeMapFqName) {
            val innerType = unwrapLazyType(expr.type)
            val lifted = lowerCascadeMapCall(expr, enclosingFunction, contextParam, lazyVars, null, "inlineMap")
            return buildLazyAwaitCall(lifted, innerType)
        }
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == tapWithLazyFqName) {
            val innerType = unwrapLazyType(expr.type)
            val lifted = lowerTapWithLazyCall(expr, enclosingFunction, contextParam, lazyVars, null, "inlineTap")
            return buildLazyAwaitCall(lifted, innerType)
        }
        if (expr is IrCall && resolveOrPatchPureFn(expr.symbol) != null) {
            val innerType = unwrapLazyType(expr.type)
            val liftedCall = lowerPureCascadeCall(expr, enclosingFunction, contextParam, lazyVars, null, "inlineCall")
            return buildLazyAwaitCall(liftedCall, innerType)
        }
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName) {
            val innerType = expr.type
            val liftedLeaf = lowerCascadeLeafCall(expr, innerType, enclosingFunction, contextParam, lazyVars)
            return buildLazyAwaitCall(liftedLeaf, innerType)
        }

        expr.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitWhen(expression: IrWhen): IrExpression {
                    if (collectAllLazyVarRefs(expression, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(expression)) {
                        val innerType = unwrapLazyType(expression.type)
                        val lifted = lowerLazyWhen(expression, innerType, enclosingFunction, contextParam, lazyVars, "inlineWhen")
                        return buildLazyAwaitCall(lifted, innerType)
                    }
                    return super.visitWhen(expression)
                }

                override fun visitTry(aTry: IrTry): IrExpression {
                    if (collectAllLazyVarRefs(aTry, lazyVars).isNotEmpty() || containsPureCascadeOrLeaf(aTry)) {
                        val innerType = unwrapLazyType(aTry.type)
                        val lifted = lowerLazyTry(aTry, innerType, enclosingFunction, contextParam, lazyVars, "inlineTry")
                        return buildLazyAwaitCall(lifted, innerType)
                    }
                    return super.visitTry(aTry)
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
                    val fq = expression.symbol.owner.fqNameWhenAvailable
                    if (fq == cascadeMapFqName) {
                        val innerType = unwrapLazyType(expression.type)
                        val lifted = lowerCascadeMapCall(expression, enclosingFunction, contextParam, lazyVars, null, "inlineMap")
                        return buildLazyAwaitCall(lifted, innerType)
                    }
                    if (fq == tapWithLazyFqName) {
                        val innerType = unwrapLazyType(expression.type)
                        val lifted = lowerTapWithLazyCall(expression, enclosingFunction, contextParam, lazyVars, null, "inlineTap")
                        return buildLazyAwaitCall(lifted, innerType)
                    }
                    if (resolveOrPatchPureFn(expression.symbol) != null) {
                        val innerType = unwrapLazyType(expression.type)
                        val liftedCall = lowerPureCascadeCall(expression, enclosingFunction, contextParam, lazyVars, null, "inlineCall")
                        return buildLazyAwaitCall(liftedCall, innerType)
                    }
                    if (fq == cascadeLeafFqName) {
                        val innerType = expression.type
                        val liftedLeaf = lowerCascadeLeafCall(expression, innerType, enclosingFunction, contextParam, lazyVars)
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
                    it.name.asString() == KEY_PARAM_NAME
                }
                if (found != null) return found
            }
            current = (current as? IrDeclaration)?.parent
        }
        return null
    }

    private fun nextNodeKey(fnSalt: Int): Int = (moduleKeySalt xor (fnSalt * 31) xor ((++nodeKeySeq) * 0x9E3779B9.toInt()))

    companion object {
        const val CONTEXT_PARAM_NAME = "\$context"
        const val KEY_PARAM_NAME = "\$key"
    }
}
