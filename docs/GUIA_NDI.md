# NDI: guía de uso con vMix

NDI® es una marca registrada de Vizrt NDI AB. Más información en https://ndi.video.

## Cómo se incluye NDI en el APK

* El NDI SDK para Android **no está en este repositorio**, que es público. GitHub Actions lo descarga en cada compilación
  desde el secreto del repositorio `NDI_SDK_URL` (script `ci/fetch_ndi_sdk.sh`) y lo borra al terminar.
* Si el secreto existe y el SDK es válido, el APK incluye `libndi.so` (biblioteca de ejecución de NDI, redistribuible según
  la licencia del SDK) y `libabp_ndi.so` (puente JNI propio, `app/src/main/cpp/abp_ndi.cpp`). El resumen de cada ejecución de
  Actions indica «NDI incluido en el APK» o «APK sin NDI».
* Sin SDK, el APK se compila igual y la app muestra NDI como «no disponible en esta compilación». No hay simulación.
* Para compilar en local con NDI: `./gradlew :app:assembleDebug -PndiIncludeDir=<SDK>/include -PndiLibDir=<carpeta con arm64-v8a/libndi.so…>`.

## Cómo funciona

```
Cámara / USB / señal de prueba → codificador H.264 + AAC (hardware) ─┬→ SRT / RTP / RTSP
                                                                     └→ NdiOutput: decodificador H.264/AAC (hardware)
                                                                          → NV12 + PCM → NDI SDK (NDI High Bandwidth)
```

* El **NDI SDK estándar** solo acepta vídeo sin comprimir; envía **NDI High Bandwidth** (códec propio de NDI en la CPU).
  NDI|HX (H.264 directo) requiere el *NDI Advanced SDK*, con licencia comercial de Vizrt, y no se usa.
* La app decodifica su propio H.264 para alimentar NDI. Así NDI funciona con cualquier fuente sin tocar la captura, y
  puede usarse a la vez que otra salida (salida simultánea). Coste: un decodificador más (por hardware) y la compresión
  NDI en la CPU. A 1080p30 el consumo de CPU, la temperatura y la batería **deben medirse en el teléfono real**.
* Latencia: la salida NDI está diseñada para no acumular retraso (ver «Si NDI va con retraso»). Valor real pendiente de
  medir en teléfono + vMix.
* Nombre en la red: NDI anuncia la fuente como `NOMBRE-DEL-EQUIPO (nombre de fuente)`. El nombre de fuente se cambia en
  Configuración → NDI.
* Receptores conectados: la app consulta cada segundo cuántos receptores (vMix, Studio Monitor…) están conectados y lo
  muestra en las estadísticas; con al menos uno el indicador pasa a LIVE.
* Descubrimiento: NDI usa mDNS. La app mantiene el servicio mDNS de Android (NsdManager) y un bloqueo multicast de Wi-Fi.

## Configurar vMix

1. Teléfono y PC con vMix en **la misma red local** (Wi-Fi 5 GHz o Ethernet). NDI no funciona por datos móviles.
2. En la app: Configuración → nombre de fuente NDI (p. ej. «Cámara 2»). Después, en la pantalla principal, pulse
   **◉ INICIAR NDI**. (También puede elegir el protocolo NDI y usar INICIAR TRANSMISIÓN.)
3. En vMix: **Add Input → NDI / Desktop Capture**, elegir `NOMBRE-DEL-TELÉFONO (Cámara 2)` y aceptar.
4. Si no aparece: en el Firewall de Windows permita vMix y *NDI Access Manager* en redes privadas, y compruebe que el
   PC y el teléfono están en la misma subred. En la app, **BUSCAR FUENTES NDI EN LA RED** muestra lo que el teléfono ve
   (por ejemplo, las salidas NDI de vMix); si ve las de vMix, el descubrimiento funciona en esa red.
5. Ancho de banda: NDI High Bandwidth a 1080p30 usa unos 100–130 Mbps. En Wi-Fi conviene 720p o una red 5 GHz sin otros
   clientes.

## Botón NDI de la pantalla principal

| Situación | Qué hace el botón |
|---|---|
| Sin transmisión | **◉ INICIAR NDI**: inicia una transmisión solo por NDI, sin tocar el protocolo configurado |
| Transmitiendo por otro protocolo (SRT, RTP, RTSP, plataformas) | **◉ AÑADIR NDI A LA TRANSMISIÓN**: añade NDI con la misma codificación, sin cortar la salida principal. Recomendado ≥ 4 GB de RAM y ≥ 6 núcleos (NDI decodifica el vídeo para enviarlo sin comprimir); por debajo, la app avisa y permite «Añadir de todos modos» |
| NDI activo | **■ DETENER NDI**: apaga NDI; si era la única salida, detiene la transmisión |
| APK sin NDI | El botón aparece desactivado: «NDI NO INCLUIDO EN ESTE APK» |

## Si NDI va con retraso o a saltos

Medidas de la app para que NDI no acumule retraso:

* El fotograma decodificado se envía en cuanto sale del decodificador (antes se recogía al llegar el siguiente, lo que
  sumaba uno o varios fotogramas), y se pide al decodificador el modo de baja latencia (Android 11+, Qualcomm, Exynos).
* El envío a NDI es asíncrono con doble búfer: la compresión NDI de un fotograma se solapa con la decodificación del
  siguiente. La copia a NV12/I420 se hace por filas (memcpy), sin recorrer píxel a píxel.
* Si el teléfono no da abasto, los fotogramas con más de 150 ms de retraso no se envían: baja la fluidez pero el retraso
  no crece (el registro muestra «N fotograma(s) sin enviar… la salida no da abasto»).
* Si el decodificador se satura, se resincroniza en el siguiente fotograma clave en vez de enviar imagen corrupta.

Causas externas habituales (la app no puede corregirlas):

* **Red**: NDI High Bandwidth necesita ~100–130 Mbps a 1080p30 (~50–60 Mbps a 720p30). Por datos móviles, VPN o Wi-Fi
  2,4 GHz compartido habrá retraso y cortes. Use Wi-Fi 5/6 GHz en la misma red que vMix, o 720p para NDI.
* **CPU del teléfono**: si el registro muestra fotogramas sin enviar, baje a 720p o 30 FPS.
* **vMix**: en la entrada NDI, desactive el búfer si está activado y compruebe que el PC no descarta fotogramas.

Qué anotar si persiste: modelo de teléfono y versión de Android, resolución/FPS, tipo de red (banda Wi-Fi, señal),
versión de vMix, retraso medido (cronómetro en pantalla grabado frente a la salida de vMix) y las líneas «NDI:» del registro.

## Herramientas de comprobación en la app

* **AUTOPRUEBA NDI** (Configuración → NDI): crea un emisor NDI temporal y un **receptor NDI real** en el propio teléfono, y
  muestra cuántos fotogramas de vídeo y audio llegaron. Comprueba que la biblioteca NDI, el descubrimiento y el transporte
  funcionan en ese teléfono. No sustituye a la prueba con vMix.
* **BUSCAR FUENTES NDI EN LA RED**: lista las fuentes NDI visibles durante 4 s.

## Qué está comprobado y qué no

* Comprobado en CI: que el código nativo compila con el SDK descargado y que el APK incluye las bibliotecas; en el emulador,
  la autoprueba y la recepción de la propia transmisión NDI con el receptor del SDK (ver `docs/PLAN_DE_PRUEBAS.md`).
* **Pendiente de validación física**: recepción en **vMix**, estabilidad, CPU, temperatura y batería en un teléfono real,
  y funcionamiento en la red Wi-Fi de producción.
