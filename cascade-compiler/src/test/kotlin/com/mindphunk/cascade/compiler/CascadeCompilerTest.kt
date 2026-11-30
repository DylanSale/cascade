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

import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCompilerApi::class)
class CascadeCompilerTest {

    @Test
    fun `plugin registrar advertises K2 support and expected plugin id`() {
        val registrar = CascadePluginRegistrar()
        assertEquals("com.mindphunk.cascade.compiler", registrar.pluginId)
        assertTrue(registrar.supportsK2)
    }

    @Test
    fun `command line processor exposes verifyIr, leanBinary, and leanProofDir options`() {
        val processor = CascadeCommandLineProcessor()
        assertEquals("com.mindphunk.cascade.compiler", processor.pluginId)
        val optionNames = processor.pluginOptions.map { it.optionName }.toSet()
        assertTrue("verifyIr" in optionNames)
        assertTrue("leanBinary" in optionNames)
        assertTrue("leanProofDir" in optionNames)
    }
}
