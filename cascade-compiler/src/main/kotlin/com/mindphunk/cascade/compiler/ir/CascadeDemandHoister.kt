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
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrElseBranch
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrThrow
import org.jetbrains.kotlin.ir.expressions.IrTry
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
internal enum class DemandTier {
    /** Top-level unconditional .await() or .collect() -> hoist to Phase 1 Demand Header. */
    TIER_1_UNCONDITIONAL,

    /** Enclosing IrWhen references only immutable params/vals initialized before first suspension -> hoist condition once to Line 0. */
    TIER_2_LOOP_INVARIANT,

    /** Enclosing IrWhen references mutable var or post-suspension val -> reserve ValueGate at Line 0 + safe latch + else/finally release. */
    TIER_3_DATA_DEPENDENT,

    ;

    companion object {
        fun fromConditionFlags(
            hasEnclosingWhen: Boolean,
            referencesMutableOrPostSuspend: Boolean,
        ): DemandTier = when {
            !hasEnclosingWhen -> TIER_1_UNCONDITIONAL
            !referencesMutableOrPostSuspend -> TIER_2_LOOP_INVARIANT
            else -> TIER_3_DATA_DEPENDENT
        }
    }
}

private data class PathClause(
    val branch: IrBranch,
    val negated: Boolean,
)

private data class DiscoveredDemand(
    val receiverSymbol: IrValueSymbol,
    val tier: DemandTier,
    val awaitCall: IrCall,
    val enclosingWhen: IrWhen? = null,
    val pathClauses: List<PathClause> = emptyList(),
)

private data class DiscoveredStreamCollect(
    val receiverSymbol: IrValueSymbol,
    val collectCall: IrCall,
    val elementType: IrType,
)

private data class Tier3GateBinding(
    val demand: DiscoveredDemand,
    val gateVariable: IrVariable,
    val latchVars: Set<IrValueSymbol>,
    // null => unconditional trigger; non-null => guard with `if (cond)`
    val latchGuardCondition: IrExpression?,
)

/**
 * Inspects @Cascade function bodies and performs:
 * - Pre-suspension immutable local `val` discovery for Tier-2 loop-invariant hoisting
 * - Stream `.collect { ... }` hoisting into Phase 1 `openCursor($context)` + `collectWith(...)`
 * - 3-tier `LazyValue.await()` demand hoisting:
 *   - Tier 1: unconditional `prefetch($context)`
 *   - Tier 2: single-evaluation synthetic `val _cascadeCond_N` + conjoined/negated nested `if`/`else` guards
 *   - Tier 3: `ValueGate` reservation + safe positive/compound monotonic latch early-prefetch + `else`/`finally` flush
 * - Automatic `$context.sealBlueprints()` barrier at the end of Phase 1.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeDemandHoister(
    private val pluginContext: IrPluginContext,
) : IrElementTransformerVoid() {

    private val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val graphContextClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.GraphContext"))
    private val graphContextFqName = graphContextClassId.asSingleFqName()
    private val lazyValueAwaitFqName = FqName("com.mindphunk.cascade.runtime.LazyValue.await")
    private val lazyValueClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.LazyValue"))
    private val valueGateClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.ValueGate"))
    private val warmStreamClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.WarmStream"))
    private val streamCursorClassId = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.StreamCursor"))
    private val warmStreamFqNames = setOf(
        FqName("com.mindphunk.cascade.runtime.WarmStream"),
        FqName("com.mindphunk.cascade.runtime.WarmStreamBlueprint"),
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

    private val currentGraphContextSymbol: IrSimpleFunctionSymbol? by lazy {
        builtinsFinder.findFunctions(CallableId(FqName("com.mindphunk.cascade.runtime"), Name.identifier("currentGraphContext"))).firstOrNull()
    }

    private val cascadeLambdaEntryFqNames = setOf(
        FqName("com.mindphunk.cascade.runtime.cascade"),
        FqName("com.mindphunk.cascade.runtime.cascadeValue"),
        FqName("com.mindphunk.cascade.runtime.cascadeRandomAccessStream"),
    )

    override fun visitCall(expression: IrCall): IrExpression {
        if (expression.symbol.owner.fqNameWhenAvailable in cascadeLambdaEntryFqNames) {
            val lambdaExpr = expression.arguments.filterIsInstance<IrFunctionExpression>().lastOrNull()
            if (lambdaExpr != null) {
                hoistCascadeLambda(lambdaExpr.function)
            }
        }
        return super.visitCall(expression)
    }

    private fun hoistCascadeLambda(lambdaFn: IrFunction) {
        val body = lambdaFn.body as? IrBlockBody ?: return
        val prefetchFn = prefetchSymbol ?: return
        val getCtxFn = currentGraphContextSymbol ?: return
        val ctxClass = builtinsFinder.findClass(graphContextClassId) ?: return

        // Seed immutable symbols with lambda params + pre-await local vals
        val immutableSyms: MutableSet<IrValueSymbol> = lambdaFn.parameters.map { it.symbol }.toMutableSet()
        val localVals = mutableSetOf<IrValueSymbol>()
        var firstAwaitStmtIdx = -1
        for ((idx, stmt) in body.statements.withIndex()) {
            if (containsLazyAwait(stmt)) {
                firstAwaitStmtIdx = idx
                break
            }
            if (stmt is IrVariable && !stmt.isVar) {
                localVals.add(stmt.symbol)
                immutableSyms.add(stmt.symbol)
            }
        }
        if (firstAwaitStmtIdx < 0) return

        // Hoist any data-independent post-await `val x = cascadeValue/cascadeStream(...)` up before firstAwaitStmtIdx
        var scanIdx = firstAwaitStmtIdx
        while (scanIdx < body.statements.size) {
            val stmt = body.statements[scanIdx]
            val init = (stmt as? IrVariable)?.takeIf { !it.isVar }?.initializer as? IrCall
            if (stmt is IrVariable &&
                init != null &&
                init.symbol.owner.fqNameWhenAvailable in staticBuilderFqNames &&
                isIndependentBuilderCall(init, immutableSyms)
            ) {
                body.statements.removeAt(scanIdx)
                body.statements.add(firstAwaitStmtIdx, stmt)
                localVals.add(stmt.symbol)
                immutableSyms.add(stmt.symbol)
                firstAwaitStmtIdx++
                scanIdx++
            } else {
                scanIdx++
            }
        }
        if (localVals.isEmpty()) return

        val awaitedReceivers = mutableListOf<Pair<IrExpression?, IrValueSymbol>>()
        val seenRecv = mutableSetOf<IrValueSymbol>()
        for (idx in firstAwaitStmtIdx until body.statements.size) {
            val stmt = body.statements[idx]
            stmt.accept(
                object : IrVisitorVoid() {
                    private var currentGuard: IrExpression? = null
                    override fun visitElement(element: IrElement) {
                        element.acceptChildrenVoid(this)
                    }
                    override fun visitWhen(expression: IrWhen) {
                        if (expression.origin == IrStatementOrigin.ANDAND || expression.origin == IrStatementOrigin.OROR) {
                            expression.branches.firstOrNull()?.condition?.accept(this, null)
                            return
                        }
                        if (currentGuard != null) return
                        for (branch in expression.branches) {
                            if (branch is IrElseBranch) continue
                            if (!containsSuspendCall(branch.condition) && !referencesMutableVar(branch.condition)) {
                                currentGuard = branch.condition
                                try {
                                    branch.result.accept(this, null)
                                } finally {
                                    currentGuard = null
                                }
                            }
                        }
                    }
                    override fun visitLoop(loop: IrLoop) {}
                    override fun visitFunctionExpression(expression: IrFunctionExpression) {}
                    override fun visitTry(aTry: IrTry) {
                        aTry.tryResult.accept(this, null)
                    }
                    override fun visitCall(expression: IrCall) {
                        if (expression.symbol.owner.fqNameWhenAvailable == lazyValueAwaitFqName) {
                            val recv = (expression.dispatchReceiver as? IrGetValue)?.symbol
                            if (recv != null && recv in localVals && seenRecv.add(recv)) {
                                awaitedReceivers.add(currentGuard to recv)
                            }
                        }
                        super.visitCall(expression)
                    }
                },
                null,
            )
            if (containsEarlyExit(stmt)) break
        }
        if (awaitedReceivers.size < 2) return

        val ctxVar = IrVariableImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            origin = IrDeclarationOrigin.DEFINED,
            symbol = IrVariableSymbolImpl(),
            name = Name.identifier("_cascadeLambdaCtx"),
            type = ctxClass.typeWith(),
            isVar = false,
            isConst = false,
            isLateinit = false,
        ).apply {
            parent = lambdaFn
            initializer = IrCallImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                ctxClass.typeWith(),
                getCtxFn,
                typeArgumentsCount = 0,
            )
        }
        val toInsert = mutableListOf<IrStatement>(ctxVar)
        for ((guard, recv) in awaitedReceivers) {
            val prefetchCall = IrCallImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                prefetchFn.owner.returnType,
                prefetchFn,
                typeArgumentsCount = 0,
            ).apply {
                dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, recv.owner.type, recv)
                arguments[1] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, ctxVar.type, ctxVar.symbol)
            }
            if (guard != null) {
                toInsert.add(
                    IrWhenImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        pluginContext.irBuiltIns.unitType,
                        null,
                        listOf(IrBranchImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, guard.deepCopyWithSymbols(lambdaFn), prefetchCall)),
                    ),
                )
            } else {
                toInsert.add(prefetchCall)
            }
        }
        sealBlueprintsSymbol?.let { sealFn ->
            toInsert.add(
                IrCallImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.unitType,
                    sealFn,
                    typeArgumentsCount = 0,
                ).apply {
                    dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, ctxVar.type, ctxVar.symbol)
                },
            )
        }
        body.statements.addAll(firstAwaitStmtIdx, toInsert)
    }

    private fun referencesMutableVar(element: IrElement): Boolean {
        var found = false
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (!found) element.acceptChildrenVoid(this)
                }
                override fun visitGetValue(expression: IrGetValue) {
                    val owner = expression.symbol.owner
                    if (owner is IrVariable && owner.isVar) found = true
                }
            },
            null,
        )
        return found
    }

    private fun containsLazyAwait(element: IrElement): Boolean {
        var found = false
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (!found) element.acceptChildrenVoid(this)
                }
                override fun visitCall(expression: IrCall) {
                    if (expression.symbol.owner.fqNameWhenAvailable == lazyValueAwaitFqName) found = true
                    super.visitCall(expression)
                }
            },
            null,
        )
        return found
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

        // Seed immutableSymbols with function parameters + pre-suspension immutable local `val`s
        val immutableSymbols: MutableSet<IrValueSymbol> = declaration.parameters.map { it.symbol }.toMutableSet()
        var phase1InsertIndex = 0
        for ((idx, stmt) in body.statements.withIndex()) {
            if (containsSuspendCall(stmt)) break
            if (stmt is IrVariable && !stmt.isVar) {
                val init = stmt.initializer
                if (init == null || isLoopInvariantCondition(init, immutableSymbols)) {
                    immutableSymbols.add(stmt.symbol)
                    phase1InsertIndex = idx + 1
                } else {
                    break
                }
            } else {
                break
            }
        }

        // Hoist any data-independent `val x = cascadeValue/cascadeStream(...)` declared later in the block
        // up into the Phase-1 static header so its `.await()` can prefetch in parallel.
        var scanIdx = phase1InsertIndex
        while (scanIdx < body.statements.size) {
            val stmt = body.statements[scanIdx]
            val init = (stmt as? IrVariable)?.takeIf { !it.isVar }?.initializer as? IrCall
            if (stmt is IrVariable &&
                init != null &&
                init.symbol.owner.fqNameWhenAvailable in staticBuilderFqNames &&
                isIndependentBuilderCall(init, immutableSymbols)
            ) {
                body.statements.removeAt(scanIdx)
                body.statements.add(phase1InsertIndex, stmt)
                immutableSymbols.add(stmt.symbol)
                phase1InsertIndex++
                scanIdx++
            } else {
                scanIdx++
            }
        }

        val demands = mutableListOf<DiscoveredDemand>()
        val streamCollects = mutableListOf<DiscoveredStreamCollect>()

        collectDemands(
            element = body,
            immutableSymbols = immutableSymbols,
            enclosingWhen = null,
            pathClauses = emptyList(),
            demands = demands,
            streamCollects = streamCollects,
        )

        if (demands.isEmpty() && streamCollects.isEmpty()) {
            return super.visitFunction(declaration)
        }

        val hoistedStatements = mutableListOf<IrStatement>()
        val seenReceivers = mutableSetOf<IrValueSymbol>()
        val tier3Bindings = mutableListOf<Tier3GateBinding>()
        val collectToCursor = mutableMapOf<IrCall, IrVariable>()
        val hoistedCondVars = mutableMapOf<IrBranch, IrVariable>()
        var gateCounter = 0
        var cursorCounter = 0
        var condCounter = 0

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
                    typeArgumentsCount = 0,
                ).apply {
                    dispatchReceiver = IrGetValueImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        sc.receiverSymbol.owner.type,
                        sc.receiverSymbol,
                    )
                    arguments[1] = IrGetValueImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        contextParam.type,
                        contextParam.symbol,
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
                    isLateinit = false,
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
                    if (demand.pathClauses.isEmpty()) continue
                    val clauseExprs = demand.pathClauses.map { clause ->
                        val condVar = hoistedCondVars.getOrPut(clause.branch) {
                            val originalCond = clause.branch.condition
                            val syntheticVar = IrVariableImpl(
                                startOffset = UNDEFINED_OFFSET,
                                endOffset = UNDEFINED_OFFSET,
                                origin = IrDeclarationOrigin.DEFINED,
                                symbol = IrVariableSymbolImpl(),
                                name = Name.identifier("_cascadeCond_${condCounter++}"),
                                type = pluginContext.irBuiltIns.booleanType,
                                isVar = false,
                                isConst = false,
                                isLateinit = false,
                            ).apply {
                                parent = declaration
                                initializer = originalCond
                            }
                            // Replace original branch condition with synthetic val so it is evaluated ONCE
                            clause.branch.condition = IrGetValueImpl(
                                UNDEFINED_OFFSET,
                                UNDEFINED_OFFSET,
                                syntheticVar.type,
                                syntheticVar.symbol,
                            )
                            hoistedStatements.add(syntheticVar)
                            syntheticVar
                        }
                        val getCond = IrGetValueImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            condVar.type,
                            condVar.symbol,
                        )
                        if (clause.negated) negateBoolean(getCond) else getCond
                    }
                    val combinedGuard = conjoinBooleans(clauseExprs)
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
                                    condition = combinedGuard,
                                    result = prefetchCall,
                                ),
                            ),
                        ),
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
                        isLateinit = false,
                    ).apply {
                        parent = declaration
                        initializer = reserveCall
                    }
                    hoistedStatements.add(gateVar)

                    // Only attach monotonic true latches for single positive conditions or pure positive && conjunctions
                    val (latchVars, latchGuard) = analyzeSafeMonotonicLatches(demand.pathClauses, body)
                    tier3Bindings.add(Tier3GateBinding(demand, gateVar, latchVars, latchGuard))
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
                    typeArgumentsCount = 0,
                ).apply {
                    dispatchReceiver = IrGetValueImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        contextParam.type,
                        contextParam.symbol,
                    )
                },
            )
        }

        // 4. Rewrite stream `.collect(collector)` -> `_cascadeCursor_N.collectWith(collector)`
        if (collectToCursor.isNotEmpty()) {
            applyStreamCollectRewrites(body, collectToCursor)
        }

        // 5. Rewrite Tier-3 `.await()`, monotonic latches, and `else` flush
        if (tier3Bindings.isNotEmpty()) {
            applyTier3Rewrites(declaration, body, tier3Bindings)
        }

        // 6. Splice Phase 1 header after pre-suspension local vals (still before first suspension)
        if (hoistedStatements.isNotEmpty()) {
            val prefixStatements = body.statements.subList(0, phase1InsertIndex).toList()
            val remainingStatements = body.statements.subList(phase1InsertIndex, body.statements.size).toList()
            body.statements.clear()
            body.statements.addAll(prefixStatements)
            body.statements.addAll(hoistedStatements)

            val releaseFn = releaseUnusedSymbol
            if (tier3Bindings.isNotEmpty() && releaseFn != null) {
                val tryBlock = IrBlockImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    type = pluginContext.irBuiltIns.unitType,
                    origin = null,
                    statements = remainingStatements,
                )
                val finallyBlock = IrBlockImpl(
                    startOffset = UNDEFINED_OFFSET,
                    endOffset = UNDEFINED_OFFSET,
                    type = pluginContext.irBuiltIns.unitType,
                    origin = null,
                    statements = tier3Bindings.map { binding ->
                        buildGateUnitCall(releaseFn, binding.gateVariable)
                    },
                )
                body.statements.add(
                    IrTryImpl(
                        startOffset = UNDEFINED_OFFSET,
                        endOffset = UNDEFINED_OFFSET,
                        type = pluginContext.irBuiltIns.unitType,
                        tryResult = tryBlock,
                        catches = emptyList(),
                        finallyExpression = finallyBlock,
                    ),
                )
            } else {
                body.statements.addAll(remainingStatements)
            }
        }

        return super.visitFunction(declaration)
    }

    private fun isIndependentBuilderCall(call: IrCall, immutableSymbols: Set<IrValueSymbol>): Boolean {
        val localDeclared = mutableSetOf<IrValueSymbol>()
        var independent = true
        call.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (independent) element.acceptChildrenVoid(this)
                }

                override fun visitFunction(declaration: IrFunction) {
                    declaration.parameters.forEach { localDeclared.add(it.symbol) }
                    super.visitFunction(declaration)
                }

                override fun visitVariable(declaration: IrVariable) {
                    localDeclared.add(declaration.symbol)
                    super.visitVariable(declaration)
                }

                override fun visitGetValue(expression: IrGetValue) {
                    val sym = expression.symbol
                    if (sym in localDeclared) return
                    val owner = sym.owner
                    if ((owner is IrVariable && owner.isVar) || sym !in immutableSymbols) {
                        independent = false
                    }
                }
            },
            null,
        )
        return independent
    }

    private val staticBuilderFqNames = setOf(
        FqName("com.mindphunk.cascade.runtime.cascadeValue"),
        FqName("com.mindphunk.cascade.runtime.cascadeStream"),
        FqName("com.mindphunk.cascade.runtime.cascadeRandomAccessStream"),
    )

    private fun containsSuspendCall(element: IrElement): Boolean {
        var found = false
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (!found) element.acceptChildrenVoid(this)
                }

                override fun visitFunctionExpression(expression: IrFunctionExpression) {
                    // Do not descend into the lazy lambda body passed to cascadeValue { ... }
                }

                override fun visitCall(expression: IrCall) {
                    if (expression.symbol.owner.isSuspend &&
                        expression.symbol.owner.fqNameWhenAvailable !in staticBuilderFqNames
                    ) {
                        found = true
                        return
                    }
                    super.visitCall(expression)
                }
            },
            null,
        )
        return found
    }

    private fun negateBoolean(expr: IrExpression): IrExpression = IrCallImpl(
        startOffset = UNDEFINED_OFFSET,
        endOffset = UNDEFINED_OFFSET,
        type = pluginContext.irBuiltIns.booleanType,
        symbol = pluginContext.irBuiltIns.booleanNotSymbol,
        typeArgumentsCount = 0,
    ).apply {
        dispatchReceiver = expr
    }

    private fun conjoinBooleans(exprs: List<IrExpression>): IrExpression {
        require(exprs.isNotEmpty())
        return exprs.reduce { acc, next ->
            IrWhenImpl(
                startOffset = UNDEFINED_OFFSET,
                endOffset = UNDEFINED_OFFSET,
                type = pluginContext.irBuiltIns.booleanType,
                origin = IrStatementOrigin.ANDAND,
                branches = listOf(
                    IrBranchImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, acc, next),
                    IrElseBranchImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        IrConstImpl.boolean(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.booleanType, true),
                        IrConstImpl.boolean(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.booleanType, false),
                    ),
                ),
            )
        }
    }

    /**
     * Extracts safe positive monotonic true latch vars for Tier-3 early prefetch.
     * - Rejects any negated branch or negated expression (e.g. `if (!sawError)`).
     * - For a single positive var (`if (triggered)`), returns `(setOf(triggered), null)` for direct trigger.
     * - For a pure positive conjunction (`if (a && b)`), returns `(setOf(a, b), condition)` so early prefetch
     *   is guarded by `if (a && b) _gate.triggerEarlyPrefetch()`.
     */
    private fun analyzeSafeMonotonicLatches(
        pathClauses: List<PathClause>,
        body: IrBlockBody,
    ): Pair<Set<IrValueSymbol>, IrExpression?> {
        if (pathClauses.size != 1) return emptySet<IrValueSymbol>() to null
        val clause = pathClauses[0]
        if (clause.negated) return emptySet<IrValueSymbol>() to null

        val condition = clause.branch.condition
        val positiveVars = extractPositiveConjunctionVars(condition) ?: return emptySet<IrValueSymbol>() to null
        if (positiveVars.isEmpty()) return emptySet<IrValueSymbol>() to null

        // Verify every var in the conjunction is monotonically set only to `true`
        val nonMonotonic = mutableSetOf<IrValueSymbol>()
        body.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitSetValue(expression: IrSetValue) {
                if (expression.symbol in positiveVars && !isConstTrue(expression.value)) {
                    nonMonotonic.add(expression.symbol)
                }
                super.visitSetValue(expression)
            }
        })

        if (nonMonotonic.isNotEmpty()) return emptySet<IrValueSymbol>() to null

        return if (positiveVars.size == 1 && condition is IrGetValue) {
            positiveVars to null
        } else {
            positiveVars to condition
        }
    }

    /**
     * If [expr] is a single `Boolean` `var` read or a pure `&&` conjunction of `Boolean` `var` reads,
     * returns all referenced `IrValueSymbol`s; otherwise returns null (e.g. if negated or uses `||`).
     */
    private fun extractPositiveConjunctionVars(expr: IrExpression): Set<IrValueSymbol>? {
        return when (expr) {
            is IrGetValue -> {
                val owner = expr.symbol.owner
                if (owner is IrVariable && owner.isVar && owner.type == pluginContext.irBuiltIns.booleanType) {
                    setOf(expr.symbol)
                } else {
                    null
                }
            }

            is IrWhen -> {
                if (expr.origin != IrStatementOrigin.ANDAND || expr.branches.size != 2) return null
                val left = extractPositiveConjunctionVars(expr.branches[0].condition) ?: return null
                val right = extractPositiveConjunctionVars(expr.branches[0].result) ?: return null
                left + right
            }

            else -> null
        }
    }

    private fun applyStreamCollectRewrites(body: IrBlockBody, collectToCursor: Map<IrCall, IrVariable>) {
        val collectWithFn = collectWithSymbol ?: return
        body.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitCall(expression: IrCall): IrExpression {
                    val cursorVar = collectToCursor[expression]
                    if (cursorVar != null && expression.arguments.size >= 2) {
                        val collectorArg = expression.arguments[1]?.transform(this, null)
                        return IrCallImpl(
                            startOffset = expression.startOffset,
                            endOffset = expression.endOffset,
                            type = pluginContext.irBuiltIns.unitType,
                            symbol = collectWithFn,
                            typeArgumentsCount = 0,
                        ).apply {
                            dispatchReceiver = IrGetValueImpl(
                                UNDEFINED_OFFSET,
                                UNDEFINED_OFFSET,
                                cursorVar.type,
                                cursorVar.symbol,
                            )
                            arguments[1] = collectorArg
                        }
                    }
                    return super.visitCall(expression)
                }
            },
            null,
        )
    }

    private fun applyTier3Rewrites(
        declaration: IrFunction,
        body: IrBlockBody,
        bindings: List<Tier3GateBinding>,
    ) {
        val openFn = openAndAwaitSymbol ?: return
        val releaseFn = releaseUnusedSymbol ?: return
        val earlyPrefetchFn = triggerEarlyPrefetchSymbol ?: return

        val awaitToGate = bindings.associate { it.demand.awaitCall to it.gateVariable }
        val whenToBindings = bindings
            .filter { it.demand.enclosingWhen != null }
            .groupBy { it.demand.enclosingWhen!! }
        val latchVarToBindings = mutableMapOf<IrValueSymbol, MutableList<Tier3GateBinding>>()
        for (binding in bindings) {
            for (v in binding.latchVars) {
                latchVarToBindings.getOrPut(v) { mutableListOf() }.add(binding)
            }
        }

        body.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitCall(expression: IrCall): IrExpression {
                    val gateVar = awaitToGate[expression]
                    if (gateVar != null) {
                        return IrCallImpl(
                            startOffset = expression.startOffset,
                            endOffset = expression.endOffset,
                            type = expression.type,
                            symbol = openFn,
                            typeArgumentsCount = 0,
                        ).apply {
                            dispatchReceiver = IrGetValueImpl(
                                UNDEFINED_OFFSET,
                                UNDEFINED_OFFSET,
                                gateVar.type,
                                gateVar.symbol,
                            )
                        }
                    }
                    return super.visitCall(expression)
                }

                override fun visitSetValue(expression: IrSetValue): IrExpression {
                    val transformed = super.visitSetValue(expression)
                    val attachedBindings = latchVarToBindings[expression.symbol]
                    if (attachedBindings != null && isConstTrue(expression.value)) {
                        val statements = mutableListOf<IrStatement>(transformed)
                        for (binding in attachedBindings) {
                            val triggerCall = buildGateUnitCall(earlyPrefetchFn, binding.gateVariable)
                            val guard = binding.latchGuardCondition
                            if (guard != null) {
                                statements.add(
                                    IrWhenImpl(
                                        startOffset = UNDEFINED_OFFSET,
                                        endOffset = UNDEFINED_OFFSET,
                                        type = pluginContext.irBuiltIns.unitType,
                                        origin = null,
                                        branches = listOf(
                                            IrBranchImpl(
                                                UNDEFINED_OFFSET,
                                                UNDEFINED_OFFSET,
                                                guard.deepCopyWithSymbols(declaration),
                                                triggerCall,
                                            ),
                                        ),
                                    ),
                                )
                            } else {
                                statements.add(triggerCall)
                            }
                        }
                        return IrBlockImpl(
                            startOffset = expression.startOffset,
                            endOffset = expression.endOffset,
                            type = pluginContext.irBuiltIns.unitType,
                            origin = null,
                            statements = statements,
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
                            statements = releaseCalls + originalResult,
                        )
                    } else {
                        val releaseBlock = IrBlockImpl(
                            startOffset = UNDEFINED_OFFSET,
                            endOffset = UNDEFINED_OFFSET,
                            type = pluginContext.irBuiltIns.unitType,
                            origin = null,
                            statements = attached.map { buildGateUnitCall(releaseFn, it.gateVariable) },
                        )
                        transformed.branches.add(
                            IrElseBranchImpl(
                                startOffset = UNDEFINED_OFFSET,
                                endOffset = UNDEFINED_OFFSET,
                                condition = IrConstImpl.boolean(
                                    UNDEFINED_OFFSET,
                                    UNDEFINED_OFFSET,
                                    pluginContext.irBuiltIns.booleanType,
                                    true,
                                ),
                                result = releaseBlock,
                            ),
                        )
                    }
                    return transformed
                }
            },
            null,
        )
    }

    private fun containsEarlyExit(element: IrElement): Boolean {
        var found = false
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (!found) element.acceptChildrenVoid(this)
                }

                override fun visitFunctionExpression(expression: IrFunctionExpression) {
                    // Returns inside a nested lambda do not exit the enclosing @Cascade function
                }

                override fun visitReturn(expression: IrReturn) {
                    found = true
                }

                override fun visitThrow(expression: IrThrow) {
                    found = true
                }
            },
            null,
        )
        return found
    }

    private fun isConstTrue(expr: IrExpression): Boolean = expr is IrConst && expr.value == true

    private fun collectDemands(
        element: IrElement,
        immutableSymbols: Set<IrValueSymbol>,
        enclosingWhen: IrWhen?,
        pathClauses: List<PathClause>,
        demands: MutableList<DiscoveredDemand>,
        streamCollects: MutableList<DiscoveredStreamCollect>,
    ) {
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitBlockBody(body: IrBlockBody) {
                    for (stmt in body.statements) {
                        stmt.accept(this, null)
                        if (containsEarlyExit(stmt)) break
                    }
                }

                override fun visitBlock(expression: IrBlock) {
                    if (expression.origin == IrStatementOrigin.ELVIS) {
                        // Only visit the LHS initializer of `a ?: b`; never hoist the short-circuited fallback RHS
                        expression.statements.firstOrNull()?.accept(this, null)
                        return
                    }
                    for (stmt in expression.statements) {
                        stmt.accept(this, null)
                        if (containsEarlyExit(stmt)) break
                    }
                }

                override fun visitLoop(loop: IrLoop) {
                    // Never hoist demands out of `for` / `while` / `do-while` loops
                }

                override fun visitFunctionExpression(expression: IrFunctionExpression) {
                    // Never hoist demands out of nested lambdas / anonymous functions
                }

                override fun visitTry(aTry: IrTry) {
                    // Only inspect the try body; never speculatively hoist demands from catch/finally
                    aTry.tryResult.accept(this, null)
                }

                override fun visitWhen(expression: IrWhen) {
                    // For short-circuit `&&` / `||`, only visit the LHS condition; never hoist short-circuited RHS
                    if (expression.origin == IrStatementOrigin.ANDAND || expression.origin == IrStatementOrigin.OROR) {
                        expression.branches.firstOrNull()?.condition?.accept(this, null)
                        return
                    }
                    val priorNegated = mutableListOf<PathClause>()
                    for (branch in expression.branches) {
                        if (branch is IrElseBranch) {
                            val effectivePath = pathClauses + priorNegated
                            collectDemands(branch.result, immutableSymbols, expression, effectivePath, demands, streamCollects)
                        } else {
                            val effectivePath = pathClauses + priorNegated + PathClause(branch, negated = false)
                            collectDemands(branch.result, immutableSymbols, expression, effectivePath, demands, streamCollects)
                            priorNegated.add(PathClause(branch, negated = true))
                        }
                    }
                }

                override fun visitCall(expression: IrCall) {
                    val calleeFqName = expression.symbol.owner.fqNameWhenAvailable
                    if (calleeFqName == lazyValueAwaitFqName) {
                        val receiver = expression.dispatchReceiver as? IrGetValue
                        if (receiver != null && receiver.symbol in immutableSymbols) {
                            val hasWhen = pathClauses.isNotEmpty()
                            val refsMutable = hasWhen && pathClauses.any {
                                !isLoopInvariantCondition(it.branch.condition, immutableSymbols)
                            }
                            val tier = DemandTier.fromConditionFlags(hasWhen, refsMutable)
                            demands.add(
                                DiscoveredDemand(
                                    receiverSymbol = receiver.symbol,
                                    tier = tier,
                                    awaitCall = expression,
                                    enclosingWhen = enclosingWhen,
                                    pathClauses = pathClauses,
                                ),
                            )
                        }
                    } else if (expression.symbol.owner.name.asString() == "collect" && pathClauses.isEmpty()) {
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
            },
            null,
        )
    }

    private fun isLoopInvariantCondition(
        condition: IrExpression,
        immutableSymbols: Set<IrValueSymbol>,
    ): Boolean {
        var invariant = true
        condition.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitFunctionExpression(expression: IrFunctionExpression) {
                    // Lazy node bodies passed to cascadeValue { ... } do not execute during Phase-1 registration
                }

                override fun visitGetValue(expression: IrGetValue) {
                    val owner = expression.symbol.owner
                    if (owner is IrVariable && owner.isVar) {
                        invariant = false
                    } else if (expression.symbol !in immutableSymbols) {
                        invariant = false
                    }
                }
            },
            null,
        )
        return invariant
    }

    private fun buildPrefetchCall(
        prefetchFn: IrSimpleFunctionSymbol,
        receiverSymbol: IrValueSymbol,
        contextParam: IrValueParameter,
    ): IrCall = IrCallImpl(
        startOffset = UNDEFINED_OFFSET,
        endOffset = UNDEFINED_OFFSET,
        type = prefetchFn.owner.returnType,
        symbol = prefetchFn,
        typeArgumentsCount = 0,
    ).apply {
        dispatchReceiver = IrGetValueImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            receiverSymbol.owner.type,
            receiverSymbol,
        )
        arguments[1] = IrGetValueImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            contextParam.type,
            contextParam.symbol,
        )
    }

    private fun buildReserveGateCall(
        reserveGateFn: IrSimpleFunctionSymbol,
        gateType: IrType,
        receiverSymbol: IrValueSymbol,
        contextParam: IrValueParameter,
    ): IrCall = IrCallImpl(
        startOffset = UNDEFINED_OFFSET,
        endOffset = UNDEFINED_OFFSET,
        type = gateType,
        symbol = reserveGateFn,
        typeArgumentsCount = 0,
    ).apply {
        dispatchReceiver = IrGetValueImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            receiverSymbol.owner.type,
            receiverSymbol,
        )
        arguments[1] = IrGetValueImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            contextParam.type,
            contextParam.symbol,
        )
    }

    private fun buildGateUnitCall(
        fnSymbol: IrSimpleFunctionSymbol,
        gateVar: IrVariable,
    ): IrCall = IrCallImpl(
        startOffset = UNDEFINED_OFFSET,
        endOffset = UNDEFINED_OFFSET,
        type = pluginContext.irBuiltIns.unitType,
        symbol = fnSymbol,
        typeArgumentsCount = 0,
    ).apply {
        dispatchReceiver = IrGetValueImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            gateVar.type,
            gateVar.symbol,
        )
    }
}
