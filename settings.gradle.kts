pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "agent-runtime-service"

include(":contract")
include(":service-sdk")
include(":client-sdk")
include(":runtime-service")
include(":runtime-console")
include(":testing:fixture-service")
include(":testing:device-tests")
