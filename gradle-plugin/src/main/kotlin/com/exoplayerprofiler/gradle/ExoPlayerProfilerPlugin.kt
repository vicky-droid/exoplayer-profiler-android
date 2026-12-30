package com.exoplayerprofiler.gradle

import com.android.build.api.instrumentation.FramesComputationMode
import com.android.build.api.instrumentation.InstrumentationScope
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

/**
 * Applies to an Android application. For each variant that is debuggable (or whose build type is
 * opted in) it weaves the profiler calls into the compiled classes, adds the profiler library at the
 * plugin's own version, and writes the optional configuration asset. Other variants get nothing:
 * no transform, no dependency, no asset.
 */
public class ExoPlayerProfilerPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val ext = project.extensions.create("exoPlayerProfiler", ExoPlayerProfilerExtension::class.java)
        ext.redaction.convention(Redaction.REDACTED)
        ext.uploadUrl.convention(DEFAULT_UPLOAD_URL)
        ext.liveUrl.convention("")
        ext.captureLevel.convention("FULL")
        ext.libraryNotation.convention("com.exoplayerprofiler:profiler:${PluginVersion.value}")

        project.pluginManager.withPlugin("com.android.application") {
            val components = project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
            components.onVariants { variant ->
                if (!VariantGate.enabled(variant.debuggable, variant.buildType, ext.enabledBuildTypes.get())) {
                    // Untouched variant: no transform, no dependency, no asset. Code that was compiled against the
                    // profiler (a library with a compileOnly reference) must still shrink without it: R8 stops on
                    // missing classes unless told they are expected.
                    val rules = project.tasks.register(
                        variant.computeTaskName("write", "ExoPlayerProfilerKeepRules"),
                        WriteProfilerKeepRulesTask::class.java,
                    )
                    variant.proguardFiles.add(rules.flatMap { it.outputFile })
                    return@onVariants
                }

                variant.instrumentation.transformClassesWith(ProfilerAsmFactory::class.java, InstrumentationScope.ALL) { params ->
                    params.excludeCallers.set(ext.excludeCallers)
                }
                variant.instrumentation.setAsmFramesComputationMode(FramesComputationMode.COMPUTE_FRAMES_FOR_INSTRUMENTED_METHODS)

                val configName = "${variant.name}Implementation"
                if (project.configurations.findByName(configName) == null) {
                    throw GradleException("exoPlayerProfiler: configuration '$configName' not found; cannot add the profiler library")
                }
                project.dependencies.add(configName, ext.libraryNotation.get())

                val writeConfig = project.tasks.register(
                    variant.computeTaskName("write", "ExoPlayerProfilerConfig"),
                    WriteProfilerConfigTask::class.java,
                ) { task ->
                    // Instrumented but not debuggable means opted in: the library needs to be told, or it stays off.
                    task.optedIn.set(!variant.debuggable)
                    task.redaction.set(ext.redaction.map { it.name })
                    task.uploadUrl.set(ext.uploadUrl)
                    task.liveUrl.set(ext.liveUrl)
                    task.captureLevel.set(ext.captureLevel)
                }
                variant.sources.assets?.addGeneratedSourceDirectory(writeConfig, WriteProfilerConfigTask::outputDir)
            }
        }
    }

    internal companion object {
        const val DEFAULT_UPLOAD_URL = "http://localhost:9091/api/v3/sessions"
    }
}

/** Which variants are instrumented. */
internal object VariantGate {
    fun enabled(debuggable: Boolean, buildType: String?, optedInBuildTypes: Set<String>): Boolean =
        debuggable || (buildType != null && buildType in optedInBuildTypes)
}

/** The plugin's own version, which is also the library version it adds. */
internal object PluginVersion {
    val value: String by lazy {
        val stream = PluginVersion::class.java.getResourceAsStream("/exoplayer-profiler-plugin.properties")
            ?: throw GradleException("exoplayer-profiler-plugin.properties is missing from the plugin jar")
        stream.use { Properties().apply { load(it) }.getProperty("version") }
            ?: throw GradleException("exoplayer-profiler-plugin.properties has no version")
    }
}

/** Writes `assets/exoplayer_profiler.properties`, read by the library's lazy install (see AutoInit in the library). */
@CacheableTask
public abstract class WriteProfilerConfigTask : DefaultTask() {
    @get:Input public abstract val optedIn: Property<Boolean>
    @get:Input public abstract val redaction: Property<String>
    @get:Input public abstract val uploadUrl: Property<String>
    @get:Input public abstract val liveUrl: Property<String>
    @get:Input public abstract val captureLevel: Property<String>
    @get:OutputDirectory public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun write() {
        val dir = outputDir.get().asFile
        dir.mkdirs()
        val props = Properties()
        props.setProperty("optedIn", optedIn.get().toString())
        props.setProperty("redaction", redaction.get())
        props.setProperty("uploadUrl", uploadUrl.get())
        props.setProperty("liveUrl", liveUrl.get())
        props.setProperty("captureLevel", captureLevel.get())
        dir.resolve("exoplayer_profiler.properties").outputStream().use { props.store(it, null) }
    }
}

/** `-dontwarn` for the profiler's packages, for variants that do not carry the library. */
@CacheableTask
public abstract class WriteProfilerKeepRulesTask : DefaultTask() {
    @get:OutputFile public abstract val outputFile: RegularFileProperty

    init {
        outputFile.convention(project.layout.buildDirectory.file("intermediates/exoplayer-profiler/$name/rules.pro"))
    }

    @TaskAction
    public fun write() {
        val f = outputFile.get().asFile
        f.parentFile.mkdirs()
        f.writeText("# Written by the com.exoplayerprofiler plugin: this variant does not include the profiler.\n-dontwarn com.exoplayerprofiler.**\n")
    }
}
