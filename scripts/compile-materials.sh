#!/usr/bin/env bash
# Compiles the .mat sources in spatial-render-filament/materials/ into
# .filamat packages (all backends, mobile) using the version-pinned matc.
# Compiled output is CHECKED IN once, as the Android AAR asset directory
# (spatial-render-filament/src/androidMain/assets/materials/), so ordinary
# builds never need the Filament host tools; re-run this after editing a
# .mat or bumping the Filament version. (iOS will load the same files from
# the FilamentBridge bundle when R2 lands.)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MATC="$ROOT/native/filament-bridge/third_party/tools/matc"
SRC="$ROOT/spatial-render-filament/materials"
OUT="$ROOT/spatial-render-filament/src/androidMain/assets/materials"

"$ROOT/scripts/fetch-filament-tools.sh"

mkdir -p "$OUT"
shopt -s nullglob
for mat in "$SRC"/*.mat; do
    name="$(basename "$mat" .mat)"
    echo "matc: $name.mat → assets/materials/$name.filamat"
    "$MATC" --api all --platform mobile -o "$OUT/$name.filamat" "$mat"
done
echo "Done."
