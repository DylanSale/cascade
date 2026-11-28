package io.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

/**
 * K2 IR lowering pipeline for `@Cascade` functions:
 * 1. [CascadeSignatureLowering]: injects intrinsic `$context: GraphContext` and `$key: Int`
 *    parameters and threads them at all call sites.
 * 2. [CascadeDemandHoister]: hoists `WarmStream.collect`, Tier-1/2/3 `LazyValue.await()` demands,
 *    monotonic latches, `else`/`finally` gate flushes, and the `$context.sealBlueprints()` barrier.
 * 3. [CascadeMemoizeLowering]: lowers `@Memoize` functions to per-request `GraphContext` slot caches.
 * 4. [CascadeBatchGroupLowering]: lowers `@BatchGroup` functions to micro-windowed `BatchGroupScheduler` calls.
 */
class CascadeIrGenerationExtension : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        CascadeSignatureLowering(pluginContext).lower(moduleFragment)
        moduleFragment.transform(CascadeDemandHoister(pluginContext), null)
        moduleFragment.transform(CascadeMemoizeLowering(pluginContext), null)
        moduleFragment.transform(CascadeBatchGroupLowering(pluginContext), null)
    }
}
