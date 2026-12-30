import com.android.build.api.dsl.LibraryExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
}

val sdkVersion = "0.7.0"
val sdkRepository = layout.buildDirectory.dir("sdk-maven/$sdkVersion")
val sdkZip = tasks.register<Zip>("sdkZip") {
    archiveFileName = "agent-runtime-sdk-$sdkVersion.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
    from(sdkRepository) { into("maven") }
}

configure(listOf(project(":contract"), project(":service-sdk"), project(":client-sdk"))) {
    group = "agent-runtime-service"
    version = sdkVersion
    apply(plugin = "maven-publish")
    plugins.withId("com.android.library") {
        extensions.configure<LibraryExtension> {
            defaultConfig.aarMetadata.minCompileSdk = 35
            publishing.singleVariant("release") { withSourcesJar() }
        }
        dependencies.add("api", "org.jetbrains.kotlin:kotlin-stdlib:2.0.21")
        tasks.withType<KotlinJvmCompile>().configureEach {
            compilerOptions {
                languageVersion.set(KotlinVersion.KOTLIN_2_0)
                apiVersion.set(KotlinVersion.KOTLIN_2_0)
            }
        }
        extensions.configure<PublishingExtension> {
            repositories.maven {
                name = "offline"
                url = sdkRepository.get().asFile.toURI()
            }
            publications.create<MavenPublication>("release") {
                afterEvaluate { from(components["release"]) }
            }
        }
    }
    val publishTask = "$path:publishReleasePublicationToOfflineRepository"
    sdkZip.configure { dependsOn(publishTask) }
}

// Set -PbuildRoot=<dir> (or ORG_GRADLE_PROJECT_buildRoot) to keep build outputs on another disk.
val buildRoot = providers.gradleProperty("buildRoot").orNull

subprojects {
    if (buildRoot != null) {
        layout.buildDirectory = file("$buildRoot/${path.removePrefix(":").replace(':', '/')}")
    }
}
