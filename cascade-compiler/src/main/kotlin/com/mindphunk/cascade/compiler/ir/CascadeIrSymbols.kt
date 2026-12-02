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
import org.jetbrains.kotlin.ir.declarations.IrAnonymousInitializer
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrTypeParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrStarProjection
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeIrSymbols(
    val pluginContext: IrPluginContext,
) {
    val runtimePkg = FqName("com.mindphunk.cascade.runtime")
    val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    val memoizeFqName = FqName("com.mindphunk.cascade.runtime.Memoize")
    val graphContextClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.GraphContext"))
    val lazyValueClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.LazyValue"))
    val streamTicketClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.StreamTicket"))
    val cascadeExecutionExceptionClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.CascadeExecutionException"))
    val pairClassId = ClassId.topLevel(FqName("kotlin.Pair"))
    val tripleClassId = ClassId.topLevel(FqName("kotlin.Triple"))
    val kotlinToFqName = FqName("kotlin.to")

    val cascadeLeafFqName = FqName("com.mindphunk.cascade.runtime.cascadeLeaf")
    val cascadeMapFqName = FqName("com.mindphunk.cascade.runtime.cascadeMap")
    val tapWithLazyFqName = FqName("com.mindphunk.cascade.runtime.tapWithLazy")
    val batchLoaderLoadFqName = FqName("com.mindphunk.cascade.runtime.BatchLoader.load")
    val batchLoaderLoadAllFqName = FqName("com.mindphunk.cascade.runtime.BatchLoader.loadAll")
    val cascadeBatchFqName = FqName("com.mindphunk.cascade.runtime.cascadeBatch")
    val cascadeBatchAllFqName = FqName("com.mindphunk.cascade.runtime.cascadeBatchAll")
    val collectToListFqName = FqName("com.mindphunk.cascade.runtime.collectToList")
    val randomAccessStreamFqName = FqName("com.mindphunk.cascade.runtime.randomAccessStream")
    val cascadeGraphFqName = FqName("com.mindphunk.cascade.runtime.cascade")
    val cascadeGraphProfiledFqName = FqName("com.mindphunk.cascade.runtime.cascadeProfiled")

    private val builtinsFinder by lazy { pluginContext.finderForBuiltins() }

    val graphContextClassSymbol by lazy { builtinsFinder.findClass(graphContextClassId) }
    val lazyValueClassSymbol by lazy { builtinsFinder.findClass(lazyValueClassId) }
    val streamTicketClassSymbol by lazy { builtinsFinder.findClass(streamTicketClassId) }
    val cascadeExecutionExceptionClassSymbol by lazy { builtinsFinder.findClass(cascadeExecutionExceptionClassId) }
    val pairClassSymbol by lazy { builtinsFinder.findClass(pairClassId) }

    val cascadeMapInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("cascadeMapInternal"))).firstOrNull()
    }
    val tapWithLazyInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("tapWithLazyInternal"))).firstOrNull()
    }
    val batchLoaderLoadInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("batchLoaderLoadInternal"))).firstOrNull()
    }
    val batchLoaderLoadAllInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("batchLoaderLoadAllInternal"))).firstOrNull()
    }
    val cascadeBatchInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("cascadeBatchInternal"))).firstOrNull()
    }
    val cascadeBatchAllInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("cascadeBatchAllInternal"))).firstOrNull()
    }
    val collectToListInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("collectToListInternal"))).firstOrNull()
    }
    val randomAccessStreamInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("randomAccessStreamInternal"))).firstOrNull()
    }
    val memoizeLazyValueSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("memoizeLazyValue"))).firstOrNull()
    }
    val pureLazyValueSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("pureLazyValue"))).firstOrNull()
    }
    val lazyProductSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("lazyProduct"))).firstOrNull()
    }
    val projectLazyFieldSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("projectLazyField"))).firstOrNull()
    }
    val cascadeGraphInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("cascadeGraphInternal"))).firstOrNull()
    }
    val cascadeGraphProfiledInternalSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(runtimePkg, Name.identifier("cascadeGraphProfiledInternal"))).firstOrNull()
    }
    val graphNodeSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("node"))).firstOrNull()
    }
    val throwableCauseGetterSymbol by lazy {
        builtinsFinder.findProperties(CallableId(ClassId.topLevel(FqName("kotlin.Throwable")), Name.identifier("cause")))
            .firstOrNull()?.owner?.getter?.symbol
    }
    val lazyAwaitSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(lazyValueClassId, Name.identifier("await"))).firstOrNull()
    }
    val arrayGetSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(ClassId.topLevel(FqName("kotlin.Array")), Name.identifier("get")))
            .firstOrNull { it.owner.parameters.size == 2 }
    }
    val arrayOfSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(FqName("kotlin"), Name.identifier("arrayOf")))
            .firstOrNull { it.owner.parameters.size == 1 && it.owner.parameters[0].varargElementType != null }
    }
    val emptyListSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(FqName("kotlin.collections"), Name.identifier("emptyList")))
            .firstOrNull { it.owner.parameters.isEmpty() }
    }
    val listOfVarargSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(FqName("kotlin.collections"), Name.identifier("listOf")))
            .firstOrNull { fn ->
                fn.owner.parameters.size == 1 && fn.owner.parameters[0].varargElementType != null
            }
    }

    var projVarSeq: Int = 0

    data class PureFnInfo(
        val originalReturnType: IrType,
        val originalParamTypes: Map<Int, IrType>, // parameter index -> unwrapped T
    )

    val pureFns = mutableMapOf<IrSimpleFunctionSymbol, PureFnInfo>()
    val loweredPureFns = mutableSetOf<IrSimpleFunctionSymbol>()

    fun hasTransitiveCascadeAnnotation(
        fn: IrSimpleFunction,
        visited: MutableSet<IrSimpleFunctionSymbol> = mutableSetOf(),
    ): Boolean {
        if (!visited.add(fn.symbol)) return false
        if (fn.hasAnnotation(cascadeFqName)) return true
        return fn.overriddenSymbols.any { hasTransitiveCascadeAnnotation(it.owner, visited) }
    }

    fun isImplicitCascadeLeafBody(declaration: IrSimpleFunction): Boolean {
        val body = declaration.body as? org.jetbrains.kotlin.ir.expressions.IrBlockBody ?: return false
        if (body.statements.size != 1) return false
        val ret = body.statements.single() as? IrReturn ?: return false
        val call = ret.value as? IrCall ?: return false
        return call.symbol.owner.fqNameWhenAvailable == cascadeLeafFqName
    }

    fun isRuntimeCascadeBuiltinCall(call: IrCall): Boolean {
        val fq = call.symbol.owner.fqNameWhenAvailable ?: return false
        return fq == cascadeLeafFqName ||
            fq == cascadeMapFqName ||
            fq == tapWithLazyFqName ||
            fq == batchLoaderLoadFqName ||
            fq == batchLoaderLoadAllFqName ||
            fq == cascadeBatchFqName ||
            fq == cascadeBatchAllFqName ||
            fq == collectToListFqName ||
            fq == randomAccessStreamFqName
    }

    fun isLazyValueType(type: IrType): Boolean = type.classFqName == lazyValueClassId.asSingleFqName()

    fun unwrapLazyType(type: IrType): IrType = if (isLazyValueType(type)) {
        (type as? IrSimpleType)?.arguments?.firstOrNull()?.typeOrNull ?: pluginContext.irBuiltIns.anyNType
    } else {
        type
    }

    /**
     * Returns true for `Pair`, `Triple`, and pure `data class`es without `init { ... }` blocks
     * (classes with `IrAnonymousInitializer` must run their constructor so validation isn't bypassed).
     */
    fun isLazyStructClass(cls: IrClass): Boolean {
        val fq = cls.fqNameWhenAvailable
        if (fq == pairClassId.asSingleFqName() || fq == tripleClassId.asSingleFqName()) return true
        if (!cls.isData || cls.primaryConstructor == null) return false
        if (cls.declarations.any { it is IrAnonymousInitializer }) return false
        return true
    }

    fun defaultLocationForFunction(fn: IrFunction): String {
        val fnName = fn.name.asString()
        val parentClass = fn.parent as? IrClass
        val className = parentClass?.name?.asString()?.takeIf { !it.startsWith("<") }
        return if (className != null) "$className.$fnName" else fnName
    }

    fun formatIrType(type: IrType): String {
        val simple = type as? IrSimpleType ?: return type.classFqName?.asString() ?: "Unknown"
        val baseName = when (val owner = simple.classifier.owner) {
            is IrClass -> owner.fqNameWhenAvailable?.asString() ?: owner.name.asString()
            is IrTypeParameter -> "TP:${owner.name.asString()}"
            else -> simple.classFqName?.asString() ?: "Unknown"
        }
        val argsStr = if (simple.arguments.isEmpty()) {
            ""
        } else {
            simple.arguments.joinToString(prefix = "<", postfix = ">", separator = ",") { arg ->
                when (arg) {
                    is IrStarProjection -> "*"

                    is IrTypeProjection -> {
                        val variance = arg.variance.label.takeIf { it.isNotEmpty() }?.let { "$it " } ?: ""
                        "$variance${formatIrType(arg.type)}"
                    }
                }
            }
        }
        val nullable = if (simple.isMarkedNullable()) "?" else ""
        return "$baseName$argsStr$nullable"
    }
}
