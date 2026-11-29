#!/usr/bin/env bash
# Builds the app-local WireGuard engine (wireguard-go + gVisor netstack) as a
# shared library for the macOS desktop app: WireGuard/build/macos/libytmuwg.dylib
# Same Go sources and C ABI as build-ios.sh; the desktop app loads it with JNA.
# ARCH=arm64 (default) or amd64.
set -euo pipefail
cd "$(dirname "$0")"

ARCH="${ARCH:-arm64}"
OUT="${OUT:-build/macos}"
mkdir -p "$OUT"
MACOSX_DEPLOYMENT_TARGET="${MACOSX_DEPLOYMENT_TARGET:-13.0}" \
GOOS=darwin GOARCH="$ARCH" CGO_ENABLED=1 \
  go build -trimpath -buildvcs=false -ldflags="-s -w -buildid=" -buildmode=c-shared \
  -o "$OUT/libytmuwg.dylib" .

for sym in YTMUWGInspect YTMUWGStart YTMUWGStatus YTMUWGLookup YTMUWGFree YTMUWGStop; do
  grep -q "${sym}" "$OUT/libytmuwg.h" || { echo "missing export ${sym}" >&2; exit 1; }
done
shasum -a 256 "$OUT/libytmuwg.dylib"
