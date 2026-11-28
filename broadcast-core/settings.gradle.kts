// Construcción independiente del núcleo de protocolos (Kotlin/JVM puro).
// Se puede compilar y probar sin Android SDK:  gradle -p broadcast-core test
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositories { mavenCentral() }
}
rootProject.name = "broadcast-core"
