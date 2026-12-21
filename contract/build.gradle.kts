plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.moss.runtime.contract"
    compileSdk = 36
    defaultConfig { minSdk = 34 }
    buildFeatures { aidl = true }
}

dependencies {
    api(libs.serialization.json)
    testImplementation(libs.junit)
}
