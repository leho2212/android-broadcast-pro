# Servidor RTSP

El teléfono actúa como **servidor RTSP 1.0** (RFC 2326). El receptor (vMix, VLC, FFmpeg) se conecta a:

```
rtsp://IP_DEL_TELEFONO:8554/live
```

| Parámetro | Valor por defecto | Notas |
|---|---|---|
| Puerto | 8554 | Android no permite puertos < 1024 sin root (no se puede usar 554) |
| Ruta | `live` | Cualquier otra ruta devuelve 404 |
| Clientes máx. | 4 | Cada cliente recibe la misma codificación; solo aumenta el tráfico de red |
| Pistas | `trackID=0` H.264, `trackID=1` AAC | El audio solo se anuncia si está activo |
| Transporte | UDP unicast o TCP intercalado | Si hay pérdidas por Wi-Fi, usa TCP en el receptor |
| Sesión | 60 s de inactividad | Se renueva con GET_PARAMETER/OPTIONS o RTCP |

Métodos: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER.

Comportamiento:

* Cada cliente empieza a recibir vídeo en un fotograma clave (la app pide un IDR al recibir PLAY).
* Se envían RTCP Sender Reports para la sincronización A/V.
* Si un cliente TCP no lee a tiempo, se descartan paquetes y se reanuda en el siguiente IDR sin afectar al resto.
* Si un cliente se desconecta, puede volver a conectarse en cualquier momento mientras la transmisión siga activa.

Comprobación en el PC: `ffplay -rtsp_transport tcp rtsp://IP_DEL_TELEFONO:8554/live`

Sin autenticación en la v1.0: úsalo solo en redes de producción de confianza.
