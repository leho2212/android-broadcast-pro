# Arquitectura técnica

## Vista general

```
 ┌──────────────┐   ┌──────────────────┐
 │ Camera Engine│   │ USB Capture Eng. │  (fuentes: entregan a Surfaces)
 │  (Camera2)   │   │ (UVCAndroid/UVC) │
 └──────┬───────┘   └────────┬─────────┘
        │ Surface de vista previa + Surface de entrada del codificador
        ▼                    ▼
 ┌────────────────────────────────────┐      ┌──────────────────┐
 │ Video Encoder (MediaCodec H.264 HW)│      │ Audio Engine     │
 │ sin B-frames, CBR, GOP, IDR a pedido│      │ AudioRecord+AAC  │
 └──────────────┬─────────────────────┘      └────────┬─────────┘
                │ EncodedFrame (Annex B / AAC crudo, reloj común µs)
                ▼                                     ▼
          ┌──────────────────────── StreamHub ────────────────────────┐
          │  una codificación → N salidas (sin codificar dos veces)   │
          └──────┬──────────────┬──────────────┬──────────────┬──────────────┬──────────┘
                 ▼              ▼              ▼              ▼              ▼
           RTP Engine      SRT Engine     RTSP Server     NDI Engine     OMT Engine
         (RtpUdpOutput)   (SrtOutput +   (RtspServer)    (NdiOutput)    (OmtOutput)
          RFC 3550/6184/   TsMuxer)                       └── DecodingSink ──┘
          3640 + SDP                                      H.264/AAC → YUV/PCM (MediaCodec)
```

Componentes transversales: **Network Manager** (`net/`), **Broadcast Service** (`service/`),
**Statistics Manager** (`TransportStats` por salida + `EngineStatus`), **User Interface** (`ui/`).

## Módulos y archivos

| Módulo pedido | Implementación |
|---|---|
| Camera Engine | `app/.../capture/CameraEngine.kt` |
| USB Capture Engine | `app/.../capture/UsbCaptureEngine.kt` |
| Video Encoder | `app/.../encode/VideoEncoder.kt`, `MediaClock.kt` |
| Audio Engine | `app/.../audio/AudioEngine.kt` |
| NDI Engine | `app/.../output/NdiOutput.kt` + `app/src/main/cpp/abp_ndi.cpp` (decodifica H.264/AAC a NV12/PCM y envía NDI High Bandwidth con el NDI SDK; solo si el APK se compiló con el SDK) |
| OMT Engine | `app/.../output/OmtOutput.kt` (DecodingSink → libvmx por JNI en `abp_omt.cpp` → `broadcast-core/.../omt/OmtSender.kt`) + anuncio DNS-SD `_omt._tcp` con NsdManager (`OmtNative.kt`). Detalle en `GUIA_OMT.md` |
| Decodificación común NDI/OMT | `app/.../output/DecodingSink.kt` |
| SRT Engine | `app/.../output/SrtOutput.kt` + `broadcast-core/.../ts/TsMuxer.kt` |
| RTP Engine | `broadcast-core/.../rtp/*` |
| RTSP Server | `broadcast-core/.../rtsp/RtspServer.kt` |
| Network Manager | `app/.../net/NetworkManager.kt` |
| Broadcast Service | `app/.../service/BroadcastService.kt` |
| Statistics Manager | `broadcast-core/.../stats/TransportStats.kt`, `engine/BroadcastEngine.status()` |
| User Interface | `app/.../ui/*` |
| Producción (STANDBY, dos fuentes, PiP) | `app/.../overlay/GlCompositor.kt` (mezclador con 2 entradas + imagen de espera), `app/.../production/Production.kt`, `broadcast-core/.../video/Scene.kt` y `MixerClock.kt`. Detalle en `GUIA_PRODUCCION.md` |
| Orquestación | `app/.../engine/BroadcastEngine.kt` |

## Decisiones técnicas (Fase 1)

| Tema | Decisión | Motivo |
|---|---|---|
| Lenguaje / SDK | Kotlin, minSdk 26, target/compileSdk 35 | Camera2 y MediaCodec modernos; requisitos actuales de Google Play |
| Núcleo de protocolos | Módulo Kotlin/JVM puro `broadcast-core` | Se prueba en cualquier PC/CI con FFmpeg como receptor real, sin teléfono |
| SRT | `srtdroid-core` 1.10.0 (libsrt precompilado, Maven Central) | Biblioteca mantenida, sin necesidad de compilar libsrt con el NDK |
| Contenedor SRT | MPEG-TS propio (H.264 + AAC ADTS, PCR, PAT/PMT) | Formato estándar que esperan los receptores SRT (vMix, FFmpeg, OBS) |
| USB UVC | `com.herohan:UVCAndroid` 1.0.13 (libuvc/libusb, sin root) | Mantenida, publicada en Maven Central, compatible con Android 14/15 |
| Cámaras USB nativas | Camera2 `LENS_FACING_EXTERNAL` | Android 14+ en algunos equipos expone webcams UVC por Camera2 |
| RTSP | Servidor propio (RFC 2326) | Sin dependencias; control total de sesiones, TCP intercalado y UDP |
| GStreamer/FFmpeg en Android | Descartados | Aumentan mucho el tamaño y la complejidad; MediaCodec ya da H.264/AAC por hardware |
| NDI | No incluido (decisión del cliente) | Licencia del SDK, NDK y conversión a vídeo sin comprimir; ver GUIA_NDI.md |

## Compositor y producción

Las fuentes ya no escriben directamente en el codificador: cada una escribe en su entrada del compositor OpenGL
(Fuente 1 y Fuente 2), que existe mientras hay fuentes abiertas. El compositor dibuja la escena (`SceneState`: STANDBY con
la imagen de espera, fuente principal y PiP) y los gráficos en cada salida conectada (codificador principal, codificador
vertical 9:16 y vista previa). Las salidas se conectan y desconectan en caliente (`setTargets`) sin reconectar las fuentes,
y cambiar la escena no toca el codificador: STANDBY ↔ EN VIVO, el cambio de fuente y el PiP no cortan la transmisión.
Con una fuente al aire se compone un fotograma por fotograma de esa fuente (marca de su sensor); en STANDBY o si deja de
entregar, el compositor genera fotogramas al FPS configurado (`MixerClock`, marcas siempre crecientes). Sin OpenGL se usa
el camino directo anterior (solo Fuente 1). Ver `GUIA_PRODUCCION.md`.

## Flujo de tiempo y sincronización A/V

* Todas las marcas de tiempo se expresan en **µs del reloj monotónico** (`System.nanoTime`).
* Vídeo: la marca del sensor (CLOCK_MONOTONIC o CLOCK_BOOTTIME según el fabricante) se convierte
  al reloj común en la primera trama (`MediaClock.SourceAligner`).
* Audio: la marca se calcula con el **número de muestras** leídas, anclado con
  `AudioRecord.getTimestamp()`. Cada 5 s se mide la deriva y se corrige si supera 10 ms.
* RTP/RTSP envían **RTCP Sender Reports** (NTP ↔ RTP) cada segundo para que el receptor alinee audio y vídeo.
* MPEG-TS usa el mismo reloj para PTS (90 kHz) y PCR.

## Robustez

* Cada salida tiene su **cola e hilo propios**; si se congestiona, descarta hasta el siguiente IDR (nunca envía P sin referencia) y pide un fotograma clave.
* Fuente: reintento automático cada 2 s tras desconexión; capturadora USB se reabre al reconectarse.
* SRT: reconexión con espera progresiva (0,5 → 5 s), reinicio del TS e IDR inmediato.
* RTSP: sesiones con tiempo de espera de 60 s (renovado por peticiones RTSP o RTCP RR); clientes lentos por TCP se resincronizan en IDR.
* Codificador: si MediaCodec falla, se reconstruye la cadena completa.

## Cómo añadir un protocolo nuevo

1. Crear una clase que extienda `BaseSink` (o implemente `OutputSink`) y empaquete `EncodedFrame` en el formato del protocolo.
2. Añadir el valor a `Protocol` (`settings/StreamSettings.kt`) y su validación.
3. Añadir el caso en `BroadcastEngine.createOutput()` y los campos en `SettingsActivity`.
No hay que tocar la captura, la codificación ni la interfaz principal.

## Transmisiones simultáneas

NDI y OMT tienen además su propio botón en la pantalla principal (`BroadcastEngine.startExtra/stopExtra`): sin
transmisión inician una transmisión solo con ese protocolo; con una transmisión en curso se añaden al `StreamHub`
en caliente (reciben la configuración H.264/AAC guardada y piden un fotograma clave) y se pueden quitar sin cortar
la salida principal. En equipos por debajo de lo recomendado se pide confirmación al operador. Si el codificador se
reinicia por un error, las salidas añadidas se reponen.

`StreamHub` reparte la misma codificación a varias salidas. La v1.0 permite una salida principal y una
secundaria (p. ej. RTP + SRT o RTSP + SRT), solo si el equipo tiene ≥ 4 GB de RAM y ≥ 6 núcleos.
