# Configuración de SRT

Implementación: **libsrt** real (biblioteca `srtdroid-core` 1.10.0), modo *live* (`SRTO_TRANSTYPE=LIVE`),
carga útil MPEG-TS de 1316 bytes (7 × 188), H.264 + AAC (ADTS).

| Parámetro | Rango | Notas |
|---|---|---|
| Modo | Caller / Listener / Rendezvous | Caller es el más simple con vMix en Listener |
| IP destino | IPv4 | No se usa en Listener |
| Puerto | 1–65535 | UDP. Por defecto 9000 |
| Latencia | 20–8000 ms | Búfer de retransmisión (ARQ). Regla práctica: ≥ 4 × RTT, mínimo 80 ms en LAN, 200–500 ms en Wi-Fi |
| Contraseña | vacío o 10–79 caracteres | Activa cifrado AES |
| Cifrado | AES-128/192/256 | `SRTO_PBKEYLEN` 16/24/32 |
| Stream ID | texto | Opcional, para servidores que enrutan por ID |

## Recuperación y reconexión

* **Recuperación de paquetes**: SRT retransmite los paquetes perdidos (NAK) dentro de la ventana de latencia; los
  que llegan tarde se descartan (TLPKTDROP) para no aumentar el retardo.
* **Reconexión automática**: si se pierde el enlace, la app reintenta cada 0,5 s → 5 s (espera progresiva).
  Al reconectar reinicia el MPEG-TS y fuerza un fotograma clave.
* **Estadísticas** (cada segundo, de `srt_bstats`): paquetes perdidos, retransmitidos, RTT y ancho de banda estimado.

## Comprobación sin vMix (en el PC)

```bash
# Teléfono en Caller hacia el PC:
ffplay "srt://0.0.0.0:9000?mode=listener&latency=120000"
# Teléfono en Listener:
ffplay "srt://IP_DEL_TELEFONO:9000?mode=caller&latency=120000"
```
(En FFmpeg la latencia va en microsegundos; añade `&passphrase=...` si usas cifrado.)
