plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.moss.runtime.console"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.moss.runtime.console"
        minSdk = 34
        targetSdk = 36
        versionCode = providers.gradleProperty("consoleVersionCode").map(String::toInt).getOrElse(3)
        versionName = "0.1.0"
    }
    buildFeatures { buildConfig = true }
}

dependencies {
    implementation(project(":contract"))
    testImplementation(libs.junit)
}
