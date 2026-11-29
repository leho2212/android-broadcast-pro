# Requisitos de red

* Funciona en **red local sin Internet**. Teléfono y PC con vMix en la misma subred (o enrutada sin NAT).
* Preferencia: **Ethernet** (adaptador USB-C con chip compatible: RTL8153, AX88179) > Wi-Fi 5/6 GHz > 2,4 GHz.
* Ruta automática (Configuración → Red → Interfaz «Automática»): si el destino está en la subred de una interfaz
  (Wi-Fi, Ethernet, USB o VPN) se usa esa; si no, la ruta del sistema de Android, que incluye la VPN activa y los
  datos móviles. Se puede fijar una interfaz concreta. RTP se enlaza a esa red (`Network.bindSocket`); SRT fija la
  red del proceso (`bindProcessToNetwork`) porque libsrt crea sus sockets en código nativo; RTSP escucha en todas.
* La pantalla principal muestra en «Red» por dónde sale la transmisión, y debajo los avisos de red.

## Transmitir por datos móviles (4G/5G)

La app permite transmitir por datos móviles; solo se bloquea si no hay ninguna red activa.

| Modo | ¿Funciona por datos móviles? |
|---|---|
| **SRT Caller** hacia una **IP pública** (o nombre DNS) con el puerto UDP redirigido al PC de vMix | Sí. Es el modo recomendado |
| SRT Caller o RTP hacia una **IP privada** (10.x, 172.16–31.x, 192.168.x) a través de una **VPN** (WireGuard, Tailscale, ZeroTier…) | Sí, si la VPN está activa en el teléfono y enruta esa IP |
| SRT Caller o RTP hacia una **IP privada sin VPN** | No: esa IP no existe en Internet. La app transmite igualmente, pero muestra un aviso |
| **RTSP** o **SRT Listener** (vMix se conecta al teléfono) | Normalmente no: el operador usa NAT (CGNAT) y no admite conexiones entrantes. La app avisa; use una VPN o SRT Caller |
| SRT Rendezvous | Depende del NAT del operador; no está garantizado |

Por datos móviles conviene un bitrate de 3–6 Mbps a 1080p30 y una latencia SRT de 1000–2000 ms (redes móviles con
más fluctuación que una red local). El consumo es de unos 2,7 GB por hora a 6 Mbps.

## Puertos

| Protocolo | Dirección | Puertos (por defecto) | Abrir en el PC con vMix |
|---|---|---|---|
| SRT Caller | Teléfono → PC | UDP 9000 | Entrada UDP 9000 |
| SRT Listener | PC → Teléfono | UDP 9000 en el teléfono | Salida (normalmente permitida) |
| SRT Rendezvous | Ambos | UDP 9000 en los dos | Entrada UDP 9000 |
| RTP | Teléfono → PC | UDP 5004–5007 | Entrada UDP 5004–5007 |
| RTSP | PC → Teléfono | TCP 8554 + UDP del servidor (20000–60000) o todo por TCP 8554 | Entrada UDP de los puertos de cliente que elija vMix, o usar RTSP sobre TCP |

## Firewall de Windows (PowerShell como administrador)

```powershell
New-NetFirewallRule -DisplayName "BroadcastPro SRT" -Direction Inbound -Protocol UDP -LocalPort 9000 -Action Allow
New-NetFirewallRule -DisplayName "BroadcastPro RTP" -Direction Inbound -Protocol UDP -LocalPort 5004-5007 -Action Allow
```
Comprueba también que la red de Windows esté marcada como **Privada** y que vMix tenga permiso en el firewall.

## Ancho de banda

Reserva al menos 1,5 × el bitrate configurado (SRT necesita margen para retransmisiones):

| Perfil | Bitrate típico | Red mínima recomendada |
|---|---|---|
| 720p30 | 3–4,5 Mbps | Wi-Fi 5 GHz estable |
| 1080p30 | 6–8 Mbps | Wi-Fi 5 GHz con buena señal o Ethernet |
| 1080p60 | 10–12 Mbps | Ethernet o Wi-Fi 6 dedicado |
| 4K30 | 25–35 Mbps | Ethernet |

## Diagnóstico

Configuración → **DIAGNÓSTICO DE RED** informa: interfaces e IP, si el destino está en la misma subred,
respuesta al eco y latencia estimada, y si el puerto TCP 8088 (interfaz web de vMix) está abierto.
Durante la transmisión se muestran bitrate real, paquetes, pérdidas/retransmisiones y RTT (SRT).
