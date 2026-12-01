#!/usr/bin/env bash
# test.sh — prevedi i pokreni verifikaciju native core-a na host-u.
#
#   ./test.sh [putanja/do/conversion/fixtures]
#
# Bez CMake-a namerno: za nekoliko .cpp fajlova nije potreban, a cmake iz
# Android Studia ($ANDROID_HOME/cmake/) nije na PATH-u. CMakeLists.txt postoji zbog Android/NDK builda, gde Gradle
# donosi svoj cmake.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
FIX="${1:-$HERE/../../conversion/fixtures}"

if [ ! -f "$FIX/mag.bin" ] || [ ! -f "$FIX/stems.bin" ]; then
  echo "Nema fixtures u $FIX"
  echo "Napravi ih:  cd $HERE/../../conversion && .venv/bin/python gen_fixture.py"
  exit 2
fi

CXX="${CXX:-clang++}"
# -O2: DSP u debug buildu nema smisla meriti (isto pravilo kao za Swift stranu).
FLAGS=(-std=c++17 -O2 -I"$HERE")
"$CXX" "${FLAGS[@]}" -o "$HERE/dsp_test"      "$HERE/demucs_dsp.cpp" "$HERE/dsp_test.cpp"
"$CXX" "${FLAGS[@]}" -o "$HERE/pipeline_test" "$HERE/demucs_dsp.cpp" "$HERE/pipeline.cpp" \
                                              "$HERE/pipeline_test.cpp"
"$CXX" "${FLAGS[@]}" -o "$HERE/resampler_test" "$HERE/resampler.cpp" "$HERE/resampler_test.cpp"

fail=0
echo "=== dsp_test (STFT/ISTFT protiv demucs fixtures) ==="
"$HERE/dsp_test" "$FIX" || fail=1
echo
echo "=== pipeline_test (spajanje grana + overlap-add) ==="
"$HERE/pipeline_test" "$FIX" || fail=1
echo
echo "=== resampler_test (presempliranje na 44100) ==="
"$HERE/resampler_test" || fail=1
echo
if [ "$fail" -eq 0 ]; then echo "✓ sve prolazi"; else echo "✗ nesto je palo"; fi
exit "$fail"
