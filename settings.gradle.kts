pluginManagement {
    repositories {
        google()
        // Maven Central mirror (Google Cloud): repo1.maven.org rate-limits the build workspace
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral(); gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}
rootProject.name = "JellyBot"
include(":app")
