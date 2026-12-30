#!/usr/bin/env python3
"""Signed release-only user-entry recall comparison in disposable CI emulator."""
import os
import re
import subprocess as sp
import time
import sqlite3
import xml.etree.ElementTree as ET
from pathlib import Path
PKG="com.tbzmike.smartslauncher"
COMP=PKG+"/fr.neamar.kiss.MainActivity"
OUT=Path("signed-recall-evidence")
OUT.mkdir(exist_ok=True)
def adb(*args, ok=True):
    p=sp.run(["adb",*map(str,args)],capture_output=True,timeout=45,check=False)
    if ok and p.returncode: raise RuntimeError((args,p.stdout.decode(errors="replace"),p.stderr.decode(errors="replace")))
    return p.stdout
def shell(*args,ok=True): return adb("shell",*args,ok=ok).decode(errors="replace")
def tree(label):
    for attempt in range(3):
        try:
            shell("uiautomator","dump","--compressed","/sdcard/recall245.xml")
            raw=adb("shell","cat","/sdcard/recall245.xml")
            root=ET.fromstring(raw)
            (OUT/f"{label}.xml").write_bytes(raw)
            return root
        except (RuntimeError, ET.ParseError): time.sleep(.3)
    raise AssertionError("UI dump unavailable: "+label)
def find_id(root,id):
    return next((n for n in root.iter("node") if n.get("resource-id","").endswith("/"+id)),None)
def visible_camera(root):
    return any(n.get("text")=="Camera" and n.get("resource-id","")==PKG+":id/item_app_name" and
               n.get("class")!="android.widget.EditText" for n in root.iter("node"))
def wait_field(label):
    end=time.monotonic()+45
    while time.monotonic()<end:
        root=tree(label)
        field=find_id(root,"searchEditText")
        if field is not None: return field
        # Handle only Android first-use permission sheet if system presents it.
        for n in root.iter("node"):
            if n.get("resource-id","").startswith("com.android.permissioncontroller:id/permission_allow") and n.get("clickable")=="true":
                tap_node(n);break
        time.sleep(1)
    raise AssertionError("Launcher search field not available: "+label)
def tap_node(node):
    x1,y1,x2,y2=map(int,re.findall(r"\d+",node.get("bounds")))
    shell("input","tap",(x1+x2)//2,(y1+y2)//2)
def open_home(label):
    shell("am force-stop",PKG)
    shell("cmd package set-home-activity --user 0",COMP)
    shell("am force-stop","com.google.android.apps.nexuslauncher",ok=False)
    status=shell("am start -W -n",COMP)
    assert "Status: ok" in status,status
    wait_field(label)
    # Existing provider/recall warm-up is asynchronous. A bounded pause is the same on both builds.
    time.sleep(10)
def type_query(label,query):
    field=wait_field(label+"-input")
    tap_node(field)
    shell("input","keyevent","KEYCODE_MOVE_END")
    old=field.get("text","")
    # This is an actual EditText, not a simulated search call. Clear any previous input via Android keyevents.
    if old and old not in ("Search","Search your phone","Search apps, contacts, …"):
        for _ in old:shell("input","keyevent","KEYCODE_DEL")
    started=time.monotonic()
    # Android's input command can deliver characters before the IME cursor settles.
    # Inject one physical key at a time, always moving to the end before the key.
    for ch in query:
        shell("input","keyevent","KEYCODE_MOVE_END")
        shell("input","text",ch)
        time.sleep(.06)
    return started
def set_limit(label,limit):
    # Disposable rooted emulator fixture ONLY: same preference populated as the app UI's History limit.
    shell("am force-stop",PKG)
    remote="/data/user/0/"+PKG+"/shared_prefs/"+PKG+"_preferences.xml"
    raw=adb("shell","cat",remote)
    root=ET.fromstring(raw)
    for n in list(root):
        if n.get("name")=="number-of-history-results": root.remove(n)
    node=ET.SubElement(root,"string",{"name":"number-of-history-results"});node.text=str(limit)
    path=OUT/f"{label}-fixture.xml"
    path.write_bytes(ET.tostring(root,encoding="utf-8",xml_declaration=True))
    adb("push",path,"/data/local/tmp/recall245prefs.xml")
    shell("cat /data/local/tmp/recall245prefs.xml > "+remote)
    assert ET.fromstring(adb("shell","cat",remote)).find("./string[@name='number-of-history-results']").text==str(limit)
    # No need to expose all app preferences as evidence. Only the new configured limit is reported.
    path.unlink()
def delayed_preview(label,query,expected):
    started=type_query(label,query)
    root=tree(label+"-immediate")
    duration=time.monotonic()-started
    assert find_id(root,"searchDatabaseNow") is not None, f"{label}: immediate capture did not observe pending real deep-search button ({duration:.2f}s)"
    field=find_id(root,"searchEditText")
    assert field is not None and field.get("text")==query,(label,"Incorrect input")
    assert visible_camera(root)==expected,(label,"Wrong immediate Camera visibility",expected)
    print(f"PASS {label}: delayed deep-search button still visible; Camera visible={expected}, capture {duration:.2f}s",flush=True)
def wait_deep(label,expected_query,require_camera=False):
    end=time.monotonic()+30
    while time.monotonic()<end:
        root=tree(label)
        if find_id(root,"searchDatabaseNow") is None and find_id(root,"searchEditText") is not None and find_id(root,"searchEditText").get("text")==expected_query and (not require_camera or visible_camera(root)):
            return root
        time.sleep(.5)
    raise AssertionError("Real deep search didn't finish: "+label)
def persisted_camera(label):
    shell("am force-stop",PKG)
    remote="/data/user/0/"+PKG+"/databases/kiss.s3db"
    path=OUT/f"{label}-fixture-db"
    adb("pull",remote,path)
    for suffix in ("-wal","-shm"):
        adb("pull",remote+suffix,str(path)+suffix,ok=False)
    try:
        with sqlite3.connect(path) as conn:
            rows=conn.execute("SELECT count(*) FROM search_recall WHERE query='ca' AND record LIKE 'app://com.android.camera2/%'").fetchone()[0]
            assert rows>0,"The completed actual prefix query did not persist Camera"
            print("PASS "+label+": actual persisted Camera association from typed ca",flush=True)
    finally:
        for suffix in ("","-wal","-shm"):
            Path(str(path)+suffix).unlink(missing_ok=True)

def test(label,path):
    adb("uninstall",PKG,ok=False)
    assert b"Success" in adb("install","-r","-g",path)
    open_home(label+"-initial")
    set_limit(label+"-large",10003)
    open_home(label+"-large-home")
    type_query(label+"-prefix","ca")
    wait_deep(label+"-prefix-deep","ca")
    time.sleep(4)
    persisted_camera(label)
    # Persisted history rehydration: stop the actual installed release, then reopen its Home.
    open_home(label+"-rehydrate-home")
    delayed_preview(label+"-large","Camera",True)
    wait_deep(label+"-full-deep","Camera")
    set_limit(label+"-zero",0)
    open_home(label+"-zero-home")
    delayed_preview(label+"-zero","Camera",False)
    root=wait_deep(label+"-zero-deep","Camera",require_camera=True)
    assert visible_camera(root),"Zero history applies only to immediate results; deep search must still find Camera"
    print("PASS "+label+": exact signed user-entry recall, full limit respected, deep result retained",flush=True)

try:
    adb("root")
    adb("wait-for-device")
    shell("svc power stayon true")
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard",ok=False)
    errors=[]
    for label,path in (("v244",os.environ["BASELINE_APK"]),("v246",os.environ["CANDIDATE_APK"])):
        try: test(label,path)
        except Exception as ex:
            import traceback
            traceback.print_exc()
            errors.append((label,str(ex)))
    assert not errors,errors
finally:
    (OUT/"logcat.txt").write_bytes(adb("logcat","-d","-t","1200",ok=False))
