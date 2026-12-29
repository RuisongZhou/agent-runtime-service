plugins {
    alias(libs.plugins.android.application)
}

// Services without business meaning. Each flavor is an independent APK for one part of the design's §20.
android {
    namespace = "dev.moss.fixture"
    compileSdk = 36
    defaultConfig {
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }
    flavorDimensions += "service"
    productFlavors {
        fun flavor(name: String, id: String = name, version: Int = 1, component: String = "FixtureService") = create(name) {
            dimension = "service"
            applicationId = "dev.moss.fixture.$id"
            versionCode = version
            versionName = "$version.0.0"
            manifestPlaceholders["component"] = "dev.moss.fixture.$component"
            manifestPlaceholders["bindPermission"] = "dev.moss.runtime.permission.BIND_AGENT_SERVICE"
        }
        flavor("alpha")
        // Compatible update of alpha with one more capability.
        flavor("alphaNext", id = "alpha", version = 2)
        flavor("beta")
        // Implements the AIDL without the SDK, so tests control every callback.
        flavor("raw", component = "RawService")
        // Declares the service ID of alpha.
        flavor("duplicate")
        flavor("broken")
        flavor("futureSpi")
        // Signed with another key by the test script.
        flavor("untrusted")
        flavor("exposed").apply { manifestPlaceholders["bindPermission"] = "" }
        // The running Service contradicts its static declaration.
        flavor("liar", component = "LiarService")
    }
}

dependencies {
    implementation(project(":service-sdk"))
    // The app with another key also calls the Runtime.
    "untrustedImplementation"(project(":client-sdk"))
    testImplementation(libs.junit)
}
