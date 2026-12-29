pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
    versionCatalogs {
        // One catalog for the library and the plugin.
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "gradle-plugin"
