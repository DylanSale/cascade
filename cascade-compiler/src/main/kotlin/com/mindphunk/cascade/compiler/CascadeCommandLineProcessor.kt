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

package com.mindphunk.cascade.compiler

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

internal object CascadeConfigurationKeys {
    val VERIFY_IR: CompilerConfigurationKey<Boolean> =
        CompilerConfigurationKey.create("com.mindphunk.cascade.compiler.verifyIr")
    val LEAN_BINARY: CompilerConfigurationKey<String> =
        CompilerConfigurationKey.create("com.mindphunk.cascade.compiler.leanBinary")
    val LEAN_PROOF_DIR: CompilerConfigurationKey<String> =
        CompilerConfigurationKey.create("com.mindphunk.cascade.compiler.leanProofDir")
    val DAG_OUTPUT_DIR: CompilerConfigurationKey<String> =
        CompilerConfigurationKey.create("com.mindphunk.cascade.compiler.dagOutputDir")
}

@OptIn(ExperimentalCompilerApi::class)
public class CascadeCommandLineProcessor : CommandLineProcessor {
    public override val pluginId: String = "com.mindphunk.cascade.compiler"

    public override val pluginOptions: Collection<AbstractCliOption> = listOf(
        CliOption(
            optionName = "verifyIr",
            valueDescription = "<true|false>",
            description = "Run Lean 4 translation validation (pure_dag_verify) on every lowered @Cascade function.",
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
        CliOption(
            optionName = "dagOutputDir",
            valueDescription = "<path>",
            description = "Directory where compile-time Cascade DAG metadata JSON is written for diagram generation.",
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
            "dagOutputDir" -> configuration.put(CascadeConfigurationKeys.DAG_OUTPUT_DIR, value)
        }
    }
}
