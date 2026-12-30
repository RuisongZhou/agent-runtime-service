plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.kylinos.ai.capability.service"
    compileSdk = 36
    defaultConfig { minSdk = 34 }

}

dependencies {
    api(project(":contract"))
    testImplementation(libs.junit)
}
