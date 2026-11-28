package io.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

/**
 * K2 IR lowering extension that rewrites @Cascade functions into lazy DAG node factories
 * and performs 3-tier demand hoisting.
 */
class CascadeIrGenerationExtension : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        moduleFragment.transform(CascadeDemandHoister(pluginContext), null)
    }
}
