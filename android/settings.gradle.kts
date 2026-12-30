val centralMirror = providers.gradleProperty("openEosCentralMirror").get()
val onGitHubActions = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"

// Gradle fetches a module's artifacts from the repository that supplied its metadata.
// Avoid hitting a throttled Central for the JAR after a successful POM request in CI.
fun RepositoryHandler.androidRepositories() {
    google()
    if (onGitHubActions) {
        maven(centralMirror)
        mavenCentral()
    } else {
        mavenCentral()
        maven(centralMirror)
    }
}

pluginManagement.repositories {
    androidRepositories()
    gradlePluginPortal()
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        androidRepositories()
    }
}

rootProject.name = "OpenEOSControl"
include(":app")
include(":camera-import-contract")
