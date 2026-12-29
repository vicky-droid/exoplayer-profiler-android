plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
}

// JitPack runs `publishToMavenLocal` on this build. The plugin is an included build, so forward it:
// one tag publishes the library and the plugin together, at the same version.
tasks.register("publishToMavenLocal") {
    dependsOn(gradle.includedBuild("gradle-plugin").task(":publishToMavenLocal"))
}
