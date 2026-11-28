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

shot() { adb exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || true; }
cmd() { adb shell am start -n $ACT "$@" >/dev/null; }
probe() { # $1 archivo, $2 nombre
  local f=$1 n=$2
  if [ ! -s "$f" ]; then echo "[$n] FALLO: no se recibió nada" | tee -a $R; return 1; fi
  ffprobe -v error -show_entries stream=codec_name,codec_type,width,height,sample_rate,channels,start_time -of compact "$f" > "$OUT/${n}_ffprobe.txt" 2>&1
  local v a
  v=$(ffprobe -v error -select_streams v:0 -count_packets -show_entries stream=nb_read_packets -of csv=p=0 "$f" 2>/dev/null | head -1)
  a=$(ffprobe -v error -select_streams a:0 -count_packets -show_entries stream=nb_read_packets -of csv=p=0 "$f" 2>/dev/null | head -1)
  ffmpeg -v error -i "$f" -f null - > "$OUT/${n}_errores_decodificacion.txt" 2>&1
  local e; e=$(wc -l < "$OUT/${n}_errores_decodificacion.txt")
  echo "[$n] vídeo=${v:-0} paquetes, audio=${a:-0} paquetes, líneas de error al decodificar=$e" | tee -a $R
  sed 's/^/    /' "$OUT/${n}_ffprobe.txt" | tee -a $R
  [ "${v:-0}" -gt 30 ]
}

echo "== Dispositivo: $(adb shell getprop ro.product.model) Android $(adb shell getprop ro.build.version.release) (API $(adb shell getprop ro.build.version.sdk))" | tee -a $R
adb install -r -g app/build/outputs/apk/debug/app-debug.apk | tee -a $R
adb logcat -c
cmd
sleep 10
shot 01_vista_previa

OK=0

# ---------- RTSP (el teléfono es servidor; FFmpeg se conecta por TCP a través de adb forward)
cmd --es abp_cmd start --es abp_protocol RTSP --ei abp_port 8554 --ei abp_width 1280 --ei abp_height 720 --ei abp_fps 30 --ei abp_bitrate 4000 --ez abp_audio true
sleep 8
shot 02_rtsp_en_directo
adb forward tcp:8554 tcp:8554
timeout 60 ffmpeg -y -v warning -rtsp_transport tcp -i rtsp://127.0.0.1:8554/live -t 10 -c copy $OUT/rtsp.mkv > $OUT/rtsp_ffmpeg.log 2>&1
shot 03_rtsp_cliente_conectado
probe $OUT/rtsp.mkv RTSP_TCP && echo "[RTSP_TCP] OK" | tee -a $R || { echo "[RTSP_TCP] FALLO" | tee -a $R; OK=1; }
cmd --es abp_cmd stop
sleep 3

# ---------- SRT Caller (teléfono → host 10.0.2.2:9000; FFmpeg en modo listener)
( timeout 70 ffmpeg -y -v warning -i "srt://0.0.0.0:9000?mode=listener&latency=200000" -t 10 -c copy $OUT/srt.ts > $OUT/srt_ffmpeg.log 2>&1 ) &
FF=$!
sleep 2
cmd --es abp_cmd start --es abp_protocol SRT --es abp_host 10.0.2.2 --ei abp_port 9000 --ei abp_width 1280 --ei abp_height 720 --ei abp_fps 30 --ei abp_bitrate 4000 --ez abp_audio true
sleep 6
shot 04_srt_en_directo
wait $FF
probe $OUT/srt.ts SRT_CALLER && echo "[SRT_CALLER] OK" | tee -a $R || { echo "[SRT_CALLER] FALLO" | tee -a $R; OK=1; }
cmd --es abp_cmd stop
sleep 3

# ---------- RTP + SDP (teléfono → host 10.0.2.2:5004)
cmd --es abp_cmd start --es abp_protocol RTP --es abp_host 10.0.2.2 --ei abp_port 5004 --ei abp_width 1280 --ei abp_height 720 --ei abp_fps 30 --ei abp_bitrate 4000 --ez abp_audio true
sleep 8
adb pull /sdcard/Android/data/$PKG/files/sdp/broadcastpro.sdp $OUT/broadcastpro_generado.sdp >/dev/null 2>&1
if [ -s $OUT/broadcastpro_generado.sdp ]; then
  # En el emulador 10.0.2.2 es el loopback del host.
  sed 's/^c=IN IP4 .*/c=IN IP4 127.0.0.1/' $OUT/broadcastpro_generado.sdp > $OUT/rtp_host.sdp
  timeout 40 ffmpeg -y -v warning -protocol_whitelist file,udp,rtp -i $OUT/rtp_host.sdp -t 8 -c copy $OUT/rtp.mkv > $OUT/rtp_ffmpeg.log 2>&1
  probe $OUT/rtp.mkv RTP && echo "[RTP] OK" | tee -a $R || { echo "[RTP] FALLO" | tee -a $R; OK=1; }
else
  echo "[RTP] FALLO: la app no generó el SDP" | tee -a $R; OK=1
fi
shot 05_rtp_en_directo
cmd --es abp_cmd stop
sleep 2
shot 06_detenido

adb logcat -d > $OUT/logcat_completo.txt
grep -E "BroadcastPro|AndroidRuntime" $OUT/logcat_completo.txt > $OUT/logcat_app.txt || true
# Mensajes del sistema relevantes (códec, cámara, cierres nativos) para diagnóstico.
grep -iE "CCodec|Codec2|MediaCodec|ACodec|GraphicBufferSource|Camera3|CameraDevice|EmulatedCamera|DEBUG|libc |Fatal signal|tombstone|ActivityManager: (Process|Killing)" $OUT/logcat_completo.txt | tail -400 > $OUT/logcat_sistema.txt || true
if grep -qE "FATAL EXCEPTION|Fatal signal" $OUT/logcat_completo.txt; then echo "Se detectó un cierre inesperado (FATAL EXCEPTION)" | tee -a $R; OK=1; fi
echo "== Resultado global: $([ $OK -eq 0 ] && echo OK || echo FALLO)" | tee -a $R
exit $OK
