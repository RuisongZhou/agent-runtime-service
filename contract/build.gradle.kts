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

// The Binder interfaces may only grow at the end. The tool of the Android SDK compares them with the last release
// in api/aidl, so an added method passes, and a removed, changed or inserted one does not.
val aidlSources = fileTree("src/main/aidl") { include("**/*.aidl") }
val releasedAidl = layout.projectDirectory.dir("api/aidl")
val aidlTool = androidComponents.sdkComponents.aidl.flatMap { it.executable }

val currentAidl = tasks.register<Exec>("currentAidl") {
    val output = layout.buildDirectory.dir("api/aidl")
    inputs.files(aidlSources, aidlTool)
    outputs.dir(output)
    val arguments = listOf("--structured", "--dumpapi", "--out=${output.get()}", "-I", file("src/main/aidl").path)
    val files = aidlSources.files.map(File::getPath).sorted()
    commandLine(listOf(aidlTool.get().asFile.path) + arguments + files)
}
tasks.register<Exec>("checkAidl") {
    dependsOn(currentAidl)
    commandLine(aidlTool.get().asFile, "--structured", "--checkapi=compatible", releasedAidl, currentAidl.get().outputs.files.singleFile)
}
tasks.register<Sync>("updateAidl") {
    from(currentAidl)
    into(releasedAidl)
}
