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
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.getAnnotation
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

/**
 * Lowers `@Cascade @BatchGroup(groupName, windowMs)` functions of shape
 * `suspend fun fetch(ids: List<K>): Map<K, V>` so concurrent calls across parallel DAG branches
 * coalesce into a single batched invocation through `$context.batchQueue(groupName, windowMs, ...)`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeBatchGroupLowering(
    private val pluginContext: IrPluginContext,
) : IrElementTransformerVoid() {

    private val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val batchGroupFqName = FqName("com.mindphunk.cascade.runtime.BatchGroup")
    private val graphContextClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.GraphContext"))
    private val batchSchedulerClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.BatchGroupScheduler"))

    private val builtinsFinder by lazy { pluginContext.finderForBuiltins() }

    private val batchQueueSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("batchQueue"))).firstOrNull()
    }

    private val batchSchedulerClassSymbol by lazy {
        builtinsFinder.findClass(batchSchedulerClassId)
    }

    private val requestAllSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(batchSchedulerClassId, Name.identifier("requestAll"))).firstOrNull()
    }

    override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
        if (!declaration.hasAnnotation(cascadeFqName) || !declaration.hasAnnotation(batchGroupFqName)) {
            return super.visitSimpleFunction(declaration)
        }

        val body = declaration.body as? IrBlockBody ?: return super.visitSimpleFunction(declaration)
        val contextParam = declaration.parameters.firstOrNull {
            it.type.classFqName == graphContextClassId.asSingleFqName()
        } ?: return super.visitSimpleFunction(declaration)

        val idsParam = declaration.parameters.firstOrNull {
            it.kind == IrParameterKind.Regular &&
                it !== contextParam &&
                it.name.asString() != CascadeSignatureLowering.CONTEXT_PARAM_NAME &&
                it.name.asString() != CascadeSignatureLowering.KEY_PARAM_NAME
        } ?: return super.visitSimpleFunction(declaration)

        val batchQueueFn = batchQueueSymbol ?: return super.visitSimpleFunction(declaration)
        val schedulerClass = batchSchedulerClassSymbol ?: return super.visitSimpleFunction(declaration)
        val requestAllFn = requestAllSymbol ?: return super.visitSimpleFunction(declaration)

        val annotation = declaration.getAnnotation(batchGroupFqName) ?: return super.visitSimpleFunction(declaration)
        val groupName = ((annotation.arguments.getOrNull(0) as? IrConst)?.value as? String)
            ?.takeIf { it.isNotBlank() }
            ?: declaration.fqNameWhenAvailable?.asString()
            ?: declaration.name.asString()
        val windowMs = (annotation.arguments.getOrNull(1) as? IrConst)?.value as? Long ?: 2L

        val keyType = (idsParam.type as? IrSimpleType)
            ?.arguments?.firstOrNull()?.typeOrNull
            ?: pluginContext.irBuiltIns.anyNType
        val valueType = (declaration.returnType as? IrSimpleType)
            ?.arguments?.getOrNull(1)?.typeOrNull
            ?: pluginContext.irBuiltIns.anyNType

        // Build local suspend lambda: `suspend (keys: List<K>) -> Map<K, V>` holding the original body
        val lambdaFn = pluginContext.irFactory.buildFun {
            startOffset = UNDEFINED_OFFSET
            endOffset = UNDEFINED_OFFSET
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            modality = Modality.FINAL
            returnType = declaration.returnType
            isSuspend = true
        }.apply {
            parent = declaration
        }

        val lambdaKeysParam = lambdaFn.addValueParameter {
            name = Name.identifier("keys")
            type = idsParam.type
            origin = IrDeclarationOrigin.DEFINED
            kind = IrParameterKind.Regular
        }

        val originalStatements = body.statements.toList()
        val lambdaBody = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.addAll(originalStatements)
        }

        // Remap `idsParam` -> `lambdaKeysParam`, retarget `return` -> `lambdaFn`, and reparent local declarations
        lambdaBody.statements.forEach { stmt ->
            if (stmt is IrDeclaration) {
                stmt.parent = lambdaFn
            }
        }
        lambdaBody.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    if (expression.symbol == idsParam.symbol) {
                        return IrGetValueImpl(
                            expression.startOffset,
                            expression.endOffset,
                            lambdaKeysParam.type,
                            lambdaKeysParam.symbol,
                            expression.origin,
                        )
                    }
                    return super.visitGetValue(expression)
                }

                override fun visitReturn(expression: IrReturn): IrExpression {
                    val visited = super.visitReturn(expression) as IrReturn
                    if (visited.returnTargetSymbol == declaration.symbol) {
                        return IrReturnImpl(
                            visited.startOffset,
                            visited.endOffset,
                            visited.type,
                            lambdaFn.symbol,
                            visited.value,
                        )
                    }
                    return visited
                }
            },
            null,
        )
        lambdaFn.body = lambdaBody

        val suspendFnType = pluginContext.irBuiltIns.suspendFunctionN(1).typeWith(
            idsParam.type,
            declaration.returnType,
        )
        val lambdaExpr = IrFunctionExpressionImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = suspendFnType,
            function = lambdaFn,
            origin = IrStatementOrigin.LAMBDA,
        )

        val schedulerType = schedulerClass.typeWith(keyType, valueType)
        val batchQueueCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = schedulerType,
            symbol = batchQueueFn,
            typeArgumentsCount = 2,
        ).apply {
            typeArguments[0] = keyType
            typeArguments[1] = valueType
            dispatchReceiver = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                contextParam.type,
                contextParam.symbol,
            )
            arguments[1] = IrConstImpl.string(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                pluginContext.irBuiltIns.stringType,
                groupName,
            )
            arguments[2] = IrConstImpl.long(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                pluginContext.irBuiltIns.longType,
                windowMs,
            )
            arguments[3] = lambdaExpr
        }

        val requestAllCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = declaration.returnType,
            symbol = requestAllFn,
            typeArgumentsCount = 0,
        ).apply {
            dispatchReceiver = batchQueueCall
            arguments[1] = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                idsParam.type,
                idsParam.symbol,
            )
        }

        body.statements.clear()
        body.statements.add(
            IrReturnImpl(
                startOffset = UNDEFINED_OFFSET,
                endOffset = UNDEFINED_OFFSET,
                type = pluginContext.irBuiltIns.nothingType,
                returnTargetSymbol = declaration.symbol,
                value = requestAllCall,
            ),
        )

        return super.visitSimpleFunction(declaration)
    }
}
