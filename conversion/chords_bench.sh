#!/bin/bash
# chords_bench.sh <folder pesama> [opcije za chords_dev]
# Prosečna majmin tačnost na anotiranim pesmama. Raspored foldera, po pesmi:
#   <folder>/<pesma>/sep/htdemucs_6s/{bass,drums,guitar,other,piano,vocals}.wav
#   <folder>/<pesma>/ref.lab     Harte anotacija (Isophonics)
#   <folder>/<pesma>/offset      pomak snimka prema anotaciji, u sekundama — određen
#                                JEDNOM, podrazumevanim parametrima (vrh krive), pa fiksiran
# Stemovi: demucs -n htdemucs_6s --overlap 0.25 (isti model i overlap kao aplikacija).
# Pre pokretanja: swiftc -O chords_dev.swift -o /tmp/chords_dev
set -e
DIR=$1; shift
BIN=${CHORDS_DEV:-/tmp/chords_dev}
sum=0; n=0; row=""
for s in "$DIR"/*/; do
  s=${s%/}; name=$(basename "$s")
  [ -f "$s/ref.lab" ] || continue
  v=$("$BIN" "$s/sep/htdemucs_6s" --lab "$s/ref.lab" --offset "$(cat "$s/offset" 2>/dev/null || echo 0)" "$@" \
      | grep OCENA | awk '{print $4}')
  row="$row $(printf '%s %s' "$name" "$v")"; sum=$(echo "$sum + $v" | bc); n=$((n+1))
done
printf "%-30s prosek %5.1f (%d pesama) |%s\n" "${*:-podrazumevano}" "$(echo "scale=2; $sum / $n" | bc)" "$n" "$row"
