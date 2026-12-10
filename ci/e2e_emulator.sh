#!/usr/bin/env bash
# Prueba de extremo a extremo en el emulador de Android (CI):
# la app real (Camera2 emulada + MediaCodec + salida) transmite y FFmpeg recibe en el host.
# Resultados en e2e/ (capturas, ffprobe, errores de decodificación, logcat, RESUMEN.txt).
set -u
PKG=com.broadcastpro.app
ACT=$PKG/.ui.MainActivity
OUT=e2e
mkdir -p $OUT
R=$OUT/RESUMEN.txt
: > $R

shot() { timeout -k 3 20 adb exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || true; }
cmd() { timeout -k 3 20 adb shell am start -n $ACT "$@" >/dev/null; }
probe() { # $1 archivo, $2 nombre
  local f=$1 n=$2
  if [ ! -s "$f" ]; then echo "[$n] FALLO: no se recibió nada" | tee -a $R; return 1; fi
  timeout -k 5 30 ffprobe -v error -show_entries stream=codec_name,codec_type,width,height,sample_rate,channels,start_time -of compact "$f" > "$OUT/${n}_ffprobe.txt" 2>&1
  local v a
  v=$(timeout -k 5 30 ffprobe -v error -select_streams v:0 -count_packets -show_entries stream=nb_read_packets -of csv=p=0 "$f" 2>/dev/null | head -1)
  a=$(timeout -k 5 30 ffprobe -v error -select_streams a:0 -count_packets -show_entries stream=nb_read_packets -of csv=p=0 "$f" 2>/dev/null | head -1)
  timeout -k 5 60 ffmpeg -nostdin -v error -i "$f" -f null - > "$OUT/${n}_errores_decodificacion.txt" 2>&1
  local e; e=$(wc -l < "$OUT/${n}_errores_decodificacion.txt")
  echo "[$n] vídeo=${v:-0} paquetes, audio=${a:-0} paquetes, líneas de error al decodificar=$e" | tee -a $R
  sed 's/^/    /' "$OUT/${n}_ffprobe.txt" | tee -a $R
  [ "${v:-0}" -gt 30 ]
}

echo "== Dispositivo: $(adb shell getprop ro.product.model) Android $(adb shell getprop ro.build.version.release) (API $(adb shell getprop ro.build.version.sdk))" | tee -a $R
adb install -r -g app/build/outputs/apk/debug/app-debug.apk | tee -a $R
adb logcat -G 16M >/dev/null 2>&1 || true
adb logcat -c
cmd
sleep 10
shot 01_vista_previa

OK=0
COMMON="--ei abp_width 1280 --ei abp_height 720 --ei abp_fps 30 --ei abp_bitrate 4000 --ez abp_audio true"

# Prueba de las tres salidas con una fuente dada ($1 = test | id de cámara, $2 = sufijo, $3 = obligatoria 1/0)
run_suite() {
  local SRC=$1 TAG=$2 REQUIRED=$3 FAIL=0
  echo "== Fuente: $SRC" | tee -a $R

  # RTSP: el teléfono es servidor; FFmpeg se conecta por TCP a través de adb forward
  cmd --es abp_cmd start --es abp_source $SRC --es abp_protocol RTSP --ei abp_port 8554 $COMMON
  sleep 9
  shot ${TAG}_rtsp
  adb forward tcp:8554 tcp:8554
  timeout -k 5 60 ffmpeg -nostdin -y -v warning -rtsp_transport tcp -i rtsp://127.0.0.1:8554/live -t 10 -c copy $OUT/${TAG}_rtsp.mkv > $OUT/${TAG}_rtsp_ffmpeg.log 2>&1
  probe $OUT/${TAG}_rtsp.mkv ${TAG}_RTSP_TCP && echo "[${TAG}_RTSP_TCP] OK" | tee -a $R || { echo "[${TAG}_RTSP_TCP] FALLO" | tee -a $R; FAIL=1; }
  cmd --es abp_cmd stop; sleep 3

  # SRT Caller: teléfono → host (10.0.2.2:9000), FFmpeg en modo listener
  ( timeout -k 5 70 ffmpeg -nostdin -y -v warning -i "srt://0.0.0.0:9000?mode=listener&latency=200000" -t 10 -c copy $OUT/${TAG}_srt.ts > $OUT/${TAG}_srt_ffmpeg.log 2>&1 ) &
  local FF=$!
  sleep 2
  cmd --es abp_cmd start --es abp_source $SRC --es abp_protocol SRT --es abp_host 10.0.2.2 --ei abp_port 9000 $COMMON
  sleep 8
  shot ${TAG}_srt
  wait $FF
  probe $OUT/${TAG}_srt.ts ${TAG}_SRT_CALLER && echo "[${TAG}_SRT_CALLER] OK" | tee -a $R || { echo "[${TAG}_SRT_CALLER] FALLO" | tee -a $R; FAIL=1; }
  cmd --es abp_cmd stop; sleep 3

  # RTP + SDP: teléfono → host (10.0.2.2:5004)
  rm -f $OUT/broadcastpro_generado.sdp
  cmd --es abp_cmd start --es abp_source $SRC --es abp_protocol RTP --es abp_host 10.0.2.2 --ei abp_port 5004 $COMMON
  sleep 8
  timeout -k 3 20 adb pull /sdcard/Android/data/$PKG/files/sdp/broadcastpro.sdp $OUT/${TAG}_broadcastpro_generado.sdp >/dev/null 2>&1
  if [ -s $OUT/${TAG}_broadcastpro_generado.sdp ]; then
    # En el emulador 10.0.2.2 es el loopback del host.
    sed 's/^c=IN IP4 .*/c=IN IP4 127.0.0.1/' $OUT/${TAG}_broadcastpro_generado.sdp > $OUT/${TAG}_rtp_host.sdp
    timeout -k 5 40 ffmpeg -nostdin -y -v warning -protocol_whitelist file,udp,rtp -i $OUT/${TAG}_rtp_host.sdp -t 8 -c copy $OUT/${TAG}_rtp.mkv > $OUT/${TAG}_rtp_ffmpeg.log 2>&1
    probe $OUT/${TAG}_rtp.mkv ${TAG}_RTP && echo "[${TAG}_RTP] OK" | tee -a $R || { echo "[${TAG}_RTP] FALLO" | tee -a $R; FAIL=1; }
  else
    echo "[${TAG}_RTP] FALLO: la app no generó el SDP (sin SPS/PPS del codificador)" | tee -a $R; FAIL=1
  fi
  shot ${TAG}_rtp
  cmd --es abp_cmd stop; sleep 3

  # RTMP (plataformas): teléfono → FFmpeg como servidor RTMP en el host (hace de YouTube/Facebook)
  ( timeout -k 5 70 ffmpeg -nostdin -y -v warning -listen 1 -i rtmp://0.0.0.0:1935/live2/clave-ci -t 10 -c copy $OUT/${TAG}_rtmp.flv > $OUT/${TAG}_rtmp_ffmpeg.log 2>&1 ) &
  local FR=$!
  sleep 2
  cmd --es abp_cmd start --es abp_source $SRC --es abp_protocol RTMP --es abp_rtmp_url rtmp://10.0.2.2:1935/live2 --es abp_rtmp_key clave-ci $COMMON
  sleep 8
  shot ${TAG}_rtmp
  wait $FR
  probe $OUT/${TAG}_rtmp.flv ${TAG}_RTMP && echo "[${TAG}_RTMP] OK" | tee -a $R || { echo "[${TAG}_RTMP] FALLO" | tee -a $R; FAIL=1; }
  cmd --es abp_cmd stop; sleep 3
  if [ $FAIL -ne 0 ] && [ "$REQUIRED" = 1 ]; then OK=1; fi
  if [ $FAIL -ne 0 ] && [ "$REQUIRED" = 0 ]; then echo "   (informativo: no bloquea el resultado global)" | tee -a $R; fi
}

# 1) Señal de prueba generada por la app → codificador H.264 + AAC → salidas (obligatoria)
run_suite test 10_senal_prueba 1

# 1-bis) Plataformas en horizontal y vertical a la vez: un destino 16:9 (como YouTube/Facebook) y otro 9:16 (como
# TikTok/Instagram), cada uno recibido por un FFmpeg distinto. Se comprueba el tamaño y el encuadre de cada vídeo.
echo "== Plataformas: horizontal 16:9 + vertical 9:16 simultáneos" | tee -a $R
frame_check() { # $1 flv, $2 ancho, $3 alto, $4 modo, $5 nombre
  timeout -k 5 30 ffmpeg -nostdin -y -v error -ss 3 -i "$1" -frames:v 1 "$OUT/$5_fotograma.png" > /dev/null 2>&1
  timeout -k 5 30 ffmpeg -nostdin -y -v error -ss 3 -i "$1" -frames:v 1 -f rawvideo -pix_fmt rgb24 "$OUT/$5.rgb" > /dev/null 2>&1
  python3 ci/check_framing.py "$OUT/$5.rgb" $2 $3 $4 $5 | tee -a $R
  local rc=${PIPESTATUS[0]}; rm -f "$OUT/$5.rgb"; return $rc
}
size_of() { timeout -k 5 20 ffprobe -v error -select_streams v:0 -show_entries stream=width,height -of csv=p=0:s=x "$1" 2>/dev/null | head -1; }
( timeout -k 5 70 ffmpeg -nostdin -y -v warning -listen 1 -i rtmp://0.0.0.0:1935/live2/clave-h -t 10 -c copy $OUT/14_horizontal.flv > $OUT/14_horizontal_ffmpeg.log 2>&1 ) &
FH=$!
( timeout -k 5 70 ffmpeg -nostdin -y -v warning -listen 1 -i rtmp://0.0.0.0:1936/live2/clave-v -t 10 -c copy $OUT/14_vertical.flv > $OUT/14_vertical_ffmpeg.log 2>&1 ) &
FV=$!
sleep 2
cmd --es abp_cmd start --es abp_source test --es abp_protocol RTMP \
  --es abp_rtmp_url rtmp://10.0.2.2:1935/live2 --es abp_rtmp_key clave-h --ez abp_rtmp_vertical false \
  --es abp_rtmp_url2 rtmp://10.0.2.2:1936/live2 --es abp_rtmp_key2 clave-v --ez abp_rtmp_vertical2 true \
  --ei abp_vertical_width 720 --ei abp_vertical_height 1280 $COMMON
sleep 8
shot 14_horizontal_y_vertical
wait $FH; wait $FV
SH=$(size_of $OUT/14_horizontal.flv); SV=$(size_of $OUT/14_vertical.flv)
echo "[ORIENTACION] tamaño recibido: horizontal=${SH:-nada} (esperado 1280x720), vertical=${SV:-nada} (esperado 720x1280)" | tee -a $R
probe $OUT/14_horizontal.flv 14_RTMP_HORIZONTAL && [ "$SH" = "1280x720" ] && frame_check $OUT/14_horizontal.flv 1280 720 horizontal 14_ENCUADRE_HORIZONTAL \
  && echo "[14_RTMP_HORIZONTAL] OK" | tee -a $R || { echo "[14_RTMP_HORIZONTAL] FALLO" | tee -a $R; OK=1; }
probe $OUT/14_vertical.flv 14_RTMP_VERTICAL && [ "$SV" = "720x1280" ] && frame_check $OUT/14_vertical.flv 720 1280 vertical 14_ENCUADRE_VERTICAL \
  && echo "[14_RTMP_VERTICAL] OK" | tee -a $R || { echo "[14_RTMP_VERTICAL] FALLO" | tee -a $R; OK=1; }
adb logcat -d 2>/dev/null | grep -E "Compositor activo|Codificador vertical|Destinos verticales|recorte central" | tail -5 | sed 's/^/    /' | tee -a $R
cmd --es abp_cmd stop; sleep 3

# (La calidad automática se prueba en el núcleo, AdaptiveBitrateRtmpTest, con una red limitada de verdad: en el emulador
# la red virtual acumula sin límite lo que envía la app, así que un límite en el ordenador no llega a frenarla.)

# 1-ter) Solo destino vertical (p. ej. solo TikTok): el codificador principal pasa a 720x1280 (sin segundo codificador).
echo "== Plataformas: solo vertical 9:16" | tee -a $R
( timeout -k 5 70 ffmpeg -nostdin -y -v warning -listen 1 -i rtmp://0.0.0.0:1936/live2/clave-v -t 10 -c copy $OUT/14_solo_vertical.flv > $OUT/14_solo_vertical_ffmpeg.log 2>&1 ) &
FV=$!
sleep 2
cmd --es abp_cmd start --es abp_source test --es abp_protocol RTMP \
  --es abp_rtmp_url rtmp://10.0.2.2:1936/live2 --es abp_rtmp_key clave-v --ez abp_rtmp_vertical true $COMMON
sleep 8
shot 14_solo_vertical
wait $FV
SV=$(size_of $OUT/14_solo_vertical.flv)
echo "[ORIENTACION] solo vertical: tamaño recibido ${SV:-nada} (esperado 720x1280)" | tee -a $R
probe $OUT/14_solo_vertical.flv 14_RTMP_SOLO_VERTICAL && [ "$SV" = "720x1280" ] && frame_check $OUT/14_solo_vertical.flv 720 1280 vertical 14_ENCUADRE_SOLO_VERTICAL \
  && echo "[14_RTMP_SOLO_VERTICAL] OK" | tee -a $R || { echo "[14_RTMP_SOLO_VERTICAL] FALLO" | tee -a $R; OK=1; }
cmd --es abp_cmd stop; sleep 3
# 1-quater) Botones individuales: cada salida se enciende y se apaga por separado sin cortar las demás.
#   SRT sola → + vertical 9:16 en directo (segundo codificador) → + RTSP → − vertical → − RTSP → − SRT (fin).
#   Se comprueba que SRT se recibe sin cortes durante todo el proceso y que cada salida añadida llega con su tamaño.
echo "== Salidas individuales (iniciar y detener cada una por separado)" | tee -a $R
cmd --es abp_cmd start --ez abp_no_start true --es abp_source test --es abp_host 10.0.2.2 --ei abp_port 9000 \
  --es abp_rtmp_url rtmp://10.0.2.2:1935/live2 --es abp_rtmp_key clave-h --ez abp_rtmp_vertical false \
  --es abp_rtmp_url2 rtmp://10.0.2.2:1936/live2 --es abp_rtmp_key2 clave-v --ez abp_rtmp_vertical2 true \
  --ei abp_vertical_width 720 --ei abp_vertical_height 1280 $COMMON
sleep 4
( timeout -k 5 70 ffmpeg -nostdin -y -v warning -i "srt://0.0.0.0:9000?mode=listener&latency=200000" -t 30 -c copy $OUT/15_srt_continua.ts > $OUT/15_srt_ffmpeg.log 2>&1 ) &
FS=$!
sleep 2
cmd --es abp_cmd output_toggle --es abp_key SRT
sleep 5
( timeout -k 5 40 ffmpeg -nostdin -y -v warning -listen 1 -i rtmp://0.0.0.0:1936/live2/clave-v -t 8 -c copy $OUT/15_vertical_en_directo.flv > $OUT/15_vertical_ffmpeg.log 2>&1 ) &
FV=$!
sleep 1
cmd --es abp_cmd output_toggle --es abp_key RTMP:1
sleep 3
cmd --es abp_cmd output_toggle --es abp_key RTSP
sleep 3
shot 15_tres_salidas
adb forward tcp:8555 tcp:9000
timeout -k 5 30 ffmpeg -nostdin -y -v warning -rtsp_transport tcp -i rtsp://127.0.0.1:8555/live -t 6 -c copy $OUT/15_rtsp_en_directo.mkv > $OUT/15_rtsp_ffmpeg.log 2>&1
wait $FV
cmd --es abp_cmd output_toggle --es abp_key RTMP:1
sleep 2
cmd --es abp_cmd output_toggle --es abp_key RTSP
wait $FS
shot 15_solo_srt
N0=$(adb logcat -d 2>/dev/null | grep -c "Transmisión detenida")
cmd --es abp_cmd output_toggle --es abp_key SRT
sleep 3
SV=$(size_of $OUT/15_vertical_en_directo.flv)
DS=$(timeout -k 5 20 ffprobe -v error -show_entries format=duration -of csv=p=0 $OUT/15_srt_continua.ts 2>/dev/null | head -1)
echo "[INDIVIDUALES] SRT recibida ${DS:-0} s seguidos (esperado ≥ 25 s); vertical añadida en directo ${SV:-nada} (esperado 720x1280)" | tee -a $R
probe $OUT/15_srt_continua.ts 15_SRT_SIN_CORTES && python3 -c "import sys; sys.exit(0 if float('${DS:-0}' or 0) >= 25 else 1)" \
  && echo "[15_SRT_SIN_CORTES] OK" | tee -a $R || { echo "[15_SRT_SIN_CORTES] FALLO" | tee -a $R; OK=1; }
probe $OUT/15_vertical_en_directo.flv 15_VERTICAL_EN_DIRECTO && [ "$SV" = "720x1280" ] && frame_check $OUT/15_vertical_en_directo.flv 720 1280 vertical 15_ENCUADRE_VERTICAL_EN_DIRECTO \
  && echo "[15_VERTICAL_EN_DIRECTO] OK" | tee -a $R || { echo "[15_VERTICAL_EN_DIRECTO] FALLO" | tee -a $R; OK=1; }
probe $OUT/15_rtsp_en_directo.mkv 15_RTSP_EN_DIRECTO && echo "[15_RTSP_EN_DIRECTO] OK" | tee -a $R || { echo "[15_RTSP_EN_DIRECTO] FALLO" | tee -a $R; OK=1; }
# Al apagar la última salida la transmisión termina sola.
adb logcat -d 2>/dev/null | grep -E "añadido a la transmisión|detenido; las demás|Transmisión detenida|Codificador vertical|Compositor activo|Destinos verticales" | tail -12 | sed 's/^/    /' | tee -a $R
N1=$(adb logcat -d 2>/dev/null | grep -c "Transmisión detenida")
[ "$N1" -gt "$N0" ] && echo "[15_FIN_AL_APAGAR_LA_ULTIMA] OK" | tee -a $R || { echo "[15_FIN_AL_APAGAR_LA_ULTIMA] FALLO" | tee -a $R; OK=1; }

# 1-quinquies) Transmisión solo vertical y se añade un destino horizontal: hay que rehacer la codificación
#   (las demás salidas se cortan 1-2 s). Se comprueba que el horizontal llega a 1280x720.
echo "== Salidas individuales: añadir horizontal a una transmisión solo vertical" | tee -a $R
( timeout -k 5 40 ffmpeg -nostdin -y -v warning -listen 1 -i rtmp://0.0.0.0:1936/live2/clave-v -t 6 -c copy $OUT/15_solo_vertical_boton.flv > $OUT/15_solo_vertical_boton_ffmpeg.log 2>&1 ) &
FV=$!
sleep 1
cmd --es abp_cmd output_toggle --es abp_key RTMP:1
wait $FV
( timeout -k 5 50 ffmpeg -nostdin -y -v warning -listen 1 -i rtmp://0.0.0.0:1935/live2/clave-h -t 8 -c copy $OUT/15_horizontal_anadido.flv > $OUT/15_horizontal_anadido_ffmpeg.log 2>&1 ) &
FH=$!
sleep 1
cmd --es abp_cmd output_toggle --es abp_key RTMP:0
wait $FH
SV=$(size_of $OUT/15_solo_vertical_boton.flv); SH=$(size_of $OUT/15_horizontal_anadido.flv)
echo "[INDIVIDUALES] solo vertical ${SV:-nada} (esperado 720x1280); horizontal añadido ${SH:-nada} (esperado 1280x720)" | tee -a $R
probe $OUT/15_solo_vertical_boton.flv 15_SOLO_VERTICAL_BOTON && [ "$SV" = "720x1280" ] \
  && echo "[15_SOLO_VERTICAL_BOTON] OK" | tee -a $R || { echo "[15_SOLO_VERTICAL_BOTON] FALLO" | tee -a $R; OK=1; }
probe $OUT/15_horizontal_anadido.flv 15_HORIZONTAL_ANADIDO && [ "$SH" = "1280x720" ] && frame_check $OUT/15_horizontal_anadido.flv 1280 720 horizontal 15_ENCUADRE_HORIZONTAL_ANADIDO \
  && echo "[15_HORIZONTAL_ANADIDO] OK" | tee -a $R || { echo "[15_HORIZONTAL_ANADIDO] FALLO" | tee -a $R; OK=1; }
cmd --es abp_cmd stop; sleep 3
# 1a) Gráficos: rótulo inferior compuesto con OpenGL antes del codificador; se comprueba en el vídeo recibido.
echo "== Gráficos sobre la imagen" | tee -a $R
cmd --es abp_cmd start --es abp_source test --es abp_protocol RTSP --ei abp_port 8554 --ez abp_overlay true $COMMON
sleep 9
shot 12_graficos
timeout -k 5 40 ffmpeg -nostdin -y -v warning -rtsp_transport tcp -i rtsp://127.0.0.1:8554/live -t 6 -c copy $OUT/12_graficos.mkv > $OUT/12_graficos_ffmpeg.log 2>&1
timeout -k 5 30 ffmpeg -nostdin -y -v error -ss 4 -i $OUT/12_graficos.mkv -frames:v 1 $OUT/12_graficos_fotograma.png
timeout -k 5 30 ffmpeg -nostdin -y -v error -ss 4 -i $OUT/12_graficos.mkv -frames:v 1 -f rawvideo -pix_fmt rgb24 $OUT/12_graficos.rgb
python3 - "$OUT/12_graficos.rgb" <<'PY' | tee -a $R
import sys
d=open(sys.argv[1],'rb').read() if len(sys.argv)>1 else b''
W,H=1280,720
if len(d)!=W*H*3: print("[GRAFICOS] FALLO: no se pudo extraer un fotograma (%d bytes)"%len(d)); sys.exit(0)
def mean(x0,x1,y0,y1):
    s=[0,0,0];n=0
    for y in range(y0,y1):
        for x in range(x0,x1):
            i=(y*W+x)*3; s[0]+=d[i]; s[1]+=d[i+1]; s[2]+=d[i+2]; n+=1
    return [v/n for v in s]
r=mean(56,76,580,665)  # margen izquierdo del rótulo (sin texto), color esperado ≈ #B71C1C al 90 %
ok = r[0]>130 and r[1]<90 and r[2]<90
print("[GRAFICOS] color medio en la zona del rótulo RGB=(%.0f,%.0f,%.0f) → %s"%(r[0],r[1],r[2],"OK: el rótulo está en el vídeo" if ok else "FALLO: no se detecta el rótulo"))
PY
# Plantillas prediseñadas: un fotograma del vídeo recibido por cada plantilla (evidencia visual, informativa).
for T in CLASICO NOTICIAS DEPORTES CORPORATIVO MINIMAL; do
  cmd --es abp_cmd overlay_theme --es abp_theme $T; sleep 3
  timeout -k 5 30 ffmpeg -nostdin -y -v error -rtsp_transport tcp -i rtsp://127.0.0.1:8554/live -t 3 -c copy $OUT/13_plantilla.mkv > /dev/null 2>&1
  timeout -k 5 20 ffmpeg -nostdin -y -v error -ss 2 -i $OUT/13_plantilla.mkv -frames:v 1 $OUT/13_plantilla_$T.png > /dev/null 2>&1
  if [ -s $OUT/13_plantilla_$T.png ]; then echo "[PLANTILLA] $T: fotograma 13_plantilla_$T.png" | tee -a $R
  else echo "[PLANTILLA] $T: sin fotograma (informativo)" | tee -a $R; fi
done
rm -f $OUT/13_plantilla.mkv
cmd --es abp_cmd stop; sleep 3
cmd --es abp_cmd overlay --ez abp_overlay false; sleep 1

# 1b) NDI (solo si el APK se compiló con el NDI SDK). Receptor NDI real dentro del propio emulador; informativa.
if unzip -l app/build/outputs/apk/debug/app-debug.apk 2>/dev/null | grep -q 'libabp_ndi.so'; then
  echo "== NDI (receptor NDI del SDK en el mismo dispositivo)" | tee -a $R
  cmd --es abp_cmd ndi_selftest
  for i in $(seq 1 30); do sleep 1; adb logcat -d 2>/dev/null | grep -q "NDI prueba autoprueba" && break; done
  L=$(adb logcat -d 2>/dev/null | grep -o "NDI prueba autoprueba: .*" | tail -1)
  echo "[NDI_AUTOPRUEBA] ${L:-sin resultado en 30 s}" | tee -a $R
  cmd --es abp_cmd start --es abp_source test --es abp_protocol NDI --es abp_ndi_name ABP_CI $COMMON
  sleep 10
  shot 15_ndi
  cmd --es abp_cmd ndi_probe
  for i in $(seq 1 40); do sleep 1; adb logcat -d 2>/dev/null | grep -q "NDI prueba transmisión" && break; done
  L=$(adb logcat -d 2>/dev/null | grep -o "NDI prueba transmisión: .*" | tail -1)
  echo "[NDI_TRANSMISION] ${L:-sin resultado en 40 s}" | tee -a $R
  echo "   (informativo: no bloquea el resultado global)" | tee -a $R
  cmd --es abp_cmd stop; sleep 3

  # Botón NDI de la pantalla principal (mismo código que el toque): (a) añadido a una transmisión RTSP en curso,
  # comprobando que RTSP sigue entregando vídeo; (b) sin transmisión, inicia solo NDI.
  ndi_probe_result() { # $1 etiqueta
    local n0; n0=$(adb logcat -d 2>/dev/null | grep -c "NDI prueba transmisión")
    cmd --es abp_cmd ndi_probe
    for i in $(seq 1 40); do sleep 1; [ "$(adb logcat -d 2>/dev/null | grep -c "NDI prueba transmisión")" -gt "$n0" ] && break; done
    L=$(adb logcat -d 2>/dev/null | grep -o "NDI prueba transmisión: .*" | tail -1)
    echo "[$1] ${L:-sin resultado en 40 s}" | tee -a $R
  }
  echo "== Botón NDI" | tee -a $R
  cmd --es abp_cmd start --es abp_source test --es abp_protocol RTSP --ei abp_port 8554 $COMMON
  sleep 8
  # abp_force = pulsar «Añadir de todos modos» (el emulador tiene menos RAM/núcleos de lo recomendado para NDI simultáneo).
  cmd --es abp_cmd ndi_toggle --ez abp_force true; sleep 6
  shot 16_boton_ndi_anadido
  ndi_probe_result NDI_BOTON_ANADIDO
  timeout -k 5 30 ffmpeg -nostdin -y -v error -rtsp_transport tcp -i rtsp://127.0.0.1:8554/live -t 4 -c copy $OUT/16_rtsp_con_ndi.mkv > /dev/null 2>&1
  NV=$(timeout -k 5 20 ffprobe -v error -select_streams v -count_packets -show_entries stream=nb_read_packets -of csv=p=0 $OUT/16_rtsp_con_ndi.mkv 2>/dev/null | head -1)
  echo "[NDI_BOTON_RTSP_SIGUE] RTSP con NDI añadido: ${NV:-0} tramas de vídeo en 4 s" | tee -a $R
  cmd --es abp_cmd ndi_toggle; sleep 3
  adb logcat -d 2>/dev/null | grep -q "NDI detenido; la transmisión principal continúa" \
    && echo "[NDI_BOTON_QUITAR] OK: NDI detenido y RTSP sigue" | tee -a $R || echo "[NDI_BOTON_QUITAR] sin confirmación en el registro" | tee -a $R
  cmd --es abp_cmd stop; sleep 3
  cmd --es abp_cmd ndi_toggle; sleep 8
  shot 17_boton_ndi_solo
  ndi_probe_result NDI_BOTON_SOLO
  cmd --es abp_cmd ndi_toggle; sleep 3
  cmd --es abp_cmd stop; sleep 3
else
  echo "== NDI: el APK no incluye NDI (sin secreto NDI_SDK_URL)" | tee -a $R
fi

# 1c) OMT (Open Media Transport). Receptor REAL: la biblioteca oficial libomtnet + libvmx (ci/omt-tool) en el host,
#     conectado por adb forward al emisor OMT de la app. Mide vídeo, colores de las barras, audio y FPS.
omt_port() { adb logcat -d 2>/dev/null | grep -o "OMT: escuchando en el puerto TCP [0-9]*" | tail -1 | grep -o "[0-9]*$"; }
omt_receive() { # $1 etiqueta, $2 segundos; barras de la señal de prueba (7 barras): roja x≈5.5/7, gris x≈0.5/7, azul x≈6.5/7
  local TAG=$1 SECS=$2 W=$3 P
  P=$(omt_port); P=${P:-6400}
  adb forward tcp:$P tcp:$P >/dev/null
  timeout -k 5 $((SECS + 40)) dotnet "$OMT_TOOL/OmtTool.dll" receive "omt://127.0.0.1:$P" $SECS \
    "$((W * 11 / 14)),200" "$((W / 14)),200" "$((W * 13 / 14)),200" > $OUT/${TAG}.txt 2>&1
  sed 's/^/    /' $OUT/${TAG}.txt | grep -E "OMT_(RESULT|COLOR|META)" | tee -a $R
  local v; v=$(grep -o "OMT_RESULT video=[0-9]*" $OUT/${TAG}.txt | grep -o "[0-9]*$")
  echo "[$TAG] puerto $P · fotogramas de vídeo recibidos por el receptor oficial: ${v:-0}" | tee -a $R
  # Criterio: flujo continuo (≥ 5 fps de media; el emulador de 2 núcleos sin GPU decodifica + VMX a ~10 fps) y
  # barra roja con el color exacto. El rendimiento real (30/60 fps) se valida en teléfono (P-22).
  [ "${v:-0}" -ge $((SECS * 5)) ] && grep "OMT_COLOR $((W * 11 / 14)),200" $OUT/${TAG}.txt | grep -o "RGB=.*" | tr -d 'RGB=' \
    | awk -F, '{ok=($1>150 && $2<70 && $3<70)} END{exit !ok}'
}
if [ -n "${OMT_TOOL:-}" ] && unzip -l app/build/outputs/apk/debug/app-debug.apk 2>/dev/null | grep -q 'x86_64/libabp_omt.so'; then
  echo "== OMT (receptor oficial libomtnet en el host vía adb forward)" | tee -a $R
  adb shell cat /proc/cpuinfo 2>/dev/null | grep -m1 "^flags" | grep -oE "\b(avx2|bmi1|bmi2|abm)\b" | tr '\n' ' ' | sed 's/^/[OMT] CPU del emulador: /' | tee -a $R; echo | tee -a $R
  # (a) Solo OMT, 720p30, señal de prueba, botón «INICIAR OMT».
  cmd --es abp_cmd start --es abp_source test --es abp_protocol OMT --es abp_omt_source ABP_CI $COMMON
  sleep 10
  shot 18_omt_720p30
  if omt_receive OMT_720P30 10 1280; then echo "[OMT_720P30] OK" | tee -a $R; else echo "[OMT_720P30] FALLO" | tee -a $R; OK=1; fi
  adb logcat -d 2>/dev/null | grep -E "BroadcastPro.*OMT|OMT:" | tail -25 | sed 's/^/    [registro] /' | tee -a $R
  grep "OMT_COLOR $((1280 * 11 / 14)),200" $OUT/OMT_720P30.txt | grep -o "RGB=.*" | tr -d 'RGB=' | awk -F, '{ok=($1>150 && $2<70 && $3<70)} END{exit !ok}' \
    && echo "[OMT_720P30_COLOR] barra roja correcta" | tee -a $R || echo "[OMT_720P30_COLOR] barra roja fuera de rango (ver OMT_720P30.txt)" | tee -a $R
  # Descubrimiento DNS-SD (_omt._tcp) desde el propio teléfono con NsdManager (el mDNS del emulador no sale al host).
  cmd --es abp_cmd omt_discover
  for i in $(seq 1 20); do sleep 1; adb logcat -d 2>/dev/null | grep -q "OMT prueba descubrimiento" && break; done
  L=$(adb logcat -d 2>/dev/null | grep -o "OMT prueba descubrimiento: .*" | tail -1)
  echo "[OMT_DESCUBRIMIENTO] ${L:-sin resultado en 20 s}" | tee -a $R
  adb logcat -d 2>/dev/null | grep -o "OMT: anunciado por DNS-SD como .*" | tail -1 | sed 's/^/[OMT_ANUNCIO] /' | tee -a $R
  adb logcat -d 2>/dev/null | grep -o "OMT: codificador VMX .*" | tail -1 | sed 's/^/[OMT_VMX] /' | tee -a $R
  # Reconexión: un segundo receptor tras cerrar el primero.
  omt_receive OMT_RECONEXION 5 1280 && echo "[OMT_RECONEXION] OK" | tee -a $R || echo "[OMT_RECONEXION] FALLO (informativo)" | tee -a $R
  cmd --es abp_cmd stop; sleep 3
  adb logcat -d 2>/dev/null | grep -q "OMT: anuncio DNS-SD retirado" && echo "[OMT_LIBERADO] anuncio retirado al detener" | tee -a $R \
    || echo "[OMT_LIBERADO] sin confirmación en el registro" | tee -a $R

  # (b) 1080p30 (informativo: depende del decodificador/CPU del emulador).
  cmd --es abp_cmd start --es abp_source test --es abp_protocol OMT --ei abp_width 1920 --ei abp_height 1080 --ei abp_fps 30 --ei abp_bitrate 8000 --ez abp_audio true
  sleep 10
  omt_receive OMT_1080P30 10 1920 && echo "[OMT_1080P30] OK" | tee -a $R || echo "[OMT_1080P30] por debajo de 5 fps, sin datos o color incorrecto (informativo)" | tee -a $R
  adb logcat -d 2>/dev/null | grep -o "OMT: codificador VMX .*" | tail -1 | sed 's/^/[OMT_VMX] /' | tee -a $R
  cmd --es abp_cmd stop; sleep 3

  # (c) OMT añadido a una transmisión RTSP en curso con el botón; RTSP debe seguir entregando vídeo.
  cmd --es abp_cmd start --es abp_source test --es abp_protocol RTSP --ei abp_port 8554 $COMMON
  sleep 8
  cmd --es abp_cmd omt_toggle --ez abp_force true; sleep 6
  shot 19_omt_anadido_a_rtsp
  omt_receive OMT_ANADIDO_A_RTSP 8 1280 && echo "[OMT_ANADIDO_A_RTSP] OK" | tee -a $R || echo "[OMT_ANADIDO_A_RTSP] FALLO (informativo)" | tee -a $R
  timeout -k 5 30 ffmpeg -nostdin -y -v error -rtsp_transport tcp -i rtsp://127.0.0.1:8554/live -t 4 -c copy $OUT/19_rtsp_con_omt.mkv > /dev/null 2>&1
  NV=$(timeout -k 5 20 ffprobe -v error -select_streams v -count_packets -show_entries stream=nb_read_packets -of csv=p=0 $OUT/19_rtsp_con_omt.mkv 2>/dev/null | head -1)
  echo "[OMT_RTSP_SIGUE] RTSP con OMT añadido: ${NV:-0} tramas de vídeo en 4 s" | tee -a $R
  cmd --es abp_cmd omt_toggle; sleep 3
  adb logcat -d 2>/dev/null | grep -q "OMT detenido; la transmisión principal continúa" \
    && echo "[OMT_BOTON_QUITAR] OK: OMT detenido y RTSP sigue" | tee -a $R || echo "[OMT_BOTON_QUITAR] sin confirmación en el registro" | tee -a $R
  cmd --es abp_cmd stop; sleep 3
  adb logcat -d 2>/dev/null | grep -E "OMT" | grep -iE "error|excep|fallo|no se pudo" | tail -20 > $OUT/omt_errores.txt || true
else
  echo "== OMT: sin receptor oficial (OMT_TOOL) o el APK no incluye libabp_omt.so para x86_64" | tee -a $R
fi

# 1d) Producción: STANDBY / EN VIVO, cambio directo Fuente 1 ↔ Fuente 2 y PiP, todo con UNA transmisión.
#   Fuente 1 = señal de prueba (hace de capturadora USB-C), Fuente 2 = segunda señal de prueba (barras invertidas; hace de
#   cámara del teléfono). Imagen de espera = PNG naranja cargado con el mismo código que la galería.
#   SRT se recibe sin interrupción durante todo el proceso; en cada paso se toma un fotograma por RTSP (añadido en directo)
#   y se comprueba qué sale al aire. Al final se cuenta que la transmisión se inició una sola vez.
echo "== Producción: STANDBY → EN VIVO, Fuente 1 ↔ Fuente 2 y PiP sin cortar la transmisión" | tee -a $R
python3 - "$OUT/standby_ci.png" <<'PY'
import sys, zlib, struct
W, H = 1280, 720
row = b'\x00' + bytes([255, 128, 0]) * W
raw = row * H
def chunk(t, b): return struct.pack('>I', len(b)) + t + b + struct.pack('>I', zlib.crc32(t + b) & 0xffffffff)
png = b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', W, H, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(raw, 9)) + chunk(b'IEND', b'')
open(sys.argv[1], 'wb').write(png)
PY
SB_DEV=/sdcard/Android/data/$PKG/files/standby_ci.png
adb shell mkdir -p /sdcard/Android/data/$PKG/files >/dev/null 2>&1
adb push $OUT/standby_ci.png $SB_DEV >/dev/null 2>&1
cmd --es abp_cmd standby_image --es abp_path $SB_DEV
sleep 2
adb logcat -d 2>/dev/null | grep -o "Imagen de STANDBY guardada: .*" | tail -1 | sed 's/^/[PRODUCCION] /' | tee -a $R
scene_frame() { # $1 nombre; resto: argumentos de check_scene.py tras el nombre
  local N=$1; shift
  rm -f $OUT/$N.mkv
  timeout -k 5 30 ffmpeg -nostdin -y -v error -rtsp_transport tcp -i rtsp://127.0.0.1:8556/live -t 3 -c copy $OUT/$N.mkv > /dev/null 2>&1
  timeout -k 5 20 ffmpeg -nostdin -y -v error -ss 2 -i $OUT/$N.mkv -frames:v 1 $OUT/${N}_fotograma.png > /dev/null 2>&1
  timeout -k 5 20 ffmpeg -nostdin -y -v error -ss 2 -i $OUT/$N.mkv -frames:v 1 -f rawvideo -pix_fmt rgb24 $OUT/$N.rgb > /dev/null 2>&1
  python3 ci/check_scene.py $OUT/$N.rgb 1280 720 "$1" $N "${@:2}" | tee -a $R
  local rc=${PIPESTATUS[0]}; rm -f $OUT/$N.rgb $OUT/$N.mkv; return $rc
}
PFAIL=0
N0=$(adb logcat -d 2>/dev/null | grep -c "Transmisión iniciada")
# Preparación: Fuente 2 activa (sin transmitir aún) y STANDBY armado antes de iniciar.
cmd --es abp_cmd start --ez abp_no_start true --es abp_source test --es abp_source2 test2 --ez abp_standby true \
  --es abp_host 10.0.2.2 --ei abp_port 9000 $COMMON
sleep 4
( timeout -k 5 90 ffmpeg -nostdin -y -v warning -i "srt://0.0.0.0:9000?mode=listener&latency=200000" -t 60 -c copy $OUT/21_srt_produccion.ts > $OUT/21_srt_ffmpeg.log 2>&1 ) &
FS=$!
sleep 2
cmd --es abp_cmd output_toggle --es abp_key SRT
sleep 4
# RTSP añadido en directo, solo para tomar fotogramas de cada paso (abp_port fija también el puerto RTSP del teléfono: 9000).
cmd --es abp_cmd output_toggle --es abp_key RTSP
sleep 3
adb forward tcp:8556 tcp:9000 >/dev/null
scene_frame 21_a_standby_al_iniciar standby || PFAIL=1
shot 21_a_standby
cmd --es abp_cmd scene --ez abp_standby false; sleep 2
scene_frame 21_b_en_vivo_fuente1 fuente1 || PFAIL=1
shot 21_b_en_vivo
cmd --es abp_cmd scene --ei abp_program 2; sleep 2
scene_frame 21_c_fuente2 fuente2 || PFAIL=1
cmd --es abp_cmd scene --ei abp_program 1; sleep 2
scene_frame 21_d_vuelta_fuente1 fuente1 || PFAIL=1
cmd --es abp_cmd scene --ez abp_pip true --es abp_pip_pos TOP_RIGHT --ei abp_pip_size 30; sleep 2
scene_frame 21_e_pip_arriba_derecha_30 pip TOP_RIGHT 30 1 || PFAIL=1
shot 21_e_pip
cmd --es abp_cmd scene --es abp_pip_pos BOTTOM_LEFT --ei abp_pip_size 40; sleep 2
scene_frame 21_f_pip_abajo_izquierda_40 pip BOTTOM_LEFT 40 1 || PFAIL=1
cmd --es abp_cmd scene --ez abp_swap true; sleep 2
scene_frame 21_g_pip_intercambiado pip BOTTOM_LEFT 40 2 || PFAIL=1
shot 21_g_pip_intercambiado
cmd --es abp_cmd scene --ez abp_pip false; sleep 2
scene_frame 21_h_pip_desactivado fuente2 || PFAIL=1
cmd --es abp_cmd scene --ez abp_standby true; sleep 2
scene_frame 21_i_standby_en_directo standby || PFAIL=1
cmd --es abp_cmd scene --ez abp_standby false --ei abp_program 1; sleep 2
scene_frame 21_j_en_vivo_otra_vez fuente1 || PFAIL=1
cmd --es abp_cmd output_toggle --es abp_key RTSP; sleep 1
cmd --es abp_cmd stop
wait $FS
N1=$(adb logcat -d 2>/dev/null | grep -c "Transmisión iniciada")
DS=$(timeout -k 5 20 ffprobe -v error -show_entries format=duration -of csv=p=0 $OUT/21_srt_produccion.ts 2>/dev/null | head -1)
GAP=$(timeout -k 5 30 ffprobe -v error -select_streams v:0 -show_entries packet=pts_time -of csv=p=0 $OUT/21_srt_produccion.ts 2>/dev/null \
  | python3 -c "import sys
t=[]
for l in sys.stdin:
    f=l.strip().split(',')[0]
    try: t.append(float(f))
    except ValueError: pass
t.sort()
print('%.3f %d' % (max((b-a for a,b in zip(t,t[1:])), default=99), len(t)))")
echo "[PRODUCCION] SRT recibida ${DS:-0} s seguidos; mayor hueco entre fotogramas de vídeo y n.º de fotogramas: ${GAP:-sin datos}; transmisiones iniciadas en la prueba: $((N1 - N0)) (esperado 1)" | tee -a $R
adb logcat -d 2>/dev/null | grep -E "Escena:|Fuente 2|primer fotograma|Imagen de STANDBY" | tail -16 | sed 's/^/    /' | tee -a $R
probe $OUT/21_srt_produccion.ts 21_SRT_PRODUCCION >/dev/null && python3 -c "
import sys
ds=float('${DS:-0}' or 0); g=float('${GAP:-99 0}'.split()[0])
sys.exit(0 if ds >= 30 and g < 0.5 else 1)" && [ $((N1 - N0)) -eq 1 ] \
  && echo "[21_SIN_CORTES] OK: una sola transmisión, sin huecos de vídeo ≥ 0,5 s" | tee -a $R || { echo "[21_SIN_CORTES] FALLO" | tee -a $R; PFAIL=1; }
[ $PFAIL -eq 0 ] && echo "[21_PRODUCCION] OK" | tee -a $R || { echo "[21_PRODUCCION] FALLO" | tee -a $R; OK=1; }

# 1e) PiP con la cámara emulada del teléfono como Fuente 2 (informativo: en el emulador la cámara puede no entregar imagen).
echo "== Producción con la cámara emulada (frontal) como Fuente 2 (informativo)" | tee -a $R
cmd --es abp_cmd start --es abp_source test --es abp_source2 front --es abp_protocol RTSP --ei abp_port 8554 $COMMON
sleep 9
cmd --es abp_cmd scene --ez abp_pip true --es abp_pip_pos TOP_RIGHT --ei abp_pip_size 35; sleep 4
shot 22_pip_camara_emulada
adb forward tcp:8556 tcp:8554 >/dev/null
timeout -k 5 30 ffmpeg -nostdin -y -v error -rtsp_transport tcp -i rtsp://127.0.0.1:8556/live -t 3 -c copy $OUT/22_pip_camara.mkv > /dev/null 2>&1
timeout -k 5 20 ffmpeg -nostdin -y -v error -ss 2 -i $OUT/22_pip_camara.mkv -frames:v 1 $OUT/22_pip_camara_fotograma.png > /dev/null 2>&1
rm -f $OUT/22_pip_camara.mkv
L=$(adb logcat -d 2>/dev/null | grep -E "Fuente 2 activa|primer fotograma de la Fuente 2|Fuente 2:" | tail -3 | tr '\n' ' ')
echo "[22_CAMARA_FUENTE2] ${L:-sin registros de la Fuente 2} (fotograma: 22_pip_camara_fotograma.png)" | tee -a $R
cmd --es abp_cmd scene --ez abp_pip false --es abp_source2 off; sleep 1
cmd --es abp_cmd stop; sleep 3

# 2) Cámara emulada (Camera2) → mismas salidas. En emulador sin GPU puede no entregar
#    fotogramas al codificador; se registra como informativa.
run_suite 0 20_camara_emulada 0
shot 30_detenido

adb logcat -d > $OUT/logcat_completo.txt
grep -E "BroadcastPro|AndroidRuntime" $OUT/logcat_completo.txt > $OUT/logcat_app.txt || true
# Mensajes del sistema relevantes (códec, cámara, cierres nativos) para diagnóstico.
grep -iE "CCodec|Codec2|MediaCodec|ACodec|GraphicBufferSource|Camera3|CameraDevice|EmulatedCamera|DEBUG|libc |Fatal signal|tombstone|ActivityManager: (Process|Killing)" $OUT/logcat_completo.txt | tail -400 > $OUT/logcat_sistema.txt || true
if grep -qE "FATAL EXCEPTION|Fatal signal" $OUT/logcat_completo.txt; then
  echo "Se detectó un cierre inesperado (FATAL EXCEPTION)" | tee -a $R
  grep -A30 -E "FATAL EXCEPTION|Fatal signal" $OUT/logcat_completo.txt | head -60 | sed 's/^/    /' | tee -a $R
  OK=1
fi
echo "== Resultado global: $([ $OK -eq 0 ] && echo OK || echo FALLO)" | tee -a $R
exit $OK
