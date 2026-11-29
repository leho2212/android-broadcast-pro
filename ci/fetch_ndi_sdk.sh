#!/usr/bin/env bash
# Descarga el NDI SDK para Android desde el secreto NDI_SDK_URL (nunca se guarda en el repositorio).
# Si el secreto no existe, la compilación sigue sin NDI.
# Exporta a GITHUB_ENV: NDI_INCLUDE_DIR (carpeta con Processing.NDI.Lib.h) y NDI_LIB_DIR (<abi>/libndi.so).
set -uo pipefail
# Cualquier problema con el SDK no rompe la compilación: se avisa y se genera el APK sin NDI.
skip() { echo "::warning::NDI desactivado en esta compilación: $1"; echo "### NDI desactivado: $1" >> "${GITHUB_STEP_SUMMARY:-/dev/null}"; exit 0; }

if [ -z "${NDI_SDK_URL:-}" ]; then
  echo "NDI_SDK_URL no está definido: se compila sin NDI."
  exit 0
fi

BASE="${RUNNER_TEMP:-/tmp}/ndi"
rm -rf "$BASE"; mkdir -p "$BASE/dl" "$BASE/x" "$BASE/jni"
echo "Descargando el NDI SDK (la URL es secreta y no se muestra)…"
# Se limpian espacios y saltos de línea pegados por error al guardar el secreto.
URL=$(printf '%s' "$NDI_SDK_URL" | tr -d '[:space:]')
# Algunos servidores de descarga rechazan clientes sin agente de navegador: se reintenta con uno.
CODE=$(curl -sSL --retry 3 --retry-delay 5 -o "$BASE/dl/sdk" -w '%{http_code}' "$URL") || true
if [ "$CODE" != "200" ]; then
  echo "Primer intento: HTTP $CODE ($(file -b "$BASE/dl/sdk" 2>/dev/null | cut -c1-60)); se reintenta con agente de navegador"
  CODE=$(curl -sSL --retry 3 --retry-delay 10 --retry-all-errors -A "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36" \
    -o "$BASE/dl/sdk" -w '%{http_code}' "$URL") || true
fi
[ "$CODE" = "200" ] || skip "no se pudo descargar el SDK desde NDI_SDK_URL (respuesta HTTP ${CODE:-sin conexión})"
echo "Descarga correcta: $(stat -c %s "$BASE/dl/sdk") bytes"
echo "Tipo de archivo: $(file -b "$BASE/dl/sdk" | cut -c1-80)"

extract() { # $1 archivo, $2 destino
  local f=$1 d=$2 t
  t=$(file -b "$f")
  case "$t" in
    *HTML*|*XML*) skip "NDI_SDK_URL devuelve una página web, no el archivo del SDK (hace falta el enlace directo al .tar.gz del NDI SDK para Android)" ;;
    *gzip*|*XZ*|*bzip2*|*"POSIX tar"*) tar -xf "$f" -C "$d" ;;
    *Zip*) unzip -q -o "$f" -d "$d" ;;
    *"shell script"*|*"POSIX shell"*|*"Bourne-Again"*|*text*)
      # Instalador autoextraíble de NDI: muestra la licencia (aceptada por el titular del repositorio) y extrae.
      ( cd "$d" && yes y | PAGER=cat bash "$f" >/dev/null 2>&1 || true ) ;;
    *) skip "formato de archivo no reconocido: $t" ;;
  esac
}

extract "$BASE/dl/sdk" "$BASE/x" || skip "no se pudo extraer el SDK"
# El .tar.gz oficial contiene a su vez un instalador .sh: se ejecuta si aparece.
for inst in $(find "$BASE/x" -maxdepth 3 -type f -name '*.sh' -iname '*NDI*'); do
  echo "Ejecutando el instalador $(basename "$inst")"
  ( cd "$(dirname "$inst")" && yes y | PAGER=cat bash "$inst" >/dev/null 2>&1 || true )
done

HDR=$(find "$BASE/x" -type f -name 'Processing.NDI.Lib.h' | head -1)
if [ -z "$HDR" ]; then
  echo "Estructura del paquete descargado:"; find "$BASE/x" -maxdepth 4 | sed "s|$BASE/x||" | head -80
  skip "no se encontró Processing.NDI.Lib.h en el paquete descargado"
fi
INC=$(dirname "$HDR")

ABIS=""
while IFS= read -r so; do
  abi=$(basename "$(dirname "$so")")
  case "$abi" in
    arm64-v8a|armeabi-v7a|x86|x86_64)
      mkdir -p "$BASE/jni/$abi"; cp "$so" "$BASE/jni/$abi/libndi.so"; ABIS="$ABIS $abi" ;;
  esac
done < <(find "$BASE/x" -type f -name 'libndi*.so*')
if [ -z "$ABIS" ]; then
  echo "Bibliotecas presentes:"; find "$BASE/x" -name '*.so*' | sed "s|$BASE/x||" | head -40
  skip "no se encontró libndi.so por ABI en el paquete descargado"
fi

echo "NDI SDK listo. Cabeceras: $(ls "$INC" | tr '\n' ' ')"
echo "ABI disponibles:$ABIS"
for abi in $ABIS; do echo "  $abi: libndi.so $(stat -c %s "$BASE/jni/$abi/libndi.so") bytes"; done
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  echo "### NDI SDK descargado: ABI$ABIS" >> "$GITHUB_STEP_SUMMARY"
fi
grep -hE 'NDILIB_CPP_DEFAULT|define PROCESSINGNDILIB' "$INC"/Processing.NDI.Lib.h | head -3 || true
if [ -n "${GITHUB_ENV:-}" ]; then
  echo "NDI_INCLUDE_DIR=$INC" >> "$GITHUB_ENV"
  echo "NDI_LIB_DIR=$BASE/jni" >> "$GITHUB_ENV"
fi
