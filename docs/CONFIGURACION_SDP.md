# Configuración SDP (RTP/UDP)

La salida RTP envía dos flujos RTP elementales y un archivo SDP los describe:

| Flujo | Puerto (por defecto) | Payload Type | Formato |
|---|---|---|---|
| Vídeo RTP | 5004 (par, configurable) | 96 (96–127) | H.264, RFC 6184, packetization-mode=1 (NAL única + FU-A), MTU 1200 |
| Vídeo RTCP | 5005 | — | Sender Report cada 1 s |
| Audio RTP | 5006 (puerto + 2) | 97 | AAC-LC, RFC 3640 mpeg4-generic, AAC-hbr |
| Audio RTCP | 5007 | — | Sender Report cada 1 s |

SPS/PPS se envían en el SDP (`sprop-parameter-sets`) **y** dentro de banda antes de cada IDR.

## Dónde obtener el SDP

* Botón **GUARDAR / COMPARTIR SDP** (visible durante una transmisión RTP).
* Archivo: `Android/data/com.broadcastpro.app/files/sdp/broadcastpro.sdp`.
* El SDP cambia si cambias resolución, perfil, frecuencia de audio o puertos: vuelve a exportarlo.

## Ejemplo real (generado por las pruebas automáticas, 720p30, AAC 48 kHz estéreo)

```
v=0
o=- 1795901723 1 IN IP4 127.0.0.1
s=Android Broadcast Pro RTP
c=IN IP4 127.0.0.1
t=0 0
a=tool:AndroidBroadcastPro
m=video 30416 RTP/AVP 96
a=rtpmap:96 H264/90000
a=fmtp:96 packetization-mode=1;profile-level-id=64001F;sprop-parameter-sets=Z2QAH6y0AoAt2AiAAAADAIAAAB4HjBlQ,aO8Pyw==
a=framerate:30
a=framesize:96 1280-720
m=audio 30418 RTP/AVP 97
a=rtpmap:97 mpeg4-generic/48000/2
a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=1190
```

En una transmisión real `c=IN IP4` lleva la IP del PC receptor y los puertos son los configurados.

## Recepción de comprobación en el PC

```bash
ffplay -protocol_whitelist file,udp,rtp -i broadcastpro.sdp
# o grabar:
ffmpeg -protocol_whitelist file,udp,rtp -i broadcastpro.sdp -c copy prueba.mkv
```

## Multicast

Si indicas una IP multicast (239.x.x.x) como destino, el SDP la refleja. La red debe soportar IGMP snooping;
en Wi-Fi doméstico el multicast suele degradarse. No probado físicamente.
