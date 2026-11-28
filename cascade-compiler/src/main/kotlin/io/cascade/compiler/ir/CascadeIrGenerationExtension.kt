package io.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

/**
 * K2 IR lowering extension that rewrites @Cascade functions:
 * 1. Performs 3-tier demand hoisting (Tier 1 unconditional, Tier 2 loop-invariant, Tier 3 ValueGate).
 * 2. Lowers @Memoize functions to per-request GraphContext slot caches.
 */
class CascadeIrGenerationExtension : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        moduleFragment.transform(CascadeDemandHoister(pluginContext), null)
        moduleFragment.transform(CascadeMemoizeLowering(pluginContext), null)
    }
}
