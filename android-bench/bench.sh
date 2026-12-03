#!/usr/bin/env bash
# bench.sh — zgradi, instaliraj, pushuj model, pokreni i ispisi rezultat.
#
#   ./bench.sh                      # svi .onnx iz ../conversion/
#   ./bench.sh ../conversion/HTDemucs6sCore.onnx
#
# Trazi prikljucen uredjaj (adb devices). Za pravi broj faze 0 to mora biti
# FIZICKI telefon — na emulatoru racuna Mac-ov CPU i broj nista ne znaci.
set -euo pipefail

PKG=com.tarmi.mazutbench
HERE="$(cd "$(dirname "$0")" && pwd)"
DEST="/sdcard/Android/data/$PKG/files"

# Izbor uredjaja. Kad su prikljuceni i telefon i emulator, bez -s bi adb pao na
# "more than one device". Birамo FIZICKI uredjaj, jer emulator ne daje validan
# broj (racuna host CPU). ANDROID_SERIAL rucno postavljen ima prednost.
if [ -z "${ANDROID_SERIAL:-}" ]; then
  phones=$(adb devices | awk '/\tdevice$/ {print $1}' | grep -v '^emulator-' || true)
  count=$(printf '%s\n' "$phones" | grep -c . || true)
  if [ "$count" -ge 1 ]; then
    ANDROID_SERIAL=$(printf '%s\n' "$phones" | head -1)
    [ "$count" -gt 1 ] && echo "Vise telefona; biram $ANDROID_SERIAL (preglasi sa ANDROID_SERIAL=...)"
  else
    ANDROID_SERIAL=$(adb devices | awk '/\tdevice$/ {print $1}' | head -1)
    [ -n "$ANDROID_SERIAL" ] && echo "!! Nema fizickog telefona — koristim $ANDROID_SERIAL. Broj NE vredi kao kapija."
  fi
  export ANDROID_SERIAL
fi
[ -n "${ANDROID_SERIAL:-}" ] || { echo "Nema prikljucenog uredjaja (adb devices)."; exit 1; }
echo "uredjaj: $ANDROID_SERIAL ($(adb shell getprop ro.product.model | tr -d '\r'))"

# Android Studio nosi JBR 25, a Gradle 8.14.3 ne ume da parsira tu verziju
# ("IllegalArgumentException: 25.0.2" pri kompilaciji settings.gradle.kts).
# Zato trazimo JDK 21 ili 17. U samom Studio-u: Settings → Build Tools →
# Gradle → Gradle JDK = 21 (ili 17), inace sync pada na isti nacin.
if [ -z "${JAVA_HOME:-}" ] || ! "$JAVA_HOME/bin/java" -version 2>&1 | grep -qE '"(17|21)\.'; then
  for v in 21 17; do
    cand=$(/usr/libexec/java_home -v "$v" 2>/dev/null) && { export JAVA_HOME="$cand"; break; }
  done
fi
[ -n "${JAVA_HOME:-}" ] || { echo "Nema JDK 17 ili 21 — instaliraj ga pa ponovi."; exit 1; }
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
echo "JDK: $("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"

MODELS=("$@")
if [ ${#MODELS[@]} -eq 0 ]; then
  shopt -s nullglob
  MODELS=("$HERE/../conversion"/*.onnx)
  shopt -u nullglob
fi
[ ${#MODELS[@]} -gt 0 ] || { echo "Nema .onnx modela. Pokreni prvo: conversion/.venv/bin/python export_onnx.py"; exit 1; }

GRADLE_ARGS=()
[ -n "${BENCH_QNN:-}" ] && GRADLE_ARGS+=(-Pqnn)
echo "→ build (release${BENCH_QNN:+, QNN AAR})"
"$HERE/gradlew" -p "$HERE" assembleRelease -q ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"}

APK="$HERE/app/build/outputs/apk/release/app-release.apk"
installed() { adb shell pm list packages 2>/dev/null | tr -d '\r' | grep -q "^package:$PKG$"; }

if [ -n "${BENCH_SKIP_INSTALL:-}" ]; then
  echo "→ install preskocen (BENCH_SKIP_INSTALL)"
else
  echo "→ install"
  # Bez -g: aplikacija ne trazi nijedno runtime dopustenje, a neki telefoni
  # (HyperOS/MIUI) odbijaju INSTALL_GRANT_ALL_REQUESTED_PERMISSIONS.
  if ! adb install -r "$APK" >/tmp/mazut_install.$$ 2>&1; then
    err=$(cat /tmp/mazut_install.$$); rm -f /tmp/mazut_install.$$
    if installed; then
      echo "   !! install pao, ali je app vec instaliran → nastavljam sa postojecom verzijom."
      echo "      (ako si menjao MainActivity.kt, ta izmena NIJE na telefonu)"
      echo "      $(printf '%s' "$err" | tail -1)"
    else
      echo "   install pao i app nije instaliran:"
      printf '   %s\n' "$err" | tail -3
      case "$err" in *USER_RESTRICTED*)
        echo ""
        echo "   HyperOS/MIUI blokira instalaciju preko USB-a. Dva puta:"
        echo "   a) Opcije za programere → uklju\u010di \"Instaliraj preko USB-a\""
        echo "   b) ili rucno: APK je pushovan u /sdcard/Download/mazut-bench.apk,"
        echo "      otvori ga u Files na telefonu i instaliraj, pa pokreni:"
        echo "      BENCH_SKIP_INSTALL=1 ./bench.sh"
        adb push "$APK" /sdcard/Download/mazut-bench.apk >/dev/null 2>&1 && \
          echo "      (APK upravo pushovan u Download)"
        ;;
      esac
      exit 1
    fi
  else
    rm -f /tmp/mazut_install.$$
  fi
fi

echo "→ push model(a) u $DEST"
adb shell mkdir -p "$DEST"
# Ocisti stare .onnx da benchmark ne meri nesto sto vise ne zelimo.
adb shell "rm -f $DEST/*.onnx" || true
for m in "${MODELS[@]}"; do
  echo "   $(basename "$m")  ($(du -m "$m" | cut -f1) MB)"
  adb push "$m" "$DEST/" >/dev/null
done
# Fiksni ulaz, ako je napravljen: export_onnx.py --dump-inputs
for b in mag.bin mix.bin; do
  [ -f "$HERE/../conversion/$b" ] && adb push "$HERE/../conversion/$b" "$DEST/" >/dev/null && echo "   $b"
done

# --- Pokretanje -------------------------------------------------------------
# Svaka konfiguracija ide u SVOJ proces. Razlog: XNNPACK alocira ~3.3 GB native
# memorije za ovaj model (CPU EP: 26 MB), pa je u zajednickom procesu, posle CPU
# konfiguracija, ubijao proces bez ikakvog zapisa u crash baferu. SNR referenca
# prezivljava restart jer je app cuva u ref_<model>.bin.

EXTRAS=""
[ -n "${BENCH_ITERS:-}" ]  && EXTRAS="$EXTRAS --ei iters $BENCH_ITERS"
[ -n "${BENCH_WARMUP:-}" ] && EXTRAS="$EXTRAS --ei warmup $BENCH_WARMUP"
# BENCH_SET=threads | qnn — skup konfiguracija (vidi MainActivity.configs)
[ -n "${BENCH_SET:-}" ]    && EXTRAS="$EXTRAS --es set $BENCH_SET"

# Stare SNR reference brisemo — model se mogao promeniti od proslog puta.
adb shell "rm -f $DEST/ref_*.bin" >/dev/null 2>&1 || true

# Watchdog: ako proces tiho umre (OOM, native crash), nista se ne ispise i
# citanje logcat-a visi doveka. Pratimo pid i ubacimo sentinel u logcat.
watchdog() {
  (
    # NE pisati `[ ... ] && break`: pod `set -e` neuspeo test vraca 1 i ubija
    # ovaj subshell, pa watchdog nikad ne proradi (tako je prvi put i promaklo).
    for _ in $(seq 1 60); do
      if [ -n "$(adb shell pidof "$PKG" 2>/dev/null | tr -d '\r')" ]; then break; fi
      sleep 1
    done
    # HyperOS zamrzne (AurogonImmobulusMode) app koji nije u prvom planu, pa
    # proces postoji, a onCreate se nikad ne izvrsi i logcat ceka doveka. To se
    # desava kad se telefon koristi tokom merenja. Ako za 30 s nema ni jedne
    # linije, prijavi to umesto da visi.
    for _ in $(seq 1 30); do
      if [ -n "$(adb logcat -d -s MazutBench:I 2>/dev/null | grep -v '^---------')" ]; then break; fi
      sleep 1
    done
    if [ -z "$(adb logcat -d -s MazutBench:I 2>/dev/null | grep -v '^---------')" ]; then
      focus=$(adb shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus | tr -d '\r')
      adb shell log -p i -t MazutBench \
        "PUKLO: bench nije krenuo za 30 s (u prvom planu je druga aplikacija?) $focus" >/dev/null 2>&1
      exit 0
    fi
    while :; do
      sleep 3
      if [ -z "$(adb shell pidof "$PKG" 2>/dev/null | tr -d '\r')" ]; then
        adb shell log -p i -t MazutBench \
          "PUKLO: proces je nestao pre kraja (OOM ili native crash)" >/dev/null 2>&1
        break
      fi
    done
  # KLJUCNO: stdout background subshell-a MORA u /dev/null. Bez toga `wd=$(watchdog)`
  # visi doveka — command substitution ceka da se pipe zatvori, a background proces
  # ga drzi otvorenim dok ne izadje.
  ) >/dev/null 2>&1 &
  echo $!
}

# run_once <extra args...> — jedan proces, cita logcat do zavrsne linije.
run_once() {
  adb logcat -c >/dev/null 2>&1 || true
  adb shell am force-stop "$PKG" >/dev/null 2>&1
  # shellcheck disable=SC2086
  adb shell am start -n "$PKG/.MainActivity" $EXTRAS "$@" >/dev/null
  wd=$(watchdog)
  # Process substitution, NE `adb logcat | while`: posle `break` pipeline ceka da
  # logcat izadje, a on izlazi tek kad pokusa da upise SLEDECU liniju — koja
  # posle "=== KRAJ ===" ne dolazi, pa je skripta visila doveka. Ovako petlja
  # izadje odmah, a logcat ubijamo rucno.
  while IFS= read -r line; do
    line="${line%$'\r'}"
    msg="${line#*MazutBench: }"
    case "$msg" in
      "=== KRAJ ==="*) break ;;
      "PUKLO:"*)       echo "$msg"; break ;;
      CONFIG:*)        echo "$msg" ;;
      "--------- beginning"*) ;;
      *) echo "$msg" ;;
    esac
  done < <(adb logcat -s MazutBench:I)
  pkill -f "adb logcat -s MazutBench:I" 2>/dev/null || true
  kill "$wd" 2>/dev/null || true
  if ! adb shell pidof "$PKG" >/dev/null 2>&1; then
    crash=$(adb logcat -d -b crash 2>/dev/null | tr -d '\r' | tail -20)
    [ -n "$crash" ] && { echo "--- crash bafer ---"; printf '%s\n' "$crash"; }
  fi
}

if [ -n "${BENCH_ONLY:-}" ]; then
  echo "→ pokrecem samo \"$BENCH_ONLY\""
  run_once --es only "$BENCH_ONLY"
else
  echo "→ trazim listu konfiguracija"
  CFGS=$(run_once --ez listConfigs true | sed -n 's/^CONFIG: //p')
  [ -n "$CFGS" ] || { echo "Nisam dobio listu konfiguracija."; exit 1; }
  # BENCH_REVERSE=1: obrnut redosled. Telefon se greje kroz seriju, pa kasnije
  # konfiguracije ispadaju sporije; dva prolaza u suprotnim smerovima to ponistavaju.
  # PRVA konfiguracija ostaje prva: ona upisuje SNR referencu (u `qnn` skupu to
  # je CPU) — obrnuta bi referencu dala EP-u koji se upravo proverava.
  # awk umesto `tail -r`, koji postoji samo na BSD/macOS-u.
  if [ -n "${BENCH_REVERSE:-}" ]; then
    CFGS=$(printf '%s\n' "$CFGS" | awk 'NR==1 {print; next} {a[++n]=$0} END {for (i=n; i>0; i--) print a[i]}')
  fi
  echo "   $(printf '%s' "$CFGS" | tr '\n' ' ')"
  for c in $CFGS; do
    echo ""
    echo "=== konfiguracija: $c (svoj proces) ==="
    run_once --es only "$c"
  done
fi
