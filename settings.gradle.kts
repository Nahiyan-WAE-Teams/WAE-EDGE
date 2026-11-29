pluginManagement {
    repositories {
        // Google-hosted Maven Central mirror reduces pressure on shared CI egress.
        maven { url = uri("https://maven-central-eu.storage-download.googleapis.com/maven2/") }
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://maven-central-eu.storage-download.googleapis.com/maven2/") }
        google()
        mavenCentral()
    }
}
rootProject.name = "WAE-edge"
include(":app")
