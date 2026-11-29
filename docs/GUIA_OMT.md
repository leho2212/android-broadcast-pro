# Guía OMT (Open Media Transport)

OMT es un protocolo abierto (licencia MIT) para enviar vídeo y audio por una red local con muy poca latencia.
vMix lo admite en **Add Input → NDI / OMT**. Esta guía explica cómo lo implementa Android Broadcast Pro, cómo
usarlo con vMix y qué está verificado y qué no.

> **Estado:** el emisor OMT de la app se ha probado contra la **biblioteca receptora oficial (libomtnet + libvmx)**
> en CI (ver «Resultados»). **No se ha probado todavía con vMix ni en un teléfono real.** Hasta entonces, la
> compatibilidad con vMix no se da por demostrada.

## 1. Arquitectura

```
Cámara / USB / señal de prueba
        │
        ▼
MediaCodec H.264 + AAC (una sola codificación) ──► StreamHub ──► SRT / RTP / RTSP / RTMP / NDI …
                                                       │
                                                       ▼
                                   OmtOutput (DecodingSink, hilo propio)
                                   ├─ MediaCodec decodifica H.264 → YUV 4:2:0 (hardware si existe)
                                   ├─ libvmx (JNI, abp_omt.cpp) → VMX1 + longitud de vista previa
                                   ├─ MediaCodec decodifica AAC → PCM 16 bits → FPA1 (float planar)
                                   └─ OmtSender (Kotlin, broadcast-core/omt) → TCP 6400–6600 → receptores
                                   NsdManager anuncia «EQUIPO (Fuente)._omt._tcp.local»
```

| Pieza | Archivo |
|---|---|
| Protocolo (cabeceras, metadatos XML exactos, FPA1, nombres) | `broadcast-core/src/main/kotlin/com/broadcastpro/core/omt/OmtProtocol.kt` |
| Emisor TCP (conexiones, suscripciones, tally, vista previa, calidad sugerida, colas) | `broadcast-core/.../omt/OmtSender.kt` |
| Salida de la app | `app/.../output/OmtOutput.kt` |
| Decodificación común con NDI | `app/.../output/DecodingSink.kt` |
| JNI y DNS-SD | `app/.../output/OmtNative.kt`, `app/src/main/cpp/abp_omt.cpp`, `app/src/main/cpp/CMakeLists.txt` |
| Códec VMX (sin modificar) | `third_party/libvmx/` |
| Receptor oficial para pruebas | `ci/omt-tool/`, `ci/build_omt_tool.sh` |

### Por qué el emisor está escrito en Kotlin

La biblioteca oficial en C (`libomt`) es un envoltorio de `libomtnet`, que está escrita en .NET y se compila con
NativeAOT. No existe una versión para Android y no se puede usar en una app Android sin llevar un entorno .NET
completo. Por eso:

- el **transporte** (TCP, cabeceras, metadatos, tally, calidad) se ha **portado a Kotlin** siguiendo
  `PROTOCOL.md` y el código de `libomtnet` (commit `27aa7ee`), y
- el **códec VMX** es el original en C++ (`libvmx`, commit `31724bb`), compilado con el NDK.

La compatibilidad del port se comprueba en CI conectando el **receptor oficial de libomtnet** al emisor de la app.

### Ruta de vídeo: decodificar el H.264 frente a capturar sin comprimir

La app codifica una sola vez en H.264 para todas las salidas. OMT necesita VMX, así que hay dos opciones:

| Ruta | Ventajas | Inconvenientes |
|---|---|---|
| **H.264 → decodificar → VMX** (la implementada) | Funciona igual con cámara, USB, señal de prueba y gráficos; no toca la captura; misma imagen que las demás salidas | Una decodificación extra (por hardware en la mayoría de teléfonos); la calidad queda limitada por el bitrate H.264 configurado |
| Captura sin comprimir → VMX (antes del codificador) | Sin pérdida de H.264; algo menos de latencia | Requiere una segunda superficie de captura y copiar cada fotograma desde la GPU; cambia el motor de captura y los gráficos; más riesgo para las salidas existentes |

Se eligió la primera por no alterar las salidas que ya funcionan. **Consejo:** para OMT, suba el bitrate H.264
(p. ej. 15–20 Mbps a 1080p30) para que la imagen que recibe VMX tenga más calidad.

## 2. Dependencias y licencias

| Componente | Uso | Licencia |
|---|---|---|
| libvmx (Open Media Transport Contributors) | Códec VMX dentro del APK | MIT (`third_party/libvmx/LICENSE.txt`) |
| sse2neon.h (incluido en libvmx) | Instrucciones SSE en ARM64 | MIT |
| libomtnet | Referencia del protocolo; solo se usa en CI como receptor | MIT |

No se incluye ningún componente que no permita redistribución. Los avisos MIT se conservan en `third_party/libvmx/`
y en los comentarios de los archivos portados.

## 3. Compilación para Android

No necesita nada extra: `./gradlew :app:assembleDebug` compila `libabp_omt.so` con CMake y el NDK.

| ABI | OMT |
|---|---|
| arm64-v8a (casi todos los teléfonos actuales) | Sí (ruta NEON de libvmx con sse2neon) |
| x86_64 (emuladores) | Sí, si la CPU tiene LZCNT (AVX2 opcional, se detecta al ejecutar) |
| armeabi-v7a (teléfonos de 32 bits) | **No**: libvmx no tiene versión de 32 bits. El botón aparece desactivado con el motivo |

## 4. Uso

### En el teléfono

1. **Configuración → OMT**: nombre del equipo (vacío = nombre del teléfono), nombre de fuente y calidad.
2. Pantalla principal → **◈ INICIAR OMT**. Si ya hay una transmisión (SRT, RTSP, plataformas…), el botón dice
   **◈ AÑADIR OMT A LA TRANSMISIÓN** y la añade **sin cortar la que está en curso**. Si el teléfono está por debajo de
   lo recomendado (4 GB de RAM y 6 núcleos), pide confirmación antes («Añadir de todos modos»).
3. **■ DETENER OMT** quita OMT. Si era la única salida, se detiene la transmisión.

En las estadísticas aparece el bloque `[OMT]`: nombre anunciado, puerto TCP, resolución, FPS, calidad en uso,
receptores, tiempo de codificación VMX por fotograma, fotogramas enviados y descartados, bitrate real y errores.

### En vMix

**Add Input → NDI / OMT** y elija `EQUIPO (Fuente)`. Si no aparece en la lista (mDNS bloqueado en la red), escriba
la dirección a mano: `omt://IP-DEL-TELÉFONO:6400` (el puerto exacto se ve en las estadísticas).

## 5. Red y puertos

| Uso | Puerto |
|---|---|
| Emisor OMT (TCP, uno por fuente) | primer libre entre **6400 y 6600** |
| Descubrimiento mDNS / DNS-SD (`_omt._tcp`) | UDP 5353 multidifusión |

Ancho de banda aproximado por receptor (datos de OMT para 1080p60; a 30 fps es la mitad):

| Calidad | 1080p60 | 1080p30 (aprox.) |
|---|---|---|
| LOW | ≈ 80 Mbps | ≈ 40 Mbps |
| MEDIUM | ≈ 200 Mbps | ≈ 100 Mbps |
| HIGH | ≈ 290 Mbps | ≈ 145 Mbps |
| DEFAULT | la que pida el receptor (vMix suele pedir MEDIUM) | |

OMT no está pensado para Internet ni para datos móviles. Use Ethernet (adaptador USB-C) o Wi-Fi 5/6 con buena señal.
Cada receptor adicional multiplica el tráfico. La app solo codifica VMX cuando al menos un receptor pide vídeo.

## 6. Resoluciones y calidad

- La resolución y los FPS son los de la transmisión (Calidad en la pantalla principal).
- La app indica el ritmo de fotogramas nominal en la cabecera OMT y la marca de tiempo real de cada fotograma.
- Si un receptor es más lento que el emisor, se descartan fotogramas en su cola (contador «descartadas») y los
  demás receptores no se ven afectados.

## 7. Solución de problemas

| Síntoma | Causa probable | Qué hacer |
|---|---|---|
| El botón dice «OMT NO DISPONIBLE (REQUIERE 64 BITS)» | Teléfono de 32 bits | No tiene solución con libvmx; use NDI o SRT |
| vMix no lista la fuente | mDNS bloqueado (aislamiento de clientes Wi-Fi, VLAN distintas, firewall) | Añádala a mano con `omt://IP:6400`; en Configuración → OMT pulse BUSCAR FUENTES OMT para ver si el teléfono ve otras fuentes |
| La fuente aparece pero se queda en negro | Firewall de Windows bloquea TCP 6400–6600 de salida/entrada | Permita vMix en el firewall para redes privadas |
| Imagen a saltos, «descartadas» sube | Red insuficiente para la calidad | Baje a LOW, use cable, o reduzca a 720p |
| «VMX ms/fotograma» mayor que 1000/FPS | CPU insuficiente para la resolución | Baje resolución o FPS |
| El teléfono se calienta | Decodificar + VMX además de H.264 | Emita solo OMT (DETENER la otra salida) o baje resolución |

## 8. Limitaciones conocidas

- No hay versión para ARM de 32 bits (limitación de libvmx).
- La imagen pasa por H.264 antes de VMX (ver sección 1).
- No se implementa el servidor de descubrimiento opcional de OMT (puerto 6399); solo mDNS/DNS-SD.
- Solo vídeo 8 bits 4:2:0 (sin alfa ni 10 bits).
- No se reciben fuentes OMT (la app solo emite).

## 9. Resultados de las pruebas

Ver `docs/PLAN_DE_PRUEBAS.md`, filas **A-31 a A-36** (automáticas) y **P-21 a P-25** (pendientes de validación física).

| Prueba (receptor oficial libomtnet) | Resultado |
|---|---|
| Núcleo Kotlin, 720p30 + audio 1 kHz | ✅ 178 fotogramas a 30 fps, colores exactos, audio pico 0,5, tally |
| App en emulador 720p30 | ✅ imagen y audio correctos; ≈ 6–10 fps (límite del emulador) |
| App en emulador 1080p30 | ✅ imagen correcta; ≈ 6–8 fps (límite del emulador) |
| Descubrimiento DNS-SD en el dispositivo | ✅ «SDK_GPHONE64_X86_64 (ABP_CI)» |
| Reconexión de un segundo receptor | ✅ |
| OMT añadido a RTSP y retirado sin cortarlo | ✅ |
| vMix | ⏳ pendiente (P-21) |
| Teléfono real: 30/60 fps, latencia, 60 min | ⏳ pendiente (P-22 a P-24) |
