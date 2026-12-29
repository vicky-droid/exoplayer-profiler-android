import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-gradle-plugin`
    `maven-publish`
}

// Library and plugin share one version, read from the root gradle.properties.
val profilerVersion: String = Properties()
    .apply { rootDir.resolve("../gradle.properties").inputStream().use { load(it) } }
    .getProperty("profilerVersion") ?: error("profilerVersion is missing from ../gradle.properties")
group = "com.exoplayerprofiler"
version = profilerVersion

kotlin {
    explicitApi()
    jvmToolchain(17)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    // AGP is provided by the consuming build: compile against its public API only.
    compileOnly(libs.agp.api)
    implementation(libs.asm)
    implementation(libs.asm.tree)

    testImplementation(libs.junit)
    testImplementation(libs.asm.util)
    testImplementation(libs.agp.api)
    testImplementation(gradleTestKit())
}

gradlePlugin {
    plugins {
        register("exoPlayerProfiler") {
            id = "com.exoplayerprofiler"
            implementationClass = "com.exoplayerprofiler.gradle.ExoPlayerProfilerPlugin"
            displayName = "ExoPlayer Playback Profiler"
            description = "Instruments debug builds so the profiler attaches with no app code."
        }
    }
}

// The plugin reads its own version at runtime: it adds the profiler dependency at this exact version.
val generateVersionResource by tasks.registering {
    val outDir = layout.buildDirectory.dir("generated/version-resource")
    val version = profilerVersion
    inputs.property("version", version)
    outputs.dir(outDir)
    doLast {
        val f = outDir.get().asFile.resolve("exoplayer-profiler-plugin.properties")
        f.parentFile.mkdirs()
        f.writeText("version=$version\n")
    }
}
sourceSets.main { resources.srcDir(generateVersionResource) }

tasks.test {
    useJUnit()
    // The tests read the repository's gradle.properties and profiler build script (lock-step check).
    systemProperty("repoRoot", rootDir.parentFile.absolutePath)
    // TestKit starts real Gradle builds; they must not need the network.
    systemProperty("gradleUserHome", gradle.gradleUserHomeDir.absolutePath)
    systemProperty("androidSdkDir", providers.environmentVariable("ANDROID_HOME").orElse(providers.environmentVariable("ANDROID_SDK_ROOT")).orElse("").get())
    maxHeapSize = "1g"
}
