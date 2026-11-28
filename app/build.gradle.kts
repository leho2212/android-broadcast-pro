plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.broadcastpro.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.broadcastpro.app"
        minSdk = 26          // Android 8.0: MediaCodec/Camera2/AudioRecord modernos
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        // Bibliotecas nativas incluidas (libsrt y libuvc) para estas ABI.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    signingConfigs {
        // Firma de publicación opcional mediante variables de entorno (secretos de CI).
        val ks = System.getenv("ABP_KEYSTORE_FILE")
        if (ks != null && file(ks).exists()) {
            create("release") {
                storeFile = file(ks)
                storePassword = System.getenv("ABP_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ABP_KEY_ALIAS")
                keyPassword = System.getenv("ABP_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        jniLibs { useLegacyPackaging = true }
    }
    lint {
        abortOnError = false
    }
}

dependencies {
    implementation("com.broadcastpro:broadcast-core")
    // SRT: libsrt precompilado + enlace Kotlin (Apache-2.0 / MPL-2.0)
    // 1.10.0: la 1.10.1 exige compileSdk 37 (AAR metadata).
    implementation("io.github.thibaultbee.srtdroid:srtdroid-core:1.10.0")
    // USB UVC: libuvc/libusb + UVCCamera (Apache-2.0)
    implementation("com.herohan:UVCAndroid:1.0.13")

    // srtdroid trae androidx.core 1.17 (exige compileSdk 36); se fija la versión que
    // usa UVCAndroid (1.13.1), compatible con compileSdk 35.
    constraints {
        implementation("androidx.core:core") { version { strictly("1.13.1") } }
        implementation("androidx.core:core-ktx") { version { strictly("1.13.1") } }
    }
}
