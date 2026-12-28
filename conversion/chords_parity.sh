#!/bin/bash
# chords_parity.sh <folder sa stemovima> [prefiks]
# Da li Android ChordDetector.kt daje iste akorde kao iOS ChordDetector.swift.
#   1. Aplikacijski ChordDetector.swift + TempoDetector.swift prevedu se u CLI
#      (uz mali stub za StemKind/StemCache) i upišu akorde u JSON.
#   2. Kotlin: JVM test ChordDetectorParityTest pročita iste WAV-ove na isti
#      način (mono na pola frekvencije, kao readMono) i uporedi sa tim JSON-om.
# Folder: <prefiks>{drums,bass,other,vocals,guitar,piano}.wav, npr.
#   ./chords_parity.sh listen_test/onnx pytorch_
# Proverava ALGORITAM; dekoderi platformi se ovde ne porede (oba čitaju WAV).
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)
DIR=$(cd "$1" && pwd); PREFIX=${2:-}
TMP=$(mktemp -d)
cat > "$TMP/stub.swift" <<'SWIFT'
import Foundation
nonisolated enum StemKind: String, CaseIterable { case vocals, drums, bass, guitar, piano, other }
nonisolated enum StemCache { static func existingDirectory(for key: String) -> URL? { nil } }
SWIFT
cat > "$TMP/main.swift" <<'SWIFT'
import Foundation
let dir = CommandLine.arguments[1], prefix = CommandLine.arguments[2]
var stems: [StemKind: URL] = [:]
for k in StemKind.allCases { stems[k] = URL(fileURLWithPath: "\(dir)/\(prefix)\(k.rawValue).wav") }
guard let track = ChordDetector.detect(stems: stems) else { print("nil"); exit(1) }
let enc = JSONEncoder(); enc.outputFormatting = [.sortedKeys]
print(String(data: try! enc.encode(track), encoding: .utf8)!)
SWIFT
swiftc -O -o "$TMP/chords_app" "$TMP/stub.swift" \
  "$ROOT/Mazut/Audio/ChordDetector.swift" "$ROOT/Mazut/Audio/TempoDetector.swift" "$TMP/main.swift" 2>&1 \
  | grep -v "warning" || true
"$TMP/chords_app" "$DIR" "$PREFIX" > "$TMP/ios.json"
echo "iOS: $(wc -c < "$TMP/ios.json") B akorda u $TMP/ios.json"
cd "$ROOT/android"
./gradlew -q :app:testDevDebugUnitTest --tests com.tarmi.mazut.ChordDetectorParityTest --rerun-tasks \
  -PchordsStems="$DIR" -PchordsPrefix="$PREFIX" -PchordsExpected="$TMP/ios.json"
