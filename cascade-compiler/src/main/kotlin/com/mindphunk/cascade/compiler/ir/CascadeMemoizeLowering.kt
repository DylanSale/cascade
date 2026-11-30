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
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCatchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrThrowImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTryImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Lowers `@Cascade @Memoize` functions using an atomic [com.mindphunk.cascade.runtime.MemoSlot]:
 * - Prevents thundering-herd duplicate execution across concurrent coroutines.
 * - Caches `null` return values accurately.
 * - Propagates exceptions to concurrent waiters without deadlocking.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeMemoizeLowering(
    private val pluginContext: IrPluginContext,
) : IrElementTransformerVoid() {

    private val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val memoizeFqName = FqName("com.mindphunk.cascade.runtime.Memoize")
    private val graphContextClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.GraphContext"))
    private val memoizeKeyClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.MemoizeKey"))
    private val memoSlotClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.MemoSlot"))

    private val builtinsFinder by lazy { pluginContext.finderForBuiltins() }

    private val acquireSlotSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("acquireMemoSlot"))).firstOrNull()
    }

    private val completeSlotSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("completeMemoSlot"))).firstOrNull()
    }

    private val failSlotSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("failMemoSlot"))).firstOrNull()
    }

    private val memoSlotClassSymbol by lazy {
        builtinsFinder.findClass(memoSlotClassId)
    }

    private val isOwnerGetterSymbol by lazy {
        builtinsFinder.findProperties(CallableId(memoSlotClassId, Name.identifier("isOwner")))
            .firstOrNull()?.owner?.getter?.symbol
    }

    private val awaitValueSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(memoSlotClassId, Name.identifier("awaitValue"))).firstOrNull()
    }

    private val memoizeKeyClassSymbol by lazy {
        builtinsFinder.findClass(memoizeKeyClassId)
    }

    private val listOfSymbol by lazy {
        builtinsFinder.findFunctions(
            CallableId(FqName("kotlin.collections"), Name.identifier("listOf")),
        ).firstOrNull { fn ->
            fn.owner.parameters.size == 1 && fn.owner.parameters[0].varargElementType != null
        }
    }

    override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
        if (!declaration.isSuspend || !declaration.hasAnnotation(cascadeFqName) || !declaration.hasAnnotation(memoizeFqName)) {
            return super.visitSimpleFunction(declaration)
        }

        val body = declaration.body as? IrBlockBody ?: return super.visitSimpleFunction(declaration)
        val contextParam = declaration.parameters.firstOrNull {
            it.type.classFqName == graphContextClassId.asSingleFqName()
        } ?: return super.visitSimpleFunction(declaration)

        val acquireFn = acquireSlotSymbol ?: return super.visitSimpleFunction(declaration)
        val completeFn = completeSlotSymbol ?: return super.visitSimpleFunction(declaration)
        val failFn = failSlotSymbol ?: return super.visitSimpleFunction(declaration)
        val slotClass = memoSlotClassSymbol ?: return super.visitSimpleFunction(declaration)
        val isOwnerGetter = isOwnerGetterSymbol ?: return super.visitSimpleFunction(declaration)
        val awaitValueFn = awaitValueSymbol ?: return super.visitSimpleFunction(declaration)
        val keyClass = memoizeKeyClassSymbol ?: return super.visitSimpleFunction(declaration)
        val keyCtor = keyClass.constructors.firstOrNull() ?: return super.visitSimpleFunction(declaration)
        val listOfFn = listOfSymbol ?: return super.visitSimpleFunction(declaration)

        val regularArgs = declaration.parameters.filter {
            it.kind == IrParameterKind.Regular &&
                it !== contextParam &&
                it.name.asString() != CascadeSignatureLowering.CONTEXT_PARAM_NAME &&
                it.name.asString() != CascadeSignatureLowering.KEY_PARAM_NAME
        }

        val anyNullableType = pluginContext.irBuiltIns.anyNType
        val arrayAnyNType = pluginContext.irBuiltIns.arrayClass.typeWith(anyNullableType)

        val varargExpr = IrVarargImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = arrayAnyNType,
            varargElementType = anyNullableType,
            elements = regularArgs.map { param ->
                IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, param.type, param.symbol)
            },
        )

        val argsListCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.listClass.typeWith(anyNullableType),
            symbol = listOfFn,
            typeArgumentsCount = 1,
        ).apply {
            typeArguments[0] = anyNullableType
            arguments[0] = varargExpr
        }

        val memoKeyCtorCall = IrConstructorCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = keyClass.typeWith(),
            symbol = keyCtor,
            typeArgumentsCount = 0,
            constructorTypeArgumentsCount = 0,
        ).apply {
            arguments[0] = IrConstImpl.string(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                pluginContext.irBuiltIns.stringType,
                declaration.fqNameWhenAvailable?.asString() ?: declaration.name.asString(),
            )
            arguments[1] = argsListCall
        }

        val memoKeyVar = IrVariableImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            origin = IrDeclarationOrigin.DEFINED,
            symbol = IrVariableSymbolImpl(),
            name = Name.identifier("_cascadeMemoKey"),
            type = keyClass.typeWith(),
            isVar = false,
            isConst = false,
            isLateinit = false,
        ).apply {
            parent = declaration
            initializer = memoKeyCtorCall
        }

        val slotType = slotClass.typeWith()
        val acquireCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = slotType,
            symbol = acquireFn,
            typeArgumentsCount = 0,
        ).apply {
            dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[1] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, memoKeyVar.type, memoKeyVar.symbol)
        }

        val slotVar = IrVariableImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            origin = IrDeclarationOrigin.DEFINED,
            symbol = IrVariableSymbolImpl(),
            name = Name.identifier("_cascadeMemoSlot"),
            type = slotType,
            isVar = false,
            isConst = false,
            isLateinit = false,
        ).apply {
            parent = declaration
            initializer = acquireCall
        }

        // if (!_cascadeMemoSlot.isOwner) return _cascadeMemoSlot.awaitValue() as R
        val isOwnerCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.booleanType,
            symbol = isOwnerGetter,
            typeArgumentsCount = 0,
        ).apply {
            dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, slotVar.type, slotVar.symbol)
        }

        val notOwner = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.booleanType,
            symbol = pluginContext.irBuiltIns.booleanNotSymbol,
            typeArgumentsCount = 0,
        ).apply {
            dispatchReceiver = isOwnerCall
        }

        val awaitCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = anyNullableType,
            symbol = awaitValueFn,
            typeArgumentsCount = 0,
        ).apply {
            dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, slotVar.type, slotVar.symbol)
        }

        val waitReturn = IrWhenImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.unitType,
            origin = null,
            branches = listOf(
                IrBranchImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    condition = notOwner,
                    result = IrReturnImpl(
                        startOffset = UNDEFINED_OFFSET,
                        endOffset = UNDEFINED_OFFSET,
                        type = pluginContext.irBuiltIns.nothingType,
                        returnTargetSymbol = declaration.symbol,
                        value = IrTypeOperatorCallImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            declaration.returnType,
                            IrTypeOperator.CAST,
                            declaration.returnType,
                            awaitCall,
                        ),
                    ),
                ),
            ),
        )

        // Rewrite every `return expr` targeting `declaration` to `return context.completeMemoSlot(_cascadeMemoSlot, expr)`
        body.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitReturn(expression: IrReturn): IrExpression {
                    val transformed = super.visitReturn(expression) as IrReturn
                    if (transformed.returnTargetSymbol == declaration.symbol) {
                        val completeCall = IrCallImpl(
                            startOffset = transformed.startOffset,
                            endOffset = transformed.endOffset,
                            type = declaration.returnType,
                            symbol = completeFn,
                            typeArgumentsCount = 1,
                        ).apply {
                            typeArguments[0] = declaration.returnType
                            dispatchReceiver = IrGetValueImpl(
                                UNDEFINED_OFFSET,
                                UNDEFINED_OFFSET,
                                contextParam.type,
                                contextParam.symbol,
                            )
                            arguments[1] = IrGetValueImpl(
                                UNDEFINED_OFFSET,
                                UNDEFINED_OFFSET,
                                slotVar.type,
                                slotVar.symbol,
                            )
                            arguments[2] = transformed.value
                        }
                        return IrReturnImpl(
                            startOffset = transformed.startOffset,
                            endOffset = transformed.endOffset,
                            type = transformed.type,
                            returnTargetSymbol = transformed.returnTargetSymbol,
                            value = completeCall,
                        )
                    }
                    return transformed
                }
            },
            null,
        )

        // Wrap owner body in `try { ... } catch (t: Throwable) { $context.failMemoSlot(_cascadeMemoSlot, t); throw t }`
        val existingStmts = body.statements.toList()
        val tryBlock = IrBlockImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.unitType,
            origin = null,
            statements = existingStmts,
        )
        val catchParam = IrVariableImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            origin = IrDeclarationOrigin.CATCH_PARAMETER,
            symbol = IrVariableSymbolImpl(),
            name = Name.identifier("_cascadeMemoErr"),
            type = pluginContext.irBuiltIns.throwableType,
            isVar = false,
            isConst = false,
            isLateinit = false,
        ).apply {
            parent = declaration
        }
        val failCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.unitType,
            symbol = failFn,
            typeArgumentsCount = 0,
        ).apply {
            dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[1] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, slotVar.type, slotVar.symbol)
            arguments[2] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, catchParam.type, catchParam.symbol)
        }
        val rethrowExpr = IrThrowImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.nothingType,
            value = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, catchParam.type, catchParam.symbol),
        )
        val catchBlock = IrBlockImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.nothingType,
            origin = null,
            statements = listOf(failCall, rethrowExpr),
        )
        val tryCatch = IrTryImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.unitType,
            tryResult = tryBlock,
            catches = listOf(IrCatchImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, catchParam, catchBlock)),
            finallyExpression = null,
        )

        body.statements.clear()
        body.statements.addAll(listOf(memoKeyVar, slotVar, waitReturn, tryCatch))
        return super.visitSimpleFunction(declaration)
    }
}
