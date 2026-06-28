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
        maven("https://mvn.getui.com/nexus/content/repositories/releases/")
        mavenCentral()
    }
}

rootProject.name = "ethusdt-price-alert"
include(":app")
