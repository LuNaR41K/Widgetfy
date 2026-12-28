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
        maven("https://jitpack.io")
        // Classic Xposed API artifacts (de.robv.android.xposed:api:82)
        maven("https://api.xposed.info/")
    }
}

rootProject.name = "WidgetBlur"
include(":app")
