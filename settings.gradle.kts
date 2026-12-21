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
rootProject.name = "AutoSwitch"
include(":app")

// Wireless debugging (ADB) client used by the built-in helper. See third_party/README.md.
include(":libadb", ":spake2")
project(":libadb").projectDir = file("third_party/libadb")
project(":spake2").projectDir = file("third_party/spake2")
