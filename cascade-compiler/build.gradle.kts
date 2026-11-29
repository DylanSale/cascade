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
    testImplementation(libs.kotest.property)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    dependsOn(tasks.jar)
    useJUnitPlatform()
    systemProperty(
        "cascade.plugin.jar",
        tasks.jar
            .get()
            .archiveFile
            .get()
            .asFile.absolutePath,
    )
    systemProperty("cascade.lean.proof.dir", rootProject.file("cascade-proof").absolutePath)
    val localLean = file("${System.getProperty("user.home")}/.local/lean-4.36.0-linux/bin/lean")
    systemProperty("cascade.lean.binary", if (localLean.exists()) localLean.absolutePath else "lean")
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
        optIn.add("io.cascade.runtime.InternalCascadeApi")
    }
}
