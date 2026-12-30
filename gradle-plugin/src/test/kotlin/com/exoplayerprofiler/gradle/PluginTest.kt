package com.exoplayerprofiler.gradle

import java.io.File
import java.util.Properties
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginTest {

    private val repoRoot = File(System.getProperty("repoRoot") ?: error("repoRoot is set by the test task"))

    @Test
    fun `a debuggable variant is enabled and a release variant is not`() {
        assertTrue(VariantGate.enabled(debuggable = true, buildType = "debug", optedInBuildTypes = emptySet()))
        assertFalse(VariantGate.enabled(debuggable = false, buildType = "release", optedInBuildTypes = emptySet()))
    }

    @Test
    fun `a build type opts in by name only`() {
        assertTrue(VariantGate.enabled(false, "staging", setOf("staging")))
        assertFalse(VariantGate.enabled(false, "release", setOf("staging")))
        assertFalse(VariantGate.enabled(false, null, setOf("staging")))
    }

    @Test
    fun `plugin version equals library version`() {
        val root = Properties().apply { File(repoRoot, "gradle.properties").inputStream().use { load(it) } }
        val libraryVersion = root.getProperty("profilerVersion")
        assertNotNull("profilerVersion in gradle.properties", libraryVersion)
        assertEquals(libraryVersion, PluginVersion.value)
        // The library publication must read the same property, never a separate literal.
        val libraryBuild = File(repoRoot, "profiler/build.gradle.kts").readText()
        assertTrue(libraryBuild.contains("gradleProperty(\"profilerVersion\")"))
        assertFalse("the library must not carry its own version literal", Regex("""orElse\("\d""").containsMatchIn(libraryBuild))
        val pluginBuild = File(repoRoot, "gradle-plugin/build.gradle.kts").readText()
        assertTrue(pluginBuild.contains("../gradle.properties") && pluginBuild.contains("profilerVersion"))
    }

    @Test
    fun `applying the plugin registers the extension with safe defaults`() {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply("com.exoplayerprofiler")
        val ext = project.extensions.getByType(ExoPlayerProfilerExtension::class.java)
        assertEquals(Redaction.REDACTED, ext.redaction.get())
        assertEquals("FULL", ext.captureLevel.get())
        assertEquals("com.exoplayerprofiler:profiler:${PluginVersion.value}", ext.libraryNotation.get())
        assertTrue(ext.enabledBuildTypes.get().isEmpty())
        assertTrue(ext.excludeCallers.get().isEmpty())
    }
}
