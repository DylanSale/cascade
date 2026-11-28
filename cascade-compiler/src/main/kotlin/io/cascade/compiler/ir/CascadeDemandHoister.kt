package io.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.FqName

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

/**
 * Inspects @Cascade function bodies, rewrites parameter/return signatures to lazy providers,
 * and hoists Tier 1/2/3 demands into the Phase 1 Demand Header before `sealBlueprints()`.
 */
class CascadeDemandHoister(
    private val pluginContext: IrPluginContext
) : IrElementTransformerVoid() {

    private val cascadeFqName = FqName("io.cascade.runtime.Cascade")

    override fun visitFunction(declaration: IrFunction): IrStatement {
        if (!declaration.hasAnnotation(cascadeFqName)) {
            return super.visitFunction(declaration)
        }
        // Signature rewriting & 3-tier demand hoisting hook for @Cascade functions
        return super.visitFunction(declaration)
    }
}
