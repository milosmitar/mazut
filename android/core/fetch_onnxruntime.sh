#!/usr/bin/env bash
# fetch_onnxruntime.sh — izvuci ORT header-e i arm64 .so u third_party/.
#
# Uzima AAR iz Gradle kesa ako postoji (android-bench ga je vec skinuo), inace
# ga skida sa Maven Central-a. Rezultat je gitignore-ovan — regenerise se ovim
# skriptom, ne commituje.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
# Verzija se cita iz app/build.gradle.kts, jer ONA odredjuje koji .so zavrsi u
# APK-u. Dve nezavisno zakucane verzije bi znacile linkovanje prema jednom ABI-ju
# a ucitavanje drugog, bez ijedne greske pri gradnji.
GRADLE="$HERE/../app/build.gradle.kts"
VER="${ORT_VERSION:-}"
if [ -z "$VER" ] && [ -f "$GRADLE" ]; then
  VER=$(sed -n 's/.*onnxruntime-android:\([0-9.]*\).*/\1/p' "$GRADLE" | head -1)
fi
VER="${VER:-1.32.0}"
echo "ORT verzija: $VER (iz app/build.gradle.kts)"
DEST="$HERE/third_party/onnxruntime"

AAR=$(find "$HOME/.gradle/caches" -name "onnxruntime-android-$VER.aar" 2>/dev/null | head -1)
if [ -z "$AAR" ]; then
  TMP="$HERE/third_party/.download"
  mkdir -p "$TMP"
  AAR="$TMP/onnxruntime-android-$VER.aar"
  URL="https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/$VER/onnxruntime-android-$VER.aar"
  echo "→ skidam $URL"
  curl -fsSL -o "$AAR" "$URL"
fi
echo "AAR: $AAR"

rm -rf "$DEST"
mkdir -p "$DEST"
# AAR je zip; raspakujemo u svoj prazan folder i uzimamo samo sta nam treba.
unzip -q -o "$AAR" "headers/*" "jni/arm64-v8a/*" -d "$DEST"
mv "$DEST/headers" "$DEST/include"
mv "$DEST/jni/arm64-v8a" "$DEST/lib-arm64-v8a"
rmdir "$DEST/jni"

echo "✓ $DEST"
echo "   include/: $(ls "$DEST/include" | wc -l | tr -d ' ') header-a"
ls -la "$DEST/lib-arm64-v8a"
