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

import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption

public open class CascadeExtension {
    public var enabled: Boolean = true
    public var verifyIr: Boolean = false
    public var leanBinary: String = "lean"
    public var leanProofDir: String = "cascade-proof"
}

/**
 * Gradle plugin (`id("com.mindphunk.cascade")`) attaching the Cascade K2 compiler plugin across
 * Kotlin Multiplatform targets (JVM, JS, iOS/Native, and Common metadata).
 */
public class CascadeGradlePlugin : KotlinCompilerPluginSupportPlugin {

    public override fun apply(target: Project) {
        target.extensions.create("cascade", CascadeExtension::class.java)
    }

    public override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        val project = kotlinCompilation.target.project
        val extension = project.extensions.findByType(CascadeExtension::class.java) ?: CascadeExtension()
        if (!extension.enabled) return false
        return kotlinCompilation.target.platformType in SUPPORTED_PLATFORMS
    }

    public override fun getCompilerPluginId(): String = "com.mindphunk.cascade.compiler"

    public override fun getPluginArtifact(): SubpluginArtifact = SubpluginArtifact(
        groupId = "com.mindphunk.cascade",
        artifactId = "cascade-compiler",
        version = "0.1.0-SNAPSHOT",
    )

    public override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>,
    ): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        val extension = project.extensions.findByType(CascadeExtension::class.java) ?: CascadeExtension()
        return project.provider {
            listOf(
                SubpluginOption(key = "verifyIr", value = extension.verifyIr.toString()),
                SubpluginOption(key = "leanBinary", value = extension.leanBinary),
                SubpluginOption(key = "leanProofDir", value = extension.leanProofDir),
            )
        }
    }

    public companion object {
        public val SUPPORTED_PLATFORMS: Set<KotlinPlatformType> = setOf(
            KotlinPlatformType.common,
            KotlinPlatformType.jvm,
            KotlinPlatformType.androidJvm,
            KotlinPlatformType.js,
            KotlinPlatformType.native,
            KotlinPlatformType.wasm,
        )
    }
}
