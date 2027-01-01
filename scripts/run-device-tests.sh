#!/usr/bin/env bash
# The device tests CI runs on an emulator. A class named here must run, and ci.yml checks that it did.
set -euo pipefail

classes="
  org.kysecurity.calendar.GoCoreExpanderTest
  org.kysecurity.calendar.keyring.SignInBrowserTest
  org.kysecurity.calendar.remind.ReminderDeviceTest
  org.kysecurity.calendar.storage.AccountStoresTest
  org.kysecurity.calendar.storage.CalendarDatabaseUpgradeTest
  org.kysecurity.calendar.storage.KeystoreSigningKeysTest
  org.kysecurity.calendar.storage.RoomLocalStoreTest
  org.kysecurity.calendar.ui.EventEditorScreenTest
  org.kysecurity.calendar.ui.HostedCalendarTest
  org.kysecurity.calendar.ui.HostedEditingTest
  org.kysecurity.calendar.ui.TaskEditorScreenTest
"

# shellcheck source=scripts/adb-limit.sh
. "$(dirname "${BASH_SOURCE[0]}")/adb-limit.sh"
trap stop_frozen_emulator EXIT

# Never on somebody's phone: the tests delete the app's accounts and change settings.
is_qemu=$(adb shell getprop ro.kernel.qemu </dev/null 2>/dev/null | tr -d '\r')
is_boot_qemu=$(adb shell getprop ro.boot.qemu </dev/null 2>/dev/null | tr -d '\r')
if [[ "$is_qemu" != "1" && "$is_boot_qemu" != "1" ]]; then
  echo "Refusing to run: the target adb device is not an Android emulator." >&2
  exit 1
fi

# Built first, so that the screen can't time out during a long build.
./gradlew --no-daemon "$@" assembleKrotriGithubDebug assembleKrotriGithubDebugAndroidTest

ready="$(dirname "${BASH_SOURCE[0]}")/emulator-ready.sh"
sh "$ready" settle
adb shell settings put global hide_error_dialogs 1 </dev/null
adb shell svc power stayon true </dev/null
adb shell settings put system screen_off_timeout 1800000 </dev/null
adb shell input keyevent KEYCODE_WAKEUP </dev/null
adb shell wm dismiss-keyguard </dev/null || true
sh "$ready" windows

with_limit "${DEVICE_TEST_LIMIT:-600}" ./gradlew --no-daemon "$@" connectedKrotriGithubDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class="$(echo $classes | tr ' ' ',')"
