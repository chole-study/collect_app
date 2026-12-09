pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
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

rootProject.name = "ring_collect_app"

include(":app")
include(":core:model")
include(":core:db")
include(":core:ble")
include(":core:sync")
include(":source:ouracapture")
include(":ring:oura")
include(":ring:xalgo")
include(":feature:export")
include(":feature:metrics")
include(":core:session")
include(":feature:sleep")
include(":feature:exercise")
include(":feature:cycle")
include(":testing:replay")
