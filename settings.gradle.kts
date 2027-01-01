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
        maven("https://www.jitpack.io")
    }
}
rootProject.name = "tachirust-anime-extensions"
include(":lib-anime")
include(":src:id:samehadaku")
include(":src:id:oploverz")
include(":src:id:animeindo")
include(":src:id:minioppai")
