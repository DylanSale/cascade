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

import com.mindphunk.cascade.compiler.fir.CascadeFirExtensionRegistrar
import com.mindphunk.cascade.compiler.ir.CascadeIrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

@OptIn(ExperimentalCompilerApi::class)
public class CascadePluginRegistrar : CompilerPluginRegistrar() {
    public override val pluginId: String = "com.mindphunk.cascade.compiler"
    public override val supportsK2: Boolean = true

    public override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val verifyIr = configuration.get(CascadeConfigurationKeys.VERIFY_IR, false)
        val leanBinary = configuration.get(CascadeConfigurationKeys.LEAN_BINARY)
        val leanProofDir = configuration.get(CascadeConfigurationKeys.LEAN_PROOF_DIR)
        val dagOutputDir = configuration.get(CascadeConfigurationKeys.DAG_OUTPUT_DIR)

        FirExtensionRegistrarAdapter.registerExtension(CascadeFirExtensionRegistrar())
        IrGenerationExtension.registerExtension(
            CascadeIrGenerationExtension(
                verifyIr = verifyIr,
                leanBinary = leanBinary,
                leanProofDir = leanProofDir,
                dagOutputDir = dagOutputDir,
            ),
        )
    }
}
