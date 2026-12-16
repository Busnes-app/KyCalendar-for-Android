pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Maven Central is read first through Google's mirror of it: Central rate-limits shared CI
        // runners (HTTP 429), and after one refusal Gradle disables the repository for the whole
        // build. The mirror serves Central's own bytes, and gradle/verification-metadata.xml checks
        // every one, so it can't substitute content. Central itself stays as the fallback.
        val centralMirror = maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralMirror"
        }
        val central = mavenCentral()
        // Kotlin plugin markers come from Maven Central (or its mirror) only. The plugin portal
        // serves its own, different bytes for the same marker coordinates
        // (org.jetbrains.kotlin.plugin.compose), so letting it answer made verification flip.
        exclusiveContent {
            forRepositories(centralMirror, central)
            filter { includeGroupByRegex("org\\.jetbrains\\.kotlin.*") }
        }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Maven Central through its mirror first, then Central itself (see pluginManagement).
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
    }
}

rootProject.name = "KyCalendar-for-Android"
include(":app")
