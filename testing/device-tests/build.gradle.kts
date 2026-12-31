plugins {
    alias(libs.plugins.android.library)
}

val avfPayloadDir = providers.gradleProperty("avfPayloadDir")

// Runs against the installed Runtime and the fixture APKs. scripts/device_tests.py prepares both.
android {
    namespace = "com.kylinos.ai.capability.devicetests"
    compileSdk = 36
    defaultConfig {
        minSdk = 34
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // Directory with arm64-v8a/libavf_payload.so, see CONTRIBUTING.md. Without it the AVF test is skipped.
    avfPayloadDir.orNull?.let { sourceSets["androidTest"].jniLibs.directories.add(it) }
}

androidComponents {
    onVariants { variant ->
        if (avfPayloadDir.isPresent) {
            variant.androidTest?.signingConfig?.apply {
                enableV2Signing.set(true)
                enableV3Signing.set(true)
            }
        }
    }
}

dependencies {
    androidTestImplementation(project(":client-sdk"))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext)
}
