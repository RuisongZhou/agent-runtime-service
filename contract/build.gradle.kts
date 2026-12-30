plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.kylinos.ai.capability.contract"
    compileSdk = 36
    defaultConfig { minSdk = 34 }
    buildFeatures { aidl = true }
}

dependencies {
    api(libs.serialization.json)
    testImplementation(libs.junit)
}

tasks.withType<org.gradle.api.tasks.bundling.Jar>().configureEach {
    if (name == "sourceReleaseJar") {
        inputs.property("omitAidlCommand", true)
        filteringCharset = "UTF-8"
        filesMatching("**/*.java") {
            filter { line: String -> line.takeUnless { it.startsWith(" * Using:") } }
        }
    }
}
