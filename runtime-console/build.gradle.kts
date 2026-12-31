plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.kylinos.ai.capability.console"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.kylinos.ai.capability.console"
        minSdk = 34
        targetSdk = 36
        versionCode = providers.gradleProperty("consoleVersionCode").map(String::toInt).getOrElse(8)
        versionName = "0.6.0"
    }
    buildFeatures { buildConfig = true }
}

dependencies {
    implementation(project(":contract"))
    testImplementation(libs.junit)
}
