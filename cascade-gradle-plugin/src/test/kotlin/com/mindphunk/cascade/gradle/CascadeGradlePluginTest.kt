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

package com.mindphunk.cascade.gradle

import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CascadeGradlePluginTest {

    @Test
    fun `plugin reports expected compiler plugin id and artifact coordinates`() {
        val plugin = CascadeGradlePlugin()
        assertEquals("com.mindphunk.cascade.compiler", plugin.getCompilerPluginId())
        val artifact = plugin.getPluginArtifact()
        assertEquals("com.mindphunk.cascade", artifact.groupId)
        assertEquals("cascade-compiler", artifact.artifactId)
        assertEquals("0.1.0-SNAPSHOT", artifact.version)
    }

    @Test
    fun `plugin supports JVM, JS, Native (iOS), and Common Kotlin Multiplatform targets`() {
        assertTrue(KotlinPlatformType.common in CascadeGradlePlugin.SUPPORTED_PLATFORMS)
        assertTrue(KotlinPlatformType.jvm in CascadeGradlePlugin.SUPPORTED_PLATFORMS)
        assertTrue(KotlinPlatformType.js in CascadeGradlePlugin.SUPPORTED_PLATFORMS)
        assertTrue(KotlinPlatformType.native in CascadeGradlePlugin.SUPPORTED_PLATFORMS)
    }
}
