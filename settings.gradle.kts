pluginManagement {
    // The Gradle plugin is its own build so this repository's demo can apply it from source.
    includeBuild("gradle-plugin")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "exoplayer-playback-profiler"
include(":profiler")
include(":demo")
