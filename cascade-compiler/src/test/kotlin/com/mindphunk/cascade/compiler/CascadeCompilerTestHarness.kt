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

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files

data class CompilationMessage(
    val severity: CompilerMessageSeverity,
    val message: String,
    val location: CompilerMessageSourceLocation?,
)

data class CompilationResult(
    val exitCode: ExitCode,
    val outputDir: File,
    val messages: List<CompilationMessage>,
    private val tempRootDir: File? = null,
) : AutoCloseable {
    val isSuccess: Boolean get() = exitCode == ExitCode.OK
    val errors: List<CompilationMessage> get() = messages.filter { it.severity.isError }
    private val openedLoaders = mutableListOf<URLClassLoader>()

    fun loadClass(fqName: String, extraClasspath: List<String> = emptyList()): Class<*> {
        val cpUrls = buildList {
            add(outputDir.toURI().toURL())
            extraClasspath.filter { it.isNotBlank() }.forEach { add(File(it).toURI().toURL()) }
            System.getProperty("java.class.path")
                .split(File.pathSeparator)
                .filter { it.isNotBlank() }
                .forEach { add(File(it).toURI().toURL()) }
        }.toTypedArray()
        val loader = URLClassLoader(cpUrls, javaClass.classLoader)
        synchronized(openedLoaders) {
            openedLoaders.add(loader)
        }
        return loader.loadClass(fqName)
    }

    override fun close() {
        synchronized(openedLoaders) {
            openedLoaders.forEach { runCatching { it.close() } }
            openedLoaders.clear()
        }
        tempRootDir?.deleteRecursively()
    }
}

object CascadeCompilerTestHarness {

    private val createdTempDirs = java.util.concurrent.ConcurrentLinkedQueue<File>()

    init {
        Runtime.getRuntime().addShutdownHook(
            Thread {
                while (true) {
                    val dir = createdTempDirs.poll() ?: break
                    runCatching { dir.deleteRecursively() }
                }
            },
        )
    }

    fun compile(
        sourceCode: String,
        fileName: String = "TestSource.kt",
        enablePlugin: Boolean = true,
        verifyIr: Boolean = false,
        leanBinary: String? = System.getProperty("cascade.lean.binary"),
        leanProofDir: String? = System.getProperty("cascade.lean.proof.dir"),
        dagOutputDir: String? = null,
        optInInternalApi: Boolean = true,
        extraClasspath: List<String> = emptyList(),
        extraSources: Map<String, String> = emptyMap(),
    ): CompilationResult {
        val tempDir = Files.createTempDirectory("cascade-compiler-test").toFile()
        createdTempDirs.add(tempDir)
        val srcDir = File(tempDir, "src").apply { mkdirs() }
        val outDir = File(tempDir, "out").apply { mkdirs() }
        val srcFile = File(srcDir, fileName).apply { writeText(sourceCode) }
        val extraFiles = extraSources.map { (name, code) -> File(srcDir, name).apply { writeText(code) } }

        val collected = mutableListOf<CompilationMessage>()
        val collector = object : MessageCollector {
            override fun clear() {
                collected.clear()
            }

            override fun hasErrors(): Boolean = collected.any { it.severity.isError }

            override fun report(
                severity: CompilerMessageSeverity,
                message: String,
                location: CompilerMessageSourceLocation?,
            ) {
                collected.add(CompilationMessage(severity, message, location))
            }
        }

        val pluginJar = System.getProperty("cascade.plugin.jar")
            ?: File(CascadePluginRegistrar::class.java.protectionDomain.codeSource.location.toURI()).absolutePath

        val args = K2JVMCompilerArguments().apply {
            freeArgs = listOf(srcFile.absolutePath) + extraFiles.map { it.absolutePath }
            destination = outDir.absolutePath
            classpath = (extraClasspath + System.getProperty("java.class.path")).joinToString(File.pathSeparator)
            noStdlib = true
            noReflect = true
            jvmTarget = "21"
            if (optInInternalApi) {
                optIn = arrayOf("com.mindphunk.cascade.runtime.InternalCascadeApi")
            }
            if (enablePlugin) {
                pluginClasspaths = arrayOf(pluginJar)
                val opts = mutableListOf<String>()
                if (verifyIr) {
                    opts.add("plugin:com.mindphunk.cascade.compiler:verifyIr=true")
                    if (!leanBinary.isNullOrBlank()) {
                        opts.add("plugin:com.mindphunk.cascade.compiler:leanBinary=$leanBinary")
                    }
                    if (!leanProofDir.isNullOrBlank()) {
                        opts.add("plugin:com.mindphunk.cascade.compiler:leanProofDir=$leanProofDir")
                    }
                }
                if (!dagOutputDir.isNullOrBlank()) {
                    opts.add("plugin:com.mindphunk.cascade.compiler:dagOutputDir=$dagOutputDir")
                }
                if (opts.isNotEmpty()) {
                    pluginOptions = opts.toTypedArray()
                }
            }
        }

        val exitCode = K2JVMCompiler().exec(collector, Services.EMPTY, args)
        return CompilationResult(exitCode, outDir, collected, tempDir)
    }
}
