plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-gradle-plugin`
    `maven-publish`
}

kotlin {
    explicitApi()
    jvmToolchain(25)
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

gradlePlugin {
    plugins {
        create("cascade") {
            id = "io.cascade"
            implementationClass = "io.cascade.gradle.CascadeGradlePlugin"
            displayName = "Cascade Kotlin Compiler Plugin"
            description = "Transforms @Cascade Kotlin functions into a lazy, proactively parallel Applicative DAG."
        }
    }
}

dependencies {
    compileOnly(libs.kotlin.gradle.plugin.api)

    testImplementation(libs.kotlin.gradle.plugin.api)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}
