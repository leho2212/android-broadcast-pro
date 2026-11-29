# Transmitir a YouTube, Facebook y TikTok (RTMP/RTMPS)

## Qué hace la app

* Protocolo **«Plataformas (RTMP/RTMPS)»**: envía la transmisión a uno o varios destinos **a la vez** (hasta 4).
* **Una sola codificación**: el mismo H.264 + AAC del codificador por hardware se reparte a todos los destinos y, si se
  configura, también a una segunda salida (por ejemplo SRT a vMix). No se codifica dos veces.
* Cada destino tiene **su propia cola, estado y reconexión** (espera progresiva de 1 a 15 s). Si una plataforma falla o
  rechaza la clave, las demás siguen transmitiendo. Las estadísticas muestran el estado de cada destino por su nombre.
* **RTMPS** (RTMP sobre TLS) con validación normal del certificado del servidor.
* La **clave de transmisión** se guarda cifrada (AES-GCM con una clave no exportable del almacén de claves de Android)
  y nunca se muestra en el registro: allí solo aparece `servidor:puerto/aplicación`.
* Al usar plataformas, el **fotograma clave se fija como máximo cada 2 s** (GOP ≤ 2 × FPS), como piden las plataformas.
* Al iniciar, la app avisa del **ancho de banda de subida** necesario (destinos × bitrate) y del consumo por hora.

## Configuración (Configuración → Plataformas)

| Plataforma | URL del servidor (preajuste) | Dónde está la clave |
|---|---|---|
| YouTube | `rtmps://a.rtmps.youtube.com/live2` (también `rtmp://a.rtmp.youtube.com/live2`) | YouTube Studio → Emitir en directo → Transmisión → Clave de transmisión |
| Facebook | `rtmps://live-api-s.facebook.com:443/rtmp/` (Facebook **exige RTMPS**) | Live Producer → Crear vídeo en directo → Usar clave de transmisión |
| TikTok | **No hay URL fija**: copie la «URL del servidor» que muestra TikTok | TikTok LIVE Studio / LIVE Center → clave de transmisión (solo cuentas con acceso) |
| Personalizado | Cualquier `rtmp://` o `rtmps://` (Restream, Twitch, servidor propio) | Según el servicio |

Pasos: marque **Activo** en cada destino, elija la plataforma, pegue la clave, guarde, y en la pantalla principal elija
el protocolo **Plataformas (RTMP/RTMPS)**. Para enviar a la vez a vMix y a plataformas, ponga «Plataformas» como
segunda salida (requiere ≥ 4 GB de RAM y ≥ 6 núcleos).

## Requisitos de cada plataforma (documentación pública, noviembre de 2026; pueden cambiar)

| | YouTube | Facebook | TikTok |
|---|---|---|---|
| Códecs | H.264 + AAC | H.264 + AAC (48 kHz recomendado) | H.264 + AAC |
| Fotograma clave | cada 2 s (máx. 4 s) | cada 2 s | cada 2 s |
| 1080p30 | ~10 Mbps recomendado (rango amplio) | máx. 1080p; recomendado ≤ 6 Mbps | ~3–6 Mbps |
| Orientación | horizontal | horizontal o vertical | **vertical** (1080×1920) recomendada |
| Acceso | cualquier canal verificado con directos activados | cualquier perfil/página | **restringido**: la clave solo aparece en cuentas con acceso a LIVE y a clave de transmisión; las claves suelen ser válidas solo para un directo |

Limitaciones de esta versión:
* La app transmite en **horizontal** (la orientación de la cámara/consola). Para TikTok en vertical haría falta una
  salida rotada, que no está implementada. TikTok acepta horizontal, pero lo muestra con bandas.
* Todas las plataformas reciben **la misma resolución y bitrate**. Si una plataforma tiene un máximo menor (Facebook
  ≤ 6 Mbps), ajuste el bitrate para la más restrictiva.

## Consumo de red

Cada destino sube el vídeo completo: **subida necesaria ≈ número de destinos × (bitrate de vídeo + audio)**.
Ejemplo: 3 destinos a 6 Mbps + 128 kbps ≈ 18,4 Mbps de subida, unos 8,3 GB por hora. Por datos móviles, compruebe
el plan; con 1 destino a 4 Mbps son ≈ 1,8 GB por hora. Si la subida no alcanza, la app descarta fotogramas hasta el
siguiente fotograma clave en ese destino (no afecta a los demás) y lo indica en las estadísticas.

## Qué está comprobado y qué no

* **Comprobado** (pruebas automáticas, `RtmpIntegrationTest`): el cliente RTMP publica en FFmpeg como servidor RTMP;
  se reciben 240/240 fotogramas de vídeo H.264 1280×720 y 376/376 de audio AAC 48 kHz, sin errores de decodificación y
  con audio y vídeo alineados. Lo mismo por **RTMPS** (TLS con certificado de prueba). En el emulador, la app real
  publica en un servidor RTMP (FFmpeg) del ordenador de CI.
* **Pendiente de validación real**: publicar en **YouTube, Facebook y TikTok** con cuentas reales (desde aquí no hay
  cuentas ni claves), el comportamiento de cada plataforma ante cortes de red y la transmisión simultánea a varias
  plataformas en un teléfono real.

Fuentes de requisitos: [YouTube: ajustes del codificador](https://support.google.com/youtube/answer/2853702),
[Facebook Live Video API](https://developers.facebook.com/docs/live-video-api/guides/streaming),
[TikTok: clave de transmisión (Restream)](https://support.restream.io/en/articles/6721574).
