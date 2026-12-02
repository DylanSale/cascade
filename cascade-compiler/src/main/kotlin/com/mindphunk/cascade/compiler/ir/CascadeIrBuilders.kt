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
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeIrBuilders(
    private val symbols: CascadeIrSymbols,
) {
    private val pluginContext get() = symbols.pluginContext

    fun buildTempVariable(
        namePrefix: String,
        type: IrType,
        initializer: IrExpression,
        parent: IrFunction,
        startOffset: Int = initializer.startOffset,
        endOffset: Int = initializer.endOffset,
    ): IrVariable = IrVariableImpl(
        startOffset = startOffset,
        endOffset = endOffset,
        origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
        symbol = IrVariableSymbolImpl(),
        name = Name.identifier("${namePrefix}_${++symbols.projVarSeq}"),
        type = type,
        isVar = false,
        isConst = false,
        isLateinit = false,
    ).apply {
        this.parent = parent
        this.initializer = initializer
    }

    fun buildSuspendComputeFn(
        enclosingFunction: IrFunction,
        returnType: IrType,
    ): IrSimpleFunction {
        val ticketListType = pluginContext.irBuiltIns.listClass.typeWith(
            symbols.streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
        )
        return pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            this.returnType = returnType
            isSuspend = true
        }.apply {
            parent = enclosingFunction
            addValueParameter {
                name = Name.identifier("reservedTickets")
                type = ticketListType
                origin = IrDeclarationOrigin.DEFINED
                kind = IrParameterKind.Regular
            }
        }
    }

    fun buildPureLazyValueCall(expr: IrExpression, innerType: IrType): IrExpression {
        val pureFn = symbols.pureLazyValueSymbol ?: return expr
        val lazyCls = symbols.lazyValueClassSymbol ?: return expr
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

    fun buildLazyAwaitCall(lazyExpr: IrExpression, innerType: IrType): IrExpression {
        val awaitFn = symbols.lazyAwaitSymbol ?: return lazyExpr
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

    fun buildGraphNodeCall(
        contextParam: IrValueParameter,
        innerType: IrType,
        lazyReturnType: IrType,
        location: String,
        prefetchVars: List<IrValueSymbol>,
        computeFn: IrSimpleFunction,
        enclosingFunction: IrFunction,
        nodeFn: IrSimpleFunctionSymbol,
        isDynamic: Boolean = false,
    ): IrExpression {
        val lazyAnyType = symbols.lazyValueClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType)
        val lazyListType = pluginContext.irBuiltIns.listClass.typeWith(lazyAnyType)
        val ticketListType = pluginContext.irBuiltIns.listClass.typeWith(
            symbols.streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
        )

        val reserveFn = buildEmptyListLambda(
            enclosingFunction,
            ticketListType,
            symbols.streamTicketClassSymbol!!.typeWith(pluginContext.irBuiltIns.anyNType),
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
            arguments[1] = symbols.buildNodeKeyExpr(enclosingFunction, contextParam, isDynamic)
            arguments[2] = IrConstImpl.string(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.stringType, location)
            arguments[3] = reserveFn
            arguments[4] = prefetchFn
            arguments[5] = computeExpr
        }
    }

    fun buildEmptyListLambda(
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
            symbols.emptyListSymbol!!,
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

    fun buildPrefetchLambda(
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
            symbols.listOfVarargSymbol!!,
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

    fun buildUniqueMemoFunctionId(declaration: IrSimpleFunction, info: CascadeIrSymbols.PureFnInfo): String {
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
            .joinToString(",") { (_, t) -> symbols.formatIrType(t) }
        val retSig = symbols.formatIrType(info.originalReturnType)
        return "$base($paramSig)->$retSig"
    }

    fun wrapReturnsWithPureMemoize(
        declaration: IrSimpleFunction,
        info: CascadeIrSymbols.PureFnInfo,
        contextParam: IrValueParameter,
        returnInnerType: IrType,
    ) {
        val memoFn = symbols.memoizeLazyValueSymbol ?: return
        val lazyCls = symbols.lazyValueClassSymbol ?: return
        val arrayOfFn = symbols.arrayOfSymbol ?: return
        val body = declaration.body as? IrBlockBody ?: return
        val lazyAnyType = lazyCls.typeWith(pluginContext.irBuiltIns.anyNType)
        val argsArrayType = pluginContext.irBuiltIns.arrayClass.typeWith(lazyAnyType)
        val fnId = buildUniqueMemoFunctionId(declaration, info)

        body.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitReturn(expression: IrReturn): IrExpression {
                    val visited = super.visitReturn(expression) as IrReturn
                    if (visited.returnTargetSymbol != declaration.symbol) return visited
                    // Construct fresh parameter IR nodes per return site so multiple returns never alias mutable IR nodes.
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
                        arguments[1] = symbols.buildNodeKeyExpr(declaration)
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
}
