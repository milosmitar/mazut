#!/usr/bin/env bash
# run.sh — izgradi, instaliraj i pokreni Mazut na telefonu, pa prati log.
#
#   ./run.sh              # build + install + pokreni + prati log
#   ./run.sh --prod       # isto, ali prod verzija (bez linka za preuzimanje, obična ikonica)
#   ./run.sh --build-only
#   MAZUT_ONNX=.../x.onnx ./run.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
PKG=com.tarmi.mazut
FLAVOR=dev; BUILD_ONLY=
for a in "$@"; do
  case "$a" in
    --prod) FLAVOR=prod ;;
    --build-only) BUILD_ONLY=1 ;;
    *) echo "Nepoznat argument: $a"; exit 1 ;;
  esac
done
MODEL="${MAZUT_ONNX:-$HERE/../conversion/HTDemucs6sCore.onnx}"

# Android Studio nosi JBR 25, koji Kotlin DSL u Gradle 8.14 ne ume da parsira
# ("IllegalArgumentException: 25.0.2"). Zato JDK 21 ili 17.
if [ -z "${JAVA_HOME:-}" ] || ! "$JAVA_HOME/bin/java" -version 2>&1 | grep -qE '"(17|21)\.'; then
  for v in 21 17; do
    cand=$(/usr/libexec/java_home -v "$v" 2>/dev/null) && { export JAVA_HOME="$cand"; break; }
  done
fi
[ -n "${JAVA_HOME:-}" ] || { echo "Nema JDK 17 ili 21."; exit 1; }
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
echo "JDK: $("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"

# ORT header-i i .so moraju postojati pre CMake-a.
if [ ! -f "$HERE/core/third_party/onnxruntime/include/onnxruntime_cxx_api.h" ]; then
  echo "→ izvlacim ONNX Runtime"
  (cd "$HERE/core" && ./fetch_onnxruntime.sh)
fi

echo "→ build"
(cd "$HERE" && ./gradlew ":app:assemble$([ $FLAVOR = prod ] && echo Prod || echo Dev)Release")
APK="$HERE/app/build/outputs/apk/$FLAVOR/release/app-$FLAVOR-release.apk"
[ -f "$APK" ] || { echo "Nema APK-a na $APK"; exit 1; }
echo "APK: $(( $(stat -f%z "$APK") / 1024 / 1024 )) MB"
[ -n "$BUILD_ONLY" ] && exit 0

if [ -z "${ANDROID_SERIAL:-}" ]; then
  phones=$(adb devices | awk '/\tdevice$/ {print $1}' | grep -v '^emulator-' || true)
  ANDROID_SERIAL=$(printf '%s\n' "$phones" | head -1)
  [ -n "$ANDROID_SERIAL" ] || { echo "Nema prikljucenog telefona."; exit 1; }
  export ANDROID_SERIAL
fi
echo "uredjaj: $ANDROID_SERIAL ($(adb shell getprop ro.product.model | tr -d '\r'))"

echo "→ install"
# Bez -g: app ne trazi ni jednu runtime dozvolu (pesma ide kroz SAF).
adb install -r "$APK" || {
  echo "Install je pao. Na HyperOS/MIUI uključi Developer options → Install via USB."
  exit 1
}

# Model NE ide u APK (109 MB); cita se iz privatnog foldera app-a.
DEST="/sdcard/Android/data/$PKG/files/HTDemucs6sCore.onnx"
if [ -f "$MODEL" ]; then
  m_sz=$(stat -f%z "$MODEL")
  d_sz=$(adb shell "stat -c%s $DEST 2>/dev/null || echo 0" | tr -d '\r')
  if [ "$m_sz" != "$d_sz" ]; then
    echo "→ pushujem model ($((m_sz / 1024 / 1024)) MB)"
    adb shell "mkdir -p /sdcard/Android/data/$PKG/files"
    adb push "$MODEL" "$DEST" >/dev/null
  else
    echo "model je vec na telefonu"
  fi
else
  echo "UPOZORENJE: nema modela na $MODEL — app ce to i reci."
fi

echo "→ pokrecem"
adb shell am start -n "$PKG/.MainActivity" >/dev/null
echo ""
echo "=== log (Ctrl-C za izlaz) ==="
adb logcat -c
adb logcat MazutNative:V MazutSeparator:V AndroidRuntime:E "*:S"
