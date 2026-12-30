#!/usr/bin/env bash
set -euo pipefail
mkdir -p verification-results
# Actual debug instrumentation with production Java sources and real Android fixture APKs.
adb install -r -g "$SMART_S_RUNTIME_INPUT/instrumented-debug.apk"
adb install -r "$SMART_S_RUNTIME_INPUT/instrumentation.apk"
for fixture in target icebox sidebar; do adb install -r "$SMART_S_RUNTIME_INPUT/$fixture.apk"; done
adb root
adb wait-for-device
adb shell settings put global enable_freeform_support 1
adb shell settings put global force_resizable_activities 1
adb shell settings put global enable_non_resizable_multi_window 1
adb reboot
adb wait-for-device
for i in $(seq 1 180); do
  [[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]] && break
  sleep 1
done
test "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1
adb root
adb wait-for-device
adb shell appops set com.tbzmike.smartslauncher.debug SYSTEM_ALERT_WINDOW allow
bash scripts/prepare_runtime_home.sh 245-sidebar
trap 'adb logcat -d -t 4000 > verification-results/245-sidebar-logcat.txt || true; adb shell dumpsys window -a windows > verification-results/245-sidebar-windows.txt || true' EXIT
adb shell am instrument -w -r -e class 'fr.neamar.kiss.freeform.FreeformRealGesture207Test#sidebarOpensExistingAppFromAnotherAppWithoutDuplicatingTask' \
  com.tbzmike.smartslauncher.debug.test/androidx.test.runner.AndroidJUnitRunner | tee verification-results/245-sidebar.log
grep -qE 'OK \([0-9]+ tests?\)' verification-results/245-sidebar.log
grep -F 'INSTRUMENTATION_CODE: -1' verification-results/245-sidebar.log
