#!/usr/bin/env python3
"""Comprueba en un fotograma recibido lo que sale al aire (STANDBY, Fuente 1, Fuente 2 o PiP).

Fuente 1 = señal de prueba (barras: gris a la izquierda ... azul a la derecha).
Fuente 2 = segunda señal de prueba (barras en orden inverso: azul a la izquierda ... gris a la derecha).
Imagen de espera de la prueba = naranja liso (255, 128, 0).

Uso:
  check_scene.py fotograma.rgb ANCHO ALTO standby NOMBRE
  check_scene.py fotograma.rgb ANCHO ALTO fuente1|fuente2 NOMBRE
  check_scene.py fotograma.rgb ANCHO ALTO pip NOMBRE POSICION TAMAÑO_% PRINCIPAL(1|2)
Imprime «[NOMBRE] ... OK/FALLO» y sale con 0 si es correcto. La geometría del PiP es la de PipLayout (broadcast-core).
"""
import sys

path, W, H, mode, name = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4], sys.argv[5]
try:
    d = open(path, 'rb').read()
except OSError:
    d = b''
if len(d) != W * H * 3:
    print("[%s] FALLO: no se pudo extraer un fotograma %dx%d (%d bytes)" % (name, W, H, len(d)))
    sys.exit(1)


def mean(x, y, r=4):
    s = [0, 0, 0]; n = 0
    for yy in range(int(y) - r, int(y) + r):
        for xx in range(int(x) - r, int(x) + r):
            i = (yy * W + xx) * 3
            s[0] += d[i]; s[1] += d[i + 1]; s[2] += d[i + 2]; n += 1
    return tuple(v / n for v in s)


def classify(c):
    r, g, b = c
    if r > 200 and 70 < g < 180 and b < 90:
        return "naranja"
    k = tuple(v > 110 for v in c)
    return {(True, True, True): "gris", (True, True, False): "amarillo", (False, True, True): "cian",
            (False, True, False): "verde", (True, False, True): "magenta", (True, False, False): "rojo",
            (False, False, True): "azul", (False, False, False): "negro"}[k]


# Color de la primera barra (izquierda) de cada fuente.
FIRST = {"1": "gris", "2": "azul"}
checks = []  # (descripción, x, y, esperado)

if mode == "standby":
    checks += [("centro", W * 0.5, H * 0.5, "naranja"), ("arriba izquierda", W * 0.1, H * 0.15, "naranja")]
elif mode in ("fuente1", "fuente2"):
    src = mode[-1]
    checks += [("barra izquierda", W * 0.5 / 7, H * 0.3, FIRST[src]),
               ("barra derecha", W * 6.5 / 7, H * 0.3, FIRST["2" if src == "1" else "1"])]
elif mode == "pip":
    pos, size, main = sys.argv[6], int(sys.argv[7]) / 100.0, sys.argv[8]
    sec = "2" if main == "1" else "1"
    size = min(max(size, 0.15), 0.50)
    w = int(round(W * size)) // 2 * 2
    h = int(round(H * size)) // 2 * 2
    m = int(round(min(W, H) * 0.03))
    x0 = m if pos in ("TOP_LEFT", "BOTTOM_LEFT") else W - m - w
    y0 = m if pos in ("TOP_LEFT", "TOP_RIGHT") else H - m - h
    # Principal: barra izquierda en una altura que el PiP no tapa.
    if pos == "TOP_LEFT":
        my = H * 0.60
    elif pos == "BOTTOM_LEFT":
        my = H * 0.20
    else:
        my = H * 0.30
    checks += [("principal (barra izquierda)", W * 0.5 / 7, my, FIRST[main]),
               ("PiP (su barra izquierda)", x0 + w * 0.5 / 7, y0 + h * 0.3, FIRST[sec]),
               ("PiP (su barra derecha)", x0 + w * 6.5 / 7, y0 + h * 0.3, FIRST[main])]
else:
    print("[%s] FALLO: modo desconocido %s" % (name, mode)); sys.exit(1)

ok = True
parts = []
for desc, x, y, exp in checks:
    c = mean(x, y)
    got = classify(c)
    good = got == exp
    ok &= good
    parts.append("%s=%s (RGB %d,%d,%d; esperado %s)" % (desc, got, c[0], c[1], c[2], exp))
print("[%s] %s → %s" % (name, "; ".join(parts), "OK" if ok else "FALLO"))
sys.exit(0 if ok else 1)
