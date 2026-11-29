# Dependencias y licencias

| Componente | Versión | Uso | Licencia |
|---|---|---|---|
| Kotlin stdlib | 2.1.21 | Lenguaje | Apache-2.0 |
| Android Gradle Plugin | 8.7.3 | Compilación | Apache-2.0 |
| srtdroid-core (io.github.thibaultbee.srtdroid) | 1.10.0 | Enlace Kotlin + `libsrtdroid.so` | Apache-2.0 |
| libsrt (Haivision), incluida en srtdroid | según srtdroid 1.10.0 | Protocolo SRT | MPL-2.0 |
| Biblioteca criptográfica incluida por srtdroid para AES | según srtdroid | Cifrado SRT | Ver el repositorio de srtdroid |
| UVCAndroid (com.herohan) | 1.0.13 | Captura USB UVC | Apache-2.0 |
| libuvc (incluida) | — | UVC | BSD-3-Clause |
| libusb 1.0 (incluida, `libusb1.0.so`) | — | Acceso USB | **LGPL-2.1**: se enlaza dinámicamente; debe citarse y permitir sustituirla |
| libjpeg-turbo (incluida) | 2.1.2 | Decodificación MJPEG | IJG + BSD-3-Clause + zlib |
| NDI SDK para Android (Vizrt), `libndi.so` | la del enlace `NDI_SDK_URL` | Salida NDI | Licencia propietaria del NDI SDK: se redistribuye solo la biblioteca de ejecución dentro del APK; el SDK no se publica en el repositorio. NDI® es marca registrada de Vizrt NDI AB |
| libyuv (incluida) | — | Conversión de color | BSD-3-Clause |
| libvmx (Open Media Transport Contributors), en `third_party/libvmx` | commit `31724bb` | Códec VMX de la salida OMT (`libabp_omt.so`, arm64-v8a y x86_64) | MIT; sin modificaciones; aviso en `third_party/libvmx/LICENSE.txt` |
| sse2neon.h (incluido en libvmx) | el de libvmx | SSE → NEON en ARM64 | MIT |
| Emisor OMT en Kotlin (`broadcast-core/.../omt`) | — | Transporte OMT | Port propio basado en libomtnet (MIT, commit `27aa7ee`); se conserva la atribución en los archivos |
| libomtnet + .NET 8 (solo CI, `ci/omt-tool`) | commit `27aa7ee` | Receptor OMT oficial para las pruebas; **no va en el APK** | MIT |
| AndroidX core/appcompat (transitivas de las anteriores) | — | — | Apache-2.0 |
| hutool-core (transitiva de UVCAndroid) | 5.8.35 | Utilidades | MulanPSL-2.0 |
| Código propio (núcleo RTP/RTSP/MPEG-TS, app) | 1.0.0 | — | Define tú la licencia del repositorio |

Sin GStreamer ni FFmpeg dentro de la app (FFmpeg solo se usa en CI como receptor de pruebas).
NDI SDK: no incluido en el repositorio (ver GUIA_NDI.md).
OMT: todos los componentes son MIT y redistribuibles; al distribuir el APK incluya el aviso de `third_party/libvmx/LICENSE.txt`
(ver GUIA_OMT.md).

Obligaciones prácticas al distribuir el APK: incluir los avisos de licencia (Apache-2.0 NOTICE, MPL-2.0 para
libsrt con enlace a su código fuente, LGPL-2.1 para libusb con enlace a su código y posibilidad de reemplazarla).
Recomendado añadir una pantalla «Licencias» antes de publicar en tiendas.
