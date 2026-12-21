plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.moss.runtime"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.moss.runtime"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
}

dependencies {
    implementation(project(":contract"))
    testImplementation(libs.junit)
}
