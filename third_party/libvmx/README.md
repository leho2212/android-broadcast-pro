# libvmx (códec VMX de Open Media Transport)

Copia sin modificar de los archivos necesarios de **libvmx**:

* Origen: https://github.com/openmediatransport/libvmx
* Commit: `31724bb96530325a989bc157c8e07538d6f1c4db`
* Licencia: MIT (`LICENSE.txt`, Copyright (c) 2025 Open Media Transport Contributors).
* `src/sse2neon.h`: proyecto sse2neon, licencia MIT (aviso en la cabecera del archivo), incluido por libvmx.

Se compila desde el código fuente con el NDK de Android (`app/src/main/cpp/CMakeLists.txt`):

| ABI | Archivos | Notas |
|---|---|---|
| arm64-v8a | `vmxcodec.cpp`, `vmxcodec_arm.cpp` | Ruta NEON de libvmx (la misma que usa el binario oficial de macOS ARM64) |
| x86_64 | `vmxcodec.cpp`, `vmxcodec_x86.cpp`, `vmxcodec_avx2.cpp` | Para el emulador; libvmx elige AVX2 o SSE en tiempo de ejecución |
| armeabi-v7a | — | libvmx no tiene implementación para ARM de 32 bits: OMT no está disponible en esa ABI |

No se han hecho cambios en el código de libvmx. Para actualizarlo, copie los mismos archivos de un commit nuevo y
actualice este documento.
