package io.cascade.compiler.ir

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid

/**
 * K2 IR lowering pipeline for `@Cascade` functions:
 * 1. [CascadeSignatureLowering]: injects intrinsic `$context: GraphContext` and `$key: Int`
 *    parameters and threads them at all call sites.
 * 2. [CascadeDemandHoister]: hoists `WarmStream.collect`, Tier-1/2/3 `LazyValue.await()` demands,
 *    monotonic latches, `else`/`finally` gate flushes, and the `$context.sealBlueprints()` barrier.
 *    When [verifyIr] is enabled, [CascadeIrVerifier] snapshots each function before and after
 *    hoisting and runs Lean 4's `cascade_verify` tactic to machine-check equivalence.
 * 3. [CascadeMemoizeLowering]: lowers `@Memoize` functions to per-request `GraphContext` slot caches.
 * 4. [CascadeBatchGroupLowering]: lowers `@BatchGroup` functions to micro-windowed `BatchGroupScheduler` calls.
 */
internal class CascadeIrGenerationExtension(
    private val verifyIr: Boolean = false,
    private val leanBinary: String? = null,
    private val leanProofDir: String? = null,
) : IrGenerationExtension {

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        CascadeSignatureLowering(pluginContext).lower(moduleFragment)

        val verifier = if (verifyIr) CascadeIrVerifier(leanBinary, leanProofDir) else null
        if (verifier != null) {
            moduleFragment.transform(
                object : IrElementTransformerVoid() {
                    override fun visitFunction(declaration: IrFunction): IrStatement {
                        verifier.snapshotBefore(declaration)
                        return super.visitFunction(declaration)
                    }
                },
                null,
            )
        }

        moduleFragment.transform(CascadeDemandHoister(pluginContext), null)

        if (verifier != null) {
            moduleFragment.transform(
                object : IrElementTransformerVoid() {
                    override fun visitFunction(declaration: IrFunction): IrStatement {
                        verifier.verifyAfter(declaration)
                        return super.visitFunction(declaration)
                    }
                },
                null,
            )
        }

        moduleFragment.transform(CascadeMemoizeLowering(pluginContext), null)
        moduleFragment.transform(CascadeBatchGroupLowering(pluginContext), null)
    }
}
