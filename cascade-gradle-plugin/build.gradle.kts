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
