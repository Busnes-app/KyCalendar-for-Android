pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Kotlin plugin markers come from Maven Central only. The plugin portal serves its own,
        // different bytes for the same marker coordinates (org.jetbrains.kotlin.plugin.compose),
        // so letting either repository answer made dependency verification flip between builds.
        exclusiveContent {
            forRepository { mavenCentral() }
            filter { includeGroupByRegex("org\\.jetbrains\\.kotlin.*") }
        }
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

rootProject.name = "KyCalendar-for-Android"
include(":app")
