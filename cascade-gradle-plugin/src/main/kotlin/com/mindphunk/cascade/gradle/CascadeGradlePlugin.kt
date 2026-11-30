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
import org.gradle.api.tasks.TaskProvider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import java.io.File

public open class CascadeExtension {
    public var enabled: Boolean = true
    public var verifyIr: Boolean = false
    public var leanBinary: String = "lean"
    public var leanProofDir: String = "cascade-proof"

    /**
     * When `true` (default), the compiler plugin exports compile-time DAG metadata so the
     * `cascadeDagDiagram` Gradle task can render HTML and Mermaid diagrams with source links.
     */
    public var dagDiagramEnabled: Boolean = true

    /**
     * Optional URL template for clickable node source links. Supports `{path}` (project-relative),
     * `{absPath}` (absolute path), `{line}`, and `{column}`.
     *
     * Examples:
     * - `"https://github.com/org/repo/blob/main/{path}#L{line}"`
     * - `"idea://open?file={absPath}&line={line}"`
     * - `"vscode://file/{absPath}:{line}:{column}"`
     *
     * Defaults to `file://{absPath}#L{line}` (with an interactive IDE switcher in the HTML viewer).
     */
    public var sourceLinkTemplate: String? = null

    /**
     * Optional custom output directory for `cascadeDagDiagram`.
     * Defaults to `<buildDir>/reports/cascade-dag`.
     */
    public var dagOutputDir: String? = null
}

/**
 * Gradle plugin (`id("com.mindphunk.cascade")`) attaching the Cascade K2 compiler plugin across
 * Kotlin Multiplatform targets (JVM, JS, iOS/Native, and Common metadata) and registering the
 * `cascadeDagDiagram` task to render interactive DAG diagrams with clickable source links.
 */
public class CascadeGradlePlugin : KotlinCompilerPluginSupportPlugin {

    public override fun apply(target: Project) {
        val extension = target.extensions.create("cascade", CascadeExtension::class.java)
        target.tasks.register(DAG_DIAGRAM_TASK_NAME, CascadeDagDiagramTask::class.java) { task ->
            task.group = "documentation"
            task.description = "Generates Cascade DAG diagrams (HTML + Mermaid) with clickable source links for every node."
            task.projectNameInput.set(target.name)
            task.projectDirPath.set(target.projectDir.absolutePath)
            task.sourceLinkTemplate.set(target.provider { extension.sourceLinkTemplate })
            task.outputDir.set(
                target.layout.dir(
                    target.provider {
                        val custom = extension.dagOutputDir
                        if (!custom.isNullOrBlank()) {
                            File(custom)
                        } else {
                            target.layout.buildDirectory.dir("reports/cascade-dag").get().asFile
                        }
                    },
                ),
            )
        }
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
        val isTestCompilation = kotlinCompilation.name.contains("test", ignoreCase = true)
        val metadataDir = project.layout.buildDirectory
            .dir("cascade/dag-metadata/${kotlinCompilation.target.name}-${kotlinCompilation.compilationName}")
            .get()
            .asFile

        if (extension.dagDiagramEnabled && !isTestCompilation) {
            val diagramTask: TaskProvider<CascadeDagDiagramTask> =
                project.tasks.named(DAG_DIAGRAM_TASK_NAME, CascadeDagDiagramTask::class.java)
            diagramTask.configure { task ->
                task.dependsOn(kotlinCompilation.compileTaskProvider)
                task.metadataDirs.from(metadataDir)
            }
        }

        return project.provider {
            val options = mutableListOf(
                SubpluginOption(key = "verifyIr", value = extension.verifyIr.toString()),
                SubpluginOption(key = "leanBinary", value = extension.leanBinary),
                SubpluginOption(key = "leanProofDir", value = extension.leanProofDir),
            )
            if (extension.dagDiagramEnabled && !isTestCompilation) {
                options.add(SubpluginOption(key = "dagOutputDir", value = metadataDir.absolutePath))
            }
            options
        }
    }

    public companion object {
        public const val DAG_DIAGRAM_TASK_NAME: String = "cascadeDagDiagram"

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
