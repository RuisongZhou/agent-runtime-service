pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven(rootDir.resolve("maven")) }
            filter { includeGroup("agent-runtime-service") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "sdk-consumer"
