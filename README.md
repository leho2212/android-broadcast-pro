# Android Broadcast Pro

Aplicación Android (Kotlin) que convierte un teléfono en una cámara de transmisión IP para **vMix**.
Fuentes: cámara integrada (Camera2) y capturadoras/cámaras **USB UVC**. Salidas: **SRT** (MPEG-TS),
**RTP/UDP con SDP**, **servidor RTSP** y **plataformas por RTMP/RTMPS** (YouTube, Facebook, TikTok; varias a la vez, ver `docs/GUIA_PLATAFORMAS.md`). **NDI** se incluye cuando el APK se compila con el NDI SDK (ver `docs/GUIA_NDI.md`). NDI® es una marca registrada de Vizrt NDI AB.

La documentación completa está en [`docs/`](docs/README.md).

## Estado de verificación

- **Verificado automáticamente en cada cambio** (GitHub Actions): núcleo de protocolos contra FFmpeg; compilación del APK
  y lint; y la **app real en un emulador Android 13** transmitiendo su señal de prueba por **RTSP, SRT y RTP**, recibida
  y decodificada por FFmpeg (detalle en [`docs/PLAN_DE_PRUEBAS.md`](docs/PLAN_DE_PRUEBAS.md), A-14 a A-17).
- **Pendiente de validación física**: cámara real y capturadoras USB, recepción en **vMix**, 4K, 60 FPS, temperatura y
  batería. Nada de esto se da por bueno hasta probarlo en un teléfono.
