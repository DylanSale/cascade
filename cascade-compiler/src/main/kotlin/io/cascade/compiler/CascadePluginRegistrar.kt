package io.cascade.compiler

import io.cascade.compiler.fir.CascadeFirExtensionRegistrar
import io.cascade.compiler.ir.CascadeIrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

@OptIn(ExperimentalCompilerApi::class)
class CascadePluginRegistrar : CompilerPluginRegistrar() {
    override val pluginId: String = "io.cascade.compiler"
    override val supportsK2: Boolean = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        FirExtensionRegistrarAdapter.registerExtension(CascadeFirExtensionRegistrar())
        IrGenerationExtension.registerExtension(CascadeIrGenerationExtension())
    }
}
