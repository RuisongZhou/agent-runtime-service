plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

android {
    namespace = "com.example.notes"
    compileSdk = 35
    defaultConfig {
        minSdk = 34
        targetSdk = 35
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

val sdkVersion = "1.0.0-alpha.2"

dependencies {
    implementation("com.kylinos.ai.capability:service-sdk:$sdkVersion")
    implementation("com.kylinos.ai.capability:client-sdk:$sdkVersion")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
