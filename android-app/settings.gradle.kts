pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

rootProject.name = "celpoint-android"

include(":core-common")
include(":core-root")
include(":core-security")
include(":feature-vault")
include(":feature-camera")
include(":feature-server")
include(":app")
