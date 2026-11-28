plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "cascade"

include(":cascade-runtime")
include(":cascade-compiler")
include(":cascade-gradle-plugin")
