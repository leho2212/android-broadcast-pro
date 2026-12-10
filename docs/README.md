# Documentación de Android Broadcast Pro

| # | Entregable | Documento |
|---|------------|-----------|
| 1–2 | Proyecto Android Studio y código fuente | Raíz del repositorio (`app/`, `broadcast-core/`) |
| 3 | APK instalable | GitHub Actions → artefacto `AndroidBroadcastPro-apk` (ver [INSTALACION.md](INSTALACION.md)) |
| 4 | Arquitectura técnica | [ARQUITECTURA.md](ARQUITECTURA.md) |
| 5 | Guía de instalación | [INSTALACION.md](INSTALACION.md) |
| 6 | Manual de usuario | [MANUAL_USUARIO.md](MANUAL_USUARIO.md) |
| 7 | Manual de configuración de vMix | [GUIA_VMIX.md](GUIA_VMIX.md) |
| 8 | Configuración SDP | [CONFIGURACION_SDP.md](CONFIGURACION_SDP.md) |
| 9 | Configuración de SRT | [GUIA_SRT.md](GUIA_SRT.md) |
| 9b | YouTube y Facebook en horizontal, TikTok e Instagram en vertical (RTMP/RTMPS) | [GUIA_PLATAFORMAS.md](GUIA_PLATAFORMAS.md) |
| 9c | Gráficos sobre la imagen | [GUIA_GRAFICOS.md](GUIA_GRAFICOS.md) |
| 9d | STANDBY / EN VIVO, dos fuentes (USB-C + cámara) y PiP | [GUIA_PRODUCCION.md](GUIA_PRODUCCION.md) |
| 10 | Guía de NDI | [GUIA_NDI.md](GUIA_NDI.md) |
| 10b | Guía de OMT (Open Media Transport) | [GUIA_OMT.md](GUIA_OMT.md) |
| 11 | Guía de RTSP | [GUIA_RTSP.md](GUIA_RTSP.md) |
| 12 | Requisitos de red | [REQUISITOS_RED.md](REQUISITOS_RED.md) |
| 13 | Solución de errores | [SOLUCION_ERRORES.md](SOLUCION_ERRORES.md) |
| 14 | Dependencias y licencias | [DEPENDENCIAS_Y_LICENCIAS.md](DEPENDENCIAS_Y_LICENCIAS.md) |
| 15 | Procedimiento de actualización | [ACTUALIZACIONES.md](ACTUALIZACIONES.md) |
| — | Plan de pruebas y resultados | [PLAN_DE_PRUEBAS.md](PLAN_DE_PRUEBAS.md) |

## Estado de la versión 1.0 (lectura obligatoria)

| Función | Estado |
|---------|--------|
| RTP/UDP + SDP, MPEG-TS, servidor RTSP (TCP y UDP) | Implementado y **probado de extremo a extremo** contra FFmpeg en CI |
| SRT (Caller / Listener / Rendezvous, cifrado AES, reconexión) | Implementado con libsrt real; **pendiente de validación física** (requiere teléfono y receptor) |
| Cámara integrada (Camera2), USB UVC, H.264/AAC por hardware | Implementado; compila contra Android 15; **pendiente de validación física** |
| Recepción en vMix (cualquier protocolo) | **No comprobado**: no hay vMix en el entorno de desarrollo. Ver GUIA_VMIX.md |
| NDI | Implementado con el NDI SDK; se incluye solo si CI descarga el SDK (secreto `NDI_SDK_URL`). Recepción en vMix **pendiente de validación física**. Ver GUIA_NDI.md |
| OMT (Open Media Transport) | Implementado (emisor en Kotlin + libvmx con el NDK, DNS-SD); probado en CI contra el **receptor oficial libomtnet**. Teléfonos de 64 bits. Recepción en vMix **pendiente de validación física**. Ver GUIA_OMT.md |
| Plataformas RTMP/RTMPS (YouTube, Facebook en 16:9; TikTok, Instagram en 9:16; varias a la vez) | Implementado y **probado contra FFmpeg** (RTMP y RTMPS) y en el emulador (16:9 + 9:16 simultáneos); publicación en cada plataforma y dos codificadores en un teléfono real **pendientes de validación real**. Ver GUIA_PLATAFORMAS.md |
| Gráficos sobre la imagen (logo, rótulo, reloj, marcador) | Compuestos con OpenGL antes del codificador; presencia en el vídeo comprobada en el emulador; rendimiento **pendiente de validación física**. Ver GUIA_GRAFICOS.md |
| STANDBY / EN VIVO, Fuente 1 (USB-C) + Fuente 2 (cámara) y PiP | Compuestos con OpenGL antes del codificador, sin cortar la transmisión; probado en el emulador con dos señales de prueba. Capturadora UVC + cámara reales **pendientes de validación física**. Ver GUIA_PRODUCCION.md |
| 4K y 50/60 FPS | Solo se ofrecen si cámara **y** codificador del teléfono los anuncian; su estabilidad debe comprobarse en cada modelo |
