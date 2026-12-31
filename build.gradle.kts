import com.android.build.api.dsl.LibraryExtension
import kotlinx.validation.KotlinApiBuildTask
import kotlinx.validation.KotlinApiCompareTask
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.api.validator) apply false
}

val sdkVersion = "1.0.0-alpha.2"
val projectUrl = "https://github.com/RuisongZhou/agent-runtime-service"
val sdkRepository = layout.buildDirectory.dir("sdk-maven/$sdkVersion")
val sdkZip = tasks.register<Zip>("sdkZip") {
    archiveFileName = "agent-runtime-sdk-$sdkVersion.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
    from(sdkRepository) { into("maven") }
    from("LICENSE")
}

tasks.register<Zip>("notesZip") {
    archiveFileName = "notes-example.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
    into("notes") {
        from("LICENSE", "THIRD_PARTY_NOTICES")
        from("examples/notes") {
            include(".gitignore", "README.md", "build.gradle.kts", "settings.gradle.kts", "gradle.properties")
            include("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties")
            include("src/**")
            filesMatching("gradlew") { permissions { unix("755") } }
        }
    }
}

val internalApi = "com.kylinos.ai.capability.contract.InternalCapabilityApi"
val apiReader = configurations.create("apiReader") {
    isCanBeConsumed = false
    defaultDependencies {
        add(project.dependencies.create("org.ow2.asm:asm-tree:9.8"))
        add(project.dependencies.create("org.jetbrains.kotlin:kotlin-metadata-jvm:2.2.10"))
    }
}

configure(listOf(project(":contract"), project(":service-sdk"), project(":client-sdk"))) {
    group = "com.kylinos.ai.capability"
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
                pom {
                    url.set(projectUrl)
                    licenses {
                        license {
                            name.set("Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                            distribution.set("repo")
                        }
                    }
                    scm {
                        url.set(projectUrl)
                        connection.set("scm:git:$projectUrl.git")
                    }
                }
                afterEvaluate { from(components["release"]) }
            }
        }
    }
    // What apps can use, compared with the snapshot in api/. The plugin itself does not know this Android plugin.
    val currentApi = tasks.register<KotlinApiBuildTask>("currentApi") {
        inputClassesDirs.from(provider { tasks.named<KotlinJvmCompile>("compileReleaseKotlin").flatMap { it.destinationDirectory } })
        inputDependencies.from(provider { tasks.named<KotlinJvmCompile>("compileReleaseKotlin").map { it.libraries } })
        nonPublicMarkers.add(internalApi)
        runtimeClasspath.from(apiReader)
        outputApiFile = layout.buildDirectory.file("api/${project.name}.api")
    }
    tasks.register<KotlinApiCompareTask>("checkApi") {
        projectApiFile = layout.projectDirectory.file("api/${project.name}.api")
        generatedApiFile = currentApi.flatMap { it.outputApiFile }
    }
    tasks.register<Copy>("updateApi") {
        from(currentApi)
        into("api")
    }
    val publishTask = "$path:publishReleasePublicationToOfflineRepository"
    sdkZip.configure { dependsOn(publishTask) }
}

// Set -PbuildRoot=<dir> (or ORG_GRADLE_PROJECT_buildRoot) to keep build outputs on another disk.
val buildRoot = providers.gradleProperty("buildRoot").orNull

subprojects {
    // Everything built here belongs together. Apps see the same types without this and cannot use the marked ones.
    tasks.withType<KotlinJvmCompile>().configureEach {
        compilerOptions.optIn.add(internalApi)
    }
    if (buildRoot != null) {
        layout.buildDirectory = file("$buildRoot/${path.removePrefix(":").replace(':', '/')}")
    }
}
