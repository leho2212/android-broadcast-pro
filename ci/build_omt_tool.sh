#!/usr/bin/env bash
# Prepara el receptor OMT de referencia para las pruebas: descarga el código OFICIAL de libomtnet y libvmx
# (licencia MIT) en versiones fijas, compila libvmx para Linux x64 y la herramienta ci/omt-tool (.NET 8).
# Exporta OMT_TOOL=<carpeta con OmtTool.dll y libvmx.so>. No forma parte del APK.
set -euo pipefail
LIBOMTNET_COMMIT=27aa7ee00ec7cf237a83911c7f9a13e260941e0f
LIBVMX_COMMIT=31724bb96530325a989bc157c8e07538d6f1c4db
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SRC="$ROOT/build/omt-src"
OUT="$ROOT/build/omt-tool"
mkdir -p "$SRC" "$OUT"
fetch() { # $1 repo, $2 commit
  local d="$SRC/$1"
  if [ ! -d "$d/.git" ]; then git init -q "$d"; git -C "$d" remote add origin "https://github.com/openmediatransport/$1"; fi
  git -C "$d" fetch -q --depth 1 origin "$2" && git -C "$d" checkout -q FETCH_HEAD
  echo "$1 @ $(git -C "$d" rev-parse --short HEAD)"
}
fetch libomtnet "$LIBOMTNET_COMMIT"
fetch libvmx "$LIBVMX_COMMIT"
CXX=${CXX:-clang++}
( cd "$SRC/libvmx/src" && $CXX -O3 -std=c++17 -fdeclspec -fPIC -mlzcnt -mavx2 -mbmi -shared \
    vmxcodec_x86.cpp vmxcodec_avx2.cpp vmxcodec.cpp -o "$OUT/libvmx.so" )
dotnet build "$ROOT/ci/omt-tool/OmtTool.csproj" -c Release -nologo -v q -p:OmtSrc="$SRC/libomtnet" -o "$OUT"
echo "Receptor OMT de referencia listo en $OUT"
[ -n "${GITHUB_ENV:-}" ] && echo "OMT_TOOL=$OUT" >> "$GITHUB_ENV" || true
