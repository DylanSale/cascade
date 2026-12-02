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

import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeStructLowering(
    private val symbols: CascadeIrSymbols,
    private val builders: CascadeIrBuilders,
    private val lowering: CascadePureDagLowering,
) {
    private val pluginContext get() = symbols.pluginContext

    /**
     * Lowers `Pair(a, b)`, `a to b`, `Triple(a, b, c)`, or any pure `data class` constructor call
     * (without `init { ... }` blocks) into a [com.mindphunk.cascade.runtime.LazyProduct] so
     * individual fields stay lazy until read. Handles dependent constructor default values by
     * lifting earlier arguments into temporary `LazyValue`s and remapping constructor parameter refs.
     */
    fun tryLowerLazyStructConstructor(
        expr: IrExpression,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
        isDynamic: Boolean = false,
    ): IrExpression? {
        val lpSym = symbols.lazyProductSymbol ?: return null
        val lazyCls = symbols.lazyValueClassSymbol ?: return null
        val arrayOfFn = symbols.arrayOfSymbol ?: return null
        val arrayGetFn = symbols.arrayGetSymbol ?: return null

        // Case 1: `a to b` infix helper -> Pair(a, b)
        if (expr is IrCall && expr.symbol.owner.fqNameWhenAvailable == symbols.kotlinToFqName) {
            val pairCls = symbols.pairClassSymbol?.owner ?: return null
            val pairCtor = pairCls.primaryConstructor ?: return null
            val leftArg = expr.arguments.getOrNull(0) ?: return null
            val rightArg = expr.arguments.getOrNull(1) ?: return null
            val leftType = expr.typeArguments.getOrNull(0) ?: leftArg.type
            val rightType = expr.typeArguments.getOrNull(1) ?: rightArg.type
            val liftedFields = listOf(
                lowering.liftExpressionToLazy(
                    expr = leftArg,
                    expectedInnerType = symbols.unwrapLazyType(leftType),
                    enclosingFunction = enclosingFunction,
                    contextParam = contextParam,
                    lazyVars = lazyVars,
                    preStatements = preStatements,
                    locationHint = "$locationHint#field0",
                    isDynamic = isDynamic,
                ),
                lowering.liftExpressionToLazy(
                    expr = rightArg,
                    expectedInnerType = symbols.unwrapLazyType(rightType),
                    enclosingFunction = enclosingFunction,
                    contextParam = contextParam,
                    lazyVars = lazyVars,
                    preStatements = preStatements,
                    locationHint = "$locationHint#field1",
                    isDynamic = isDynamic,
                ),
            )
            return buildLazyProductNode(
                targetCtor = pairCtor.symbol,
                typeArgs = listOf(leftType, rightType),
                fieldInnerTypes = listOf(symbols.unwrapLazyType(leftType), symbols.unwrapLazyType(rightType)),
                liftedFields = liftedFields,
                resultType = expectedInnerType,
                enclosingFunction = enclosingFunction,
                contextParam = contextParam,
                locationHint = locationHint,
                lpSym = lpSym,
                lazyCls = lazyCls,
                arrayOfFn = arrayOfFn,
                arrayGetFn = arrayGetFn,
                isDynamic = isDynamic,
            )
        }

        // Case 2: Direct constructor call to Pair, Triple, or any pure `data class`
        if (expr is IrConstructorCall) {
            val ctor = expr.symbol.owner
            val targetClass = ctor.parentAsClass
            if (!symbols.isLazyStructClass(targetClass)) return null
            if (targetClass.primaryConstructor?.symbol != ctor.symbol) return null
            val regularParams = ctor.parameters.filter { it.kind == IrParameterKind.Regular }
            if (regularParams.isEmpty()) return null

            val usesAnyDefault = ctor.parameters.withIndex().any { (idx, p) ->
                p.kind == IrParameterKind.Regular && expr.arguments.getOrNull(idx) == null
            }

            val localLazyVars = if (usesAnyDefault) lazyVars.toMutableMap() else lazyVars
            val localBlockStmts = mutableListOf<IrStatement>()
            val effectivePreStatements = preStatements ?: localBlockStmts
            val ctorParamToFieldVar = mutableMapOf<IrValueSymbol, Pair<IrValueSymbol, IrType>>()
            val fieldInnerTypes = mutableListOf<IrType>()
            val liftedFields = mutableListOf<IrExpression>()

            var fieldIdx = 0
            for ((idx, param) in ctor.parameters.withIndex()) {
                if (param.kind != IrParameterKind.Regular) continue
                val explicitArg = expr.arguments.getOrNull(idx)
                val rawArg: IrExpression = if (explicitArg != null) {
                    explicitArg
                } else {
                    val copiedDefault = param.defaultValue?.expression?.deepCopyWithSymbols(enclosingFunction)
                        ?: return null
                    if (ctorParamToFieldVar.isNotEmpty()) {
                        remapCtorParamRefs(copiedDefault, ctorParamToFieldVar)
                    } else {
                        copiedDefault
                    }
                }
                val fieldInnerType = symbols.unwrapLazyType(rawArg.type)
                val lifted = lowering.liftExpressionToLazy(
                    expr = rawArg,
                    expectedInnerType = fieldInnerType,
                    enclosingFunction = enclosingFunction,
                    contextParam = contextParam,
                    lazyVars = localLazyVars,
                    preStatements = effectivePreStatements,
                    locationHint = "$locationHint#field$fieldIdx",
                    isDynamic = isDynamic,
                )
                fieldInnerTypes.add(fieldInnerType)
                if (usesAnyDefault) {
                    val fieldVar = builders.buildTempVariable(
                        namePrefix = "_cascadeField",
                        type = lifted.type,
                        initializer = lifted,
                        parent = enclosingFunction,
                        startOffset = rawArg.startOffset,
                        endOffset = rawArg.endOffset,
                    )
                    effectivePreStatements.add(fieldVar)
                    ctorParamToFieldVar[param.symbol] = fieldVar.symbol to fieldInnerType
                    localLazyVars[fieldVar.symbol] = fieldInnerType
                    liftedFields.add(
                        IrGetValueImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            fieldVar.type,
                            fieldVar.symbol,
                        ),
                    )
                } else {
                    liftedFields.add(lifted)
                }
                fieldIdx++
            }

            val typeArgs = expr.typeArguments.map { it ?: pluginContext.irBuiltIns.anyNType }
            val productExpr = buildLazyProductNode(
                targetCtor = ctor.symbol,
                typeArgs = typeArgs,
                fieldInnerTypes = fieldInnerTypes,
                liftedFields = liftedFields,
                resultType = expectedInnerType,
                enclosingFunction = enclosingFunction,
                contextParam = contextParam,
                locationHint = locationHint,
                lpSym = lpSym,
                lazyCls = lazyCls,
                arrayOfFn = arrayOfFn,
                arrayGetFn = arrayGetFn,
                isDynamic = isDynamic,
            )
            return if (preStatements == null && localBlockStmts.isNotEmpty()) {
                IrBlockImpl(
                    startOffset = expr.startOffset,
                    endOffset = expr.endOffset,
                    type = productExpr.type,
                    origin = null,
                    statements = localBlockStmts + productExpr,
                )
            } else {
                productExpr
            }
        }

        return null
    }

    private fun remapCtorParamRefs(
        expr: IrExpression,
        ctorParamToFieldVar: Map<IrValueSymbol, Pair<IrValueSymbol, IrType>>,
    ): IrExpression = expr.transform(
        object : IrElementTransformerVoid() {
            override fun visitGetValue(expression: IrGetValue): IrExpression {
                val mapped = ctorParamToFieldVar[expression.symbol]
                if (mapped != null) {
                    return IrGetValueImpl(
                        expression.startOffset,
                        expression.endOffset,
                        mapped.second,
                        mapped.first,
                        expression.origin,
                    )
                }
                return super.visitGetValue(expression)
            }
        },
        null,
    )

    private fun buildLazyProductNode(
        targetCtor: IrConstructorSymbol,
        typeArgs: List<IrType>,
        fieldInnerTypes: List<IrType>,
        liftedFields: List<IrExpression>,
        resultType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        locationHint: String,
        lpSym: IrSimpleFunctionSymbol,
        lazyCls: IrClassSymbol,
        arrayOfFn: IrSimpleFunctionSymbol,
        arrayGetFn: IrSimpleFunctionSymbol,
        isDynamic: Boolean,
    ): IrExpression {
        val lazyAnyType = lazyCls.typeWith(pluginContext.irBuiltIns.anyNType)
        val fieldsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(lazyAnyType)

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
            for ((idx, fieldInnerType) in fieldInnerTypes.withIndex()) {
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
                arguments[idx] = builders.buildLazyAwaitCall(castElem, fieldInnerType)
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
            arguments[1] = symbols.buildNodeKeyExpr(enclosingFunction, contextParam, isDynamic)
            arguments[2] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, locationHint)
            arguments[3] = fieldsArrayExpr
            arguments[4] = matExpr
        }
    }

    /**
     * Resolves a property getter or `componentN()` call on a `Pair`, `Triple`, or pure `data class`
     * into its primary constructor field index, returning `null` if not a struct field projection.
     */
    fun resolveStructFieldIndex(call: IrCall): Int? {
        val receiver = call.dispatchReceiver ?: return null
        if (call.arguments.size != 1) return null
        val receiverType = symbols.unwrapLazyType(receiver.type)
        val cls = receiverType.classOrNull?.owner ?: return null
        if (!symbols.isLazyStructClass(cls)) return null
        val primaryCtor = cls.primaryConstructor ?: return null
        val regularParams = primaryCtor.parameters.filter { it.kind == IrParameterKind.Regular }

        val fn = call.symbol.owner
        val fnName = fn.name.asString()

        if (fnName.startsWith("component")) {
            val compNum = fnName.removePrefix("component").toIntOrNull()
            if (compNum != null && compNum in 1..regularParams.size) {
                return compNum - 1
            }
        }

        val propName = fn.correspondingPropertySymbol?.owner?.name?.asString() ?: return null
        val idx = regularParams.indexOfFirst { it.name.asString() == propName }
        return if (idx >= 0) idx else null
    }

    /**
     * Lowers `p.second` / `val (_, b) = p` / `output.result` into `projectLazyField(...)` so
     * sibling fields on a `LazyProduct` are never evaluated.
     */
    fun tryLowerLazyFieldProjection(
        expr: IrExpression,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>?,
        locationHint: String,
        isDynamic: Boolean = false,
    ): IrExpression? {
        if (expr !is IrCall) return null
        val fieldIndex = resolveStructFieldIndex(expr) ?: return null
        val receiver = expr.dispatchReceiver ?: return null
        val receiverHasLazy = (receiver is IrGetValue && receiver.symbol in lazyVars) ||
            lowering.lazyReadRewriter.collectReferencedLazyVars(receiver, lazyVars).isNotEmpty() ||
            lowering.lazyReadRewriter.containsPureCascadeOrLeaf(receiver)
        if (!receiverHasLazy) return null

        val projSym = symbols.projectLazyFieldSymbol ?: return null
        val lazyCls = symbols.lazyValueClassSymbol ?: return null
        val receiverInnerType = symbols.unwrapLazyType(receiver.type)

        val liftedReceiver = lowering.liftExpressionToLazy(
            expr = receiver,
            expectedInnerType = receiverInnerType,
            enclosingFunction = enclosingFunction,
            contextParam = contextParam,
            lazyVars = lazyVars,
            preStatements = preStatements,
            locationHint = "$locationHint#recv",
            isDynamic = isDynamic,
        )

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
            arguments[3] = symbols.buildNodeKeyExpr(enclosingFunction, contextParam, isDynamic)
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
    fun hoistInlineFieldProjections(
        expr: IrExpression,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        preStatements: MutableList<IrStatement>,
        locationHint: String,
        isDynamic: Boolean = false,
    ): IrExpression = expr.transform(
        object : IrElementTransformerVoid() {
            override fun visitWhen(expression: IrWhen): IrExpression = expression

            override fun visitTry(aTry: IrTry): IrExpression = aTry

            override fun visitFunctionExpression(expression: IrFunctionExpression): IrExpression = expression

            override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement = declaration

            override fun visitCall(expression: IrCall): IrExpression {
                val fieldIndex = resolveStructFieldIndex(expression)
                if (fieldIndex != null) {
                    val innerType = symbols.unwrapLazyType(expression.type)
                    val projected = tryLowerLazyFieldProjection(
                        expr = expression,
                        expectedInnerType = innerType,
                        enclosingFunction = enclosingFunction,
                        contextParam = contextParam,
                        lazyVars = lazyVars,
                        preStatements = preStatements,
                        locationHint = locationHint,
                        isDynamic = isDynamic,
                    )
                    if (projected != null) {
                        val tmpVar = builders.buildTempVariable(
                            namePrefix = "_cascadeProj",
                            type = projected.type,
                            initializer = projected,
                            parent = enclosingFunction,
                            startOffset = expression.startOffset,
                            endOffset = expression.endOffset,
                        )
                        preStatements.add(tmpVar)
                        lazyVars[tmpVar.symbol] = innerType
                        return IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            innerType,
                            tmpVar.symbol,
                        )
                    }
                }
                return super.visitCall(expression)
            }
        },
        null,
    )
}
