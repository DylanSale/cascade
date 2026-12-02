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
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import java.io.File
import java.util.Properties
import javax.inject.Inject

public abstract class CascadeExtension @Inject constructor(
    objects: ObjectFactory,
) {
    public val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    public val verifyIr: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    public val leanBinary: Property<String> = objects.property(String::class.java).convention("lean")
    public val leanProofDir: Property<String> = objects.property(String::class.java).convention("cascade-proof")

    /**
     * When `true` (default), the compiler plugin exports compile-time DAG metadata so the
     * `cascadeDagDiagram` Gradle task can render HTML and Mermaid diagrams with source links.
     */
    public val dagDiagramEnabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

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
    public val sourceLinkTemplate: Property<String> = objects.property(String::class.java)

    /**
     * Optional custom output directory for `cascadeDagDiagram`.
     * Defaults to `<buildDir>/reports/cascade-dag`.
     */
    public val dagOutputDir: Property<String> = objects.property(String::class.java)
}

/**
 * Gradle plugin (`id("com.mindphunk.cascade")`) attaching the Cascade K2 compiler plugin across
 * supported Kotlin Multiplatform targets (JVM, JS, iOS/Linux Native, and Common metadata) and
 * registering the Configuration-Cache-compatible `cascadeDagDiagram` task to render interactive
 * DAG diagrams with clickable source links.
 */
public class CascadeGradlePlugin : KotlinCompilerPluginSupportPlugin {

    public override fun apply(target: Project) {
        val extension = target.extensions.create("cascade", CascadeExtension::class.java)
        val projectName = target.name
        val projectDirPath = target.projectDir.absolutePath
        val defaultOutDir = target.layout.buildDirectory.dir("reports/cascade-dag")
        val providers = target.providers
        val layout = target.layout
        val dagOutputDirProp = extension.dagOutputDir
        val sourceLinkTemplateProp = extension.sourceLinkTemplate

        target.tasks.register(DAG_DIAGRAM_TASK_NAME, CascadeDagDiagramTask::class.java) { task ->
            task.group = "documentation"
            task.description = "Generates Cascade DAG diagrams (HTML + Mermaid) with clickable source links for every node."
            task.projectNameInput.set(projectName)
            task.projectDirPath.set(projectDirPath)
            task.sourceLinkTemplate.set(sourceLinkTemplateProp)
            task.outputDir.set(
                layout.dir(
                    providers.provider {
                        val custom = dagOutputDirProp.orNull
                        if (!custom.isNullOrBlank()) {
                            File(custom)
                        } else {
                            defaultOutDir.get().asFile
                        }
                    },
                ),
            )
        }
    }

    public override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        val project = kotlinCompilation.target.project
        val extension = project.extensions.findByType(CascadeExtension::class.java)
        if (extension != null && !extension.enabled.get()) return false
        return kotlinCompilation.target.platformType in SUPPORTED_PLATFORMS
    }

    public override fun getCompilerPluginId(): String = "com.mindphunk.cascade.compiler"

    public override fun getPluginArtifact(): SubpluginArtifact = SubpluginArtifact(
        groupId = "com.mindphunk.cascade",
        artifactId = "cascade-compiler",
        version = resolvePluginVersion(),
    )

    public override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>,
    ): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        val extension = project.extensions.findByType(CascadeExtension::class.java)
            ?: project.extensions.create("cascade", CascadeExtension::class.java)
        val isTestCompilation = kotlinCompilation.name.contains("test", ignoreCase = true)
        val metadataDir = project.layout.buildDirectory
            .dir("cascade/dag-metadata/${kotlinCompilation.target.name}-${kotlinCompilation.compilationName}")
            .get()
            .asFile
        val metadataDirPath = metadataDir.absolutePath

        if (extension.dagDiagramEnabled.get() && !isTestCompilation) {
            val diagramTask: TaskProvider<CascadeDagDiagramTask> =
                project.tasks.named(DAG_DIAGRAM_TASK_NAME, CascadeDagDiagramTask::class.java)
            diagramTask.configure { task ->
                task.dependsOn(kotlinCompilation.compileTaskProvider)
                task.metadataDirs.from(metadataDir)
            }
        }

        // Capture only Gradle Properties / plain Strings so the Provider is Configuration-Cache-safe.
        val verifyIrProp = extension.verifyIr
        val leanBinaryProp = extension.leanBinary
        val leanProofDirProp = extension.leanProofDir
        val dagEnabledProp = extension.dagDiagramEnabled

        return project.providers.provider {
            val options = mutableListOf(
                SubpluginOption(key = "verifyIr", value = verifyIrProp.get().toString()),
                SubpluginOption(key = "leanBinary", value = leanBinaryProp.get()),
                SubpluginOption(key = "leanProofDir", value = leanProofDirProp.get()),
            )
            if (dagEnabledProp.get() && !isTestCompilation) {
                options.add(SubpluginOption(key = "dagOutputDir", value = metadataDirPath))
            }
            options
        }
    }

    public companion object {
        public const val DAG_DIAGRAM_TASK_NAME: String = "cascadeDagDiagram"

        public val SUPPORTED_PLATFORMS: Set<KotlinPlatformType> = setOf(
            KotlinPlatformType.common,
            KotlinPlatformType.jvm,
            KotlinPlatformType.js,
            KotlinPlatformType.native,
        )

        private fun resolvePluginVersion(): String {
            val stream = CascadeGradlePlugin::class.java.classLoader
                ?.getResourceAsStream("cascade-version.properties")
                ?: return "0.1.0-SNAPSHOT"
            val props = Properties()
            stream.use { props.load(it) }
            return props.getProperty("version")?.takeIf { it.isNotBlank() } ?: "0.1.0-SNAPSHOT"
        }
    }
}
