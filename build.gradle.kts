plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

allprojects {
    group = "io.cascade"
    version = "0.1.0-SNAPSHOT"

    repositories {
        mavenCentral()
    }
}
