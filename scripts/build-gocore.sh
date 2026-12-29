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
  -javapkg org.kysecurity.calendar.gocore -trimpath -ldflags="-s -w -buildid= -extldflags=-Wl,-z,max-page-size=16384" -o "$work/tmp-calendarcore.aar" ./mobile
# Phones with 16 KB memory pages (and Google Play) need 16 KB segments, so a smaller one stops here.
readelf=("$ndk"/toolchains/llvm/prebuilt/*/bin/llvm-readelf)
for abi in arm64-v8a x86_64; do
  unzip -p "$work/tmp-calendarcore.aar" "jni/$abi/libgojni.so" > "$work/tmp-libgojni.so"
  aligns=$("${readelf[0]}" -lW "$work/tmp-libgojni.so" | awk '$1 == "LOAD" { print $NF }' | sort -u)
  rm -f "$work/tmp-libgojni.so"
  [ "$aligns" = 0x4000 ] || { echo "build-gocore: $abi segments are aligned to ${aligns:-nothing}, not 0x4000" >&2; exit 1; }
done
# The commit stamp goes next to the AAR: checkGoCorePin compares it with the pinned gitlink.
git rev-parse HEAD > "$out.commit.tmp"
mv "$work/tmp-calendarcore.aar" "$out"
rm -f "$work/tmp-calendarcore-sources.jar"
mv "$out.commit.tmp" "$out.commit"
