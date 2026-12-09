plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// NDI: solo se compila si el SDK está presente fuera del repositorio (CI: secreto NDI_SDK_URL → ci/fetch_ndi_sdk.sh).
// Sin SDK, el APK se genera sin NDI y la app lo muestra como «no disponible en esta compilación».
val ndiInclude: String? = (System.getenv("NDI_INCLUDE_DIR") ?: findProperty("ndiIncludeDir") as String?)
    ?.takeIf { file("$it/Processing.NDI.Lib.h").exists() }
val ndiLibDir: String? = (System.getenv("NDI_LIB_DIR") ?: findProperty("ndiLibDir") as String?)
    ?.takeIf { file(it).isDirectory }
val appAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val ndiAbis: List<String> = if (ndiInclude != null && ndiLibDir != null)
    appAbis.filter { file("$ndiLibDir/$it/libndi.so").exists() } else emptyList()
val ndiEnabled = ndiAbis.isNotEmpty()
if (ndiEnabled) logger.lifecycle("NDI activado para: $ndiAbis") else logger.lifecycle("NDI desactivado (SDK no presente)")

android {
    namespace = "com.broadcastpro.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.broadcastpro.app"
        minSdk = 26          // Android 8.0: MediaCodec/Camera2/AudioRecord modernos
        targetSdk = 35
        // En la CI cada compilación sube de versión (número de ejecución), para distinguir los APK dentro de la app.
        val ciRun = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        val ciSha = System.getenv("ABP_COMMIT")?.take(7)
        versionCode = ciRun ?: 1
        versionName = if (ciRun != null) "1.0.$ciRun" + (ciSha?.let { " ($it)" } ?: "") else "1.0.0-local"
        // Bibliotecas nativas incluidas (libsrt y libuvc) para estas ABI.
        // Con NDI solo se generan las ABI para las que el SDK trae libndi.so.
        ndk { abiFilters += if (ndiEnabled) ndiAbis else appAbis }
        buildConfigField("boolean", "NDI_ENABLED", ndiEnabled.toString())
        // Código nativo: libvmx para OMT (siempre) y el puente NDI (solo con SDK).
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
                if (ndiEnabled) arguments += listOf("-DNDI_INCLUDE_DIR=$ndiInclude", "-DNDI_LIB_DIR=$ndiLibDir")
            }
        }
    }

    buildFeatures { buildConfig = true }

    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    if (ndiEnabled) {
        // libndi.so se empaqueta desde la carpeta del SDK descargado (nunca desde el repositorio).
        sourceSets["main"].jniLibs.srcDir(ndiLibDir!!)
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
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += listOf("**/libndi.so", "**/libc++_shared.so")
        }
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
