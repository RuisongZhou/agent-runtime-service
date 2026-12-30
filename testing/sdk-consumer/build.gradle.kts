plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

android {
    namespace = "dev.moss.example.consumer"
    compileSdk = 35
    defaultConfig {
        minSdk = 34
        targetSdk = 35
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

val sdkVersion: String by project

dependencies {
    implementation("agent-runtime-service:service-sdk:$sdkVersion")
    implementation("agent-runtime-service:client-sdk:$sdkVersion")
    testImplementation("junit:junit:4.13.2")
}
