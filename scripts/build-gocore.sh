#!/usr/bin/env bash
# Builds the Calendar Go core AAR from the pinned KyCalendar source (design §3.1). Never
# downloads a prebuilt AAR: gomobile and gobind come from the source's own go.mod, the Go
# toolchain is the one installed (GOTOOLCHAIN=local), and the NDK is pinned by the caller.
# usage: build-gocore.sh <kycalendar-source> <ndk-dir> <out.aar>
set -euo pipefail
src=$1 ndk=$2 out=$3
[ -x "$ndk/ndk-build" ] || { echo "build-gocore: no NDK at $ndk (install it, or set ANDROID_NDK_HOME)" >&2; exit 1; }
export GOTOOLCHAIN=local GOFLAGS=-mod=readonly
work=$(dirname "$out")
mkdir -p "$work/bin"
bin=$(cd "$work/bin" && pwd)
cd "$src"
GOBIN="$bin" go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
ANDROID_NDK_HOME="$ndk" PATH="$bin:$PATH" gomobile bind -target=android/arm64,android/amd64 -androidapi 31 \
  -javapkg org.kysecurity.calendar.gocore -trimpath -ldflags="-s -w -buildid=" -o "$work/tmp-calendarcore.aar" ./mobile
# The commit stamp goes next to the AAR: checkGoCorePin compares it with the pinned gitlink.
git rev-parse HEAD > "$out.commit.tmp"
mv "$work/tmp-calendarcore.aar" "$out"
rm -f "$work/tmp-calendarcore-sources.jar"
mv "$out.commit.tmp" "$out.commit"
