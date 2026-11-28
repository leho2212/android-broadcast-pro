# Guía de instalación

## 1. Obtener el APK (GitHub Actions)

Cada `push` a `main` ejecuta el flujo **Compilación y pruebas** (`.github/workflows/android.yml`):

1. Pruebas del núcleo de protocolos con FFmpeg como receptor real.
2. Compilación de `AndroidBroadcastPro-debug.apk` y `AndroidBroadcastPro-release.apk` + `SHA256SUMS.txt`.

Para descargarlo: repositorio en GitHub → **Actions** → última ejecución verde → sección *Artifacts* →
`AndroidBroadcastPro-apk` (zip). Al crear una etiqueta `v1.0.0` (`git tag v1.0.0 && git push --tags`) el APK
se publica además en **Releases**.

> El APK *release* se firma con la clave de depuración salvo que configures los secretos
> `ABP_KEYSTORE_BASE64`, `ABP_KEYSTORE_PASSWORD`, `ABP_KEY_ALIAS` y `ABP_KEY_PASSWORD`
> (keystore propio en base64). Para Google Play es obligatorio usar tu propia clave.

## 2. Instalar en el teléfono

1. Requisitos: Android 8.0 (API 26) o superior. Recomendado Android 11+ con chip de gama media/alta.
2. Copia el APK al teléfono y ábrelo. Android pedirá permitir "Instalar apps desconocidas" para la app desde la que lo abras.
3. También por USB con ADB: `adb install -r AndroidBroadcastPro-release.apk`
4. Primer arranque: concede **Cámara**, **Micrófono** y **Notificaciones** (Android 13+).

## 3. Compilar en Android Studio

1. Android Studio Ladybug (2024.2) o posterior, JDK 17.
2. *File → Open* sobre la carpeta raíz del repositorio. Android Studio descargará Gradle 8.14.3, AGP 8.7.3 y el SDK 35.
3. *Run ▶* con el teléfono conectado (depuración USB activada).

Línea de comandos:

```bash
./gradlew :app:assembleDebug              # APK en app/build/outputs/apk/debug/
./gradlew -p broadcast-core test          # pruebas del núcleo (requiere ffmpeg en el PATH)
```

## 4. Capturadora USB

* El teléfono debe soportar **USB OTG (host)**. Usa un adaptador USB-C OTG o un hub USB-C con alimentación.
* Al conectar la capturadora, Android pregunta si abrir *Broadcast Pro*: marca "Usar siempre" para evitar el diálogo en cada reconexión.
* Capturadoras HDMI→USB baratas (MS2109/MS2130) suelen ofrecer 1080p30 en MJPEG; verifica los modos en la app (se registran en el log).
