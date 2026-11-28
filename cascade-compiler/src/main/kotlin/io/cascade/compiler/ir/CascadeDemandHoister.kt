package io.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrElseBranch
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrElseBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTryImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Classification of .await() / .collect() demand calls for 3-tier hoisting.
 */
enum class DemandTier {
    /** Top-level unconditional .await() or .collect() -> hoist to Phase 1 Demand Header. */
    TIER_1_UNCONDITIONAL,

    /** Enclosing IrWhen references only immutable params/vals initialized before first suspension -> clone condition to Line 0. */
    TIER_2_LOOP_INVARIANT,

    /** Enclosing IrWhen references mutable var or post-suspension val -> reserve ValueGate at Line 0 + monotonic latch + else/finally release. */
    TIER_3_DATA_DEPENDENT;

    companion object {
        fun fromConditionFlags(
            hasEnclosingWhen: Boolean,
            referencesMutableOrPostSuspend: Boolean
        ): DemandTier = when {
            !hasEnclosingWhen -> TIER_1_UNCONDITIONAL
            !referencesMutableOrPostSuspend -> TIER_2_LOOP_INVARIANT
            else -> TIER_3_DATA_DEPENDENT
        }
    }
}

private data class DiscoveredDemand(
    val receiverSymbol: IrValueSymbol,
    val tier: DemandTier,
    val awaitCall: IrCall,
    val enclosingWhen: IrWhen? = null,
    val guardCondition: IrExpression? = null
)

private data class DiscoveredStreamCollect(
    val receiverSymbol: IrValueSymbol,
    val collectCall: IrCall,
    val elementType: IrType
)

private data class Tier3GateBinding(
    val demand: DiscoveredDemand,
    val gateVariable: IrVariable,
    val latchVars: Set<IrValueSymbol>
)

/**
 * Inspects @Cascade function bodies and performs:
 * - Stream `.collect { ... }` hoisting into Phase 1 `openCursor($context)` + `collectWith(...)`
 * - 3-tier `LazyValue.await()` demand hoisting (Tier 1 prefetch, Tier 2 loop-invariant prefetch,
 *   Tier 3 `ValueGate` reservation + monotonic latch early-prefetch + `else`/`finally` flush)
 * - Automatic `$context.sealBlueprints()` barrier at the end of Phase 1.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class CascadeDemandHoister(
    private val pluginContext: IrPluginContext
) : IrElementTransformerVoid() {

    private val cascadeFqName = FqName("io.cascade.runtime.Cascade")
    private val graphContextClassId = ClassId.topLevel(FqName("io.cascade.runtime.GraphContext"))
    private val graphContextFqName = graphContextClassId.asSingleFqName()
    private val lazyValueAwaitFqName = FqName("io.cascade.runtime.LazyValue.await")
    private val lazyValueClassId = ClassId.topLevel(FqName("io.cascade.runtime.LazyValue"))
    private val valueGateClassId = ClassId.topLevel(FqName("io.cascade.runtime.ValueGate"))
    private val warmStreamClassId = ClassId.topLevel(FqName("io.cascade.runtime.WarmStream"))
    private val streamCursorClassId = ClassId.topLevel(FqName("io.cascade.runtime.StreamCursor"))
    private val warmStreamFqNames = setOf(
        FqName("io.cascade.runtime.WarmStream"),
        FqName("io.cascade.runtime.WarmStreamBlueprint")
    )

    private val builtinsFinder by lazy { pluginContext.finderForBuiltins() }

    private val prefetchSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(lazyValueClassId, Name.identifier("prefetch"))).firstOrNull()
    }

    private val reserveGateSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(lazyValueClassId, Name.identifier("reserveGate"))).firstOrNull()
    }

    private val valueGateClassSymbol: IrClassSymbol? by lazy {
        builtinsFinder.findClass(valueGateClassId)
    }

    private val triggerEarlyPrefetchSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(valueGateClassId, Name.identifier("triggerEarlyPrefetch"))).firstOrNull()
    }

    private val openAndAwaitSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(valueGateClassId, Name.identifier("openAndAwait"))).firstOrNull()
    }

    private val releaseUnusedSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(valueGateClassId, Name.identifier("releaseUnused"))).firstOrNull()
    }

    private val openCursorSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(warmStreamClassId, Name.identifier("openCursor"))).firstOrNull()
    }

    private val streamCursorClassSymbol: IrClassSymbol? by lazy {
        builtinsFinder.findClass(streamCursorClassId)
    }

    private val collectWithSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(streamCursorClassId, Name.identifier("collectWith"))).firstOrNull()
    }

    private val sealBlueprintsSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(graphContextClassId, Name.identifier("sealBlueprints"))).firstOrNull()
    }

    override fun visitFunction(declaration: IrFunction): IrStatement {
        if (!declaration.hasAnnotation(cascadeFqName)) {
            return super.visitFunction(declaration)
        }

        val body = declaration.body as? IrBlockBody ?: return super.visitFunction(declaration)
        val contextParam = declaration.parameters.firstOrNull {
            it.type.classFqName == graphContextFqName
        } ?: return super.visitFunction(declaration)

        val prefetchFn = prefetchSymbol ?: return super.visitFunction(declaration)

        val paramSymbols = declaration.parameters.map { it.symbol }.toSet()
        val demands = mutableListOf<DiscoveredDemand>()
        val streamCollects = mutableListOf<DiscoveredStreamCollect>()

        collectDemands(body, paramSymbols, enclosingWhen = null, enclosingCondition = null, demands = demands, streamCollects = streamCollects)

        if (demands.isEmpty() && streamCollects.isEmpty()) {
            return super.visitFunction(declaration)
        }

        val hoistedStatements = mutableListOf<IrStatement>()
        val seenReceivers = mutableSetOf<IrValueSymbol>()
        val tier3Bindings = mutableListOf<Tier3GateBinding>()
        val collectToCursor = mutableMapOf<IrCall, IrVariable>()
        var gateCounter = 0
        var cursorCounter = 0

        // 1. Hoist WarmStream.collect { ... } into Phase 1 `val _cascadeCursor_N = stream.openCursor($context)`
        val openCursorFn = openCursorSymbol
        val cursorClass = streamCursorClassSymbol
        if (openCursorFn != null && cursorClass != null) {
            for (sc in streamCollects) {
                val cursorType = cursorClass.typeWith(sc.elementType)
                val openCall = IrCallImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    type = cursorType,
                    symbol = openCursorFn,
                    typeArgumentsCount = 0
                ).apply {
                    dispatchReceiver = IrGetValueImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        sc.receiverSymbol.owner.type,
                        sc.receiverSymbol
                    )
                    arguments[1] = IrGetValueImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        contextParam.type,
                        contextParam.symbol
                    )
                }
                val cursorVar = IrVariableImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    origin = IrDeclarationOrigin.DEFINED,
                    symbol = IrVariableSymbolImpl(),
                    name = Name.identifier("_cascadeCursor_${cursorCounter++}"),
                    type = cursorType,
                    isVar = false,
                    isConst = false,
                    isLateinit = false
                ).apply {
                    parent = declaration
                    initializer = openCall
                }
                hoistedStatements.add(cursorVar)
                collectToCursor[sc.collectCall] = cursorVar
            }
        }

        // 2. Hoist Tier 1 / Tier 2 / Tier 3 LazyValue.await() demands
        for (demand in demands) {
            if (!seenReceivers.add(demand.receiverSymbol)) continue
            when (demand.tier) {
                DemandTier.TIER_1_UNCONDITIONAL -> {
                    hoistedStatements.add(buildPrefetchCall(prefetchFn, demand.receiverSymbol, contextParam))
                }
                DemandTier.TIER_2_LOOP_INVARIANT -> {
                    val cond = demand.guardCondition?.deepCopyWithSymbols(declaration) ?: continue
                    val prefetchCall = buildPrefetchCall(prefetchFn, demand.receiverSymbol, contextParam)
                    hoistedStatements.add(
                        IrWhenImpl(
                            startOffset = UNDEFINED_OFFSET,
                            endOffset = UNDEFINED_OFFSET,
                            type = pluginContext.irBuiltIns.unitType,
                            origin = null,
                            branches = listOf(
                                IrBranchImpl(
                                    startOffset = UNDEFINED_OFFSET,
                                    endOffset = UNDEFINED_OFFSET,
                                    condition = cond,
                                    result = prefetchCall
                                )
                            )
                        )
                    )
                }
                DemandTier.TIER_3_DATA_DEPENDENT -> {
                    val reserveGateFn = reserveGateSymbol ?: continue
                    val gateClass = valueGateClassSymbol ?: continue
                    val gateType = gateClass.typeWith(demand.awaitCall.type)
                    val reserveCall = buildReserveGateCall(reserveGateFn, gateType, demand.receiverSymbol, contextParam)
                    val gateVar = IrVariableImpl(
                        startOffset = UNDEFINED_OFFSET,
                        endOffset = UNDEFINED_OFFSET,
                        origin = IrDeclarationOrigin.DEFINED,
                        symbol = IrVariableSymbolImpl(),
                        name = Name.identifier("_cascadeGate_${gateCounter++}"),
                        type = gateType,
                        isVar = false,
                        isConst = false,
                        isLateinit = false
                    ).apply {
                        parent = declaration
                        initializer = reserveCall
                    }
                    hoistedStatements.add(gateVar)

                    val latchVars = demand.guardCondition
                        ?.let { findMonotonicTrueLatchVars(it, body) }
                        ?: emptySet()
                    tier3Bindings.add(Tier3GateBinding(demand, gateVar, latchVars))
                }
            }
        }

        // 3. Automatic Phase 1 -> Phase 2 barrier: `$context.sealBlueprints()`
        val sealFn = sealBlueprintsSymbol
        if (hoistedStatements.isNotEmpty() && sealFn != null) {
            hoistedStatements.add(
                IrCallImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    type = pluginContext.irBuiltIns.unitType,
                    symbol = sealFn,
                    typeArgumentsCount = 0
                ).apply {
                    dispatchReceiver = IrGetValueImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        contextParam.type,
                        contextParam.symbol
                    )
                }
            )
        }

        // 4. Rewrite stream `.collect(collector)` -> `_cascadeCursor_N.collectWith(collector)`
        if (collectToCursor.isNotEmpty()) {
            applyStreamCollectRewrites(body, collectToCursor)
        }

        // 5. Rewrite Tier-3 `.await()`, monotonic latches, and `else` flush
        if (tier3Bindings.isNotEmpty()) {
            applyTier3Rewrites(body, tier3Bindings)
        }

        // 6. Emit Phase 1 header + Phase 2 body (with `finally { _gate.releaseUnused() }` when Tier 3 gates exist)
        if (hoistedStatements.isNotEmpty()) {
            val releaseFn = releaseUnusedSymbol
            if (tier3Bindings.isNotEmpty() && releaseFn != null) {
                val originalStatements = body.statements.toList()
                body.statements.clear()
                body.statements.addAll(hoistedStatements)

                val tryBlock = IrBlockImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    type = pluginContext.irBuiltIns.unitType,
                    origin = null,
                    statements = originalStatements
                )
                val finallyBlock = IrBlockImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    type = pluginContext.irBuiltIns.unitType,
                    origin = null,
                    statements = tier3Bindings.map { binding ->
                        buildGateUnitCall(releaseFn, binding.gateVariable)
                    }
                )
                body.statements.add(
                    IrTryImpl(
                        startOffset = UNDEFINED_OFFSET,
                        endOffset = UNDEFINED_OFFSET,
                        type = pluginContext.irBuiltIns.unitType,
                        tryResult = tryBlock,
                        catches = emptyList(),
                        finallyExpression = finallyBlock
                    )
                )
            } else {
                body.statements.addAll(0, hoistedStatements)
            }
        }

        return super.visitFunction(declaration)
    }

    private fun applyStreamCollectRewrites(body: IrBlockBody, collectToCursor: Map<IrCall, IrVariable>) {
        val collectWithFn = collectWithSymbol ?: return
        body.transformChildren(object : IrElementTransformerVoid() {
            override fun visitCall(expression: IrCall): IrExpression {
                val cursorVar = collectToCursor[expression]
                if (cursorVar != null && expression.arguments.size >= 2) {
                    val collectorArg = expression.arguments[1]?.transform(this, null)
                    return IrCallImpl(
                        startOffset = expression.startOffset,
                        endOffset = expression.endOffset,
                        type = pluginContext.irBuiltIns.unitType,
                        symbol = collectWithFn,
                        typeArgumentsCount = 0
                    ).apply {
                        dispatchReceiver = IrGetValueImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            cursorVar.type,
                            cursorVar.symbol
                        )
                        arguments[1] = collectorArg
                    }
                }
                return super.visitCall(expression)
            }
        }, null)
    }

    private fun applyTier3Rewrites(body: IrBlockBody, bindings: List<Tier3GateBinding>) {
        val openFn = openAndAwaitSymbol ?: return
        val releaseFn = releaseUnusedSymbol ?: return
        val earlyPrefetchFn = triggerEarlyPrefetchSymbol ?: return

        val awaitToGate = bindings.associate { it.demand.awaitCall to it.gateVariable }
        val whenToBindings = bindings
            .filter { it.demand.enclosingWhen != null }
            .groupBy { it.demand.enclosingWhen!! }
        val latchVarToGates = mutableMapOf<IrValueSymbol, MutableList<IrVariable>>()
        for (binding in bindings) {
            for (v in binding.latchVars) {
                latchVarToGates.getOrPut(v) { mutableListOf() }.add(binding.gateVariable)
            }
        }

        body.transformChildren(object : IrElementTransformerVoid() {
            override fun visitCall(expression: IrCall): IrExpression {
                val gateVar = awaitToGate[expression]
                if (gateVar != null) {
                    return IrCallImpl(
                        startOffset = expression.startOffset,
                        endOffset = expression.endOffset,
                        type = expression.type,
                        symbol = openFn,
                        typeArgumentsCount = 0
                    ).apply {
                        dispatchReceiver = IrGetValueImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            gateVar.type,
                            gateVar.symbol
                        )
                    }
                }
                return super.visitCall(expression)
            }

            override fun visitSetValue(expression: IrSetValue): IrExpression {
                val transformed = super.visitSetValue(expression)
                val gates = latchVarToGates[expression.symbol]
                if (gates != null && isConstTrue(expression.value)) {
                    val statements = mutableListOf<IrStatement>(transformed)
                    for (gateVar in gates) {
                        statements.add(buildGateUnitCall(earlyPrefetchFn, gateVar))
                    }
                    return IrBlockImpl(
                        startOffset = expression.startOffset,
                        endOffset = expression.endOffset,
                        type = pluginContext.irBuiltIns.unitType,
                        origin = null,
                        statements = statements
                    )
                }
                return transformed
            }

            override fun visitWhen(expression: IrWhen): IrExpression {
                val transformed = super.visitWhen(expression) as IrWhen
                val attached = whenToBindings[expression] ?: return transformed
                val elseBranch = transformed.branches.firstOrNull { it is IrElseBranch }
                if (elseBranch != null) {
                    val releaseCalls = attached.map { buildGateUnitCall(releaseFn, it.gateVariable) }
                    val originalResult = elseBranch.result
                    elseBranch.result = IrBlockImpl(
                        startOffset = originalResult.startOffset,
                        endOffset = originalResult.endOffset,
                        type = originalResult.type,
                        origin = null,
                        statements = releaseCalls + originalResult
                    )
                } else {
                    val releaseBlock = IrBlockImpl(
                        startOffset = UNDEFINED_OFFSET,
                        endOffset = UNDEFINED_OFFSET,
                        type = pluginContext.irBuiltIns.unitType,
                        origin = null,
                        statements = attached.map { buildGateUnitCall(releaseFn, it.gateVariable) }
                    )
                    transformed.branches.add(
                        IrElseBranchImpl(
                            startOffset = UNDEFINED_OFFSET,
                            endOffset = UNDEFINED_OFFSET,
                            condition = IrConstImpl.boolean(
                                UNDEFINED_OFFSET,
                                UNDEFINED_OFFSET,
                                pluginContext.irBuiltIns.booleanType,
                                true
                            ),
                            result = releaseBlock
                        )
                    )
                }
                return transformed
            }
        }, null)
    }

    private fun findMonotonicTrueLatchVars(condition: IrExpression, body: IrBlockBody): Set<IrValueSymbol> {
        val candidateVars = mutableSetOf<IrValueSymbol>()
        condition.accept(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitGetValue(expression: IrGetValue) {
                val owner = expression.symbol.owner
                if (owner is IrVariable && owner.isVar && owner.type == pluginContext.irBuiltIns.booleanType) {
                    candidateVars.add(expression.symbol)
                }
            }
        }, null)

        if (candidateVars.isEmpty()) return emptySet()

        val nonMonotonic = mutableSetOf<IrValueSymbol>()
        body.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitSetValue(expression: IrSetValue) {
                if (expression.symbol in candidateVars && !isConstTrue(expression.value)) {
                    nonMonotonic.add(expression.symbol)
                }
                super.visitSetValue(expression)
            }
        })

        return candidateVars - nonMonotonic
    }

    private fun isConstTrue(expr: IrExpression): Boolean =
        expr is IrConst && expr.value == true

    private fun collectDemands(
        element: IrElement,
        immutableSymbols: Set<IrValueSymbol>,
        enclosingWhen: IrWhen?,
        enclosingCondition: IrExpression?,
        demands: MutableList<DiscoveredDemand>,
        streamCollects: MutableList<DiscoveredStreamCollect>
    ) {
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitWhen(expression: IrWhen) {
                for (branch in expression.branches) {
                    val isElse = branch is IrElseBranch
                    val effectiveWhen = if (isElse) enclosingWhen else expression
                    val effectiveCond = if (isElse) enclosingCondition else branch.condition
                    collectDemands(branch.result, immutableSymbols, effectiveWhen, effectiveCond, demands, streamCollects)
                }
            }

            override fun visitCall(expression: IrCall) {
                val calleeFqName = expression.symbol.owner.fqNameWhenAvailable
                if (calleeFqName == lazyValueAwaitFqName) {
                    val receiver = expression.dispatchReceiver as? IrGetValue
                    if (receiver != null && receiver.symbol in immutableSymbols) {
                        val hasWhen = enclosingCondition != null
                        val refsMutable = enclosingCondition != null &&
                            !isLoopInvariantCondition(enclosingCondition, immutableSymbols)
                        val tier = DemandTier.fromConditionFlags(hasWhen, refsMutable)
                        demands.add(
                            DiscoveredDemand(
                                receiverSymbol = receiver.symbol,
                                tier = tier,
                                awaitCall = expression,
                                enclosingWhen = enclosingWhen,
                                guardCondition = enclosingCondition
                            )
                        )
                    }
                } else if (expression.symbol.owner.name.asString() == "collect" && enclosingCondition == null) {
                    val receiver = expression.dispatchReceiver as? IrGetValue
                    if (receiver != null &&
                        receiver.symbol in immutableSymbols &&
                        receiver.type.classFqName in warmStreamFqNames
                    ) {
                        val elemType = (receiver.type as? IrSimpleType)
                            ?.arguments
                            ?.firstOrNull()
                            ?.typeOrNull
                            ?: pluginContext.irBuiltIns.anyNType
                        streamCollects.add(DiscoveredStreamCollect(receiver.symbol, expression, elemType))
                    }
                }
                super.visitCall(expression)
            }
        })
    }

    private fun isLoopInvariantCondition(
        condition: IrExpression,
        immutableSymbols: Set<IrValueSymbol>
    ): Boolean {
        var invariant = true
        condition.accept(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitGetValue(expression: IrGetValue) {
                val owner = expression.symbol.owner
                if (owner is IrVariable && owner.isVar) {
                    invariant = false
                } else if (expression.symbol !in immutableSymbols) {
                    invariant = false
                }
            }
        }, null)
        return invariant
    }

    private fun buildPrefetchCall(
        prefetchFn: IrSimpleFunctionSymbol,
        receiverSymbol: IrValueSymbol,
        contextParam: IrValueParameter
    ): IrCall {
        return IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = prefetchFn.owner.returnType,
            symbol = prefetchFn,
            typeArgumentsCount = 0
        ).apply {
            dispatchReceiver = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                receiverSymbol.owner.type,
                receiverSymbol
            )
            arguments[1] = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                contextParam.type,
                contextParam.symbol
            )
        }
    }

    private fun buildReserveGateCall(
        reserveGateFn: IrSimpleFunctionSymbol,
        gateType: IrType,
        receiverSymbol: IrValueSymbol,
        contextParam: IrValueParameter
    ): IrCall {
        return IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = gateType,
            symbol = reserveGateFn,
            typeArgumentsCount = 0
        ).apply {
            dispatchReceiver = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                receiverSymbol.owner.type,
                receiverSymbol
            )
            arguments[1] = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                contextParam.type,
                contextParam.symbol
            )
        }
    }

    private fun buildGateUnitCall(
        fnSymbol: IrSimpleFunctionSymbol,
        gateVar: IrVariable
    ): IrCall {
        return IrCallImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            type = pluginContext.irBuiltIns.unitType,
            symbol = fnSymbol,
            typeArgumentsCount = 0
        ).apply {
            dispatchReceiver = IrGetValueImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                gateVar.type,
                gateVar.symbol
            )
        }
    }
}
