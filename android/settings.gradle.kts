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
rootProject.name = "led-sign-bridge"
include(":app")
include(":servemark")
include(":kds")
include(":staff")
include(":tablet")
include(":unified")
include(":scout")
