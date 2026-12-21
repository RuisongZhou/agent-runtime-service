plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.moss.runtime.client"
    compileSdk = 36
    defaultConfig { minSdk = 34 }

}

dependencies {
    api(project(":contract"))
    testImplementation(libs.junit)
}
