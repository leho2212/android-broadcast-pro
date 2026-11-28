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

rootProject.name = "AndroidBroadcastPro"

// Núcleo de protocolos (Kotlin puro, sin dependencias de Android): RTP, SDP, RTCP,
// MPEG-TS y servidor RTSP. Es una construcción independiente para poder probarse
// en cualquier JVM con FFmpeg como receptor.
includeBuild("broadcast-core")

include(":app")
