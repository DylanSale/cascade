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

package io.cascade.gradle

import kotlin.test.Test
import kotlin.test.assertEquals

class CascadeGradlePluginTest {

    @Test
    fun `plugin reports expected compiler plugin id and artifact coordinates`() {
        val plugin = CascadeGradlePlugin()
        assertEquals("io.cascade.compiler", plugin.getCompilerPluginId())
        val artifact = plugin.getPluginArtifact()
        assertEquals("io.cascade", artifact.groupId)
        assertEquals("cascade-compiler", artifact.artifactId)
        assertEquals("0.1.0-SNAPSHOT", artifact.version)
    }
}
