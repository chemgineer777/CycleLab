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

rootProject.name = "CycleLab"

// Pure-Kotlin analytics engine (FIT parsing + all the sports-science maths). No Android deps.
include(":core")
// Command-line runner for the engine: point it at a Garmin export folder and get a report.
include(":cli")

// The Android app needs an Android SDK. Skip it when none is configured so the
// engine and CLI can still be built/tested on a plain JVM machine or CI box.
val hasAndroidSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
if (hasAndroidSdk) include(":app")
