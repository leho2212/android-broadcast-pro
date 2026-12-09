# Manual de usuario

## Pantalla principal

La app trabaja en horizontal. A la izquierda, la **vista previa** con el indicador de estado y,
debajo, los **controles de cámara**. A la derecha, la **consola**:

| Zona | Función |
|---|---|
| Lámparas LIVE / CONNECTED / DISCONNECTED / ERROR | Estado global. LIVE = al menos un receptor está recibiendo. CONNECTED = transmitiendo o servidor activo esperando receptor. DISCONNECTED = fuente o enlace perdido, reintentando. ERROR = fallo que requiere atención. |
| Estado | Mensajes de cada salida y de la fuente |
| ● INICIAR TRANSMISIÓN | Arranca codificador, audio y salida(s) |
| ◉ INICIAR NDI / AÑADIR NDI / DETENER NDI | Inicia NDI solo, lo añade a la transmisión en curso o lo apaga (ver `GUIA_NDI.md`) |
| ■ DETENER TRANSMISIÓN | Detiene todo y libera la red |
| CAMBIAR FUENTE | Lista cámaras (trasera, frontal, otras lentes, externas), capturadoras USB y la **señal de prueba** (barras de color con hora y contador de fotogramas, útil para ajustar vMix y medir latencia). En directo cambia la fuente sin cortar la salida (misma resolución) |
| CONFIGURACIÓN | Destinos, SRT, RTSP, audio, red, salida simultánea, registro |
| Protocolo y destino | SRT, RTP/UDP + SDP, servidor RTSP y NDI (si el APK incluye el NDI SDK; si no, aparece como no disponible) |
| Calidad | Resolución (720p/1080p/4K), FPS (25/30/50/60) y bitrate. **Solo se listan combinaciones que la cámara y el codificador del teléfono declaran soportar** |
| Audio | Vúmetro (pico y RMS en dBFS), SILENCIAR/ACTIVAR AUDIO y volumen 0–200 % |
| Red y estadísticas | IP local, códec, bitrate real medido, paquetes, tramas descartadas, pérdidas/retransmisiones y RTT (SRT), clientes (RTSP), temperatura y batería |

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
