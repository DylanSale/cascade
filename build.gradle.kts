plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.spotless)
}

allprojects {
    group = "io.cascade"
    version = "0.1.0-SNAPSHOT"

    repositories {
        mavenCentral()
    }
}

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
            path = "cascade-compiler/src/main/kotlin/io/cascade/compiler/fir/CascadeDiagnostics.kt"
        }
        trimTrailingWhitespace()
        endWithNewline()
    }
    kotlinGradle {
        target("*.gradle.kts", "cascade-*/*.gradle.kts")
        targetExclude("**/build/**")
        ktlint()
        trimTrailingWhitespace()
        endWithNewline()
    }
}
