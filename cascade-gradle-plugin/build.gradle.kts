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
    `java-gradle-plugin`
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

gradlePlugin {
    plugins {
        create("cascade") {
            id = "com.mindphunk.cascade"
            implementationClass = "com.mindphunk.cascade.gradle.CascadeGradlePlugin"
            displayName = "Cascade Kotlin Compiler Plugin"
            description = "Transforms @Cascade Kotlin functions into a lazy, proactively parallel Applicative DAG."
        }
    }
}

val generatedResourcesDir = layout.buildDirectory.dir("generated/resources/cascade")

val generateCascadeVersionProperties =
    tasks.register("generateCascadeVersionProperties") {
        val outDir = generatedResourcesDir
        val pluginVersion = project.version.toString()
        inputs.property("version", pluginVersion)
        outputs.dir(outDir)
        doLast {
            val target = outDir.get().file("cascade-version.properties").asFile
            target.parentFile.mkdirs()
            target.writeText("version=$pluginVersion\n")
        }
    }

sourceSets.main {
    resources.srcDir(generateCascadeVersionProperties)
}

dependencies {
    compileOnly(libs.kotlin.gradle.plugin.api)

    testImplementation(gradleTestKit())
    testImplementation(libs.kotlin.gradle.plugin.api)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.pluginUnderTestMetadata {
    pluginClasspath.from(configurations.compileClasspath)
}

tasks.test {
    useJUnitPlatform()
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
