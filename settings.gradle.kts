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

rootProject.name = "flip4-bt-bridge"

include(":shared")
// The phone build sets flip4.s26Only=true in ~/.gradle/gradle.properties to skip the Flip-side modules.
if (providers.gradleProperty("flip4.s26Only").orNull != "true") {
    include(":flip4-host")
    include(":flip4-root-daemon")
}
include(":s26-link")
include(":s26-phone")
include(":s26-messages")
