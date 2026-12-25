pluginManagement {
    repositories {
        // Google's mirror of Maven Central: avoids Maven Central's per-IP rate limits on shared CI hosts.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "android-media-backup"

include(":core", ":s3", ":probe")
