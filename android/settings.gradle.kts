pluginManagement {
    repositories {
        google()
        // Google-Spiegel von Maven Central zuerst: Maven Central selbst antwortet GitHub-Runnern
        // oft mit HTTP 429. Inhalte werden über gradle/verification-metadata.xml (SHA-256) geprüft.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Google-Spiegel von Maven Central zuerst: Maven Central selbst antwortet GitHub-Runnern
        // oft mit HTTP 429. Inhalte werden über gradle/verification-metadata.xml (SHA-256) geprüft.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}
rootProject.name = "IPTVPlayer"
include(":app")
