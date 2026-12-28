#!/usr/bin/env bash
set -euo pipefail
bash scripts/verify_242_update_notifications.sh
bash scripts/prepare_runtime_home.sh update-panel-regression
adb shell am force-stop com.tbzmike.smartslauncher.debug
adb shell am instrument -w -r -e class fr.neamar.kiss.androidTest.MoreAppsByTebzaIntegrationTest \
  com.tbzmike.smartslauncher.debug.test/androidx.test.runner.AndroidJUnitRunner | tee verification-results/244-recommendations.log
grep -qE 'OK \([0-9]+ tests?\)' verification-results/244-recommendations.log
grep -F 'INSTRUMENTATION_CODE: -1' verification-results/244-recommendations.log
