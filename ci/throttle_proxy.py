#!/usr/bin/env python3
"""Proxy TCP con la subida limitada, para simular una conexión a Internet lenta en la prueba de calidad automática.

Uso: throttle_proxy.py PUERTO_LOCAL HOST:PUERTO_DESTINO KBPS SEGUNDOS_LIMITADO
Durante SEGUNDOS_LIMITADO la dirección cliente → servidor queda limitada a KBPS; después pasa sin límite
(la red «mejora»). Registra en la salida estándar cuándo cambia el límite.
"""
import socket
import sys
import threading
import time

port, dest, kbps, limited_s = int(sys.argv[1]), sys.argv[2], int(sys.argv[3]), float(sys.argv[4])
dhost, dport = dest.split(':')
start = [None]


def pipe(src, dst, limit):
    try:
        while True:
            data = src.recv(4096)
            if not data:
                break
            dst.sendall(data)
            if limit and start[0] is not None and time.time() - start[0] < limited_s:
                time.sleep(len(data) * 8 / (kbps * 1000.0))
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


srv = socket.socket()
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(('0.0.0.0', port))
srv.listen(4)
print("proxy %d -> %s limitado a %d kbps durante %.0f s" % (port, dest, kbps, limited_s), flush=True)
while True:
    c, _ = srv.accept()
    if start[0] is None:
        start[0] = time.time()
        threading.Timer(limited_s, lambda: print("límite retirado (red sin restricción)", flush=True)).start()
    s = socket.create_connection((dhost, int(dport)))
    threading.Thread(target=pipe, args=(c, s, True), daemon=True).start()
    threading.Thread(target=pipe, args=(s, c, False), daemon=True).start()
