#!/usr/bin/env bash
# Can this version still read what earlier versions saved? Run before every upload.
#
#   tools/update_check/run.sh                     # every fixtures/<version>-<build>
#   tools/update_check/run.sh ~/Documents/Backup  # also a copy of a real app container
#
# Works on copies in a temporary home folder; the folders given are only read.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; APP="$HERE/../../Mazut"
TMP="$(mktemp -d)/update-check"; mkdir -p "$TMP"; trap 'rm -rf "$(dirname "$TMP")"' EXIT
swiftc -O -swift-version 5 -default-isolation MainActor -suppress-warnings -o "$TMP/check" "$HERE/main.swift" \
  "$APP"/Audio/{UserFile,StemCache,Stem,Playlist,PracticeSettings,SongNote,ChordDetector,TempoDetector}.swift \
  "$APP"/Learning/{LearningLibrary,LearningCloudSync}.swift
failed=0
check() {  # label, folder holding MazutStems/ and MazutLearning/, flags
  local home="$TMP/home"; rm -rf "$home"; mkdir -p "$home/Library/Application Support"
  for d in MazutStems MazutLearning; do
    if [ -d "$2/$d" ]; then cp -Rc "$2/$d" "$home/Library/Application Support/"; fi
  done
  echo "$1"; CFFIXED_USER_HOME="$home" "$TMP/check" ${3:-} || failed=1
}
for f in "$HERE"/fixtures/*/; do check "$(basename "$f")" "$f" --safeguards; done
for b in "$@"; do check "$b" "$b/Library/Application Support"; done
exit $failed
