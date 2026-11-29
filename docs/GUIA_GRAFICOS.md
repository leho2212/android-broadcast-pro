# Gráficos sobre la imagen

## Qué se puede mostrar

| Elemento | Opciones |
|---|---|
| Logotipo | Imagen PNG (con transparencia) elegida del teléfono; esquina y tamaño (6–25 % del ancho); opacidad fija del 90 % |
| Plantilla prediseñada | **Clásico**, **Noticias**, **Deportes**, **Corporativo** o **Minimalista**, con 6 colores de acento (rojo, azul, verde, naranja, morado, grafito). Cambia el diseño del rótulo, el marcador, el reloj y la etiqueta EN VIVO |
| Rótulo inferior | Título y subtítulo (los textos largos se recortan con «…» para no salirse de la imagen) |
| Reloj | Hora del teléfono (HH:mm:ss), en una esquina; se actualiza cada segundo |
| Marcador | Dos equipos y su puntuación, centrado arriba; botones +1 / −1. En Noticias, Deportes y Corporativo, con casillas separadas para equipos y goles, estilo televisión |
| Etiqueta EN VIVO | Texto editable con punto parpadeante, en una esquina; si coincide con el reloj se coloca al lado |

Plantillas:

| Plantilla | Rótulo inferior |
|---|---|
| Clásico | Banda redondeada del color de acento |
| Noticias | Barra de acento, título en mayúsculas sobre blanco y franja de subtítulo del color de acento |
| Deportes | Bloques inclinados con degradado, texto en cursiva y mayúsculas |
| Corporativo | Panel oscuro translúcido con degradado y línea fina de acento |
| Minimalista | Sin caja: texto con sombra y subrayado corto |

Botón **GRÁFICOS** en la pantalla principal. Cada cambio (activar, desactivar, texto, marcador) se aplica **al
instante, también en directo**. El interruptor general «Gráficos activados» se aplica al **iniciar** la transmisión.

## Cómo funciona y qué implica

```
Fuente (cámara / USB / señal de prueba) → SurfaceTexture → OpenGL ES: imagen + capa de gráficos → codificador H.264
                                                                                                   └→ todas las salidas
```

* Los gráficos se **componen dentro del vídeo antes del codificador**, así que aparecen en **todas** las salidas a la vez:
  SRT, RTP, RTSP, NDI y plataformas (YouTube, Facebook, TikTok). Se sigue codificando una sola vez.
* La vista previa del teléfono muestra los mismos gráficos dibujados encima, para que el operador los vea.
* **Rendimiento**: una pasada de GPU por fotograma (dos cuadriláteros). La capa de gráficos solo se redibuja cuando
  cambia algo, o una vez por segundo si el reloj está visible.
* **Latencia**: el compositor no guarda fotogramas: dibuja cada uno en cuanto llega y conserva su marca de tiempo. El
  retardo añadido esperado es de menos de un fotograma; **debe medirse en el teléfono real**.
* Si el interruptor general está desactivado, no hay compositor: la fuente va directa al codificador, como antes.
* **Orientación**: el compositor dibuja la imagen de la fuente con la misma orientación y proporción que llega al
  codificador sin gráficos. (Corregido el 29-11-2026: antes se aplicaba el giro de 90° que la cámara indica para
  pantallas verticales, y con los gráficos activados el vídeo salía girado y deformado.)
* Si el teléfono no puede crear el contexto OpenGL, la transmisión sigue **sin gráficos** y se muestra un aviso.

## Qué está comprobado y qué no

* **Comprobado en el emulador (CI)**: con el rótulo activado, el vídeo recibido por FFmpeg (RTSP) contiene el rótulo:
  se extrae un fotograma y se mide el color en la zona del rótulo. El fotograma se guarda como
  `12_graficos_fotograma.png` en la rama `resultados-ci`.
* **Plantillas (CI)**: se guarda un fotograma del vídeo recibido con cada plantilla (`13_plantilla_<NOMBRE>.png` en
  `resultados-ci`).
* **Pendiente de validación física**: la corrección de orientación con la **cámara real** (en el emulador la cámara no
  entrega imagen al codificador, así que no se puede comprobar en CI); rendimiento, temperatura y latencia en un teléfono real a 1080p y 4K, y el
  comportamiento con cámara real y capturadora USB.
