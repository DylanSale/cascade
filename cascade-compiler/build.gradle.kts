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

import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    alias(libs.plugins.kotlin.jvm)
    `maven-publish`
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    explicitApi()
    jvmToolchain(25)
    compilerOptions {
        allWarningsAsErrors.set(true)
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":cascade-runtime"))
    compileOnly(libs.kotlin.compiler.embeddable)

    testImplementation(libs.kotlin.compiler.embeddable)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

val localLeanFile = file("${System.getProperty("user.home")}/.local/lean-4.36.0-linux/bin/lean")
val resolvedLeanBinary = if (localLeanFile.exists()) localLeanFile.absolutePath else "lean"
val leanProofDir = rootProject.layout.projectDirectory.dir("cascade-proof")
val leanSourceFile = leanProofDir.file("CascadeProof.lean")
val leanOleanFile = leanProofDir.file("CascadeProof.olean")

val compileLeanProof =
    tasks.register<Exec>("compileLeanProof") {
        group = "verification"
        description = "Compiles cascade-proof/CascadeProof.lean into CascadeProof.olean with Lean 4."
        inputs.file(leanSourceFile)
        outputs.file(leanOleanFile)
        workingDir = rootProject.projectDir
        commandLine(
            resolvedLeanBinary,
            "-o",
            leanOleanFile.asFile.absolutePath,
            leanSourceFile.asFile.absolutePath,
        )
    }

tasks.test {
    dependsOn(tasks.jar, compileLeanProof)
    useJUnitPlatform()
    val jarFileProvider = tasks.jar.flatMap { it.archiveFile }
    val proofDirPath = leanProofDir.asFile.absolutePath
    val leanBinPath = resolvedLeanBinary
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-Dcascade.plugin.jar=${jarFileProvider.get().asFile.absolutePath}",
                "-Dcascade.lean.proof.dir=$proofDirPath",
                "-Dcascade.lean.binary=$leanBinPath",
            )
        },
    )
}

if (providers.gradleProperty("cascade.coverage").map(String::toBoolean).getOrElse(false)) {
    apply(plugin = "jacoco")
    tasks.named<JacocoReport>("jacocoTestReport") {
        dependsOn(tasks.test)
        reports {
            xml.required.set(true)
            html.required.set(true)
        }
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions {
        optIn.add("com.mindphunk.cascade.runtime.InternalCascadeApi")
    }
}
