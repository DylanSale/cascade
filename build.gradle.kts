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

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.spotless)
}

allprojects {
    group = "com.mindphunk.cascade"
    version = "0.1.0-SNAPSHOT"

    repositories {
        mavenCentral()
    }
}

val apacheLicenseHeader =
    """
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

""".trimStart()

spotless {
    kotlin {
        target("cascade-*/src/**/*.kt")
        targetExclude("**/build/**")
        ktlint().editorConfigOverride(
            mapOf(
                "ktlint_standard_max-line-length" to "disabled",
                "ktlint_standard_filename" to "disabled",
            ),
        )
        suppressLintsFor {
            step = "ktlint"
            shortCode = "standard:property-naming"
            path = "cascade-compiler/src/main/kotlin/com/mindphunk/cascade/compiler/fir/CascadeDiagnostics.kt"
        }
        licenseHeader(apacheLicenseHeader)
        trimTrailingWhitespace()
        endWithNewline()
    }
    kotlinGradle {
        target("*.gradle.kts", "cascade-*/*.gradle.kts")
        targetExclude("**/build/**")
        ktlint()
        licenseHeader(apacheLicenseHeader, "(plugins|pluginManagement|rootProject|import|@file)")
        trimTrailingWhitespace()
        endWithNewline()
    }
}
