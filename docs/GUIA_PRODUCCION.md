# Producción: STANDBY / EN VIVO, dos fuentes y PiP

Todo lo de esta guía se decide **antes del codificador**, en el compositor OpenGL (`overlay/GlCompositor.kt`). La
transmisión es una sola: el codificador, las salidas (SRT, RTSP, NDI, OMT, plataformas…) y sus conexiones no se
detienen, no se reinician ni se reconectan al cambiar lo que sale al aire.

```
 Fuente 1 · USB-C (capturadora UVC) ─┐
 Fuente 2 · cámara del teléfono ─────┼─► compositor: STANDBY | fuente principal (+ PiP) + gráficos ─► codificador(es) ─► salidas
 Imagen de espera (galería) ─────────┘                                                         └─► vista previa
```

## 1. STANDBY / EN VIVO

- **IMAGEN DE ESPERA…** (pantalla principal) o **Configuración → STANDBY → ELEGIR DE LA GALERÍA** abre la galería del
  teléfono (selector de fotos en Android 13+). La imagen se copia dentro de la app, así que sigue disponible en las
  próximas sesiones aunque se borre el original. Se puede cambiar en cualquier momento, también en directo.
  Sin imagen propia se muestra un cartel «EN ESPERA». **QUITAR** vuelve al cartel.
- **STANDBY** pone la imagen de espera al aire; **EN VIVO** vuelve a la fuente principal. El cambio se aplica en el
  siguiente fotograma.
- **Iniciar en STANDBY** (casilla en la pantalla principal y en Configuración): toda transmisión empieza mostrando la
  imagen. También se puede pulsar STANDBY antes de INICIAR.
- La imagen se muestra completa, sin recortar ni deformar (bandas negras si su proporción no coincide con la salida,
  p. ej. una imagen 16:9 en TikTok 9:16).
- En STANDBY la vista previa muestra la imagen y, en pequeño abajo a la derecha, la fuente principal para poder
  encuadrar antes de pasar a EN VIVO (ese recuadro **no** sale al aire).
- El audio sigue saliendo en STANDBY; use SILENCIAR si no quiere sonido durante la espera.

## 2. Dos fuentes con cambio directo

- **Fuente 1** es la elegida en CAMBIAR FUENTE: normalmente la capturadora UVC por USB-C (también puede ser una cámara).
- **Fuente 2** es la cámara integrada del teléfono: **ACTIVAR FUENTE 2** la abre a la vez que la Fuente 1 y
  **CÁMARA TRASERA ⇄ / FRONTAL** cambia de cámara. Se puede activar, desactivar o cambiar de cámara en directo.
- **FUENTE 1 · USB-C** / **FUENTE 2 · …** eligen la fuente principal. Las dos fuentes están abiertas todo el tiempo,
  por eso el cambio es instantáneo (corte en el siguiente fotograma) y no interrumpe la transmisión.
- Cada fuente puede tener su propia resolución: el compositor la encuadra a la salida sin deformar.
- Si la fuente al aire se desconecta, la salida no se queda sin vídeo: se repite el último fotograma al ritmo configurado
  hasta que vuelva (o hasta que se pase a la otra fuente o a STANDBY).

**Limitaciones del teléfono**

- USB-C + cámara del teléfono a la vez es el uso previsto (la capturadora no usa el servicio de cámaras de Android).
- Dos cámaras integradas a la vez (p. ej. Fuente 1 = trasera y Fuente 2 = frontal) solo se permiten si Android declara
  que el teléfono puede usarlas simultáneamente (`getConcurrentCameraIds`, Android 11+). Si no, la app lo explica y no
  intenta abrirlas, para no dejar sin imagen a la Fuente 1.
- Dos fuentes abiertas consumen más batería y temperatura; la protección térmica sigue activa.

## 3. Picture in Picture (PiP)

- **PiP: SÍ / NO** muestra la otra fuente en una ventana con borde blanco sobre la principal.
- **⇄ INTERCAMBIAR** cambia cuál es la principal y cuál la ventana.
- **POSICIÓN** recorre las cuatro esquinas (↖ ↗ ↘ ↙).
- **− TAMAÑO / + TAMAÑO** ajustan la ventana entre el 15 % y el 50 % del ancho de la salida, en pasos del 5 %.
- La ventana conserva la proporción de cada salida, de modo que en la salida vertical 9:16 también queda bien colocada.
  Los gráficos (rótulos, logo, marcador) quedan por encima del PiP.
- Posición y tamaño se guardan para la próxima vez.

## 4. Sin OpenGL

Si el teléfono no ofrece OpenGL ES 2 utilizable, la app funciona como antes (Fuente 1 directa al codificador) y avisa
de que STANDBY, PiP y la Fuente 2 no están disponibles.

## 5. Qué se ha probado y qué no

Probado automáticamente en CI (ver `PLAN_DE_PRUEBAS.md`, A-37 a A-41): geometría del PiP y reloj (núcleo) y, en el
emulador, una única transmisión SRT recibida sin cortes mientras se pasa por STANDBY, Fuente 1, Fuente 2, PiP en dos
posiciones y tamaños, intercambio y vuelta a STANDBY, comprobando en el vídeo recibido qué sale al aire en cada paso.
En el emulador la Fuente 1 y la Fuente 2 son señales de prueba generadas por la app.

Pendiente de validación física (P-38 a P-43): capturadora UVC real por USB-C a la vez que la cámara del teléfono,
cámaras reales frontal/trasera, rendimiento y temperatura con dos fuentes durante 60 min, y recepción en vMix.
