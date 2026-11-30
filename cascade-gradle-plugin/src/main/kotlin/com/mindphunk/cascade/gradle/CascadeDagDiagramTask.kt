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

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Gradle task (`cascadeDagDiagram`) that aggregates compile-time Cascade DAG metadata emitted by
 * `:cascade-compiler` and writes interactive HTML (`cascade-dag.html`), Mermaid (`cascade-dag.mmd`),
 * and merged JSON (`cascade-dag.json`) diagrams with clickable source links for every node.
 */
@DisableCachingByDefault(because = "Generated DAG diagrams embed local source file links.")
public abstract class CascadeDagDiagramTask : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val metadataDirs: ConfigurableFileCollection

    @get:Input
    public abstract val projectNameInput: Property<String>

    @get:Input
    public abstract val projectDirPath: Property<String>

    @get:Input
    @get:Optional
    public abstract val sourceLinkTemplate: Property<String>

    @get:OutputDirectory
    public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val jsonFiles = metadataDirs.files
            .filter { it.exists() }
            .flatMap { dir ->
                if (dir.isDirectory) {
                    dir.walkTopDown().filter { it.isFile && it.name.endsWith(".cascade-dag.json") }.toList()
                } else if (dir.name.endsWith(".cascade-dag.json")) {
                    listOf(dir)
                } else {
                    emptyList()
                }
            }

        val graph = CascadeDagDiagramGenerator.loadAndMerge(
            projectName = projectNameInput.get(),
            metadataFiles = jsonFiles,
        )
        val outDir = outputDir.get().asFile
        val projDir = File(projectDirPath.get())
        CascadeDagDiagramGenerator.generateAll(
            graph = graph,
            projectDir = projDir,
            outputDir = outDir,
            sourceLinkTemplate = sourceLinkTemplate.orNull,
        )

        val htmlFile = File(outDir, "cascade-dag.html")
        val mmdFile = File(outDir, "cascade-dag.mmd")
        logger.lifecycle(
            "Cascade DAG diagram generated (${graph.nodes.size} nodes, ${graph.edges.size} edges):\n" +
                "  HTML:    file://${htmlFile.absolutePath}\n" +
                "  Mermaid: ${mmdFile.absolutePath}",
        )
    }
}
