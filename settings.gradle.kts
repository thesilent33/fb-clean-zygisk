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

rootProject.name = "fb-clean-zygisk"

include(":common")

fun hasAndroidSdk(): Boolean {
    if (!System.getenv("ANDROID_HOME").isNullOrBlank()) return true
    if (!System.getenv("ANDROID_SDK_ROOT").isNullOrBlank()) return true
    val localProps = file("local.properties")
    if (localProps.exists() && localProps.readText().contains("sdk.dir=")) return true
    return false
}

if (hasAndroidSdk()) {
    include(":dex-payload")
    include(":native-zygisk")
} else {
    println("[fb-clean-zygisk] Android SDK not detected locally; enabling :common JVM module only (full build runs in GitHub Actions CI).")
}
