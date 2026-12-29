plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    // From source: the root settings include the plugin build. No install or attach call in the app.
    id("com.exoplayerprofiler")
}

android {
    namespace = "com.exoplayerprofiler.demo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.exoplayerprofiler.demo"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        debug {
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The plugin adds com.exoplayerprofiler:profiler to debug builds; inside this repository that
// coordinate is this project.
configurations.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.exoplayerprofiler:profiler")).using(project(":profiler"))
    }
}

dependencies {
    // The demo calls the public API directly (session attributes, ad-break button), so it compiles against
    // the library in every build type. Instrumentation still applies to debug only.
    implementation(project(":profiler"))
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.ui)
}
