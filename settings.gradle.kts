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
    }
}

rootProject.name = "SloiMap"
include(":app")
include(":extensions:wind", ":extensions:skate")

// The renderer comparison is independent of the offline production build.
if (providers.gradleProperty("sloiNativeLab").orNull == "true") include(":native-map")
