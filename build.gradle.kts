plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
}

// Set -PbuildRoot=<dir> (or ORG_GRADLE_PROJECT_buildRoot) to keep build outputs on another disk.
val buildRoot = providers.gradleProperty("buildRoot").orNull

subprojects {
    if (buildRoot != null) {
        layout.buildDirectory = file("$buildRoot/${path.removePrefix(":").replace(':', '/')}")
    }
}
