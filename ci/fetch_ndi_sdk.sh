#!/usr/bin/env bash
# Descarga el NDI SDK para Android desde el secreto NDI_SDK_URL (nunca se guarda en el repositorio).
# Si el secreto no existe, la compilación sigue sin NDI.
# Exporta a GITHUB_ENV: NDI_INCLUDE_DIR (carpeta con Processing.NDI.Lib.h) y NDI_LIB_DIR (<abi>/libndi.so).
set -euo pipefail

if [ -z "${NDI_SDK_URL:-}" ]; then
  echo "NDI_SDK_URL no está definido: se compila sin NDI."
  exit 0
fi

BASE="${RUNNER_TEMP:-/tmp}/ndi"
rm -rf "$BASE"; mkdir -p "$BASE/dl" "$BASE/x" "$BASE/jni"
echo "Descargando el NDI SDK (la URL es secreta y no se muestra)…"
curl -fsSL --retry 3 --retry-delay 5 -o "$BASE/dl/sdk" "$NDI_SDK_URL"
echo "Tipo de archivo: $(file -b "$BASE/dl/sdk" | cut -c1-80)"

extract() { # $1 archivo, $2 destino
  local f=$1 d=$2 t
  t=$(file -b "$f")
  case "$t" in
    *HTML*|*XML*) echo "::error::La URL devolvió una página web, no el SDK. Use el enlace directo de descarga."; return 1 ;;
    *gzip*|*XZ*|*bzip2*|*"POSIX tar"*) tar -xf "$f" -C "$d" ;;
    *Zip*) unzip -q -o "$f" -d "$d" ;;
    *"shell script"*|*"POSIX shell"*|*"Bourne-Again"*|*text*)
      # Instalador autoextraíble de NDI: muestra la licencia (aceptada por el titular del repositorio) y extrae.
      ( cd "$d" && yes y | PAGER=cat bash "$f" >/dev/null 2>&1 || true ) ;;
    *) echo "Formato no reconocido: $t"; return 1 ;;
  esac
}

extract "$BASE/dl/sdk" "$BASE/x"
# El .tar.gz oficial contiene a su vez un instalador .sh: se ejecuta si aparece.
for inst in $(find "$BASE/x" -maxdepth 3 -type f -name '*.sh' -iname '*NDI*'); do
  echo "Ejecutando el instalador $(basename "$inst")"
  ( cd "$(dirname "$inst")" && yes y | PAGER=cat bash "$inst" >/dev/null 2>&1 || true )
done

HDR=$(find "$BASE/x" -type f -name 'Processing.NDI.Lib.h' | head -1)
if [ -z "$HDR" ]; then
  echo "::error::No se encontró Processing.NDI.Lib.h en el paquete descargado. Estructura:"
  find "$BASE/x" -maxdepth 4 | sed "s|$BASE/x||" | head -80
  exit 1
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
  echo "::error::No se encontró libndi.so por ABI. Bibliotecas presentes:"
  find "$BASE/x" -name '*.so*' | sed "s|$BASE/x||" | head -40
  exit 1
fi

echo "NDI SDK listo. Cabeceras: $(ls "$INC" | tr '\n' ' ')"
echo "ABI disponibles:$ABIS"
grep -hE 'NDILIB_CPP_DEFAULT|define PROCESSINGNDILIB' "$INC"/Processing.NDI.Lib.h | head -3 || true
if [ -n "${GITHUB_ENV:-}" ]; then
  echo "NDI_INCLUDE_DIR=$INC" >> "$GITHUB_ENV"
  echo "NDI_LIB_DIR=$BASE/jni" >> "$GITHUB_ENV"
fi
