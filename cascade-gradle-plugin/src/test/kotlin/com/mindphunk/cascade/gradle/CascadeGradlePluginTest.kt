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

import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
        assertFalse(KotlinPlatformType.wasm in CascadeGradlePlugin.SUPPORTED_PLATFORMS)
    }

    @Test
    fun `applying plugin registers cascade extension with Gradle Properties and cascadeDagDiagram task`() {
        val project = ProjectBuilder.builder().withName("demo-app").build()
        project.pluginManager.apply(CascadeGradlePlugin::class.java)

        val ext = project.extensions.findByType(CascadeExtension::class.java)
        assertNotNull(ext)
        assertTrue(ext.enabled.get())
        assertFalse(ext.verifyIr.get())
        assertEquals("lean", ext.leanBinary.get())
        assertEquals("cascade-proof", ext.leanProofDir.get())
        assertTrue(ext.dagDiagramEnabled.get())

        val task = project.tasks.findByName(CascadeGradlePlugin.DAG_DIAGRAM_TASK_NAME)
        assertNotNull(task)
        assertTrue(task is CascadeDagDiagramTask)
        assertEquals("documentation", task.group)
    }

    @Test
    fun `cascadeDagDiagram task renders HTML SVG and Mermaid diagrams with clickable source links`() {
        val tempDir = Files.createTempDirectory("cascade-gradle-dag-test").toFile()
        try {
            val projectDir = File(tempDir, "my-service").apply { mkdirs() }
            val srcFile = File(projectDir, "src/main/kotlin/ShopDag.kt").apply {
                parentFile.mkdirs()
                writeText("// sample source")
            }
            val metaDir = File(tempDir, "metadata").apply { mkdirs() }
            val outDir = File(tempDir, "reports/cascade-dag")

            val escapedPath = srcFile.absolutePath.replace("\\", "\\\\")
            File(metaDir, "my-service.cascade-dag.json").writeText(
                """
                {
                  "module": "my-service",
                  "nodes": [
                    {"id": "shop.run", "name": "ShopDag.run", "fqName": "shop.run", "kind": "ROOT", "filePath": "$escapedPath", "line": 12, "column": 5, "location": "ShopDag.run"},
                    {"id": "shop.buildCard", "name": "ShopDag.buildCard", "fqName": "shop.buildCard", "kind": "NODE", "filePath": "$escapedPath", "line": 24, "column": 5, "location": "ShopDag.buildCard"},
                    {"id": "shop.loadFx", "name": "ShopDag.loadFx", "fqName": "shop.loadFx", "kind": "MEMOIZED_LEAF", "filePath": "$escapedPath", "line": 42, "column": 5, "location": "ShopDag.loadFx"}
                  ],
                  "edges": [
                    {"from": "shop.run", "to": "shop.buildCard", "callFilePath": "$escapedPath", "callLine": 15, "conditional": false, "fanOut": true},
                    {"from": "shop.buildCard", "to": "shop.loadFx", "callFilePath": "$escapedPath", "callLine": 28, "conditional": true, "fanOut": false}
                  ]
                }
                """.trimIndent(),
            )

            val project = ProjectBuilder.builder().withName("my-service").withProjectDir(projectDir).build()
            project.pluginManager.apply(CascadeGradlePlugin::class.java)
            val task = project.tasks.named(CascadeGradlePlugin.DAG_DIAGRAM_TASK_NAME, CascadeDagDiagramTask::class.java).get()
            task.metadataDirs.from(metaDir)
            task.outputDir.set(outDir)
            task.sourceLinkTemplate.set("https://github.com/mindphunk/cascade/blob/main/{path}#L{line}")
            task.generate()

            val htmlFile = File(outDir, "cascade-dag.html")
            val mmdFile = File(outDir, "cascade-dag.mmd")
            val jsonFile = File(outDir, "cascade-dag.json")
            assertTrue(htmlFile.isFile, "Expected cascade-dag.html")
            assertTrue(mmdFile.isFile, "Expected cascade-dag.mmd")
            assertTrue(jsonFile.isFile, "Expected cascade-dag.json")

            val html = htmlFile.readText()
            assertTrue(html.contains("<svg"), "Expected inline SVG diagram in HTML")
            assertTrue(html.contains("https://github.com/mindphunk/cascade/blob/main/src/main/kotlin/ShopDag.kt#L12"), html)
            assertTrue(html.contains("https://github.com/mindphunk/cascade/blob/main/src/main/kotlin/ShopDag.kt#L24"), html)
            assertTrue(html.contains("https://github.com/mindphunk/cascade/blob/main/src/main/kotlin/ShopDag.kt#L42"), html)
            assertTrue(html.contains("idea://open?file="), "Expected IntelliJ link scheme switcher in HTML")

            val mmd = mmdFile.readText()
            assertTrue(mmd.contains("flowchart TD"), mmd)
            assertTrue(mmd.contains("click N0 \"https://github.com/mindphunk/cascade/blob/main/src/main/kotlin/ShopDag.kt#L12\""), mmd)
            assertTrue(mmd.contains("click N2 \"https://github.com/mindphunk/cascade/blob/main/src/main/kotlin/ShopDag.kt#L42\""), mmd)
            assertTrue(mmd.contains("-. if/when .->"), "Expected dashed conditional edge in Mermaid")
            assertTrue(mmd.contains("-- fan-out -->"), "Expected fan-out edge label in Mermaid")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `recursive-descent JSON parser handles braces, brackets, escaped quotes, unicode escapes, and script XSS escaping`() {
        val tempDir = Files.createTempDirectory("cascade-gradle-parser-test").toFile()
        try {
            val projectDir = File(tempDir, "svc").apply { mkdirs() }
            val srcFile = File(projectDir, "src/{v1}/ShopDag.kt").apply {
                parentFile.mkdirs()
                writeText("// source in braced dir")
            }
            val metaDir = File(tempDir, "metadata").apply { mkdirs() }
            val outDir = File(tempDir, "reports/cascade-dag")

            val escapedPath = srcFile.absolutePath.replace("\\", "\\\\")
            File(metaDir, "svc.cascade-dag.json").writeText(
                """
                {
                  "module": "mod \"nodes\": [fake]",
                  "nodes": [
                    {"id": "shop.{run}", "name": "ShopDag.{run}${'\\'}u0021", "fqName": "shop.{run}", "kind": "ROOT", "filePath": "$escapedPath", "line": 10, "column": 1, "location": "ShopDag.{run}"},
                    {"id": "shop.leaf", "name": "ShopDag.leaf", "fqName": "shop.leaf", "kind": "LEAF", "filePath": "$escapedPath", "line": 20, "column": 1, "location": "ShopDag.leaf"}
                  ],
                  "edges": [
                    {"from": "shop.{run}", "to": "shop.leaf", "callFilePath": "$escapedPath", "callLine": 12, "conditional": false, "fanOut": false}
                  ]
                }
                """.trimIndent(),
            )

            val graph = CascadeDagDiagramGenerator.loadAndMerge("svc", listOf(File(metaDir, "svc.cascade-dag.json")))
            assertEquals(2, graph.nodes.size)
            assertEquals("ShopDag.{run}!", graph.nodes[0].name)
            assertEquals(1, graph.edges.size)

            val maliciousTemplate = "https://example.com/</script><script>alert(1)</script>/{path}#L{line}"
            val html = CascadeDagDiagramGenerator.renderHtml(graph, projectDir, maliciousTemplate)
            assertFalse(
                html.contains("</script><script>alert(1)</script>"),
                "HTML script embedding must escape </script> to prevent XSS",
            )
            assertTrue(html.contains("<\\/script>"), "Expected escaped <\\/script> in JS string literal")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `GradleRunner executes cascadeDagDiagram cleanly with Gradle Configuration Cache`() {
        val projectDir = Files.createTempDirectory("cascade-testkit-cc").toFile()
        try {
            File(projectDir, "settings.gradle.kts").writeText(
                """
                rootProject.name = "testkit-demo"
                """.trimIndent(),
            )
            val metaDir = File(projectDir, "meta").apply { mkdirs() }
            File(metaDir, "demo-00000001.cascade-dag.json").writeText(
                """
                {
                  "module": "testkit-demo",
                  "nodes": [
                    {"id": "demo.root", "name": "root", "fqName": "demo.root", "kind": "ROOT", "filePath": "", "line": 1, "column": 1, "location": "root"}
                  ],
                  "edges": []
                }
                """.trimIndent(),
            )
            File(projectDir, "build.gradle.kts").writeText(
                """
                plugins {
                    id("com.mindphunk.cascade")
                }

                cascade {
                    enabled.set(true)
                    dagDiagramEnabled.set(true)
                    sourceLinkTemplate.set("https://example.com/{path}#L{line}")
                }

                tasks.named<com.mindphunk.cascade.gradle.CascadeDagDiagramTask>("cascadeDagDiagram") {
                    metadataDirs.from(layout.projectDirectory.dir("meta"))
                }
                """.trimIndent(),
            )

            val firstRun = GradleRunner.create()
                .withProjectDir(projectDir)
                .withPluginClasspath()
                .withArguments("cascadeDagDiagram", "--configuration-cache")
                .build()
            assertEquals(TaskOutcome.SUCCESS, firstRun.task(":cascadeDagDiagram")?.outcome)
            assertTrue(File(projectDir, "build/reports/cascade-dag/cascade-dag.html").isFile)

            // Second run verifies Configuration Cache reuse cleanly without serialization errors.
            val secondRun = GradleRunner.create()
                .withProjectDir(projectDir)
                .withPluginClasspath()
                .withArguments("cascadeDagDiagram", "--configuration-cache")
                .build()
            assertTrue(
                secondRun.output.contains("Reusing configuration cache") ||
                    secondRun.task(":cascadeDagDiagram")?.outcome == TaskOutcome.UP_TO_DATE,
                "Expected Configuration Cache reuse on second run, output:\n${secondRun.output}",
            )
        } finally {
            projectDir.deleteRecursively()
        }
    }
}
