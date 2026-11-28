package io.cascade.gradle

import kotlin.test.Test
import kotlin.test.assertEquals

class CascadeGradlePluginTest {

    @Test
    fun `plugin reports expected compiler plugin id and artifact coordinates`() {
        val plugin = CascadeGradlePlugin()
        assertEquals("io.cascade.compiler", plugin.getCompilerPluginId())
        val artifact = plugin.getPluginArtifact()
        assertEquals("io.cascade", artifact.groupId)
        assertEquals("cascade-compiler", artifact.artifactId)
        assertEquals("0.1.0-SNAPSHOT", artifact.version)
    }
}
