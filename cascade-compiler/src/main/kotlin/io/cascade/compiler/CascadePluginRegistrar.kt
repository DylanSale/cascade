package io.cascade.compiler

import io.cascade.compiler.fir.CascadeFirExtensionRegistrar
import io.cascade.compiler.ir.CascadeIrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

@OptIn(ExperimentalCompilerApi::class)
public class CascadePluginRegistrar : CompilerPluginRegistrar() {
    public override val pluginId: String = "io.cascade.compiler"
    public override val supportsK2: Boolean = true

    public override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val verifyIr = configuration.get(CascadeConfigurationKeys.VERIFY_IR, false)
        val leanBinary = configuration.get(CascadeConfigurationKeys.LEAN_BINARY)
        val leanProofDir = configuration.get(CascadeConfigurationKeys.LEAN_PROOF_DIR)

        FirExtensionRegistrarAdapter.registerExtension(CascadeFirExtensionRegistrar())
        IrGenerationExtension.registerExtension(
            CascadeIrGenerationExtension(
                verifyIr = verifyIr,
                leanBinary = leanBinary,
                leanProofDir = leanProofDir,
            ),
        )
    }
}
