package io.cascade.compiler

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

internal object CascadeConfigurationKeys {
    val VERIFY_IR: CompilerConfigurationKey<Boolean> =
        CompilerConfigurationKey.create("io.cascade.compiler.verifyIr")
    val LEAN_BINARY: CompilerConfigurationKey<String> =
        CompilerConfigurationKey.create("io.cascade.compiler.leanBinary")
    val LEAN_PROOF_DIR: CompilerConfigurationKey<String> =
        CompilerConfigurationKey.create("io.cascade.compiler.leanProofDir")
}

@OptIn(ExperimentalCompilerApi::class)
public class CascadeCommandLineProcessor : CommandLineProcessor {
    public override val pluginId: String = "io.cascade.compiler"

    public override val pluginOptions: Collection<AbstractCliOption> = listOf(
        CliOption(
            optionName = "verifyIr",
            valueDescription = "<true|false>",
            description = "Run Lean 4 translation validation (cascade_verify) on every lowered @Cascade function.",
            required = false,
        ),
        CliOption(
            optionName = "leanBinary",
            valueDescription = "<path>",
            description = "Path to the Lean 4 binary for verifyIr.",
            required = false,
        ),
        CliOption(
            optionName = "leanProofDir",
            valueDescription = "<path>",
            description = "Path to directory containing compiled CascadeProof.olean.",
            required = false,
        ),
    )

    public override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) {
        when (option.optionName) {
            "verifyIr" -> configuration.put(CascadeConfigurationKeys.VERIFY_IR, value.toBoolean())
            "leanBinary" -> configuration.put(CascadeConfigurationKeys.LEAN_BINARY, value)
            "leanProofDir" -> configuration.put(CascadeConfigurationKeys.LEAN_PROOF_DIR, value)
        }
    }
}
