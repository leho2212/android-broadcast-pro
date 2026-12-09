#!/usr/bin/env python3
"""Comprueba el encuadre de un fotograma de la señal de prueba (barras de color) recibido por RTMP.

Uso: check_framing.py fotograma.rgb ANCHO ALTO modo nombre
  modo = horizontal: imagen completa (borde izquierdo gris, centro verde, borde derecho azul)
  modo = vertical:   recorte central 9:16 sin deformar (izquierda cian, centro verde, derecha magenta)
Imprime una línea «[nombre] ... OK/FALLO» y sale con 0 si es correcto.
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


def mean(fx, fy, r=4):
    cx, cy = int(fx * W), int(fy * H)
    s = [0, 0, 0]; n = 0
    for y in range(cy - r, cy + r):
        for x in range(cx - r, cx + r):
            i = (y * W + x) * 3
            s[0] += d[i]; s[1] += d[i + 1]; s[2] += d[i + 2]; n += 1
    return tuple(v / n for v in s)


def classify(c):
    r, g, b = (v > 110 for v in c)
    return {(True, True, True): "gris", (True, True, False): "amarillo", (False, True, True): "cian",
            (False, True, False): "verde", (True, False, True): "magenta", (True, False, False): "rojo",
            (False, False, True): "azul", (False, False, False): "negro"}[(r, g, b)]


expected = {"horizontal": ("gris", "verde", "azul"), "vertical": ("cian", "verde", "magenta")}[mode]
got = tuple(classify(mean(fx, 0.3)) for fx in (0.08, 0.5, 0.92))
ok = got == expected
print("[%s] %dx%d %s: barras izquierda/centro/derecha = %s (esperado %s) → %s" % (
    name, W, H, mode, "/".join(got), "/".join(expected), "OK" if ok else "FALLO"))
sys.exit(0 if ok else 1)
