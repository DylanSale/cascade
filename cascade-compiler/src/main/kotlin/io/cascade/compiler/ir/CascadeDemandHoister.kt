package io.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.classFqName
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
    val guardCondition: IrExpression? = null
)

/**
 * Inspects @Cascade function bodies and hoists Tier 1 (unconditional) and Tier 2 (loop-invariant)
 * LazyValue.await() demands into Phase 1 prefetch calls at the start of the function body.
 */
class CascadeDemandHoister(
    private val pluginContext: IrPluginContext
) : IrElementTransformerVoid() {

    private val cascadeFqName = FqName("io.cascade.runtime.Cascade")
    private val graphContextFqName = FqName("io.cascade.runtime.GraphContext")
    private val lazyValueAwaitFqName = FqName("io.cascade.runtime.LazyValue.await")
    private val lazyValueClassId = ClassId.topLevel(FqName("io.cascade.runtime.LazyValue"))

    private val prefetchSymbol: IrSimpleFunctionSymbol? by lazy {
        pluginContext.referenceFunctions(
            CallableId(lazyValueClassId, Name.identifier("prefetch"))
        ).firstOrNull()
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

        // Walk body statements, tracking enclosing IrWhen conditions
        collectDemands(body, paramSymbols, enclosingCondition = null, out = demands)

        if (demands.isEmpty()) {
            return super.visitFunction(declaration)
        }

        val hoistedStatements = mutableListOf<IrStatement>()
        val seenReceivers = mutableSetOf<IrValueSymbol>()

        for (demand in demands) {
            if (!seenReceivers.add(demand.receiverSymbol)) continue
            val prefetchCall = buildPrefetchCall(prefetchFn, demand.receiverSymbol, contextParam)
            when (demand.tier) {
                DemandTier.TIER_1_UNCONDITIONAL -> {
                    hoistedStatements.add(prefetchCall)
                }
                DemandTier.TIER_2_LOOP_INVARIANT -> {
                    val cond = demand.guardCondition?.deepCopyWithSymbols(declaration) ?: continue
                    val ifExpr = IrWhenImpl(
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
                    hoistedStatements.add(ifExpr)
                }
                DemandTier.TIER_3_DATA_DEPENDENT -> {
                    // Handled by ValueGate reservation in full Tier-3 lowering
                }
            }
        }

        if (hoistedStatements.isNotEmpty()) {
            body.statements.addAll(0, hoistedStatements)
        }

        return super.visitFunction(declaration)
    }

    private fun collectDemands(
        element: IrElement,
        immutableSymbols: Set<IrValueSymbol>,
        enclosingCondition: IrExpression?,
        out: MutableList<DiscoveredDemand>
    ) {
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitWhen(expression: IrWhen) {
                for (branch in expression.branches) {
                    val cond = branch.condition
                    val isElse = cond is IrExpression && cond.type == pluginContext.irBuiltIns.booleanType &&
                        cond.toString().contains("CONST Boolean type=kotlin.Boolean value=true")
                    val effectiveCond = if (isElse) enclosingCondition else cond
                    collectDemands(branch.result, immutableSymbols, effectiveCond, out)
                }
            }

            override fun visitCall(expression: IrCall) {
                if (expression.symbol.owner.fqNameWhenAvailable == lazyValueAwaitFqName) {
                    val receiver = expression.dispatchReceiver as? IrGetValue
                    if (receiver != null && receiver.symbol in immutableSymbols) {
                        val hasWhen = enclosingCondition != null
                        val refsMutable = enclosingCondition != null &&
                            !isLoopInvariantCondition(enclosingCondition, immutableSymbols)
                        val tier = DemandTier.fromConditionFlags(hasWhen, refsMutable)
                        out.add(DiscoveredDemand(receiver.symbol, tier, enclosingCondition))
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
}
