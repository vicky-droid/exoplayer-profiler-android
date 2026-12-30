package com.exoplayerprofiler.gradle

import java.io.File
import java.util.Properties
import java.util.zip.ZipFile
import org.gradle.testkit.runner.GradleRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * Builds a tiny Android app with the plugin applied, offline. The profiler library is replaced by a
 * stub jar in a local Maven repository, so the test needs only the plugin, AGP and Media3 from the
 * Gradle cache. Debug must carry the hooks and the library; release must carry neither.
 */
class TestKitTest {

    @get:Rule val tmp = TemporaryFolder()

    private val repoRoot = File(System.getProperty("repoRoot")!!)

    private fun sdkDir(): String? {
        System.getProperty("androidSdkDir")?.takeIf { it.isNotEmpty() }?.let { return it }
        val lp = File(repoRoot, "local.properties")
        if (!lp.exists()) return null
        return Properties().apply { lp.inputStream().use { load(it) } }.getProperty("sdk.dir")
    }

    private fun writeStubLibrary(repo: File, version: String) {
        val dir = File(repo, "com/exoplayerprofiler/profiler/$version").apply { mkdirs() }
        File(dir, "profiler-$version.pom").writeText(
            """<project><modelVersion>4.0.0</modelVersion><groupId>com.exoplayerprofiler</groupId>
               <artifactId>profiler</artifactId><version>$version</version><packaging>jar</packaging></project>""",
        )
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/exoplayerprofiler/ExoPlayerProfiler", null, "java/lang/Object", null)
        for ((name, desc) in listOf(
            "onBuilderContext" to "(Landroid/content/Context;)V",
            "onPlayerBuilt" to "(Landroidx/media3/exoplayer/ExoPlayer;)V",
            "observeAds" to "(Ljava/lang/Object;)V",
        )) {
            val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, desc, null, null)
            mv.visitCode(); mv.visitInsn(Opcodes.RETURN); mv.visitMaxs(0, 1); mv.visitEnd()
        }
        for (name in listOf("wrapAdEventListener", "wrapAdErrorListener")) {
            val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "(Ljava/lang/Object;)Ljava/lang/Object;", null, null)
            mv.visitCode(); mv.visitVarInsn(Opcodes.ALOAD, 0); mv.visitInsn(Opcodes.ARETURN); mv.visitMaxs(1, 1); mv.visitEnd()
        }
        cw.visitEnd()
        java.util.zip.ZipOutputStream(File(dir, "profiler-$version.jar").outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("com/exoplayerprofiler/ExoPlayerProfiler.class"))
            z.write(cw.toByteArray()); z.closeEntry()
        }
    }

    private fun dexText(apk: File): String = ZipFile(apk).use { z ->
        z.entries().asSequence().filter { it.name.endsWith(".dex") }.joinToString("\n") { String(z.getInputStream(it).readBytes(), Charsets.ISO_8859_1) }
    }

    @Test
    fun `debug carries the hooks and the library, release carries neither`() {
        val sdk = sdkDir()
        assumeTrue("Android SDK not found", sdk != null && File(sdk).isDirectory)
        val version = PluginVersion.value
        val project = tmp.newFolder("app-project")
        val repo = tmp.newFolder("stub-repo")
        writeStubLibrary(repo, version)

        File(project, "local.properties").writeText("sdk.dir=$sdk\n")
        File(project, "gradle.properties").writeText("android.useAndroidX=true\norg.gradle.jvmargs=-Xmx2g\n")
        File(project, "settings.gradle").writeText(
            """
            pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
            dependencyResolutionManagement { repositories { google(); mavenCentral(); maven { url = uri("${repo.toURI()}") } } }
            rootProject.name = "tiny"
            include ":app"
            """.trimIndent(),
        )
        // AGP and the plugin under test share the buildscript classpath, so the plugin sees AGP's
        // classes (the injected TestKit classpath is a separate loader and cannot).
        val pluginClasspath = PluginTest::class.java.getResourceAsStream("/plugin-under-test-metadata.properties")!!.use {
            Properties().apply { load(it) }.getProperty("implementation-classpath")
        }.split(File.pathSeparator).filter { it.isNotEmpty() }
        val files = pluginClasspath.joinToString(", ") { "\"" + it.replace("\\", "/") + "\"" }
        File(project, "build.gradle").writeText(
            """
            buildscript {
                repositories { google(); mavenCentral() }
                dependencies {
                    classpath "com.android.tools.build:gradle:8.13.2"
                    classpath files($files)
                }
            }
            """.trimIndent(),
        )
        val app = File(project, "app").apply { mkdirs() }
        File(app, "build.gradle").writeText(
            """
            apply plugin: "com.android.application"
            apply plugin: "com.exoplayerprofiler"
            android {
                buildTypes {
                    release { minifyEnabled true; proguardFiles getDefaultProguardFile("proguard-android-optimize.txt"), "rules.pro" }
                    staging { debuggable false }
                }
                namespace "tiny.app"
                compileSdk 36
                defaultConfig { minSdk 24; targetSdk 36 }
                compileOptions { sourceCompatibility JavaVersion.VERSION_17; targetCompatibility JavaVersion.VERSION_17 }
            }
            exoPlayerProfiler {
                excludeCallers.add("tiny.app.Thumbs")
                enabledBuildTypes.add("staging")
            }
            dependencies {
                implementation "androidx.media3:media3-exoplayer:1.11.0"
                // Like a library compiled against the profiler: release must still shrink without the library.
                compileOnly "com.exoplayerprofiler:profiler:$version"
                compileOnly("com.google.ads.interactivemedia.v3:interactivemedia:3.40.0") { transitive = false }
            }
            """.trimIndent(),
        )
        File(app, "src/main/AndroidManifest.xml").also { it.parentFile.mkdirs() }.writeText(
            """<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application/></manifest>""",
        )
        val srcDir = File(app, "src/main/java/tiny/app").apply { mkdirs() }
        File(srcDir, "Main.java").writeText(
            """
            package tiny.app;
            import android.content.Context;
            import androidx.media3.exoplayer.ExoPlayer;
            import com.google.ads.interactivemedia.v3.api.AdEvent;
            import com.google.ads.interactivemedia.v3.api.AdsManager;
            public class Main {
                public ExoPlayer main(Context c) { return new ExoPlayer.Builder(c).build(); }
                public ExoPlayer custom(Context c) {
                    return new ExoPlayer.Builder(c, new androidx.media3.exoplayer.DefaultRenderersFactory(c)).build();
                }
                public void ads(AdsManager m, AdEvent.AdEventListener l) { m.addAdEventListener(l); }
            }
            """.trimIndent(),
        )
        // Uses only a non-default constructor, so its context hook can come from nowhere else.
        File(project, "app/src/main/java/tiny/app/Generic.java").writeText(
            """
            package tiny.app;
            import android.content.Context;
            import androidx.media3.exoplayer.DefaultRenderersFactory;
            import androidx.media3.exoplayer.ExoPlayer;
            public class Generic {
                public ExoPlayer make(Context c) { return new ExoPlayer.Builder(c, new DefaultRenderersFactory(c)).build(); }
            }
            """.trimIndent(),
        )
        File(app, "rules.pro").writeText("-keep class tiny.app.LibraryLike { *; }\n-keep class tiny.app.Main { *; }\n")
        File(srcDir, "LibraryLike.java").writeText(
            """
            package tiny.app;
            public class LibraryLike {
                public void use() { com.exoplayerprofiler.ExoPlayerProfiler.observeAds(null); }
            }
            """.trimIndent(),
        )
        File(srcDir, "Thumbs.java").writeText(
            """
            package tiny.app;
            import android.content.Context;
            import androidx.media3.exoplayer.ExoPlayer;
            public class Thumbs {
                public ExoPlayer thumb(Context c) { return new ExoPlayer.Builder(c).build(); }
            }
            """.trimIndent(),
        )

        val result = GradleRunner.create()
            .withProjectDir(project)
            // The real Gradle user home, so the build resolves AGP and Media3 from the existing offline cache.
            .withTestKitDir(File(System.getProperty("gradleUserHome")!!))
            .withArguments("--offline", "--stacktrace", ":app:assembleDebug", ":app:assembleRelease", ":app:assembleStaging")
            .forwardOutput()
            .build()
        assertTrue(result.output, result.output.contains("BUILD SUCCESSFUL"))

        val debugApk = File(app, "build/outputs/apk/debug/app-debug.apk")
        val releaseApk = File(app, "build/outputs/apk/release/app-release-unsigned.apk")
        assertTrue(debugApk.exists())
        assertTrue(releaseApk.exists())

        fun configAsset(apk: File): Properties = ZipFile(apk).use { z ->
            Properties().apply { z.getInputStream(z.getEntry("assets/exoplayer_profiler.properties")).use { load(it) } }
        }
        val stagingApk = File(app, "build/outputs/apk/staging/app-staging-unsigned.apk")
        assertTrue("opted-in staging has the hooks", dexText(stagingApk).contains("onPlayerBuilt"))
        assertEquals("true", configAsset(stagingApk).getProperty("optedIn"))
        assertEquals("false", configAsset(debugApk).getProperty("optedIn"))

        val debug = dexText(debugApk)
        assertTrue("debug has the player hook", debug.contains("onPlayerBuilt"))
        assertTrue("debug has the context hook", debug.contains("onBuilderContext"))
        // observeAds survives in the dex through LibraryLike's own call; the woven ads hook is the wrap.
        assertTrue("debug has the ads hook", debug.contains("wrapAdEventListener"))
        assertTrue("debug has the library", debug.contains("Lcom/exoplayerprofiler/ExoPlayerProfiler;"))
        ZipFile(debugApk).use { assertTrue("debug has the config asset", it.getEntry("assets/exoplayer_profiler.properties") != null) }

        // Per class: the transformed Main has the player, context and ads hooks; the excluded Thumbs only the context hook.
        fun transformed(name: String): String = File(app, "build/intermediates/classes/debug").walkTopDown()
            .first { it.isFile && it.name == "$name.class" && it.path.contains("transform") }.readText(Charsets.ISO_8859_1)
        val main = transformed("Main")
        assertTrue(main.contains("onPlayerBuilt") && main.contains("wrapAdEventListener") && main.contains("onBuilderContext"))
        assertFalse("woven registrations wrap in place, they do not append a profiler listener", main.contains("observeAds"))
        assertTrue("a RenderersFactory constructor gives the context", transformed("Generic").contains("onBuilderContext"))
        val thumbs = transformed("Thumbs")
        assertFalse("excluded caller has no player hook", thumbs.contains("onPlayerBuilt"))
        assertTrue(thumbs.contains("onBuilderContext"))

        val release = dexText(releaseApk)
        // LibraryLike keeps its own reference to the library (like a library compiled against it), so only the
        // woven calls are searched for: none of them may appear in release.
        for (hook in listOf("onPlayerBuilt", "onBuilderContext", "wrapAdEventListener", "wrapAdErrorListener")) {
            assertFalse("release has no $hook", release.contains(hook))
        }
        ZipFile(releaseApk).use { assertTrue("release has no config asset", it.getEntry("assets/exoplayer_profiler.properties") == null) }
    }
}
