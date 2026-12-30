#!/usr/bin/env bash
set -euo pipefail
# Reuse the previously verified notification/recommendation regression.
bash scripts/verify_244_notification_and_settings.sh
run_test() {
  local class="$1" log="$2"
  adb shell am force-stop com.tbzmike.smartslauncher.debug
  bash scripts/prepare_runtime_home.sh "$log"
  adb shell am instrument -w -r -e class "$class" \
    com.tbzmike.smartslauncher.debug.test/androidx.test.runner.AndroidJUnitRunner | tee "verification-results/$log.log"
  grep -qE 'OK \([0-9]+ tests?\)' "verification-results/$log.log"
  grep -F 'INSTRUMENTATION_CODE: -1' "verification-results/$log.log"
}
run_test fr.neamar.kiss.androidTest.HistoryFirstSearch181RegressionTest 245-history-first
run_test fr.neamar.kiss.androidTest.TwoStageSearch240RegressionTest 245-stable-generation-and-ranking
run_test fr.neamar.kiss.androidTest.InstantHistory185RegressionTest 245-instant-history
run_test fr.neamar.kiss.androidTest.HomeDiscoverSwipeRegressionTest 245-home-gestures

run_test fr.neamar.kiss.db.SearchRecallDatabase195RegressionTest 245-persistent-recall-db

run_test fr.neamar.kiss.update.AutomaticUpdateDownloadTest 246-automatic-update
