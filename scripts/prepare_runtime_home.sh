#!/usr/bin/env bash
# CI emulator only: establish a real, unlocked, focused Home before instrumentation.
# No application assertions are retried or suppressed here.
set -euo pipefail
stage="${1:?verification stage required}"
mkdir -p verification-results
pkg=com.tbzmike.smartslauncher.debug
component="$pkg/fr.neamar.kiss.MainActivity"
diagnostics() {
  adb shell dumpsys window > "verification-results/$stage-readiness-window.txt" 2>&1 || true
  adb shell dumpsys activity settings > "verification-results/$stage-readiness-activity.txt" 2>&1 || true
  adb logcat -d -t 1200 > "verification-results/$stage-readiness-logcat.txt" 2>&1 || true
}
trap 'diagnostics' ERR
adb wait-for-device
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell cmd package set-home-activity --user 0 "$component"
adb shell am force-stop com.google.android.apps.nexuslauncher
adb shell am start -W -n "$component"
# sys.boot_completed alone precedes display/keyguard/Home settlement on some images.
# Require stable focus, not an arbitrary sleep or a dialog assertion bypass.
stable=0
for attempt in $(seq 1 90); do
  boot="$(adb shell getprop sys.boot_completed | tr -d '\r')"
  anim="$(adb shell getprop init.svc.bootanim | tr -d '\r')"
  focus="$(adb shell dumpsys window displays | grep -E 'mCurrentFocus[[:space:]]*=' | grep -F "$component" | head -n 1 || true)"
  if [ -z "$focus" ]; then
    focus="$(adb shell dumpsys window | grep -E 'mCurrentFocus[[:space:]]*=' | grep -F "$component" | head -n 1 || true)"
  fi
  if [[ "$boot" == 1 && ( "$anim" == stopped || -z "$anim" ) && "$focus" == *"$pkg/fr.neamar.kiss.MainActivity"* ]]; then
    stable=$((stable+1))
    if [ "$stable" -ge 3 ]; then
      echo "PASS: $stage unlocked, boot complete and launcher focused"
      exit 0
    fi
  else
    stable=0
  fi
  sleep 1
done
echo "Emulator Home did not become ready: $stage; focus=$focus" >&2
diagnostics
exit 1
