#!/usr/bin/env bash
set -euo pipefail
mkdir -p verification-results
adb install -r -g runtime-input/instrumented-debug.apk
adb install -r runtime-input/instrumentation.apk
bash scripts/prepare_runtime_home.sh auto-update246
trap 'adb logcat -d -t 1500 > verification-results/auto-update-logcat.txt || true' EXIT
adb shell am instrument -w -r -e class fr.neamar.kiss.update.AutomaticUpdateDownloadTest com.tbzmike.smartslauncher.debug.test/androidx.test.runner.AndroidJUnitRunner | tee verification-results/246-auto.log
grep -qE 'OK \([0-9]+ tests?\)' verification-results/246-auto.log
grep -F 'INSTRUMENTATION_CODE: -1' verification-results/246-auto.log
