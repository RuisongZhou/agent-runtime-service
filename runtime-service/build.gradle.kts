plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.kylinos.ai.capability"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.kylinos.ai.capability"
        minSdk = 34
        targetSdk = 36
        versionCode = providers.gradleProperty("runtimeVersionCode").map(String::toInt).getOrElse(18)
        versionName = "1.0.0-alpha.2"
        // Reported to clients and in diagnostics, so tests can prove that the Runtime was not rebuilt.
        val buildId = providers.gradleProperty("runtimeBuildId").orElse("local")
        buildConfigField("String", "BUILD_ID", "\"$versionName+${buildId.get()}\"")
    }
    buildFeatures { buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(project(":contract"))
    testImplementation(libs.junit)
}

/** The platform may depend on the contract and general libraries only, never on a Service or an SDK. */
val checkRuntimeDependencies = tasks.register("checkRuntimeDependencies") {
    description = "Fails when the Runtime links anything besides the contract and general-purpose libraries."
    val components = configurations.named("releaseRuntimeClasspath").flatMap { it.incoming.resolutionResult.rootComponent }
    val allowedProjects = setOf(":runtime-service", ":contract")
    val allowedGroups = setOf("org.jetbrains.kotlin", "org.jetbrains.kotlinx", "org.jetbrains")
    doLast {
        val seen = linkedSetOf<ResolvedComponentResult>()
        fun visit(component: ResolvedComponentResult) {
            if (!seen.add(component)) return
            component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { visit(it.selected) }
        }
        visit(components.get())
        val unexpected = seen.map { it.id }.filterNot {
            when (it) {
                is ProjectComponentIdentifier -> it.projectPath in allowedProjects
                is ModuleComponentIdentifier -> it.group in allowedGroups
                else -> false
            }
        }
        check(unexpected.isEmpty()) { "unexpected Runtime dependencies: $unexpected" }
        seen.forEach { logger.lifecycle("runtime dependency: ${it.id.displayName}") }
    }
}
tasks.named("check") { dependsOn(checkRuntimeDependencies) }
