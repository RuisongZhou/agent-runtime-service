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
            filter { includeGroup("com.kylinos.ai.capability") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "notes"
