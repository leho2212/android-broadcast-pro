# Plan de pruebas y resultados

Leyenda: **✅ Realizada** (con evidencia verificable) · **⏳ Pendiente de validación física** (requiere teléfono,
capturadora o vMix, que no existen en el entorno de desarrollo) · **— No aplica en v1.0**.

## A. Pruebas realizadas (automáticas, reproducibles)

Se ejecutan en cada `push` en GitHub Actions (trabajo «Núcleo de protocolos») y localmente con
`./gradlew -p broadcast-core test`. Material: H.264 1280×720 30 fps (perfil High, sin B-frames, GOP 30) y
AAC-LC 48 kHz estéreo de 8 s, generados con FFmpeg; **FFmpeg 6.1 actúa como receptor** por la red local (127.0.0.1).

| ID | Prueba | Resultado |
|---|---|---|
| A-01 | División Annex B (códigos de 3 y 4 bytes) | ✅ |
| A-02 | AudioSpecificConfig AAC-LC (48 kHz/2ch = `11 90`, 44,1 kHz = `12 10`) | ✅ |
| A-03 | Cabecera ADTS idéntica a la de FFmpeg | ✅ |
| A-04 | CRC-32/MPEG-2 (vector `123456789` → `0376E6E7`) | ✅ |
| A-05 | Lectura de resolución y `profile-level-id` desde el SPS real (1280×720, `64001F`) | ✅ |
| A-06 | **MPEG-TS** (contenedor de SRT): ffprobe detecta H.264 1280×720 + AAC 48 kHz; 240/240 tramas de vídeo y 376/376 de audio; decodificación completa **sin errores**; desfase inicial A/V 0,0 s | ✅ |
| A-07 | Bloques TS de 1316 bytes (7 × 188) por datagrama | ✅ |
| A-08 | **RTP/UDP + SDP**: FFmpeg recibe con el SDP generado; H.264 1280×720 + AAC; 181 tramas de vídeo en 6 s; sin errores de decodificación; desfase A/V 0,0 s | ✅ |
| A-09 | **RTSP por TCP intercalado**: FFmpeg `-rtsp_transport tcp`; H.264 + AAC; 150 tramas en 5 s; sin errores; desfase A/V 0,0 s | ✅ |
| A-10 | **RTSP por UDP**: FFmpeg `-rtsp_transport udp`; mismo resultado que A-09 | ✅ |
| A-11 | RTSP devuelve 404 en una ruta distinta de la configurada | ✅ |
| A-12 | Compilación del código Android completo contra el framework de Android 15 (verificación de tipos) | ✅ |
| A-13 | Compilación del APK (debug y release) con AGP en GitHub Actions + lint | ✅ (ejecución 46202074839) |
| A-14 | **App real en emulador Android 13 (API 33, x86_64)**, fuente «señal de prueba» (barras generadas por la app) → MediaCodec H.264 + AAC → **RTSP por TCP**: FFmpeg recibe H.264 1280×720 + AAC 48 kHz estéreo; 145 tramas de vídeo y 335 de audio en ~10 s | ✅ |
| A-15 | Igual que A-14 → **SRT Caller** (libsrt en el teléfono, FFmpeg *listener* en el host): 181 tramas de vídeo y 466 de audio; decodificación sin avisos | ✅ |
| A-16 | Igual que A-14 → **RTP/UDP con el SDP que genera la app**: 184 tramas de vídeo y 333 de audio | ✅ |
| A-17 | Cámara emulada (Camera2) → codificador en el emulador | ❌ informativa (ver nota) |
| A-18 | Selección de red (lógica `RoutePlanner`, 10 casos): datos móviles permitidos; aviso por IP privada sin VPN; VPN en la subred del destino; interfaz preferida ausente; avisos de CGNAT en RTSP/SRT Listener; error solo sin ninguna red | ✅ |
| A-19 | MPEG-TS tras conectar o reconectar: no sale audio ni vídeo no clave antes del primer IDR; el flujo empieza por PAT y PMT | ✅ |
| A-20 | **RTMP** a FFmpeg como servidor (`-listen 1`): H.264 1280×720 + AAC 48 kHz; 240/240 tramas de vídeo y 376/376 de audio; sin errores; inicio A/V alineado | ✅ |
| A-21 | **RTMPS** (TLS) con el mismo resultado que A-20 | ✅ |
| A-22 | Validación de URL RTMP (YouTube `live2`, Facebook `:443/rtmp/`) y codificación AMF0 | ✅ |
| A-23 | App real en emulador → **RTMP** (protocolo «Plataformas») hacia FFmpeg como servidor: 238 tramas de vídeo y 452 de audio en ~10 s | ✅ |
| A-24 | App real en emulador con **gráficos** (rótulo y reloj): en el fotograma decodificado del vídeo recibido (RTSP) el color medio de la zona del rótulo es RGB(168,29,27), el esperado; fotograma guardado como `12_graficos_fotograma.png` | ✅ |
| A-25 | **NDI SDK real** (NDI SDK for Android 6.4.0.2) descargado en CI desde el secreto `NDI_SDK_URL`; el módulo nativo `libabp_ndi.so` compila y el APK incluye `libndi.so` para arm64-v8a, armeabi-v7a y x86_64 | ✅ (ejecución 46232649847) |
| A-26 | **Autoprueba NDI** en el emulador: emisor temporal → receptor NDI del SDK en el mismo dispositivo: fuente descubierta (10.0.2.16:5961), 1 conexión, 83 fotogramas 1280×720 a 30 fps y 83 bloques de audio 48 kHz estéreo | ✅ |
| A-27 | App real en emulador → **salida NDI** (señal de prueba, H.264 decodificado → NV12): el receptor del SDK descubre «LOCALHOST (ABP_CI)», se conecta y recibe 42 fotogramas 1280×720 a 30 fps y 175 bloques de audio 48 kHz estéreo | ✅ |
| A-28 | **Plantillas de gráficos** (Clásico, Noticias, Deportes, Corporativo, Minimalista): fotograma del vídeo recibido por RTSP con cada plantilla (`13_plantilla_<NOMBRE>.png`), revisado visualmente | ✅ |
| A-29 | **Botón INICIAR NDI** sin transmisión (emulador): inicia solo NDI; el receptor del SDK recibe 48 fotogramas 1280×720 a 30 fps y 186 bloques de audio 48 kHz estéreo | ✅ (ejecución 46290567457) |
| A-30 | **Botón AÑADIR NDI** con RTSP en curso (emulador de 2 núcleos y 1,9 GB, confirmando «Añadir de todos modos»): el emisor NDI se crea y se anuncia, RTSP sigue entregando vídeo, y DETENER NDI lo quita sin cortar RTSP. El receptor de prueba **no llegó a descubrir** la fuente en 15 s; con la CPU del emulador saturada (RTSP bajó a ~12 fps) | ⚠️ parcial |
| A-31 | **Emisor OMT (núcleo Kotlin) → receptor oficial libomtnet + libvmx (.NET 8)** en CI: 7 s de barras VMX 1280×720 a 30 fps y tono 1 kHz 48 kHz estéreo. Recibe 178 fotogramas a 30 fps, 177 bloques de audio (pico 0,5), barra roja RGB 191,0,0, gris 190,190,190, información del emisor y tally de programa (`OmtSenderTest`) | ✅ |
| A-32 | **App real en emulador → salida OMT** (ejecuciones 46295649512 y 46299390558) (señal de prueba 720p30 → H.264 → decodificar → libvmx por JNI → emisor OMT), receptor oficial en el host por `adb forward`: vídeo 1280×720 con colores exactos (rojo 191,0,0; gris 192,192,192; azul 0,0,191), audio 48 kHz estéreo, `OMTInfo` y tally PGM en la app. **≈ 10 fps** en el emulador (2 núcleos, sin GPU, sin AVX2) | ✅ (funcional) · ⏳ rendimiento |
| A-33 | **Descubrimiento DNS-SD** `_omt._tcp`: la app se anuncia como «SDK_GPHONE64_X86_64 (ABP_CI)» y NsdManager del propio dispositivo la encuentra; el anuncio se retira al detener. (El mDNS del emulador no sale al host: la búsqueda desde otro equipo queda para P-21) | ✅ |
| A-34 | OMT **1080p30** en emulador: 1920×1080 con colores exactos, ≈ 7,8 fps (límite de CPU del emulador) | ✅ (funcional) · ⏳ rendimiento |
| A-35 | **Reconexión OMT**: un segundo receptor se conecta tras cerrar el primero y recibe vídeo y audio | ✅ |
| A-36 | **Botón AÑADIR OMT** con RTSP en curso (confirmando «Añadir de todos modos»): el receptor OMT recibe, RTSP sigue entregando vídeo y DETENER OMT lo quita sin cortar RTSP | ✅ |
| A-37 | **Núcleo** (`SceneTest`): posición y tamaño del PiP en 16:9 y 9:16, límites 15–50 %, intercambio, imagen de espera sin deformar y marcas de tiempo sin saltos ni repeticiones al pasar STANDBY ↔ EN VIVO | ✅ (ejecución 48436567313) |
| A-38 | **Emulador, paso 21**: STANDBY armado antes de iniciar → la transmisión empieza con la imagen de espera (cargada con el mismo código que la galería): fotograma recibido naranja RGB 251,126,0 | ✅ |
| A-39 | **Emulador, paso 21**: EN VIVO → Fuente 2 → Fuente 1 → PiP ↗ 30 % → PiP ↙ 40 % → intercambio → sin PiP → STANDBY → EN VIVO; en los 10 pasos el fotograma recibido por RTSP muestra lo esperado (`ci/check_scene.py`) | ✅ |
| A-40 | **Emulador, paso 21**: durante todo A-38/A-39 la salida SRT se recibe sin interrupción: 60 s seguidos, 1364 fotogramas, mayor hueco 0,16 s, sin errores de decodificación; la transmisión se inició una sola vez | ✅ |
| A-41 | **Emulador, paso 22** (informativo): cámara frontal emulada como Fuente 2 abierta a la vez que la Fuente 1 y en PiP; entrega imagen al compositor | ✅ |

Notas sobre OMT (A-31 a A-36): el receptor es la biblioteca **oficial** de OMT, no una autoprueba propia. Cuando la CPU no da
abasto, la app descarta los fotogramas con más de 150 ms de retraso en lugar de acumular latencia. En el emulador, la
velocidad varía entre ejecuciones (6–10 fps a 720p, 6–8 fps a 1080p) y el desfase A/V medido al conectar va de ≈ 115 a
≈ 580 ms a 720p y hasta ≈ 2 s a 1080p, porque la decodificación H.264 por software del emulador no llega a tiempo real;
es una medida del emulador, no de un teléfono, y la sincronía real queda para P-22/P-23. El audio del emulador es silencio (pico 0); el nivel
de audio se comprueba en A-31. Nada de esto sustituye la prueba con vMix ni en un teléfono real (P-21 a P-25).

Notas sobre A-14 a A-17 y A-23 (en RTMP, FFmpeg muestra avisos «non monotonically increasing dts» por marcas de tiempo repetidas al redondear a milisegundos; no son errores de imagen) (trabajo «Extremo a extremo en emulador», script `ci/e2e_emulator.sh`; evidencias en la rama
`resultados-ci`: capturas, ffprobe, SDP generado y logcat):
- En RTSP y RTP, `ffmpeg -f null` muestra entre 7 y 10 avisos *«non monotonically increasing dts»*: son marcas de tiempo
  repetidas al redondear a milisegundos en el archivo MKV de captura, no errores de decodificación de la imagen.
  Con el codificador por software del emulador el ritmo de tramas no es regular; se revisará con el codificador
  por hardware de un teléfono real.
- A-17: en el emulador la vista previa de la cámara funciona, pero el HAL de cámara emulado no entrega búferes a la
  superficie del codificador («Can't dequeue next output buffer»). Es una limitación conocida del emulador sin GPU;
  la ruta cámara → codificador **queda pendiente de validación física** y no se da por buena.
- Este emulador no es un teléfono real: no valida rendimiento, temperatura, 4K, 60 FPS ni recepción en vMix.

Los informes HTML/XML de cada ejecución se publican como artefacto `informe-pruebas-nucleo`.

Limitaciones de estas pruebas: usan 127.0.0.1 (sin pérdidas reales de red), FFmpeg como receptor (no vMix) y
material generado por libx264 (no por el codificador del teléfono). SRT no se prueba aquí porque `libsrtdroid.so`
solo existe para Android; sí se prueba su contenedor MPEG-TS (A-06, A-07).

## B. Pruebas pendientes de validación física

Registrar para cada una: modelo de teléfono, versión de Android, red, resultado, captura de las estadísticas de la app.

| ID | Prueba | Criterio de aceptación | Estado |
|---|---|---|---|
| P-00 | Datos móviles: SRT Caller a IP pública de vMix y a IP privada por VPN | Imagen y audio en vMix; la app muestra «Red: Datos móviles» o «VPN» | ⏳ |
| P-06 | Plataformas: YouTube, Facebook y TikTok con claves reales, por separado y a la vez | Directo visible en cada plataforma 10 min; reconexión tras corte de red | ⏳ |
| P-07 | Gráficos (logo, rótulo, reloj, marcador) a 1080p30 en teléfono real con cámara | Visibles en vMix y plataformas; sin pérdida de fotogramas; medir CPU/GPU y temperatura 30 min | ⏳ |
| P-01 | Cámara trasera → SRT (Caller) → vMix | Imagen y audio estables 10 min, sin pérdidas visibles | ⏳ |
| P-02 | Cámara trasera → SRT (Listener y Rendezvous) → vMix | Conecta y mantiene 10 min | ⏳ |
| P-03 | Cámara trasera → RTSP (UDP y TCP) → vMix | Conecta; reconecta tras cerrar/abrir la entrada en vMix | ⏳ |
| P-04 | Cámara trasera → RTP + SDP → vMix | Verificar si vMix abre el SDP; si no, documentar y usar FFmpeg | ⏳ |
| P-05 | Cámara trasera → NDI → vMix (Add Input → NDI) | Fuente visible en vMix, imagen y audio estables 10 min; medir CPU y temperatura | ⏳ |
| P-06 | Cámara frontal con SRT, RTSP y RTP | Imagen correcta (sin espejo en la salida) | ⏳ |
| P-07 | Capturadora USB (HDMI) con SRT, RTSP y RTP | Detección, modos listados, vista previa y salida | ⏳ |
| P-08 | Desconectar y reconectar la capturadora en directo | La salida sigue y la imagen vuelve sola | ⏳ |
| P-09 | Audio integrado | Vúmetro responde; audio limpio en vMix | ⏳ |
| P-10 | Audio externo USB (micrófono y audio de la capturadora) | Se selecciona y llega a vMix | ⏳ |
| P-11 | 720p30 y 1080p30 | Bitrate real ≈ configurado; sin tramas descartadas en LAN | ⏳ |
| P-12 | 1080p60 / 4K30 (si el equipo los ofrece) | 30 min sin caídas de FPS ni protección térmica | ⏳ |
| P-13 | Estabilidad 3 h (1080p30 SRT) | Sin cortes; deriva A/V < 1 fotograma al final | ⏳ |
| P-14 | Pérdida de conexión (apagar Wi-Fi 30 s, desconectar cable) | SRT reconecta solo; RTSP permite reconectar | ⏳ |
| P-15 | Sincronía A/V con claqueta (palmada o vídeo de sincronía) al inicio y tras 1 h | Desfase < 40 ms y constante | ⏳ |
| P-16 | Temperatura (registrar estado térmico cada 15 min) | Sin parada por emergencia a 1080p30 | ⏳ |
| P-17 | Consumo de batería (1 h sin cargar) | Registrar % consumido | ⏳ |
| P-18 | Segundo plano y pantalla apagada 30 min | La transmisión continúa | ⏳ |
| P-19 | Salida simultánea RTP + SRT | Ambas reciben; sin tramas descartadas | ⏳ |
| P-20 | Cambio de fuente en directo (trasera ↔ USB) | La salida no se corta | ⏳ |
| P-21 | **OMT → vMix**: INICIAR OMT con la cámara trasera; vMix Add Input → NDI / OMT | La fuente «EQUIPO (Fuente)» aparece sola en vMix; imagen y audio correctos; tally de programa visible en las estadísticas | ⏳ |
| P-22 | OMT 720p30, 1080p30 y 1080p60 con calidad LOW, MEDIUM, HIGH y DEFAULT, por Wi-Fi y por Ethernet USB-C | Sin descartes en LAN; «VMX ms/fotograma» < 1000/FPS; anotar bitrate real | ⏳ |
| P-23 | Latencia OMT (cronómetro en pantalla grabado junto a la salida de vMix) | Anotar ms; comparar con NDI y SRT en el mismo teléfono | ⏳ |
| P-24 | OMT 60 min a 1080p30 + reconexión (cerrar y abrir la entrada en vMix; cortar Wi-Fi 30 s) | Sin cortes; vMix vuelve a recibir solo; temperatura sin protección térmica | ⏳ |
| P-25 | OMT añadido a SRT/RTSP/plataformas en curso (botón AÑADIR OMT) | La salida principal no se corta; ambas reciben | ⏳ |
| P-26 | **YouTube horizontal + TikTok vertical a la vez** (cámara trasera 1080p, teléfono en horizontal, vertical 720×1280) | YouTube recibe 16:9 y TikTok 9:16 sin deformar; la persona centrada en el marco amarillo de la vista previa sale en TikTok; anotar temperatura y batería a los 30 min | ⏳ |
| P-27 | **Facebook horizontal + Instagram vertical** (Live Producer, cuenta profesional) | Ambos directos visibles con su orientación; la URL/clave nuevas de Instagram funcionan | ⏳ |
| P-28 | Teléfono con un solo codificador por hardware (si se dispone de uno): YouTube + TikTok | La app avisa, transmite a YouTube y desactiva TikTok sin cerrarse | ⏳ |
| P-29 | **«Sostengo el teléfono en vertical»** con la cámara trasera y la delantera | TikTok/Instagram reciben la imagen vertical completa y derecha (no girada ni en espejo inesperado); YouTube recibe un recorte 16:9 | ⏳ |
| P-30 | Gráficos activos con destinos horizontales y verticales | Rótulos completos y legibles en ambos vídeos, sin deformar | ⏳ |
| P-31 | **Calidad automática**: YouTube a 8 Mbps por datos móviles; limitar la subida (p. ej. alejarse de la antena o limitar el router a 3 Mbps) | En ≤ 3 s «Calidad» baja y el directo no se corta; al quitar el límite vuelve a 8 Mbps en ≤ 2 min | ⏳ |
| P-32 | Calidad automática con YouTube + TikTok (dos codificadores) por la misma red limitada | Bajan los dos vídeos; ninguno se corta | ⏳ |
| P-33 | Calidad automática por SRT a vMix con pérdidas (Wi-Fi lejano) | El bitrate se ajusta a las pérdidas; sin cortes en vMix | ⏳ |
| P-34 | Líneas guía 9:16: comparar la zona segura con la interfaz real de TikTok e Instagram | Caras y rótulos dentro de la zona segura no quedan tapados | ⏳ |
| P-35 | Botones individuales en un teléfono real: iniciar SRT, añadir YouTube y TikTok, apagar YouTube | SRT y TikTok siguen sin cortes en vMix y en TikTok; YouTube termina | ⏳ |
| P-36 | Añadir TikTok (9:16) en directo a una transmisión horizontal con la cámara real | Breve congelación de imagen como máximo; ninguna salida se desconecta | ⏳ |
| P-37 | Transmisión solo TikTok y añadir YouTube | Aviso previo; corte de 1-2 s y reconexión automática de ambas | ⏳ |
| P-38 | Capturadora UVC por USB-C (Fuente 1) y cámara trasera (Fuente 2) abiertas a la vez | Ambas con imagen en la vista previa; ninguna se cierra sola | ⏳ |
| P-39 | Cambio directo Fuente 1 ↔ Fuente 2 en directo a vMix por SRT | Corte limpio, sin congelación ni reconexión en vMix | ⏳ |
| P-40 | PiP con cámara frontal sobre la capturadora: posición, tamaño e intercambio en directo | Ventana nítida, sin deformar, también en TikTok 9:16 | ⏳ |
| P-41 | STANDBY con una foto de la galería (vertical y horizontal) → EN VIVO, con YouTube | La foto completa y sin girar; YouTube no corta al cambiar | ⏳ |
| P-42 | Dos fuentes + PiP durante 60 min a 1080p30 | Sin caída de FPS ni corte por temperatura | ⏳ |
| P-43 | Desenchufar la capturadora con la Fuente 1 al aire | La salida sigue (última imagen), se puede pasar a Fuente 2 o STANDBY; al reconectar vuelve la imagen | ⏳ |

## C. Hoja de resultados físicos

| Fecha | Equipo / Android | Prueba | Resultado | Observaciones |
|---|---|---|---|---|
| | | | | |
