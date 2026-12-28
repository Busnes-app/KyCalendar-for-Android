#!/usr/bin/env bash
# Takes the phone pictures for the store listing into build/screenshots/, in light and dark.
# Runs in CI on an emulator (.github/workflows/screenshots.yml). Uses Try demo, so it needs no server.
set -euo pipefail

app=org.kysecurity.calendar
out=build/screenshots
here="$(dirname "${BASH_SOURCE[0]}")"

# shellcheck source=scripts/adb-limit.sh
. "$here/adb-limit.sh"
trap stop_frozen_emulator EXIT

# Never on somebody's phone: this clears the app and changes settings.
is_qemu=$(adb shell getprop ro.kernel.qemu </dev/null 2>/dev/null | tr -d '\r')
is_boot_qemu=$(adb shell getprop ro.boot.qemu </dev/null 2>/dev/null | tr -d '\r')
if [[ "$is_qemu" != "1" && "$is_boot_qemu" != "1" ]]; then
  echo "Refusing to run: the target adb device is not an Android emulator." >&2
  exit 1
fi

rm -rf "$out"
mkdir -p "$out"
./gradlew --no-daemon assembleKrotriPlayDebug

look() {
  adb shell uiautomator dump /sdcard/ui.xml </dev/null >/dev/null
  adb exec-out cat /sdcard/ui.xml </dev/null
}

# Waits until a text is on the screen, then prints the middle of it.
find_text() {
  local at
  for _ in $(seq 30); do
    at=$(look | python3 -I -c '
import re, sys, xml.etree.ElementTree as ET
try:
    nodes = list(ET.fromstring(sys.stdin.read()).iter("node"))
except ET.ParseError:
    sys.exit()
names = [(n, (n.get("text", ""), n.get("content-desc", ""))) for n in nodes]
hit = next((n for n, t in names if sys.argv[1] in t), None)
if hit is None:
    hit = next((n for n, t in names if any(sys.argv[1] in x for x in t)), None)
if hit is not None:
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", hit.get("bounds")))
    print((x1 + x2) // 2, (y1 + y2) // 2)
' "$1") || true
    [ -z "$at" ] || { echo "$at"; return; }
    sleep 1
  done
  echo "\"$1\" never came up ($mode)" >&2
  adb exec-out screencap -p </dev/null > "$out/failed-$mode.png" || true
  return 1
}

tap() {
  local at
  at=$(find_text "$1")
  # shellcheck disable=SC2086 # two numbers
  adb shell input tap $at </dev/null
}

# Two equal pictures in a row: the screen has settled.
shot() {
  local file="$out/phone-$mode-$1.png"
  find_text "$2" >/dev/null
  for _ in $(seq 30); do
    adb exec-out screencap -p </dev/null > "$file.new"
    if [ -s "$file" ] && cmp -s "$file.new" "$file"; then rm "$file.new"; return; fi
    mv "$file.new" "$file"
    sleep 1
  done
  echo "screen $1 never settled ($mode)" >&2
  return 1
}

sh "$here/emulator-ready.sh" settle
adb shell settings put global hide_error_dialogs 1 </dev/null
adb shell svc power stayon true </dev/null
adb shell input keyevent KEYCODE_WAKEUP </dev/null
adb shell wm dismiss-keyguard </dev/null || true
# Play takes phone pictures of 1080x1920, but none that is more than twice as tall as wide.
adb shell wm size 1080x1920 </dev/null
adb shell wm density 420 </dev/null

# A Monday, so that the demo's events, which are placed around today, fill the week.
adb root </dev/null >/dev/null
adb wait-for-device </dev/null
adb shell settings put global auto_time 0 </dev/null
adb shell settings put global auto_time_zone 0 </dev/null
adb shell date 011111002027.00 </dev/null >/dev/null
[ "$(adb shell date +%F </dev/null | tr -d '\r')" = 2027-01-11 ] || { echo "the emulator's date did not change" >&2; exit 1; }

adb shell settings put global sysui_demo_allowed 1 </dev/null
for cmd in "enter" "clock -e hhmm 1100" "notifications -e visible false" \
  "battery -e level 100 -e plugged false" "network -e wifi show -e level 4 -e mobile hide"; do
  # shellcheck disable=SC2086
  adb shell am broadcast -a com.android.systemui.demo -e command $cmd </dev/null >/dev/null
done
adb install -r app/build/outputs/apk/krotriPlay/debug/*.apk </dev/null >/dev/null

for mode in light dark; do
  if [ "$mode" = dark ]; then night=yes; else night=no; fi
  adb shell cmd uimode night "$night" </dev/null
  sh "$here/emulator-ready.sh" windows
  adb shell pm clear "$app" </dev/null >/dev/null
  adb shell am start -W -n "$app/.MainActivity" </dev/null >/dev/null
  shot 01-signin "Try demo"
  tap "Try demo"
  tap "Month"
  shot 02-month "January"
  tap "Week"
  shot 03-week "Team sync"
  tap "Day"
  shot 04-day "Lunch with Sam"
  tap "Agenda"
  shot 05-agenda "Design review"
  tap "Design review"
  shot 06-event "Design review"
done
ls -1 "$out"
