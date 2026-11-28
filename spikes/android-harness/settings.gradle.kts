// Spike harness: a minimal app that runs the loader under the real app security domain
// (untrusted_app), which `adb shell` does not. Throwaway tooling for M0; not the product app.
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
rootProject.name = "lampara-spike-harness"
include(":app")
