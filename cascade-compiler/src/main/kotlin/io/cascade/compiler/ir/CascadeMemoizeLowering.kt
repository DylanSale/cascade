package io.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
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
 * Lowers `@Cascade @Memoize` functions so identical input argument permutations within
 * the same [io.cascade.runtime.GraphContext] share a cached result.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class CascadeMemoizeLowering(
    private val pluginContext: IrPluginContext
) : IrElementTransformerVoid() {

    private val cascadeFqName = FqName("io.cascade.runtime.Cascade")
    private val memoizeFqName = FqName("io.cascade.runtime.Memoize")
    private val graphContextClassId = ClassId.topLevel(FqName("io.cascade.runtime.GraphContext"))
    private val memoizeKeyClassId = ClassId.topLevel(FqName("io.cascade.runtime.MemoizeKey"))

    private val builtinsFinder by lazy { pluginContext.finderForBuiltins() }

    private val lookupMemoizedSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("lookupMemoized"))).firstOrNull()
    }

    private val storeMemoizedSymbol by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("storeMemoized"))).firstOrNull()
    }

    private val memoizeKeyClassSymbol by lazy {
        builtinsFinder.findClass(memoizeKeyClassId)
    }

    private val listOfSymbol by lazy {
        builtinsFinder.findFunctions(
            CallableId(FqName("kotlin.collections"), Name.identifier("listOf"))
        ).firstOrNull { fn ->
            fn.owner.parameters.size == 1 && fn.owner.parameters[0].varargElementType != null
        }
    }

    override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
        if (!declaration.hasAnnotation(cascadeFqName) || !declaration.hasAnnotation(memoizeFqName)) {
            return super.visitSimpleFunction(declaration)
        }

        val body = declaration.body as? IrBlockBody ?: return super.visitSimpleFunction(declaration)
        val contextParam = declaration.parameters.firstOrNull {
            it.type.classFqName == graphContextClassId.asSingleFqName()
        } ?: return super.visitSimpleFunction(declaration)

        val lookupFn = lookupMemoizedSymbol ?: return super.visitSimpleFunction(declaration)
        val storeFn = storeMemoizedSymbol ?: return super.visitSimpleFunction(declaration)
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
            }
        )

        val argsListCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.listClass.typeWith(anyNullableType),
            symbol = listOfFn,
            typeArgumentsCount = 1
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
            constructorTypeArgumentsCount = 0
        ).apply {
            arguments[0] = IrConstImpl.string(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                pluginContext.irBuiltIns.stringType,
                declaration.fqNameWhenAvailable?.asString() ?: declaration.name.asString()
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
            isLateinit = false
        ).apply {
            parent = declaration
            initializer = memoKeyCtorCall
        }

        // val _cached = context.lookupMemoized<R>(_cascadeMemoKey)
        // if (_cached != null) return _cached
        val lookupCall = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = anyNullableType,
            symbol = lookupFn,
            typeArgumentsCount = 0
        ).apply {
            dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, contextParam.type, contextParam.symbol)
            arguments[1] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, memoKeyVar.type, memoKeyVar.symbol)
        }

        val cachedVar = IrVariableImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            origin = IrDeclarationOrigin.DEFINED,
            symbol = IrVariableSymbolImpl(),
            name = Name.identifier("_cascadeCached"),
            type = anyNullableType,
            isVar = false,
            isConst = false,
            isLateinit = false
        ).apply {
            parent = declaration
            initializer = lookupCall
        }

        val isNotNull = IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.booleanType,
            symbol = pluginContext.irBuiltIns.booleanNotSymbol,
            typeArgumentsCount = 0
        ).apply {
            dispatchReceiver = IrCallImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                pluginContext.irBuiltIns.booleanType,
                pluginContext.irBuiltIns.eqeqSymbol,
                typeArgumentsCount = 0
            ).apply {
                arguments[0] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, cachedVar.type, cachedVar.symbol)
                arguments[1] = IrConstImpl.constNull(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.nothingNType)
            }
        }

        val earlyReturn = org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.unitType,
            origin = null,
            branches = listOf(
                org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    condition = isNotNull,
                    result = IrReturnImpl(
                        startOffset = UNDEFINED_OFFSET,
                        endOffset = UNDEFINED_OFFSET,
                        type = pluginContext.irBuiltIns.nothingType,
                        returnTargetSymbol = declaration.symbol,
                        value = org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            declaration.returnType,
                            org.jetbrains.kotlin.ir.expressions.IrTypeOperator.CAST,
                            declaration.returnType,
                            IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, cachedVar.type, cachedVar.symbol)
                        )
                    )
                )
            )
        )

        // Rewrite every `return expr` targeting `declaration` to `return context.storeMemoized(_cascadeMemoKey, expr)`
        body.transformChildren(object : IrElementTransformerVoid() {
            override fun visitReturn(expression: IrReturn): IrExpression {
                val transformed = super.visitReturn(expression) as IrReturn
                if (transformed.returnTargetSymbol == declaration.symbol) {
                    val storeCall = IrCallImpl(
                        startOffset = transformed.startOffset,
                        endOffset = transformed.endOffset,
                        type = declaration.returnType,
                        symbol = storeFn,
                        typeArgumentsCount = 1
                    ).apply {
                        typeArguments[0] = declaration.returnType
                        dispatchReceiver = IrGetValueImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            contextParam.type,
                            contextParam.symbol
                        )
                        arguments[1] = IrGetValueImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            memoKeyVar.type,
                            memoKeyVar.symbol
                        )
                        arguments[2] = transformed.value
                    }
                    return IrReturnImpl(
                        startOffset = transformed.startOffset,
                        endOffset = transformed.endOffset,
                        type = transformed.type,
                        returnTargetSymbol = transformed.returnTargetSymbol,
                        value = storeCall
                    )
                }
                return transformed
            }
        }, null)

        body.statements.addAll(0, listOf(memoKeyVar, cachedVar, earlyReturn))
        return super.visitSimpleFunction(declaration)
    }
}
