#!/usr/bin/env bash
set -euo pipefail
mkdir -p verification-results
BASELINE=verification-results/SmartSLauncher-241.apk
curl -fLsS --retry 3 --max-time 120 https://github.com/tbzmike/smart-s-launcher/releases/download/v3.30.241/SmartSLauncher.apk -o "$BASELINE"
echo "19f60b81b3b520c2609b070c3dc2b66ecfe532cc9ef86ca38614ca1bd2fd7179  $BASELINE" | sha256sum -c -
if [ "${1:-}" = "36" ]; then
  BASELINE=prior-candidate/SmartSLauncher.apk
  echo "b65f22980d38d1b1df962ea11fbc3a24ea27ed66e5961bdf1b09a5f68b3a2bc9  $BASELINE" | sha256sum -c -
fi
PKG=com.tbzmike.smartslauncher
COMP="$PKG/fr.neamar.kiss.SettingsActivity"
trap 'adb logcat -d -t 2500 > verification-results/241-logcat.txt || true; adb shell dumpsys activity activities > verification-results/241-activity.txt || true; adb exec-out screencap -p > verification-results/241-end.png || true' EXIT
adb root
adb wait-for-device
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard || true
adb install -r -g "$BASELINE" | tee verification-results/241-install.log
adb shell am start -W -n "$COMP" | tee verification-results/244-settings.log
grep -F 'Status: ok' verification-results/244-settings.log
adb install -r -g candidate/SmartSLauncher.apk | tee verification-results/241-upgrade.log
grep -F 'Success' verification-results/241-upgrade.log
adb shell dumpsys package "$PKG" | grep -F 'versionCode=673'
adb shell dumpsys package "$PKG" | grep -F 'versionName=3.30.244'
adb shell am force-stop "$PKG"
adb shell am start -W -n "$COMP" | tee verification-results/244-settings.log
grep -F 'Status: ok' verification-results/244-settings.log
python3 - <<'PY'
import re, subprocess, time, xml.etree.ElementTree as ET
from pathlib import Path

def adb(*args):
    return subprocess.check_output(["adb",*args],timeout=45).decode(errors="replace")
def dump():
    for attempt in range(3):
        try:
            adb("shell","uiautomator","dump","/sdcard/window241.xml")
            text=adb("shell","cat","/sdcard/window241.xml")
            return ET.fromstring(text)
        except (subprocess.CalledProcessError,ET.ParseError):
            time.sleep(1)
    raise AssertionError("Could not inspect Settings")
def node(root,title):
    return next((n for n in root.iter("node") if n.get("text")==title),None)
size=re.findall(r"(\d+)x(\d+)",adb("shell","wm","size"))[-1]
w,h=map(int,size)
for attempt in range(10):
    root=dump()
    page=node(root,"More apps by Tebza")
    if page is not None:
        x1,y1,x2,y2=map(int,re.findall(r"\d+",page.get("bounds")))
        adb("shell","input","tap",str((x1+x2)//2),str((y1+y2)//2))
        break
    adb("shell","input","swipe",str(w//2),str(int(h*.83)),str(w//2),str(int(h*.28)),"350")
else:
    raise AssertionError("More apps by Tebza missing from real Settings")
for attempt in range(6):
    root=dump()
    if all(node(root,title) is not None for title in ("EdgeSwitch","Tebza IR","Tebza Toolbox")):
        assert node(root,"LinkDrop") is None
        assert node(root,"Smart S Launcher") is None, "Self-promotion should not appear"
        Path("verification-results/241-more-apps.xml").write_text(ET.tostring(root,encoding="unicode"))
        break
    time.sleep(1)
else:
    raise AssertionError("Signed recommendation page did not display all three apps")
print("PASS: real signed v244 Settings page shows exactly the expected recommended app names after updating v241")
PY

JOB=$((0x53535550))
for attempt in $(seq 1 10); do
  adb shell dumpsys jobscheduler > verification-results/244-jobs-before-reboot.txt
  if grep -E "JOB #.*/$JOB:.*$PKG/fr.neamar.kiss.update.UpdateCheckJobService" verification-results/244-jobs-before-reboot.txt; then break; fi
  sleep 1
done
grep -E "JOB #.*/$JOB:.*$PKG/fr.neamar.kiss.update.UpdateCheckJobService" verification-results/244-jobs-before-reboot.txt
adb shell cmd jobscheduler get-job-state "$PKG" "$JOB" | tee verification-results/244-job-state.txt
! grep -F 'unknown' verification-results/244-job-state.txt
adb shell am start -W -f 0x14000000 -n "$COMP" --ez open_app_updates true | tee verification-results/244-update-settings.log
grep -F 'Status: ok' verification-results/244-update-settings.log
python3 - <<'UITEST'
import subprocess, time, xml.etree.ElementTree as ET
for attempt in range(8):
    subprocess.run(["adb","shell","uiautomator","dump","/sdcard/update243.xml"],check=True,timeout=45)
    xml=subprocess.check_output(["adb","shell","cat","/sdcard/update243.xml"],timeout=45)
    from pathlib import Path
    Path("verification-results/244-update-view.xml").write_bytes(xml)
    root=ET.fromstring(xml)
    if any(n.get("text") == "Check for Smart S Launcher update" for n in root.iter("node")):
        assert not any(n.get("text") == "Change Default Launcher" for n in root.iter("node")), "Not a focused update panel"
        print("PASS: update intent opens the focused App updates panel, check control immediately visible")
        break
    time.sleep(1)
else:
    raise AssertionError("App update navigation unavailable")
UITEST
adb reboot
adb wait-for-device
for i in $(seq 1 90); do
  [[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == "1" ]] && break
  sleep 2
done
test "$(adb shell getprop sys.boot_completed | tr -d '\r')" = "1"
adb root
adb wait-for-device
adb shell dumpsys jobscheduler > verification-results/244-jobs-after-reboot.txt
grep -E "JOB #.*/$JOB:.*$PKG/fr.neamar.kiss.update.UpdateCheckJobService" verification-results/244-jobs-after-reboot.txt
echo 'PASS: persisted daily update job survived reboot'
