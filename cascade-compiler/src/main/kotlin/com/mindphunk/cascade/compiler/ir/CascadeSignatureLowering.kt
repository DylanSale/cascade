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
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Injects intrinsic synthetic parameters (`$context: GraphContext`, `$key: Int`) into every
 * `@Cascade` function and threads them automatically at all call sites (both from other
 * `@Cascade` functions and from `cascade { ... }` root blocks).
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeSignatureLowering(
    private val pluginContext: IrPluginContext,
) {
    private val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val graphContextClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.GraphContext"))
    private val graphContextFqName = graphContextClassId.asSingleFqName()

    private val builtinsFinder by lazy { pluginContext.finderForBuiltins() }

    private val graphContextType by lazy {
        builtinsFinder.findClass(graphContextClassId)?.typeWith()
    }

    private val currentGraphContextSymbol by lazy {
        builtinsFinder.findFunctions(
            CallableId(FqName("com.mindphunk.cascade.runtime"), Name.identifier("currentGraphContext")),
        ).firstOrNull()
    }

    fun lower(moduleFragment: IrModuleFragment) {
        val ctxType = graphContextType ?: return
        val transformed = mutableMapOf<IrSimpleFunctionSymbol, Int>()

        // Pass 1: Append synthetic `$context: GraphContext` and `$key: Int` to @Cascade functions
        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
                    val isCascadeFn = declaration.hasAnnotation(cascadeFqName) ||
                        declaration.overriddenSymbols.any { it.owner.hasAnnotation(cascadeFqName) }
                    if (isCascadeFn &&
                        declaration.isSuspend &&
                        declaration.parameters.none { it.name.asString() == CONTEXT_PARAM_NAME }
                    ) {
                        val originalParamCount = declaration.parameters.size
                        declaration.addValueParameter {
                            name = Name.identifier(CONTEXT_PARAM_NAME)
                            type = ctxType
                            origin = IrDeclarationOrigin.DEFINED
                            kind = IrParameterKind.Regular
                        }
                        declaration.addValueParameter {
                            name = Name.identifier(KEY_PARAM_NAME)
                            type = pluginContext.irBuiltIns.intType
                            origin = IrDeclarationOrigin.DEFINED
                            kind = IrParameterKind.Regular
                        }
                        transformed[declaration.symbol] = originalParamCount
                    }
                    return super.visitSimpleFunction(declaration)
                }
            },
            null,
        )

        // Pass 2: Thread `$context` and `$key` at every call site to a transformed @Cascade function
        val contextStack = ArrayDeque<IrValueParameter>()

        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitFunction(declaration: IrFunction): IrStatement {
                    val ctxParam = declaration.parameters.firstOrNull {
                        it.type.classFqName == graphContextFqName
                    }
                    if (ctxParam != null) {
                        contextStack.addLast(ctxParam)
                    }
                    return try {
                        super.visitFunction(declaration)
                    } finally {
                        if (ctxParam != null) {
                            contextStack.removeLast()
                        }
                    }
                }

                override fun visitCall(expression: IrCall): IrExpression {
                    val visited = super.visitCall(expression) as IrCall
                    val owner = visited.symbol.owner
                    val originalParamCount = transformed[visited.symbol] ?: run {
                        // Cross-module @Cascade function: Kotlin @Metadata serializes FIR params (before IR lowering),
                        // so external @Cascade stubs from other modules/JARs don't yet list ($context, $key) in IR.
                        // Mirror Compose's external-symbol transformer: patch the external stub once so call sites match
                        // the compiled JVM bytecode signature of Module A (excluding built-in com.mindphunk.cascade.runtime DSL fns).
                        val isRuntimeBuiltin = owner.fqNameWhenAvailable?.asString()?.startsWith("com.mindphunk.cascade.runtime.") == true
                        val isExternalCascade = !isRuntimeBuiltin && owner.isSuspend && (
                            owner.hasAnnotation(cascadeFqName) ||
                                owner.overriddenSymbols.any { it.owner.hasAnnotation(cascadeFqName) }
                            )
                        if (isExternalCascade && owner.parameters.none { it.name.asString() == CONTEXT_PARAM_NAME }) {
                            val origCount = owner.parameters.size
                            owner.addValueParameter {
                                name = Name.identifier(CONTEXT_PARAM_NAME)
                                type = ctxType
                                origin = IrDeclarationOrigin.DEFINED
                                kind = IrParameterKind.Regular
                            }
                            owner.addValueParameter {
                                name = Name.identifier(KEY_PARAM_NAME)
                                type = pluginContext.irBuiltIns.intType
                                origin = IrDeclarationOrigin.DEFINED
                                kind = IrParameterKind.Regular
                            }
                            transformed[visited.symbol] = origCount
                            origCount
                        } else {
                            return visited
                        }
                    }
                    val currentContext = contextStack.lastOrNull()
                    val contextExpr: IrExpression = if (currentContext != null) {
                        IrGetValueImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            currentContext.type,
                            currentContext.symbol,
                        )
                    } else {
                        val getterSym = currentGraphContextSymbol ?: return visited
                        IrCallImpl(
                            startOffset = UNDEFINED_OFFSET,
                            endOffset = UNDEFINED_OFFSET,
                            type = ctxType,
                            symbol = getterSym,
                            typeArgumentsCount = 0,
                        )
                    }

                    val callSiteKey = (visited.startOffset * 31) xor visited.symbol.owner.name.asString().hashCode()

                    val rewritten = IrCallImpl(
                        startOffset = visited.startOffset,
                        endOffset = visited.endOffset,
                        type = visited.type,
                        symbol = visited.symbol,
                        typeArgumentsCount = visited.typeArguments.size,
                        origin = visited.origin,
                        superQualifierSymbol = visited.superQualifierSymbol,
                    )

                    for (i in visited.typeArguments.indices) {
                        rewritten.typeArguments[i] = visited.typeArguments[i]
                    }
                    for (i in 0 until originalParamCount) {
                        rewritten.arguments[i] = visited.arguments[i]
                    }
                    rewritten.arguments[originalParamCount] = contextExpr
                    rewritten.arguments[originalParamCount + 1] = IrConstImpl.int(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        pluginContext.irBuiltIns.intType,
                        callSiteKey,
                    )
                    return rewritten
                }
            },
            null,
        )
    }

    companion object {
        const val CONTEXT_PARAM_NAME = "\$context"
        const val KEY_PARAM_NAME = "\$key"
    }
}
