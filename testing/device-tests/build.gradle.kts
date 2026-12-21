plugins {
    alias(libs.plugins.android.library)
}

// Runs against the installed Runtime and the fixture APKs. scripts/device_tests.py prepares both.
android {
    namespace = "dev.moss.runtime.devicetests"
    compileSdk = 36
    defaultConfig {
        minSdk = 34
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

dependencies {
    androidTestImplementation(project(":client-sdk"))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext)
}
