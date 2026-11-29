# Solución de errores

| Síntoma | Causa probable | Solución |
|---|---|---|
| «El codificador no admite …» | Resolución/FPS fuera de las capacidades del chip | Baja a 1080p o 30 FPS. La app solo ofrece lo que el equipo declara |
| No aparece 25 o 50 FPS | La cámara no tiene un rango AE fijo de 25/50 | Limitación del hardware; usa 30/60 |
| Vista previa negra | Otra app usa la cámara, o falta permiso | Cierra la otra app; Ajustes → Apps → Broadcast Pro → Permisos |
| DISCONNECTED con «Cámara desconectada» | El sistema reclamó la cámara | La app reintenta cada 2 s automáticamente |
| Capturadora no aparece | Sin OTG, cable sin datos, o falta alimentación | Usa hub con alimentación; comprueba OTG; reconecta |
| «Permiso USB denegado» | Se rechazó el diálogo | Reconecta y acepta; marca «Usar siempre» |
| «La capturadora no ofrece WxH» | Modo no soportado | El mensaje lista los modos reales; elige uno de ellos |
| «Transmitiendo por Datos móviles» con aviso de IP privada | El destino (p. ej. 10.10.10.2) es una IP de red local y no hay VPN | Active la VPN que enlaza con el PC de vMix, o use la IP pública del router de vMix con el puerto UDP redirigido. Ver REQUISITOS_RED.md |
| Aviso «vMix normalmente no podrá conectarse» (RTSP/SRT Listener por datos móviles) | El operador móvil no admite conexiones entrantes (CGNAT) | Use SRT Caller hacia vMix, una VPN, o Wi-Fi/Ethernet |
| SRT «reconectando» sin fin (Caller) | vMix no escucha, IP/puerto erróneo, firewall | Revisa entrada SRT Listener en vMix y la regla UDP; usa DIAGNÓSTICO |
| SRT conecta y cae | Contraseña/longitud de clave distinta | Deben coincidir exactamente en ambos lados |
| Cortes con SRT por Wi-Fi | Latencia demasiado baja | Sube a 300–500 ms o baja el bitrate |
| RTSP 503 | El codificador aún no generó SPS/PPS | Espera 1–2 s tras INICIAR y reintenta |
| RTSP sin imagen por UDP | Firewall del PC bloquea los puertos de cliente | Usa «RTSP over TCP» en el receptor |
| RTP sin imagen | SDP desactualizado o puertos bloqueados | Exporta de nuevo el SDP; abre UDP 5004–5007 |
| Audio desfasado | Fuente con retardo propio (capturadora HDMI) | La app corrige la deriva del reloj; el retardo fijo de la capturadora se compensa en vMix (Audio delay) |
| Sin audio | Permiso de micrófono denegado o entrada USB ausente | Concede el permiso; elige «Micrófono integrado» |
| Baja el bitrate solo | Protección térmica | Ventila el equipo, retira la funda, baja resolución |
| La transmisión se corta con la pantalla apagada | Optimización de batería del fabricante | Ajustes → Batería → sin restricciones para Broadcast Pro |

Registro de errores: `Android/data/com.broadcastpro.app/files/logs/broadcastpro.log` (adjúntalo al reportar fallos)
o `adb logcat -s BroadcastPro`.
