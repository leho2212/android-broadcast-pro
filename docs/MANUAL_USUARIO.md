# Manual de usuario

## Pantalla principal

La app trabaja en horizontal. A la izquierda, la **vista previa** con el indicador de estado y,
debajo, los **controles de cámara**. A la derecha, la **consola**:

| Zona | Función |
|---|---|
| Lámparas LIVE / CONNECTED / DISCONNECTED / ERROR | Estado global. LIVE = al menos un receptor está recibiendo. CONNECTED = transmitiendo o servidor activo esperando receptor. DISCONNECTED = fuente o enlace perdido, reintentando. ERROR = fallo que requiere atención. |
| Estado | Mensajes de cada salida y de la fuente |
| ● INICIAR TRANSMISIÓN | Arranca codificador, audio y salida(s) |
| Salidas · inicio individual | Un botón por salida: **SRT, NDI, OMT** y **cada plataforma** (YouTube 16:9, Facebook 16:9, TikTok 9:16, Instagram 9:16…). Cada botón enciende o apaga solo esa salida; ver «Salidas individuales». RTP/UDP y RTSP se eligen en «Protocolo y destino» y salen con ● INICIAR TRANSMISIÓN |
| ■ DETENER TRANSMISIÓN | Detiene todo y libera la red |
| CAMBIAR FUENTE | Lista cámaras (trasera, frontal, otras lentes, externas), capturadoras USB y la **señal de prueba** (barras de color con hora y contador de fotogramas, útil para ajustar vMix y medir latencia). En directo cambia la fuente sin cortar la salida (misma resolución) |
| CONFIGURACIÓN | Destinos, SRT, RTSP, audio, red, salida simultánea, registro |
| Protocolo y destino | SRT, RTP/UDP + SDP, servidor RTSP y NDI (si el APK incluye el NDI SDK; si no, aparece como no disponible) |
| Calidad | Resolución (720p/1080p/4K), FPS (25/30/50/60) y bitrate. **Solo se listan combinaciones que la cámara y el codificador del teléfono declaran soportar** |
| Audio | Vúmetro (pico y RMS en dBFS), SILENCIAR/ACTIVAR AUDIO y volumen 0–200 % |
| Red y estadísticas | IP local, códec, bitrate real medido, paquetes, tramas descartadas, pérdidas/retransmisiones y RTT (SRT), clientes (RTSP), temperatura y batería |

## Producción: STANDBY, fuentes y PiP

Panel «Producción» bajo INICIAR/DETENER (detalle en [GUIA_PRODUCCION.md](GUIA_PRODUCCION.md)):

- **STANDBY / EN VIVO**: imagen de espera o fuente principal al aire, sin cortar la transmisión. **IMAGEN DE ESPERA…**
  elige la imagen en la galería (queda guardada). **Iniciar en STANDBY**: las transmisiones empiezan con la imagen.
- **FUENTE 1 · USB-C / FUENTE 2**: cambio directo instantáneo. **ACTIVAR FUENTE 2** abre la cámara del teléfono;
  **CÁMARA TRASERA/FRONTAL ⇄** la cambia.
- **PiP: SÍ/NO**, **⇄ INTERCAMBIAR**, **POSICIÓN** (4 esquinas) y **− / + TAMAÑO** (15–50 %).
- Sobre la vista previa, la etiqueta **STANDBY** o **EN VIVO · FUENTE n (+ PiP)** indica lo que sale al aire.

## Salidas individuales

Debajo de INICIAR/DETENER hay un botón por salida. Cada uno funciona por separado:

* **▶ SALIDA** (apagada): si no hay transmisión, empieza a emitir solo por esa salida. Si ya hay transmisión, la añade
  sin cortar las que están en directo (misma codificación).
* **■ SALIDA · EN VIVO** (rojo): pulse para detener solo esa salida; las demás siguen. Al apagar la última, la
  transmisión termina.
* Aparecen todos los destinos de Configuración → Plataformas (no hace falta marcarlos como activos: la casilla
  «activo» solo decide qué sale con ● INICIAR TRANSMISIÓN). **TikTok e Instagram tienen siempre su botón**: si aún no
  tienen URL o clave (cambian en cada directo), el botón muestra «⚙ … (configurar)» y lleva a Configuración.
* RTP/UDP y RTSP no tienen botón propio en la pantalla principal: se usan como protocolo principal o secundario
  desde «Protocolo y destino» / Configuración.
* **Orientación**: un destino 9:16 (TikTok/Instagram) añadido a una transmisión horizontal pone en marcha el
  codificador vertical en ese momento, sin cortar las demás salidas (la imagen puede congelarse un instante mientras se
  reconecta la fuente). Al apagar el último destino vertical, ese codificador se detiene.
* **Única excepción**: si la transmisión es **solo vertical** (p. ej. empezó con el botón de TikTok) y se añade una
  salida horizontal (YouTube, SRT, RTSP, RTP, NDI u OMT), hay que rehacer la codificación: la app lo pregunta antes y las
  salidas en curso se cortan 1-2 segundos y se reconectan solas. Para evitarlo, empiece por la salida horizontal.
* NDI y OMT piden confirmación si el teléfono está por debajo de lo recomendado para emitirlos a la vez que otra salida.
* La calidad automática y la protección térmica siguen funcionando con cualquier combinación de salidas.
* Si se emite a una plataforma desde una transmisión iniciada para vMix con un GOP de más de 2 s, la app pide un
  fotograma clave cada 2 s, como exigen las plataformas.

## Controles de cámara (Camera2)

* **Zoom**: usa el rango real (`CONTROL_ZOOM_RATIO`, incluye ultra gran angular < 1x en Android 11+).
* **Enfoque manual**: solo si la cámara lo admite (distancia mínima de enfoque > 0).
* **AF AUTO / BLOQUEAR AF**: continuo para vídeo o barrido único y bloqueo.
* **Exposición** (compensación EV), **BLOQ. AE**, **balance de blancos** (modos reales del equipo) y **BLOQ. AWB**.
* Lentes: muchos teléfonos exponen la gran angular/teleobjetivo como cámaras separadas en *CAMBIAR FUENTE*; otros solo a través del zoom de la cámara lógica.

## Flujo de trabajo recomendado

1. Conecta el teléfono a la misma red que el PC con vMix (mejor Ethernet por adaptador USB-C o Wi-Fi 5 GHz).
2. CONFIGURACIÓN → elige protocolo y destino → GUARDAR. Usa **DIAGNÓSTICO DE RED** para comprobar la IP de vMix.
3. Elige fuente, resolución, FPS y bitrate.
4. Configura la entrada en vMix (ver GUIA_VMIX.md).
5. INICIAR TRANSMISIÓN. La app puede pasar a segundo plano: la notificación muestra el estado y el botón DETENER.

## Modo broadcast

* Servicio en primer plano con notificación; WakeLock parcial y Wi-Fi de baja latencia.
* Pantalla encendida opcional.
* Protección térmica: al 70 % del bitrate en temperatura severa, 50 % en crítica y parada en emergencia.
* Registro: `Android/data/com.broadcastpro.app/files/logs/broadcastpro.log` (también visible en Configuración → VER REGISTRO).
* Algunos fabricantes (Xiaomi, Huawei, Samsung) cierran apps en segundo plano: desactiva la optimización de batería para Broadcast Pro.

## Gráficos y plataformas

* **GRÁFICOS** (pantalla principal): logotipo, rótulo inferior, reloj y marcador; se activan y desactivan en directo. Ver `GUIA_GRAFICOS.md`.
* **Plataformas**: en Configuración → Plataformas active YouTube, Facebook, TikTok, Instagram o un servidor propio y pegue la URL y la clave; elija el protocolo «Plataformas (RTMP/RTMPS)». YouTube y Facebook salen en horizontal 16:9 y TikTok e Instagram en vertical 9:16 (cambiable por destino); con el teléfono en horizontal, el marco amarillo de la vista previa indica la zona que sale en vertical, con tercios y zona segura (botón GUÍA 9:16 para mostrarlas siempre u ocultarlas). La **calidad automática** (activada por defecto) baja el bitrate si la conexión empeora para que la transmisión no se corte y lo vuelve a subir cuando mejora. Ver `GUIA_PLATAFORMAS.md`.
