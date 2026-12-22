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
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralMirror"
        }
        mavenCentral()
        // Exclude Kotlin plugin markers from the plugin portal so they resolve only from Maven
        // Central (or its mirror) above. The plugin portal serves its own, different bytes for
        // the same marker coordinates (org.jetbrains.kotlin.plugin.compose), which would flip
        // checksum verification. Filtering the portal (rather than using exclusiveContent on the
        // mirror/Central) keeps the mirror serving all other plugin-classpath dependencies too.
        gradlePluginPortal {
            content {
                excludeGroupByRegex("org\\.jetbrains\\.kotlin.*")
            }
        }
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
