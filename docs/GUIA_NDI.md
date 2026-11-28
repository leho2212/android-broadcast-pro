# NDI: situación y procedimiento

## Estado en la versión 1.0

**NDI no está incluido.** Por decisión del cliente (28-11-2026) la versión 1.0 se entrega con SRT, RTP y RTSP.
La app no simula NDI: el selector lo muestra como «no disponible en esta compilación» y no permite elegirlo.
`NdiSupport.isAvailable` solo devuelve `true` si las bibliotecas nativas del SDK están empaquetadas.

## Licencia y límites reales

* El **NDI SDK** (Vizrt) es gratuito pero propietario: se descarga en ndi.video aceptando su licencia, que
  permite redistribuir las bibliotecas de ejecución dentro de una app, **no** publicar el SDK (cabeceras,
  bibliotecas) en un repositorio público. Este repositorio es público, así que el SDK nunca debe subirse a él.
* La app debe mostrar el aviso de marca/licencia NDI que exija la versión del SDK utilizada.
* **NDI High Bandwidth**: requiere enviar vídeo **sin comprimir** (UYVY/NV12) a la biblioteca, que lo comprime
  con su códec propio en la CPU. En Android, 1080p30 supone ~95 MB/s de copia y un consumo de CPU alto; es viable en
  gamas altas, dudoso en gamas medias y se debe medir temperatura y batería.
* **NDI HX (H.264)**: el envío de H.264 ya comprimido no forma parte del SDK estándar; requiere el *NDI Advanced SDK*
  (licencia comercial con Vizrt). Con él se podría reutilizar el codificador por hardware actual.

## Procedimiento para integrarlo en el futuro

1. Descargar el NDI SDK para Android y aceptar la licencia.
2. Guardar el SDK fuera del repositorio público (secreto de CI `NDI_SDK_URL` apuntando a un enlace privado, o compilación local).
3. Añadir un módulo con CMake/NDK que compile un puente JNI `libabp_ndi.so` (crear emisor `NDIlib_send_create`, enviar
   `NDIlib_send_send_video_v2` y `NDIlib_send_send_audio_v3`, nombre de fuente configurable, descubrimiento mDNS).
4. Para High Bandwidth: añadir una tercera superficie de captura (ImageReader YUV_420_888) y convertir a NV12/UYVY.
5. Implementar `NdiOutput : BaseSink` y activar el caso `Protocol.NDI` en `BroadcastEngine.createOutput()`.
6. Validar con *NDI Studio Monitor* y vMix (Add Input → NDI / Desktop Capture).
