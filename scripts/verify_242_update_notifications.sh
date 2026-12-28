#!/usr/bin/env bash
set -euo pipefail
mkdir -p verification-results
adb install -r -g "$SMART_S_RUNTIME_INPUT/instrumented-debug.apk"
adb install -r "$SMART_S_RUNTIME_INPUT/instrumentation.apk"
adb shell am instrument -w -r -e class fr.neamar.kiss.update.PeriodicUpdateCheckTest \
    com.tbzmike.smartslauncher.debug.test/androidx.test.runner.AndroidJUnitRunner | tee verification-results/242-periodic-notifications.log
grep -qE 'OK \([0-9]+ tests?\)' verification-results/242-periodic-notifications.log
grep -F 'INSTRUMENTATION_CODE: -1' verification-results/242-periodic-notifications.log
echo 'PASS: daily persisted job, newer-only native notification, dedupe, toggle, no downloads'
