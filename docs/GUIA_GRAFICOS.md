# Gráficos sobre la imagen

## Qué se puede mostrar

| Elemento | Opciones |
|---|---|
| Logotipo | Imagen PNG (con transparencia) elegida del teléfono; esquina y tamaño (6–25 % del ancho); opacidad fija del 90 % |
| Rótulo inferior | Título y subtítulo sobre una banda de color |
| Reloj | Hora del teléfono (HH:mm:ss), en una esquina; se actualiza cada segundo |
| Marcador | Dos equipos y su puntuación, centrado arriba; botones +1 / −1 |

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
* Si el teléfono no puede crear el contexto OpenGL, la transmisión sigue **sin gráficos** y se muestra un aviso.

## Qué está comprobado y qué no

* **Comprobado en el emulador (CI)**: con el rótulo activado, el vídeo recibido por FFmpeg (RTSP) contiene el rótulo:
  se extrae un fotograma y se mide el color en la zona del rótulo. El fotograma se guarda como
  `12_graficos_fotograma.png` en la rama `resultados-ci`.
* **Pendiente de validación física**: rendimiento, temperatura y latencia en un teléfono real a 1080p y 4K, y el
  comportamiento con cámara real y capturadora USB.
