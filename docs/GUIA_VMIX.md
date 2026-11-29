# Configuración de vMix

> **Importante.** La recepción en vMix **no se ha podido comprobar** durante el desarrollo (no hay vMix en el
> entorno). Lo que sí está comprobado: los flujos generados por la app se reciben y decodifican sin errores con
> **FFmpeg** (RTP+SDP, RTSP TCP/UDP, MPEG-TS). Los pasos de vMix siguientes se basan en su documentación y deben
> validarse en la prueba física (ver PLAN_DE_PRUEBAS.md). Los nombres exactos de menús pueden variar según la versión de vMix.

## Antes de empezar (todas las opciones)

1. Anota la **IP del PC con vMix** (`ipconfig` en Windows) y la **IP del teléfono** (sección Red de la app).
2. Ambos en la misma red local. Permite los puertos en el Firewall de Windows (ver REQUISITOS_RED.md).

## SRT (recomendado para vMix)

| App (teléfono) | vMix → Add Input → **Stream / SRT** |
|---|---|
| **Caller** → IP del PC, puerto 9000 | Tipo **SRT (Listener)**, puerto 9000 |
| **Listener** en el puerto 9000 | Tipo **SRT (Caller)**, Hostname = IP del teléfono, puerto 9000 |
| **Rendezvous** IP del PC, puerto 9000 | Tipo **SRT (Rendezvous)**, IP del teléfono, puerto 9000 |

* **Latency**: mismo valor en ambos extremos (SRT negocia el mayor). Red cableada: 80–120 ms; Wi-Fi: 200–500 ms.
* **Passphrase** y **Key Length** (AES-128/192/256) idénticos en ambos lados, o ambos vacíos.
* **Stream ID**: déjalo vacío salvo que vMix lo pida.
* Contenido: MPEG-TS con H.264 + AAC.

## RTSP

1. En la app: protocolo **Servidor RTSP**, puerto 8554, ruta `live`. INICIAR TRANSMISIÓN.
2. vMix → Add Input → **Stream / SRT** → tipo **RTSP** (o **RTSP over TCP** si hay pérdidas por Wi-Fi).
3. URL: `rtsp://IP_DEL_TELEFONO:8554/live`
4. Funciona con hasta 4 clientes simultáneos (configurable).

## RTP + SDP

1. En la app: protocolo **RTP/UDP + SDP**, IP destino = PC con vMix, puerto 5004 (vídeo), 5006 (audio).
2. INICIAR TRANSMISIÓN y pulsa **GUARDAR / COMPARTIR SDP** para pasar `broadcastpro.sdp` al PC.
3. vMix: según su documentación, las entradas *Stream* aceptan URLs que FFmpeg sabe abrir. **No está comprobado
   que vMix acepte un archivo `.sdp` local**. Si vMix no lo abre, usa SRT o RTSP (contienen el mismo H.264/AAC),
   o recibe el RTP con FFmpeg/VLC en el PC (`ffplay -protocol_whitelist file,udp,rtp -i broadcastpro.sdp`).
4. RTP no es RTSP ni MPEG-TS/UDP: son flujos RTP elementales (RFC 6184 / RFC 3640) descritos por el SDP.

## NDI

Disponible si el APK se compiló con el NDI SDK (ver GUIA_NDI.md). En vMix: *Add Input → NDI / Desktop Capture* → `NOMBRE-DEL-TELÉFONO (nombre de fuente)`. Solo en red local. Recepción en vMix pendiente de validación física.

## Recomendaciones

* Activa en vMix *Hardware decoding* si la entrada lo ofrece.
* Ajusta en la app el bitrate a la red: 1080p30 ≈ 6–8 Mbps; 720p30 ≈ 3–4,5 Mbps; 1080p60 ≈ 10–12 Mbps.
* GOP = FPS (un fotograma clave por segundo) para que vMix enganche rápido.
