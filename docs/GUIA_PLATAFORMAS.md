# Transmitir a YouTube, Facebook, TikTok e Instagram (RTMP/RTMPS)

## Qué hace la app

* Protocolo **«Plataformas (RTMP/RTMPS)»**: envía la transmisión a uno o varios destinos **a la vez** (hasta 5).
* **Cada destino tiene su orientación**: YouTube y Facebook en **horizontal 16:9**; TikTok e Instagram en
  **vertical 9:16**. Se puede cambiar por destino (Configuración → Plataformas → Orientación).
* **Codificación**: todos los destinos de la misma orientación comparten un único H.264 + AAC (y, si se configura, también
  una segunda salida, por ejemplo SRT a vMix). Si a la vez hay destinos horizontales y verticales, la app usa **dos
  codificadores por hardware** (16:9 y 9:16) que salen de la misma cámara; el audio AAC se codifica una sola vez.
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
| Instagram | **No hay URL fija**: copie la URL `rtmps://…` que muestra Instagram | instagram.com desde un ordenador → Crear → **Directo** (Live Producer) → software de transmisión: URL y clave (cuentas profesionales; cambian en cada directo) |
| Personalizado | Cualquier `rtmp://` o `rtmps://` (Restream, Twitch, servidor propio) | Según el servicio |

Pasos: marque **Activo** en cada destino, elija la plataforma (la orientación se ajusta sola), pegue la URL y la clave,
guarde, y en la pantalla principal elija
el protocolo **Plataformas (RTMP/RTMPS)**. Para enviar a la vez a vMix y a plataformas, ponga «Plataformas» como
segunda salida (requiere ≥ 4 GB de RAM y ≥ 6 núcleos).

## Horizontal y vertical a la vez

| Destinos activos | Qué hace la app |
|---|---|
| Solo horizontales (YouTube, Facebook) | Un codificador con la resolución elegida (720p, 1080p o 4K), como hasta ahora |
| Solo verticales (TikTok, Instagram) | Un codificador **vertical** (720×1280 o 1080×1920) |
| Horizontales y verticales | **Dos codificadores**: el horizontal con la resolución elegida y el vertical 720×1280 o 1080×1920 |

**Encuadre vertical** (Configuración → Vídeo vertical 9:16):
* **Teléfono en horizontal (opción por defecto)**: el vídeo vertical es un **recorte central 9:16** de la imagen
  horizontal, sin deformar. En la vista previa se oscurece lo que queda fuera y un marco amarillo indica la zona que
  sale en TikTok/Instagram: encuadre a la persona en el centro. De una imagen 1080p el recorte usa 608×1080 píxeles,
  así que en 720×1280 se amplía ≈ 1,2× y en 1080×1920 ≈ 1,8× (menos nítido). **Recomendado: 720×1280**, o capturar en 4K
  si el teléfono lo permite (entonces el recorte no pierde nitidez).
* **«Sostengo el teléfono en vertical»**: se aplica el giro de la cámara; el vídeo vertical usa la **imagen completa** y
  el horizontal (YouTube/Facebook) pasa a ser un recorte central 16:9. Solo tiene sentido con las cámaras del teléfono
  (una capturadora USB no gira). La consola de la app sigue en horizontal.
* Los **gráficos** (rótulos, logotipo, reloj…) se dibujan por separado para cada salida, a su tamaño, así que en vertical
  no se cortan ni se deforman.
* **Bitrate vertical**: proporcional a sus píxeles respecto al horizontal (1080p a 8000 kbps → 720×1280 a ≈ 3550 kbps;
  1080×1920 usa el mismo que el horizontal).

**Si el teléfono no puede codificar dos vídeos a la vez** (solo tiene un codificador H.264 por hardware, o no admite el
tamaño vertical) la app lo avisa, transmite en horizontal y **desactiva los destinos verticales**. Alternativa: hacer
dos transmisiones separadas (solo horizontales y, en otro momento, solo verticales), o usar un servicio de
retransmisión (Restream u otro) que haga la versión vertical en la nube.

Dos codificadores consumen más batería y calientan más: use cargador, evite fundas y deje activa la protección térmica
(reduce el bitrate de ambos vídeos si el teléfono se calienta).

## Líneas guía verticales en el monitor

Sobre la vista previa, cuando hay destinos verticales (o siempre, con el botón **GUÍA 9:16** de la esquina superior
derecha: AUTO → SIEMPRE → OCULTA):
* **Marco amarillo** y zonas oscurecidas: lo que queda dentro es exactamente lo que sale en TikTok/Instagram.
* **Tercios** (líneas blancas finas) y **cruz central**, para componer el plano vertical.
* **Zona segura** (rectángulo azul discontinuo): lo que no tapan los textos, comentarios y botones de las apps
  verticales. Los márgenes son aproximados (14 % arriba, 22 % abajo, 6 % a la izquierda y 14 % a la derecha) porque cada
  app los cambia: deje caras y rótulos importantes dentro.

## Calidad automática según la conexión

Activada por defecto (Configuración → Vídeo → «Calidad automática según la conexión»).
* Empieza con el **bitrate elegido** (la mejor calidad) y cada segundo mide, en cada salida de red, el **retraso de
  envío** (vídeo que la red aún no ha podido enviar), los **fotogramas descartados**, las **pérdidas SRT** y las
  **reconexiones**.
* Si la red no da abasto, **baja el bitrate en 1–2 s** (al 80 %, o al 60 % / al caudal que la red está aceptando si se
  satura) para que la transmisión no se corte. Nunca baja del 15 % del elegido (mínimo 500 kbps).
* Cuando la red vuelve a estar estable, **lo vuelve a subir por pasos** (cada 6 s de red estable, +10 % o al menos el 8 % del elegido) hasta el elegido: de 0,5 a 8 Mbps en algo más de 1 minuto. Si una subida vuelve
  a saturar, ese nivel queda como techo 1 minuto y la app espera más antes de volver a intentarlo (evita subir y bajar
  sin parar).
* Ajusta a la vez los dos vídeos (horizontal y vertical), porque comparten la misma subida a Internet.
* Se combina con la protección térmica: se usa el menor de los dos límites.
* En la consola aparece «Calidad: AUTO 5,6 / 8,0 Mbps (70 %) · red lenta, bajando» y cada cambio queda en el registro.
* La **resolución no cambia** durante la transmisión (cambiarla cortaría el directo); solo el bitrate.
* Funciona con plataformas (RTMP), SRT y RTSP. RTP por UDP no informa de congestión; NDI y OMT no dependen del bitrate.

## Requisitos de cada plataforma (documentación pública, diciembre de 2026; pueden cambiar)

| | YouTube | Facebook | TikTok | Instagram |
|---|---|---|---|---|
| Códecs | H.264 + AAC | H.264 + AAC (48 kHz recomendado) | H.264 + AAC | H.264 + AAC |
| Fotograma clave | cada 2 s (máx. 4 s) | cada 2 s | cada 2 s | cada 2 s |
| Bitrate orientativo | 1080p30 ~10 Mbps | máx. 1080p; ≤ 6 Mbps | ~3–6 Mbps | ~3–6 Mbps |
| Orientación en la app | **horizontal 16:9** | **horizontal 16:9** | **vertical 9:16** | **vertical 9:16** |
| Acceso | canal verificado con directos activados | cualquier perfil/página | **restringido**: la clave solo aparece en cuentas con acceso a LIVE y a clave de transmisión (TikTok fija los requisitos, p. ej. edad y seguidores, y los cambia); la clave suele valer para un solo directo | **cuentas profesionales** (creador o empresa) desde instagram.com en un ordenador (Live Producer); URL y clave nuevas en cada directo |

Limitaciones:
* Todos los destinos de la misma orientación reciben **la misma resolución y bitrate**. Si una plataforma tiene un
  máximo menor (Facebook ≤ 6 Mbps), ajuste el bitrate para la más restrictiva.
* TikTok e Instagram no publican una URL fija: hay que copiarla de su herramienta en cada directo. Si la plataforma no
  le ofrece clave de transmisión, la app no puede emitir allí (no hay otra vía oficial por RTMP).

## Consumo de red

Cada destino sube el vídeo completo: **subida necesaria ≈ suma de (bitrate de vídeo de su orientación + audio) de cada
destino**. La app muestra el cálculo al iniciar.
Ejemplo: 3 destinos a 6 Mbps + 128 kbps ≈ 18,4 Mbps de subida, unos 8,3 GB por hora. Por datos móviles, compruebe
el plan; con 1 destino a 4 Mbps son ≈ 1,8 GB por hora. Si la subida no alcanza, la app descarta fotogramas hasta el
siguiente fotograma clave en ese destino (no afecta a los demás) y lo indica en las estadísticas.

## Iniciar cada plataforma por separado

En la pantalla principal, «Salidas · inicio individual» tiene un botón por destino (y por SRT, NDI y OMT);
TikTok e Instagram siempre aparecen y, si les falta la URL o la clave, el botón lleva a configurarlas. Cada plataforma se enciende y se apaga sin cortar las demás; ver «Salidas individuales» en `MANUAL_USUARIO.md`.
Un destino vertical añadido en directo pone en marcha el codificador 9:16 en ese momento. Solo al añadir una salida
horizontal a una transmisión que era solo vertical se rehace la codificación (corte de 1-2 s, la app avisa antes).

## Qué está comprobado y qué no

* **Comprobado** (pruebas automáticas, `RtmpIntegrationTest`): el cliente RTMP publica en FFmpeg como servidor RTMP;
  se reciben 240/240 fotogramas de vídeo H.264 1280×720 y 376/376 de audio AAC 48 kHz, sin errores de decodificación y
  con audio y vídeo alineados. Lo mismo por **RTMPS** (TLS con certificado de prueba). En el emulador, la app real
  publica en un servidor RTMP (FFmpeg) del ordenador de CI.
* **Comprobado en el emulador** (CI, `ci/e2e_emulator.sh`, pasos 14): un destino horizontal y otro vertical a la vez,
  cada uno recibido por un FFmpeg distinto: llegan **1280×720** y **720×1280**, y en el vertical las barras de color
  confirman un **recorte central sin deformar** (`ci/check_framing.py`). Con solo un destino vertical llega 720×1280.
  Botones individuales (paso 15): SRT sola, se añaden un destino vertical y RTSP en directo y se vuelven a quitar;
  SRT se recibe sin cortes todo el tiempo, el vertical añadido llega a 720×1280 con el encuadre correcto, y al apagar
  la última salida la transmisión termina. También se comprueba añadir un horizontal a una transmisión solo vertical.
  Los cálculos de encuadre tienen pruebas unitarias (`FramingTest`). Las reglas de la calidad automática (bajar al
  saturarse, volver al máximo, histéresis, mínimo) tienen pruebas unitarias (`AdaptiveBitrateTest`), y
  `AdaptiveBitrateRtmpTest` la prueba con una red real limitada: la salida RTMP publica en FFmpeg a través de un proxy
  que limita la subida a 800 kbps durante 12 s; el bitrate baja, vuelve a subir al quitar el límite y la publicación
  no se corta. En el emulador no se puede simular una red lenta (su red virtual acumula los datos sin frenar a la app).
* **Pendiente de validación real** (ver PLAN_DE_PRUEBAS, P-26 a P-30): publicar en **YouTube, Facebook, TikTok e
  Instagram** con cuentas reales (desde aquí no hay cuentas ni claves); dos codificadores a la vez en un teléfono real
  (no todos los teléfonos lo permiten; temperatura y batería); la opción «teléfono en vertical» con la cámara real (en el
  emulador la cámara no entrega imagen al codificador, así que el giro de la cámara no se ha podido comprobar); el
  comportamiento de cada plataforma ante cortes de red; la calidad automática con una red real que se degrada (P-31 a
  P-33); y la posición de la zona segura frente a la interfaz real de TikTok e Instagram.

Fuentes de requisitos: [YouTube: ajustes del codificador](https://support.google.com/youtube/answer/2853702),
[Facebook Live Video API](https://developers.facebook.com/docs/live-video-api/guides/streaming),
[TikTok: clave de transmisión (Restream)](https://support.restream.io/en/articles/6721574),
[Instagram Live Producer](https://about.instagram.com/blog/tips-and-tricks/instagram-live-producer/).
