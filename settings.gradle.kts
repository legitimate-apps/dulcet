pluginManagement {
    repositories {
        google()
        // Google's copy of Maven Central, asked first: Central answers a shared build machine with 429 now and
        // then, and Gradle gives the whole build up at once. What the copy lacks comes from Central.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "Dulcet"
include(":core")
include(":core-conformance")
include(":server")
include(":dulcet-api-conformance")
include(":android:shared")
include(":android:app")
include(":android:tv")
