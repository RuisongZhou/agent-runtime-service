plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.moss.fixture"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.moss.fixture"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }
}

dependencies {
    implementation(project(":service-sdk"))
    testImplementation(libs.junit)
}
