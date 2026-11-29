package io.cascade.gradle

import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption

open class CascadeExtension {
    var enabled: Boolean = true
    var verifyIr: Boolean = false
    var leanBinary: String = "lean"
    var leanProofDir: String = "cascade-proof"
}

class CascadeGradlePlugin : KotlinCompilerPluginSupportPlugin {

    override fun apply(target: Project) {
        target.extensions.create("cascade", CascadeExtension::class.java)
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean = true

    override fun getCompilerPluginId(): String = "io.cascade.compiler"

    override fun getPluginArtifact(): SubpluginArtifact = SubpluginArtifact(
        groupId = "io.cascade",
        artifactId = "cascade-compiler",
        version = "0.1.0-SNAPSHOT"
    )

    override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        val extension = project.extensions.findByType(CascadeExtension::class.java) ?: CascadeExtension()
        return project.provider {
            listOf(
                SubpluginOption(key = "verifyIr", value = extension.verifyIr.toString()),
                SubpluginOption(key = "leanBinary", value = extension.leanBinary),
                SubpluginOption(key = "leanProofDir", value = extension.leanProofDir)
            )
        }
    }
}
