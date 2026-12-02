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
    alias(libs.plugins.kotlin.multiplatform)
    `maven-publish`
}

kotlin {
    explicitApi()
    jvmToolchain(25)
    applyDefaultHierarchyTemplate()

    compilerOptions {
        allWarningsAsErrors.set(true)
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
        testRuns.named("test") {
            executionTask.configure {
                useJUnitPlatform()
            }
        }
    }

    js {
        nodejs()
    }

    iosArm64()
    iosSimulatorArm64()
    iosX64()
    linuxX64()

    targets.configureEach {
        compilations.configureEach {
            if (name.contains("test", ignoreCase = true)) {
                compileTaskProvider.configure {
                    compilerOptions {
                        optIn.add("com.mindphunk.cascade.runtime.InternalCascadeApi")
                    }
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.coroutines.core)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }

        jvmTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            implementation(libs.kotest.property)
            implementation(libs.lincheck)
            runtimeOnly(libs.junit.platform.launcher)
        }
    }
}

if (providers.gradleProperty("cascade.coverage").map(String::toBoolean).getOrElse(false)) {
    apply(plugin = "jacoco")
    tasks.register<JacocoReport>("jacocoTestReport") {
        dependsOn("jvmTest")
        group = "verification"
        description = "Generates JaCoCo code coverage reports for cascade-runtime JVM tests."
        reports {
            xml.required.set(true)
            html.required.set(true)
        }
        sourceDirectories.setFrom(
            files(
                "src/commonMain/kotlin",
                "src/jvmMain/kotlin",
            ),
        )
        classDirectories.setFrom(
            fileTree(layout.buildDirectory.dir("classes/kotlin/jvm/main")),
        )
        executionData.setFrom(
            fileTree(layout.buildDirectory.dir("jacoco")).include("*.exec"),
        )
    }
}
