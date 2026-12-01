#!/usr/bin/env bash
# test_device.sh — isti testovi kao test.sh, ali prevedeni NDK-om i pokrenuti
# NA TELEFONU (arm64). Host test je vec arm64 sa istim clang-om, pa ovo nije
# provera tacnosti nego: (a) da se core prevodi za Android, (b) koliko DSP
# stvarno traje na telefonu — broj koji treba za planiranje, jer se na Androidu
# DSP NE krije za inferencijom.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
FIX="${1:-$HERE/../../conversion/fixtures}"
MODEL="${MAZUT_ONNX:-$HERE/../../conversion/HTDemucs6sCore.onnx}"
DEST=/data/local/tmp/mazut
API=26

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK_DIR=$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)
[ -n "$NDK_DIR" ] || { echo "Nema NDK u $SDK/ndk — instaliraj ga iz Android Studia."; exit 1; }
CXX=$(ls "$NDK_DIR"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android$API-clang++ 2>/dev/null | head -1)
[ -x "$CXX" ] || { echo "Nema aarch64-linux-android$API-clang++ u $NDK_DIR"; exit 1; }
echo "NDK: $(basename "$NDK_DIR")"

if [ -z "${ANDROID_SERIAL:-}" ]; then
  phones=$(adb devices | awk '/\tdevice$/ {print $1}' | grep -v '^emulator-' || true)
  ANDROID_SERIAL=$(printf '%s\n' "$phones" | head -1)
  [ -n "$ANDROID_SERIAL" ] || { echo "Nema prikljucenog telefona."; exit 1; }
  export ANDROID_SERIAL
fi
echo "uredjaj: $ANDROID_SERIAL ($(adb shell getprop ro.product.model | tr -d '\r'))"

OUT="$HERE/build-android"
ORT="$HERE/third_party/onnxruntime"
mkdir -p "$OUT"
# -static-libstdc++: samostalni izvrsni fajl preko `adb shell` nema
# libc++_shared.so pri ruci.
FLAGS=(-std=c++17 -O2 -I"$HERE" -static-libstdc++)
echo "→ prevodim za arm64"
"$CXX" "${FLAGS[@]}" -o "$OUT/dsp_test"      "$HERE/demucs_dsp.cpp" "$HERE/dsp_test.cpp"
"$CXX" "${FLAGS[@]}" -o "$OUT/pipeline_test" "$HERE/demucs_dsp.cpp" "$HERE/pipeline.cpp" \
                                             "$HERE/pipeline_test.cpp"

HAVE_E2E=0
if [ -d "$ORT/include" ] && [ -f "$MODEL" ]; then
  "$CXX" "${FLAGS[@]}" -I"$ORT/include" -o "$OUT/e2e_test" \
    "$HERE/demucs_dsp.cpp" "$HERE/pipeline.cpp" "$HERE/ort_inference.cpp" "$HERE/e2e_test.cpp" \
    -L"$ORT/lib-arm64-v8a" -lonnxruntime
  HAVE_E2E=1
else
  echo "   (bez e2e: nema $ORT/include — pokreni ./fetch_onnxruntime.sh — ili modela $MODEL)"
fi

echo "→ pushujem (fixtures ~125 MB, samo ako se promenili)"
adb shell "mkdir -p $DEST/fixtures"
adb push "$OUT/dsp_test" "$OUT/pipeline_test" "$DEST/" >/dev/null
for f in mix mag spec_out time_out ispec stems; do
  local_sz=$(stat -f%z "$FIX/$f.bin")
  dev_sz=$(adb shell "stat -c%s $DEST/fixtures/$f.bin 2>/dev/null || echo 0" | tr -d '\r')
  if [ "$local_sz" != "$dev_sz" ]; then
    echo "   $f.bin"
    adb push "$FIX/$f.bin" "$DEST/fixtures/" >/dev/null
  fi
done
if [ "$HAVE_E2E" -eq 1 ]; then
  adb push "$OUT/e2e_test" "$DEST/" >/dev/null
  adb push "$ORT/lib-arm64-v8a/libonnxruntime.so" "$DEST/" >/dev/null
  m_sz=$(stat -f%z "$MODEL")
  d_sz=$(adb shell "stat -c%s $DEST/model.onnx 2>/dev/null || echo 0" | tr -d '\r')
  if [ "$m_sz" != "$d_sz" ]; then
    echo "   model.onnx ($((m_sz / 1024 / 1024)) MB)"
    adb push "$MODEL" "$DEST/model.onnx" >/dev/null
  fi
fi
adb shell "chmod +x $DEST/dsp_test $DEST/pipeline_test $DEST/e2e_test 2>/dev/null || true"

echo ""
echo "=== dsp_test na telefonu ==="
adb shell "cd $DEST && ./dsp_test fixtures" | tr -d '\r'
echo ""
echo "=== pipeline_test na telefonu ==="
adb shell "cd $DEST && ./pipeline_test fixtures" | tr -d '\r'

if [ "$HAVE_E2E" -eq 1 ]; then
  echo ""
  echo "=== e2e_test na telefonu (pravi model preko ORT-a) ==="
  # LD_LIBRARY_PATH: libonnxruntime.so stoji pored izvrsnog fajla.
  adb shell "cd $DEST && LD_LIBRARY_PATH=$DEST ./e2e_test model.onnx fixtures ${MAZUT_THREADS:-8}" | tr -d '\r'
fi
