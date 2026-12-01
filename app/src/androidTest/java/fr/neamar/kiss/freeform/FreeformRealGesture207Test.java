package fr.neamar.kiss.freeform;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.graphics.Insets;

import androidx.test.filters.SdkSuppress;
import androidx.preference.PreferenceManager;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import fr.neamar.kiss.MainActivity;

/**
 * Real service, root Binder, SurfaceFlinger, actual touch events and actual rendered pixels.
 * The emulator grants shell root to the debug instrumentation transport only; the production
 * source set does not contain the test override. No mocked task coordinates or gestures.
 */
@SdkSuppress(minSdkVersion = 35)
public final class FreeformRealGesture207Test {
    private static final String PKG = "com.tbzmike.shortcutfixture.target";
    private static final String COMPONENT = PKG + "/com.tbzmike.shortcutfixture.FixtureFreeformActivity";
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context app = instrumentation.getTargetContext();
    private final UiAutomation ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
    private int id;
    private long downTime;
    private Rect usable;
    private final float density = app.getResources().getDisplayMetrics().density;

    private Rect switchBubble(String name) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 18000;
        while (SystemClock.elapsedRealtime() < deadline) {
            for (WindowFrameLookup.Window w : WindowFrameLookup.parse(shell("dumpsys window -a windows"))) {
                if (w.name.equals(name) && w.valid()) return new Rect(w.frame[0],w.frame[1],w.frame[2],w.frame[3]);
            }
            SystemClock.sleep(120);
        }
        throw new AssertionError("Missing switcher overlay: " + name + " logs=" +
                shell("logcat -d -t 1500 -s SmartSidebar:V KISS:V AndroidRuntime:E"));
    }

    // A PID/task ID can survive Activity.onDestroy/onCreate. Require a fresh
    // sample from the exact live Activity object after each completed transfer.
    private String activityState(int taskId,int display,long after) throws Exception {
        java.util.regex.Pattern pattern=java.util.regex.Pattern.compile("state "+taskId+" (\\d+) ([a-f0-9-]+) (\\d+) (\\d+)");
        long deadline=SystemClock.elapsedRealtime()+10000;
        String logs="";
        do{
            logs=shell("logcat -d -s SmartTaskState:I");
            java.util.regex.Matcher match=pattern.matcher(logs);
            String state=null;
            while(match.find()){
                if(Long.parseLong(match.group(4))>=after&&Integer.parseInt(match.group(1))==display)
                    state=match.group(2)+":"+match.group(3);
            }
            if(state!=null)return state;
            SystemClock.sleep(100);
        }while(SystemClock.elapsedRealtime()<deadline);
        throw new AssertionError("No fresh Activity instance sample on display "+display+" for task "+taskId+": "+logs);
    }

    private void playingWhileBubbled(int taskId) throws Exception {
        String originalPid = shell("pidof " + PKG).trim().split("\\s+")[0];
        assertTrue("Live bubble must have an existing app process", originalPid.matches("[0-9]+"));
        long end=SystemClock.elapsedRealtime()+14000;
        int initial=-1,display=-1;
        boolean advanced=false;
        while(SystemClock.elapsedRealtime()<end) {
            String lines=shell("logcat -d -s SmartBubbleMedia:I");
            for(String line:lines.split("\n")) {
                java.util.regex.Matcher sample=java.util.regex.Pattern.compile("tick "+taskId+" (\\d+) (\\d+)").matcher(line);
                if(!sample.find())continue;
                int d=Integer.parseInt(sample.group(1)), pos=Integer.parseInt(sample.group(2));
                if(d==0)continue;
                if(initial<0 || display!=d) { initial=pos; display=d; }
                else if(pos>=initial+500) {
                    advanced=true;
                    assertEquals("Bubble playback must retain its original PID", originalPid,
                            shell("pidof " + PKG).trim().split("\\s+")[0]);
                    int adj = Integer.parseInt(shell("su 0 cat /proc/" + originalPid + "/oom_score_adj").trim());
                    assertTrue("Bubbled app must remain visible/important rather than cached: " + adj, adj <= 200);
                    // The real ActivityManager token must exist, not merely a naturally visible process.
                    String processes = shell("dumpsys activity processes " + PKG);
                    if (!processes.contains("Smart S live bubble") || !processes.contains("PID #" + originalPid + ":")) {
                        SystemClock.sleep(100);
                        continue;
                    }
                    return;
                }
            }
            SystemClock.sleep(160);
        }
        File dir=new File(app.getFilesDir(),"freeform207-evidence");assertTrue(dir.isDirectory()||dir.mkdirs());
        for(String service:new String[]{"activity activities","activity processes","window windows","display","media.audio_flinger","media.player"}){
            try(java.io.FileWriter out=new java.io.FileWriter(new File(dir,"playback-"+service.replace(' ','-')+".txt"))){
                out.write(shell("dumpsys "+service));
            }
        }
        try(java.io.FileWriter out=new java.io.FileWriter(new File(dir,"playback-logcat.txt"))){
            out.write(shell("logcat -d -s SmartBubbleMedia:V SmartBubblePriority:V SmartMini:V MediaPlayer:V MediaCodec:V"));
        }
        throw new AssertionError((advanced?"Playback advanced but the explicit priority lease was not verified: ":"Media playback did not advance: ")
                +taskId+" "+shell("logcat -d -s SmartBubblePriority:V"));
    }

    private Rect longPressMenu(Rect bubble) throws Exception {
        motion(MotionEvent.ACTION_DOWN,bubble.centerX(),bubble.centerY());
        SystemClock.sleep(FloatingHoldTimes.read(app).menuMillis()+260);
        motion(MotionEvent.ACTION_UP,bubble.centerX(),bubble.centerY());
        return switchBubble("Smart S bubble menu");
    }

    private void verifyExpandedMemberTap(String family) throws Exception {
        boolean windows = family.equals("windows");
        int expected = Integer.MAX_VALUE;
        for (NativeTaskClient.Task task : new NativeTaskClient(app).list(false))
            if (task.display > 0 && (task.pkg.equals(PKG) || task.pkg.equals("com.tbzmike.shortcutfixture.icebox")))
                expected = Math.min(expected, task.id);
        assertTrue("Two bubbled fixtures must include the first grid member", expected < Integer.MAX_VALUE);
        final int selected = expected;
        Rect folder = switchBubble("Smart S " + family + " folder");
        tap(folder.centerX(), folder.centerY());
        Rect panel = switchBubble("Smart S " + family + " folder contents");
        SystemClock.sleep(400);
        int x = panel.left + dp(38), y = panel.top + dp(38);
        longPressMenu(new Rect(x-1,y-1,x+1,y+1));
        tap(x,y);
        await("one tap on held " + family + " folder member restores its exact task", doc -> {
            JSONArray tasks = doc.getJSONArray("tasks");
            for (int i=0; i<tasks.length(); i++) {
                JSONObject task = tasks.getJSONObject(i);
                if (task.getInt("id")==selected && task.getInt("display")==0 && task.getBoolean("visible")
                        && task.getInt("mode")==(windows ? 5 : 1)) return true;
            }
            return false;
        });
        if (windows) {
            for (NativeTaskClient.Task task : new NativeTaskClient(app).list(false))
                if (task.id == selected) assertTrue(FreeformSession.operate(app,task.id,task.component,"minimize",null,usable));
        } else shell("input keyevent KEYCODE_HOME");
        switchBubble("Smart S " + family + " folder");
    }

    private void expectFolderPanels(String name, int expected) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        int count;
        do {
            count = 0;
            for (WindowFrameLookup.Window w : WindowFrameLookup.parse(shell("dumpsys window -a windows")))
                if (name.equals(w.name) && w.valid()) count++;
            assertTrue("Duplicate visible panels: " + name, count <= 1);
            if (count == expected) return;
            SystemClock.sleep(80);
        } while (SystemClock.elapsedRealtime() < deadline);
        assertEquals(name, expected, count);
    }

    private void dropFolder(String family) throws Exception {
        Rect folder = switchBubble("Smart S " + family + " folder");
        String contents = "Smart S " + family + " folder contents";
        for (int cycle = 0; cycle < 3; cycle++) {
            tap(folder.centerX(), folder.centerY());
            expectFolderPanels(contents, 1);
            tap(folder.centerX(), folder.centerY());
            expectFolderPanels(contents, 0);
        }
        motion(MotionEvent.ACTION_DOWN,folder.centerX(),folder.centerY());
        motion(MotionEvent.ACTION_MOVE,folder.centerX()+dp(25),folder.centerY()+dp(25));
        Rect x = switchBubble("Smart S " + family + " folder close target");
        motion(MotionEvent.ACTION_MOVE,x.centerX(),x.centerY());
        motion(MotionEvent.ACTION_UP,x.centerX(),x.centerY());
    }

    private void checkFullscreenSwitching() throws Exception {
        boolean previousStyle=FullscreenPresentation.live(app);
        FullscreenPresentation.set(app,false);
        String previous = shell("settings get secure enabled_accessibility_services").trim();
        String service = app.getPackageName() + "/fr.neamar.kiss.freeform.FullscreenBubbleService";
        String enabled = "null".equals(previous) || previous.isEmpty() ? service : previous + ":" + service;
        try {
            shell("settings put secure enabled_accessibility_services " + enabled);
            shell("input keyevent KEYCODE_HOME");
            shell("am start -W --windowingMode 1 -n " + COMPONENT);
            JSONObject first = task(await("first fullscreen task", d -> task(d) != null && task(d).getBoolean("focused")));
            int firstId = first.getInt("id");
            String initialActivity=activityState(firstId,0,0);
            SystemClock.sleep(850);
            long iconParkedAt=SystemClock.elapsedRealtime();
            shell("input keyevent KEYCODE_HOME");
            Rect firstBubble = switchBubble("Smart S fullscreen switch " + firstId);
            playingWhileBubbled(firstId);
            int iconDisplay=task(state()).getInt("display");
            assertTrue(iconDisplay>0);
            assertEquals("Icon bubble must not recreate or redeliver the activity",initialActivity,activityState(firstId,iconDisplay,iconParkedAt));
            longPressMenu(firstBubble);
            assertTrue("Long press alone keeps task bubbled",task(state()).getInt("display")>0);
            tap(usable.centerX(),usable.bottom-dp(15));
            String second = "com.tbzmike.shortcutfixture.icebox";
            shell("am start -W --windowingMode 1 -n " + second + "/com.tbzmike.shortcutfixture.FixtureFreeformActivity");
            SystemClock.sleep(850);
            int secondId = -1;
            JSONArray rows = state().getJSONArray("tasks");
            for (int i=0;i<rows.length();i++) if (second.equals(rows.getJSONObject(i).getString("pkg")))
                secondId=rows.getJSONObject(i).getInt("id");
            assertTrue(secondId >= 0);
            longPressMenu(firstBubble);
            long iconRestoredAt=SystemClock.elapsedRealtime();
            tap(firstBubble.centerX(),firstBubble.centerY());
            await("same first task restored fullscreen", d -> task(d).getInt("id")==firstId && task(d).getBoolean("focused") && task(d).getInt("mode")==1);
            assertEquals("Icon restore retains the original Activity",initialActivity,activityState(firstId,0,iconRestoredAt));
            Rect other = switchBubble("Smart S fullscreen switch " + secondId);
            tap(other.centerX(),other.centerY());
            Rect again = switchBubble("Smart S fullscreen switch " + firstId);
            motion(MotionEvent.ACTION_DOWN,again.centerX(),again.centerY());
            motion(MotionEvent.ACTION_MOVE,again.centerX()+dp(25),again.centerY()+dp(25));
            Rect x = switchBubble("Smart S fullscreen close target");
            motion(MotionEvent.ACTION_MOVE,x.centerX(),x.centerY());
            motion(MotionEvent.ACTION_UP,x.centerX(),x.centerY());
            await("drag to X closes only first fullscreen task", d -> task(d)==null);
            shell("am start -W --windowingMode 1 -n " + COMPONENT);
            SystemClock.sleep(900);
            shell("input keyevent KEYCODE_HOME");
            switchBubble("Smart S fullscreen folder");
            SharedPreferences layouts=app.getSharedPreferences("switch-folder-layouts",Context.MODE_PRIVATE);
            assertTrue(layouts.edit().putBoolean("fullscreen",false).commit());
            switchBubble("Smart S fullscreen switch " + secondId);
            assertTrue(layouts.edit().putBoolean("fullscreen",true).commit());
            verifyExpandedMemberTap("fullscreen");
            Rect folder=switchBubble("Smart S fullscreen folder");
            tap(folder.centerX(),folder.centerY());
            Rect panel=switchBubble("Smart S fullscreen folder contents");
            int itemX=panel.left+dp(38), itemY=panel.top+dp(38);
            motion(MotionEvent.ACTION_DOWN,itemX,itemY);
            motion(MotionEvent.ACTION_MOVE,itemX+dp(20),itemY+dp(20));
            Rect itemTarget=switchBubble("Smart S fullscreen folder close target");
            motion(MotionEvent.ACTION_MOVE,itemTarget.centerX(),itemTarget.centerY());
            motion(MotionEvent.ACTION_UP,itemTarget.centerX(),itemTarget.centerY());
            await("only one fullscreen member closed",d -> {
                JSONArray list=d.getJSONArray("tasks"); int remaining=0;
                for(int i=0;i<list.length();i++) {
                    String pkg=list.getJSONObject(i).getString("pkg");
                    if(PKG.equals(pkg)||second.equals(pkg)) remaining++;
                }
                return remaining==1;
            });
            boolean firstRemains=task(state())!=null;
            String relaunch=firstRemains ? second+"/com.tbzmike.shortcutfixture.FixtureFreeformActivity" : COMPONENT;
            shell("am start -W --windowingMode 1 -n "+relaunch);
            SystemClock.sleep(900);
            shell("input keyevent KEYCODE_HOME");
            dropFolder("fullscreen");
            await("bulk close removes both switcher tasks", d -> task(d)==null && !d.getJSONArray("tasks").toString().contains(second));
        } finally {
            FullscreenPresentation.set(app,previousStyle);
            if ("null".equals(previous) || previous.isEmpty()) shell("settings delete secure enabled_accessibility_services");
            else shell("settings put secure enabled_accessibility_services " + previous);
        }
    }

    private Rect stackFrame(int count) throws Exception {
        // The emulator may be servicing a display reparent and a GPU relayout
        // concurrently. Require the same exact final dimensions and real pixels.
        long deadline=SystemClock.elapsedRealtime()+30000;
        int extra=Math.min(3,count-1)*dp(12);
        int expected=Math.max(1,Math.min(dp(120),usable.width()/3))+extra;
        while(SystemClock.elapsedRealtime()<deadline){
            Rect found=null;
            for(WindowFrameLookup.Window w:WindowFrameLookup.parse(shell("dumpsys window -a windows"))){
                if(!w.name.equals("Smart S fullscreen live stack")||!w.valid())continue;
                assertNull("Duplicate fullscreen live stack",found);
                found=new Rect(w.frame[0],w.frame[1],w.frame[2],w.frame[3]);
            }
            if(found!=null&&Math.abs(found.width()-expected)<=dp(3))return found;
            SystemClock.sleep(150);
        }
        File dir=new File(app.getFilesDir(),"freeform207-evidence");
        assertTrue(dir.isDirectory()||dir.mkdirs());
        try(java.io.FileWriter out=new java.io.FileWriter(new File(dir,"stack-timeout-"+count+".txt"))){
            out.write(state().toString(2)+"\n"+shell("dumpsys window windows")
                    +"\n"+shell("logcat -d -s SmartSCardMotion:I SmartMini:V SmartBubblePriority:V"));
        }
        throw new AssertionError("Missing fullscreen live stack with "+count+" cards");
    }

    private Rect stackTexture(Rect stack,int count,android.util.Size size) {
        int extra=Math.min(3,count-1)*dp(12);
        Rect card=new Rect(stack.left+extra,stack.top+dp(24)+extra,stack.right,stack.bottom);
        return liveTexture(card,true,size);
    }

    private void assertMotion(String direction,int id) throws Exception {
        long end=SystemClock.elapsedRealtime()+5000;
        String logs="";
        while(SystemClock.elapsedRealtime()<end){
            logs=shell("logcat -d -s SmartSCardMotion:I");
            if(java.util.regex.Pattern.compile(direction+" task="+id+" frames=([2-9]|[1-9][0-9]+) intermediate=true").matcher(logs).find())return;
            SystemClock.sleep(100);
        }
        throw new AssertionError("No intermediate animation frames for "+direction+" task "+id+": "+logs);
    }

    private void checkFullscreenLiveStack() throws Exception {
        assertTrue(ui.setRotation(UiAutomation.ROTATION_FREEZE_0));
        long end=SystemClock.elapsedRealtime()+10000;
        do{usable=area();if(usable.height()>usable.width())break;SystemClock.sleep(150);}while(SystemClock.elapsedRealtime()<end);
        assertTrue(usable.height()>usable.width());
        boolean normalStyle=FreeformMinimizeStyle.live(app);
        FullscreenPresentation.set(app,true);
        FullscreenPresentation.preferences(app).edit().putInt(FullscreenPresentation.MOTION_KEY,400).commit();
        FullscreenBubbleService.setMiniatureAnimationsEnabled(app,false);
        assertEquals("Disabling animations removes transition duration",0,FullscreenPresentation.motionDuration(app));
        assertTrue("Disabling animation does not change live card style",FullscreenPresentation.live(app));
        FullscreenBubbleService.setMiniatureAnimationsEnabled(app,true);
        assertEquals("Enabling animations restores preferred speed",400,FullscreenPresentation.motionDuration(app));
        shell("logcat -c");
        assertEquals("Normal floating window style remains independent",normalStyle,FreeformMinimizeStyle.live(app));
        shell("am start -W --windowingMode 1 -n "+COMPONENT);
        JSONObject first=task(await("first fullscreen card source",d->task(d)!=null&&task(d).getBoolean("focused")));
        int firstId=first.getInt("id");
        String pid=shell("pidof "+PKG).trim().split("\\s+")[0];
        // Establish that the fixture is actually playing before testing Home.
        // This is a precondition, not a substitute for the later parked playback assertion.
        long playbackStart=SystemClock.elapsedRealtime()+12000;
        boolean started=false;
        while(SystemClock.elapsedRealtime()<playbackStart){
            if(shell("logcat -d -s SmartBubbleMedia:I").contains("tick "+firstId+" 0 ")){started=true;break;}
            SystemClock.sleep(150);
        }
        assertTrue("Fixture media must be playing before Home",started);
        String originalActivity=activityState(firstId,0,0);
        long homeStarted=SystemClock.elapsedRealtime();
        shell("input keyevent KEYCODE_HOME");
        await("Home parks same fullscreen app",d->task(d)!=null&&task(d).getInt("id")==firstId&&task(d).getInt("display")>0);
        Rect one=stackFrame(1);
        NativeTaskClient.Task firstTask=null;
        for(NativeTaskClient.Task row:new NativeTaskClient(app).list(false))if(row.id==firstId)firstTask=row;
        assertNotNull(firstTask);
        android.util.Size size=LiveBubbleDisplays.previewSize(firstTask);assertNotNull(size);
        livePixels("fullscreen-live-one.png",stackTexture(one,1,size));
        assertEquals("First miniature must preserve the Activity and avoid new intents",originalActivity,
                activityState(firstId,firstTask.display,homeStarted));
        assertFalse("Home does not replay a second launcher shrink",
                shell("logcat -d -s SmartSCardMotion:I").contains("begin shrink task="+firstId));
        long homeToPreview=SystemClock.elapsedRealtime()-homeStarted;
        Rect holdContent=stackTexture(one,1,size);
        motion(MotionEvent.ACTION_DOWN,holdContent.centerX(),holdContent.centerY());
        FloatingHoldTimes holdTiming=FloatingHoldTimes.read(app);
        SystemClock.sleep(holdTiming.menuMillis()+200);
        switchBubble("Smart S bubble menu");
        SystemClock.sleep(holdTiming.hideMillis()-holdTiming.menuMillis()+200);
        motion(MotionEvent.ACTION_UP,holdContent.centerX(),holdContent.centerY());
        assertTrue("Five second hold hides all floating overlays",TemporaryFloatingVisibility.hidden());
        playingWhileBubbled(firstId);
        assertEquals(pid,shell("pidof "+PKG).trim().split("\\s+")[0]);
        shell("input keyevent KEYCODE_HOME");
        long visibleDeadline=SystemClock.elapsedRealtime()+5000;
        while(TemporaryFloatingVisibility.hidden()&&SystemClock.elapsedRealtime()<visibleDeadline)SystemClock.sleep(100);
        assertFalse("Actual Home restores all floating overlays",TemporaryFloatingVisibility.hidden());
        assertEquals("Restore retains miniature position",one,stackFrame(1));
        livePixels("fullscreen-live-after-hide.png",stackTexture(one,1,size));
        File timingDir=new File(app.getFilesDir(),"freeform207-evidence");
        assertTrue(timingDir.isDirectory()||timingDir.mkdirs());
        try(java.io.FileWriter timing=new java.io.FileWriter(new File(timingDir,"transition-timing.txt"))){
            timing.write("Home to verified live card (ms): "+homeToPreview+"\n");
        }
        playingWhileBubbled(firstId);
        String second="com.tbzmike.shortcutfixture.icebox";
        shell("am start -W --windowingMode 1 -n "+second+"/com.tbzmike.shortcutfixture.FixtureFreeformActivity");
        SystemClock.sleep(850);
        shell("input keyevent KEYCODE_HOME");
        await("Second fullscreen task parked on its own display",d->{
            JSONArray rows=d.getJSONArray("tasks");
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.getJSONObject(i);
                if(second.equals(row.getString("pkg"))&&row.getInt("display")>0
                        &&row.getInt("mode")==1&&row.getBoolean("visible"))return true;
            }
            return false;
        });
        Rect two=stackFrame(2);
        livePixels("fullscreen-live-stacked.png",stackTexture(two,2,size),0xff11b8d5);
        // Swipe left on content: the next card becomes selected without task transfer.
        Rect front=stackTexture(two,2,size);
        motion(MotionEvent.ACTION_DOWN,front.centerX(),front.centerY());
        motion(MotionEvent.ACTION_MOVE,front.centerX()-dp(35),front.centerY());
        motion(MotionEvent.ACTION_UP,front.centerX()-dp(35),front.centerY());
        livePixels("fullscreen-live-swiped.png",stackTexture(two,2,size));
        assertEquals(firstTask.display,task(state()).getInt("display"));
        assertEquals(pid,shell("pidof "+PKG).trim().split("\\s+")[0]);
        // Move the entire overlay using the top handle.
        int hx=two.left+dp(28),hy=two.top+dp(12);
        motion(MotionEvent.ACTION_DOWN,hx,hy);
        motion(MotionEvent.ACTION_MOVE,hx-dp(35),hy+dp(35));
        motion(MotionEvent.ACTION_UP,hx-dp(35),hy+dp(35));
        Rect moved=stackFrame(2);
        assertTrue("Whole stack moves",Math.abs(moved.left-two.left)>=dp(15)||Math.abs(moved.top-two.top)>=dp(15));
        front=stackTexture(moved,2,size);
        long restoreStarted=SystemClock.elapsedRealtime();
        tap(front.centerX(),front.centerY());
        await("Swipe selects first card, tap restores exact fullscreen task",d->task(d)!=null&&task(d).getInt("id")==firstId
                &&task(d).getInt("display")==0&&task(d).getInt("mode")==1&&task(d).getBoolean("focused"));
        assertEquals(pid,shell("pidof "+PKG).trim().split("\\s+")[0]);
        assertMotion("expand",firstId);
        livePixels("fullscreen-live-restored-full.png",usable);
        assertEquals("Animated fullscreen return must preserve Activity state",originalActivity,activityState(firstId,0,restoreStarted));
        stackFrame(1);
        // Verify OFF with real Home and tap gestures, not just a preference.
        FullscreenBubbleService.setMiniatureAnimationsEnabled(app,false);
        assertEquals(0,FullscreenPresentation.motionDuration(app));
        shell("logcat -c");
        long offParkStarted=SystemClock.elapsedRealtime();
        shell("input keyevent KEYCODE_HOME");
        await("OFF: same task parked",d->task(d)!=null&&task(d).getInt("id")==firstId&&task(d).getInt("display")>0);
        Rect off=stackFrame(2);
        livePixels("fullscreen-motion-off-miniature.png",stackTexture(off,2,size));
        playingWhileBubbled(firstId);
        assertEquals("Repeated park must preserve original Activity",originalActivity,activityState(firstId,firstTask.display,offParkStarted));
        assertEquals(pid,shell("pidof "+PKG).trim().split("\\s+")[0]);
        Rect offContent=stackTexture(off,2,size);
        long offRestoreStarted=SystemClock.elapsedRealtime();
        tap(offContent.centerX(),offContent.centerY());
        await("OFF: exact task restores fullscreen",d->task(d)!=null&&task(d).getInt("id")==firstId
                &&task(d).getInt("display")==0&&task(d).getInt("mode")==1&&task(d).getBoolean("focused"));
        livePixels("fullscreen-motion-off-restored.png",usable);
        assertEquals("Instant fullscreen return must preserve Activity state",originalActivity,activityState(firstId,0,offRestoreStarted));
        stackFrame(1);
        String offLogs=shell("logcat -d -s SmartSCardMotion:I");
        assertFalse("OFF must not start shrink animation",offLogs.contains("begin shrink task="+firstId));
        assertFalse("OFF must not start expand animation",offLogs.contains("begin expand task="+firstId));
        assertEquals(pid,shell("pidof "+PKG).trim().split("\\s+")[0]);
        FullscreenBubbleService.setMiniatureAnimationsEnabled(app,true);
        assertEquals("ON restores speed after real OFF transitions",400,FullscreenPresentation.motionDuration(app));
        shell("logcat -c");
        long finalParkStarted=SystemClock.elapsedRealtime();
        shell("input keyevent KEYCODE_HOME");
        Rect again=stackFrame(2);
        livePixels("fullscreen-live-return.png",stackTexture(again,2,size));
        assertEquals("Third park retains exact Activity",originalActivity,activityState(firstId,firstTask.display,finalParkStarted));
        assertFalse("Home does not replay a second launcher shrink",
                shell("logcat -d -s SmartSCardMotion:I").contains("begin shrink task="+firstId));
        tap(again.right-dp(12),again.top+dp(12));
        await("Close selected card only",d->task(d)==null&&d.getJSONArray("tasks").toString().contains(second));
        Rect remaining=stackFrame(1);
        tap(remaining.right-dp(12),remaining.top+dp(12));
        await("Remaining card closes independently",d->!d.getJSONArray("tasks").toString().contains(second));
    }

    @Test public void savedGeometryAndSwipeDirectionAreIndependent(){
        String component="test.232/.Window",key="floating-layout:"+component;
        SharedPreferences prefs=PreferenceManager.getDefaultSharedPreferences(app);
        Rect area=new Rect(0,0,1000,1800),custom=new Rect(120,200,700,1100);
        try{
            FreeformSession.rememberPopup(app,new FreeformSession.Entry(-1,component,custom));
            assertEquals(custom,FreeformSession.defaultPopup(app,component,area));
            assertFalse(custom.equals(FreeformSession.defaultPopup(app,"test.232/.Other",area)));
            assertTrue(BubbleMenu.quickUp(0,-250,200,1f));
            assertFalse(BubbleMenu.quickUp(0,-250,900,1f));
            assertFalse(BubbleMenu.quickUp(240,-250,200,1f));
            assertFalse(BubbleMenu.quickUp(0,250,200,1f));
            assertFalse(BubbleMenu.quickUp(0,-30,100,1f));
        }finally{prefs.edit().remove(key).apply();}
    }
    @Test public void launchMemoryIsExactAndSurvivesDisableUntilManualClear(){
        SharedPreferences prefs=PreferenceManager.getDefaultSharedPreferences(app);
        boolean original=SmartLaunchMemory.enabled(app);
        String a="app://229-test/one",b="app://229-test/two";
        try{
            SmartLaunchMemory.clear(app,a);SmartLaunchMemory.clear(app,b);
            prefs.edit().putBoolean(SmartLaunchMemory.ENABLED,true).commit();
            assertFalse(SmartLaunchMemory.shouldFloat(app,a));
            SmartLaunchMemory.remember(app,a);
            assertTrue(SmartLaunchMemory.shouldFloat(app,a));
            assertFalse("Separate exact item must not inherit pin",SmartLaunchMemory.shouldFloat(app,b));
            prefs.edit().putBoolean(SmartLaunchMemory.ENABLED,false).commit();
            assertFalse(SmartLaunchMemory.shouldFloat(app,a));assertTrue(SmartLaunchMemory.pinned(app,a));
            SmartLaunchMemory.remember(app,b);assertFalse(SmartLaunchMemory.pinned(app,b));
            SmartLaunchMemory.rememberSidebar(app,b);
            assertTrue("Explicit sidebar launches remain pinned even if automatic memory is off",SmartLaunchMemory.shouldFloat(app,b));
            SmartLaunchMemory.clear(app,b);assertFalse(SmartLaunchMemory.shouldFloat(app,b));
            prefs.edit().putBoolean(SmartLaunchMemory.ENABLED,true).commit();
            assertTrue(SmartLaunchMemory.shouldFloat(app,a));
            SmartLaunchMemory.clear(app,a);assertFalse(SmartLaunchMemory.shouldFloat(app,a));
            SmartLaunchMemory.remember(app,a);
            SmartLaunchMemory.rememberSidebar(app,b);
            SmartLaunchMemory.clearAll(app);
            assertFalse("Bulk clear removes the history pin",SmartLaunchMemory.pinned(app,a));
            assertFalse("Bulk clear removes the sidebar pin",SmartLaunchMemory.pinned(app,b));
            assertTrue("Bulk clear preserves launch memory settings",SmartLaunchMemory.enabled(app));
        }finally{
            SmartLaunchMemory.clear(app,a);SmartLaunchMemory.clear(app,b);
            prefs.edit().putBoolean(SmartLaunchMemory.ENABLED,original).commit();
        }
    }

    private static Object fieldValue(Object object,String field) throws Exception {
        java.lang.reflect.Field f=(object instanceof Class?(Class<?>)object:object.getClass()).getDeclaredField(field);
        f.setAccessible(true);return f.get(object instanceof Class?null:object);
    }
    private static <T extends android.view.View> T child(android.view.View view,Class<T> type){
        if(type.isInstance(view))return type.cast(view);
        if(view instanceof android.view.ViewGroup){
            android.view.ViewGroup group=(android.view.ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){
                T found=child(group.getChildAt(i),type);if(found!=null)return found;
            }
        }
        return null;
    }
    private void selectSidebarRow(String pkg,String query,boolean frozen) throws Exception {
        long deadline=SystemClock.elapsedRealtime()+18000;
        final java.util.concurrent.atomic.AtomicReference<Rect> target=new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<String> diagnostic=new java.util.concurrent.atomic.AtomicReference<>("");
        do{
            instrumentation.runOnMainSync(()->{
                try{
                    Object sidebar=SmartFloatingSidebar.current();if(sidebar==null)return;
                    android.view.View panel=(android.view.View)fieldValue(sidebar,"panel");if(panel==null)return;
                    android.widget.EditText search=child(panel,android.widget.EditText.class);
                    android.widget.ListView list=child(panel,android.widget.ListView.class);
                    if(search==null||list==null)return;
                    if(!query.contentEquals(search.getText()))search.setText(query);
                    diagnostic.set("query="+search.getText()+" count="+list.getCount());
                    for(int i=0;i<list.getCount();i++){
                        Object item=list.getItemAtPosition(i);
                        if(!(item instanceof fr.neamar.kiss.pojo.AppPojo))continue;
                        fr.neamar.kiss.pojo.AppPojo appRow=(fr.neamar.kiss.pojo.AppPojo)item;
                        if(!pkg.equals(appRow.packageName))continue;
                        if(frozen&&!appRow.isDisabled()){diagnostic.set("Frozen row rendered enabled");return;}
                        int relative=i-list.getFirstVisiblePosition();
                        if(relative<0||relative>=list.getChildCount()){list.setSelection(i);return;}
                        android.view.View row=list.getChildAt(relative);
                        if(row!=null&&row.isShown()&&row.getWidth()>0&&row.getHeight()>0){
                            int[] xy=new int[2],listXY=new int[2];
                            row.getLocationOnScreen(xy);list.getLocationOnScreen(listXY);
                            Rect rect=new Rect(xy[0],xy[1],xy[0]+row.getWidth(),xy[1]+row.getHeight());
                            if(rect.intersect(listXY[0],listXY[1],listXY[0]+list.getWidth(),listXY[1]+list.getHeight()))
                                target.set(rect);
                        }
                        return;
                    }
                }catch(Exception failure){diagnostic.set(failure.toString());}
            });
            if(target.get()!=null)break;
            SystemClock.sleep(150);
        }while(SystemClock.elapsedRealtime()<deadline);
        assertNotNull("Real sidebar search row: "+pkg+" "+diagnostic.get(),target.get());
        Rect r=target.get();tap(r.centerX(),r.centerY());
    }

    @Test public void overlappingAppLeavesOnlyExposedCaptionTouchable() {
        Rect backTitle = new Rect(24, 409, 542, 469);
        android.graphics.Region exposed = new android.graphics.Region(backTitle);
        exposed.op(new Rect(87, 237, 604, 1326), android.graphics.Region.Op.DIFFERENCE);
        assertEquals(new Rect(24, 409, 87, 469), FreeformOverlayService.largestExposedPart(exposed));
        exposed.setEmpty();
        assertTrue(FreeformOverlayService.largestExposedPart(exposed).isEmpty());
    }

    @Test public void sidebarOpensExistingAppFromAnotherAppWithoutDuplicatingTask() throws Exception {
        assertEquals("0",shell("su 0 id -u").trim());
        SharedPreferences prefs=PreferenceManager.getDefaultSharedPreferences(app);
        boolean rootBefore=prefs.getBoolean("root-mode",false), sidebarBefore=prefs.getBoolean("smart-sidebar-enabled",false);
        boolean switcherBefore=prefs.getBoolean(FullscreenBubbleService.SWITCHER_ENABLED,true);
        boolean liveBefore=FreeformMinimizeStyle.live(app);
        boolean memoryBefore=SmartLaunchMemory.enabled(app),freezeBefore=prefs.getBoolean("freeze-history",false);
        boolean detectBefore=fr.neamar.kiss.utils.FrozenAppPreferences.detect(app);
        boolean autoBefore=prefs.getBoolean(fr.neamar.kiss.utils.FrozenAppPreferences.PREF_AUTO_ENABLE,true);
        String oldSide=prefs.getString("smart-sidebar-side","right"),oldGesture=prefs.getString("smart-sidebar-gesture","both");
        boolean oldSearch=prefs.getBoolean("smart-sidebar-search",true),oldClose=prefs.getBoolean("smart-sidebar-autoclose",true);
        String previous=shell("settings get secure enabled_accessibility_services").trim();
        String service=app.getPackageName()+"/fr.neamar.kiss.freeform.FullscreenBubbleService";
        String enabled=java.util.Arrays.stream(previous.split(":")).filter(value -> !value.equals(service) && !value.equals("null")).collect(java.util.stream.Collectors.joining(":"));
        android.accessibilityservice.AccessibilityServiceInfo uiInfo=ui.getServiceInfo();
        int priorFlags=uiInfo.flags;
        uiInfo.flags|=android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ui.setServiceInfo(uiInfo);
        assertTrue(prefs.edit().putBoolean("root-mode",true).putBoolean("smart-sidebar-enabled",true)
                .putBoolean(FullscreenBubbleService.SWITCHER_ENABLED,false)
                .putBoolean(SmartLaunchMemory.ENABLED,true).putBoolean("freeze-history",false)
                .putString("smart-sidebar-side","right").putString("smart-sidebar-gesture","both")
                .putBoolean("smart-sidebar-search",true).putBoolean("smart-sidebar-autoclose",true).commit());
        installRootTransport();FreeformMinimizeStyle.set(app,false);
        // The emulator grants root to adb shell, not arbitrary app UIDs. Execute the exact
        // production-generated command through actual shell root, with real exit status.
        fr.neamar.kiss.RootCommandTestTransport.install(command->{
            try{
                // UiAutomation command strings are not a portable shell quoting API.
                // Feed the real production command verbatim to the emulator root shell.
                ParcelFileDescriptor[] pipes=ui.executeShellCommandRw("su 0 sh");
                String script=command+"\ncode=$?; printf '\\nSMART_ROOT_EXIT=%s\\n' \"$code\"; exit \"$code\"\n";
                try(java.io.OutputStream input=new ParcelFileDescriptor.AutoCloseOutputStream(pipes[1])){
                    input.write(script.getBytes(StandardCharsets.UTF_8));input.flush();
                }
                String result;
                try(InputStream output=new ParcelFileDescriptor.AutoCloseInputStream(pipes[0])){
                    result=new String(output.readAllBytes(),StandardCharsets.UTF_8);
                }
                int marker=result.lastIndexOf("SMART_ROOT_EXIT=");
                if(marker<0||!result.substring(marker).trim().equals("SMART_ROOT_EXIT=0")){
                    android.util.Log.w("SmartRootFixture","Root command failed: "+command+" => "+result);
                    return null;
                }
                return result.substring(0,marker);
            }catch(IOException failure){android.util.Log.w("SmartRootFixture","Root transport failed",failure);return null;}
        });
        try{
            shell("am start -W -n "+app.getPackageName()+"/fr.neamar.kiss.MainActivity");
            shell("am force-stop "+PKG);
            // The MAIN shortcut fixture deliberately finishes in onCreate. Use the persistent
            // activity and let exact-package task selection reuse it from the app list.
            shell("am start -W --windowingMode 1 -n "+COMPONENT);
            int originalId=task(await("existing fixture app",d->task(d)!=null&&task(d).getBoolean("focused"))).getInt("id");
            // The sidebar must be reachable from a different foreground app, not only Home.
            shell("am start -W --windowingMode 1 -n com.tbzmike.shortcutfixture.icebox/com.tbzmike.shortcutfixture.FixtureFreeformActivity");
            if(enabled.isEmpty()) shell("settings delete secure enabled_accessibility_services");
            else shell("settings put secure enabled_accessibility_services "+enabled);
            Rect handle=switchBubble("Smart S floating sidebar handle");
            instrumentation.runOnMainSync(() -> {
                try {
                    SmartFloatingSidebar sidebar = SmartFloatingSidebar.current();
                    android.view.View attached = (android.view.View) fieldValue(sidebar, "handle");
                    ((WindowManager) fieldValue(sidebar, "wm")).removeViewImmediate(attached);
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
            });
            handle = switchBubble("Smart S floating sidebar handle");
            assertFalse("Sidebar works with bubble accessibility disabled",FullscreenBubbleService.serviceAuthorized(app));
            assertFalse("Sidebar remains usable with fullscreen bubbles off",FullscreenBubbleService.enabled(app));
            tap(handle.centerX(),handle.centerY());
            switchBubble("Smart S floating app sidebar");
            selectSidebarRow(PKG,"Shortcut Fixture",false);
            JSONObject opened=task(await("same task restored as floating from sidebar",d->task(d)!=null&&task(d).getInt("id")==originalId
                    &&task(d).getInt("mode")==5&&task(d).getBoolean("visible")));
            assertEquals(originalId,opened.getInt("id"));
            String titleName = "Smart S freeform title " + originalId;
            switchBubble(titleName);
            instrumentation.runOnMainSync(() -> {
                try {
                    java.lang.ref.WeakReference<?> ref = (java.lang.ref.WeakReference<?>) fieldValue(FreeformOverlayService.class, "active");
                    Object overlay = ref.get();
                    java.util.Map<?, ?> decorations = (java.util.Map<?, ?>) fieldValue(overlay, "decorations");
                    android.view.View title = (android.view.View) fieldValue(decorations.get(originalId), "title");
                    ((WindowManager) fieldValue(overlay, "wm")).removeViewImmediate(title);
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
            });
            switchBubble(titleName);
            // The sidebar has no QueryInterface, but must still use the ordinary history write
            // and save the exact indexed launch identity.
            fr.neamar.kiss.pojo.AppPojo indexed=null;
            for(fr.neamar.kiss.pojo.AppPojo candidate:fr.neamar.kiss.KissApplication.getApplication(app)
                    .getDataHandler().getApplicationsWithoutExcluded())if(PKG.equals(candidate.packageName)){indexed=candidate;break;}
            assertNotNull("Indexed sidebar identity",indexed);
            String historyId=indexed.getHistoryId();
            long until=SystemClock.elapsedRealtime()+5000;
            boolean recorded=false;
            do{
                recorded=false;
                for(fr.neamar.kiss.db.ValuedHistoryRecord entry:fr.neamar.kiss.db.DBHelper.getHistory(app,100,
                        fr.neamar.kiss.db.HistoryMode.RECENCY))if(historyId.equals(entry.record)){recorded=true;break;}
                if(recorded&&SmartLaunchMemory.pinned(app,historyId))break;
                SystemClock.sleep(100);
            }while(SystemClock.elapsedRealtime()<until);
            assertTrue("Sidebar launch recorded in history",recorded);
            assertTrue("Sidebar launch remembers floating mode",SmartLaunchMemory.pinned(app,historyId));
            SmartLaunchMemory.clear(app,historyId);

            // Real frozen package: intentionally disable its app, search from the sidebar,
            // tap the actual result, and verify PM state plus the actual native floating task.
            final String frozenPackage="com.tbzmike.shortcutfixture.sidebar";
            final String frozenComponent=frozenPackage+"/com.tbzmike.shortcutfixture.FixtureFreeformActivity";
            shell("am force-stop "+frozenPackage);
            shell("pm disable-user --user 0 "+frozenPackage);
            assertFalse("Fixture must really be frozen",fr.neamar.kiss.utils.AppLaunchUtils.isPackageEnabledNow(app,frozenPackage));
            prefs.edit().putBoolean(fr.neamar.kiss.utils.FrozenAppPreferences.PREF_DETECT,false)
                    .putBoolean(fr.neamar.kiss.utils.FrozenAppPreferences.PREF_AUTO_ENABLE,false).commit();
            shell("am start -W --windowingMode 1 -n com.tbzmike.shortcutfixture.icebox/com.tbzmike.shortcutfixture.FixtureFreeformActivity");
            Rect frozenHandle=switchBubble("Smart S floating sidebar handle");
            tap(frozenHandle.centerX(),frozenHandle.centerY());
            switchBubble("Smart S floating app sidebar");
            selectSidebarRow(frozenPackage,"Floating Sidebar Fixture",true);
            JSONObject frozenTask=await("frozen app enabled and floating",d->{
                JSONArray rows=d.getJSONArray("tasks");
                int matches=0;
                for(int i=0;i<rows.length();i++){
                    JSONObject row=rows.getJSONObject(i);
                    if(frozenPackage.equals(row.getString("pkg"))&&row.getInt("type")==1
                            &&row.getInt("mode")==5&&row.getBoolean("visible"))matches++;
                }
                return matches==1&&fr.neamar.kiss.utils.AppLaunchUtils.isActivityEnabledNow(app,
                        ComponentName.unflattenFromString(frozenComponent));
            });
            assertNotNull(frozenTask);
            assertTrue("Only selected frozen package enabled",fr.neamar.kiss.utils.AppLaunchUtils.isPackageEnabledNow(app,frozenPackage));
            String frozenId="app://"+frozenComponent;
            long pinEnd=SystemClock.elapsedRealtime()+6000;
            boolean frozenRecorded=false;
            do{
                frozenRecorded=fr.neamar.kiss.db.DBHelper.getHistory(app,100,
                        fr.neamar.kiss.db.HistoryMode.RECENCY).stream().anyMatch(row->frozenId.equals(row.record));
                if(frozenRecorded&&SmartLaunchMemory.pinned(app,frozenId))break;
                SystemClock.sleep(100);
            }while(SystemClock.elapsedRealtime()<pinEnd);
            assertTrue("Frozen sidebar launch retains pin",SmartLaunchMemory.pinned(app,frozenId));
            assertTrue("Frozen sidebar launch persisted in History",frozenRecorded);
            SmartLaunchMemory.clear(app,frozenId);
        }finally{
            shell("pm enable --user 0 com.tbzmike.shortcutfixture.sidebar");
            shell("am force-stop com.tbzmike.shortcutfixture.sidebar");
            fr.neamar.kiss.RootCommandTestTransport.install(null);
            prefs.edit().putBoolean(fr.neamar.kiss.utils.FrozenAppPreferences.PREF_DETECT,detectBefore)
                    .putBoolean(fr.neamar.kiss.utils.FrozenAppPreferences.PREF_AUTO_ENABLE,autoBefore).commit();
            prefs.edit().putBoolean("smart-sidebar-enabled",sidebarBefore)
                    .putBoolean(FullscreenBubbleService.SWITCHER_ENABLED,switcherBefore)
                    .putBoolean(SmartLaunchMemory.ENABLED,memoryBefore).putBoolean("freeze-history",freezeBefore)
                    .putString("smart-sidebar-side",oldSide)
                    .putString("smart-sidebar-gesture",oldGesture).putBoolean("smart-sidebar-search",oldSearch)
                    .putBoolean("smart-sidebar-autoclose",oldClose).commit();
            if("null".equals(previous)||previous.isEmpty())shell("settings delete secure enabled_accessibility_services");
            else shell("settings put secure enabled_accessibility_services "+previous);
            shell("am force-stop "+PKG);
            FreeformMinimizeStyle.set(app,liveBefore);
            FreeformTestTransport.install(null);prefs.edit().putBoolean("root-mode",rootBefore).commit();
            uiInfo.flags=priorFlags;ui.setServiceInfo(uiInfo);
        }
    }

    @Test public void fullscreenLiveStackHomeSwipeAndRestore() throws Exception {
        assertEquals("0",shell("su 0 id -u").trim());
        SharedPreferences prefs=PreferenceManager.getDefaultSharedPreferences(app);
        boolean previousRoot=prefs.getBoolean("root-mode",false);
        boolean previousStyle=FullscreenPresentation.live(app);
        int previousMotion=FullscreenPresentation.motionDuration(app);
        int oldMenu=prefs.getInt(FloatingHoldTimes.MENU_KEY,FloatingHoldTimes.DEFAULT_MENU);
        int oldHide=prefs.getInt(FloatingHoldTimes.HIDE_KEY,FloatingHoldTimes.DEFAULT_HIDE);
        assertTrue(FloatingHoldTimes.valid(3,5));
        assertFalse(FloatingHoldTimes.valid(5,3));
        assertFalse(FloatingHoldTimes.valid(3,3));
        String previous=shell("settings get secure enabled_accessibility_services").trim();
        String service=app.getPackageName()+"/fr.neamar.kiss.freeform.FullscreenBubbleService";
        String enabled="null".equals(previous)||previous.isEmpty()?service:previous+":"+service;
        assertTrue(prefs.edit().putBoolean("root-mode",true).commit());
        installRootTransport();
        // This test drives the real Home activity using shell/input and never
        // calls scenario.onActivity. Android may retain a Home activity after
        // finish(), so don't use ActivityScenario.close as a teardown assertion.
        try{
            shell("am start -W -n "+app.getPackageName()+"/fr.neamar.kiss.MainActivity");
            shell("am force-stop "+PKG);
            shell("am force-stop com.tbzmike.shortcutfixture.icebox");
            shell("settings put secure enabled_accessibility_services "+enabled);
            shell("input keyevent KEYCODE_HOME");
            // Exercise both configured non-default thresholds using real touch.
            assertTrue(prefs.edit().putInt(FloatingHoldTimes.MENU_KEY,2)
                    .putInt(FloatingHoldTimes.HIDE_KEY,4).commit());
            assertEquals(2000L,FloatingHoldTimes.read(app).menuMillis());
            assertEquals(4000L,FloatingHoldTimes.read(app).hideMillis());
            checkFullscreenLiveStack();
        }finally{
            if("null".equals(previous)||previous.isEmpty())shell("settings delete secure enabled_accessibility_services");
            else shell("settings put secure enabled_accessibility_services "+previous);
            shell("am force-stop "+PKG);
            shell("am force-stop com.tbzmike.shortcutfixture.icebox");
            FreeformTestTransport.install(null);
            prefs.edit().putBoolean("root-mode",previousRoot).commit();
            FullscreenPresentation.set(app,previousStyle);
            FullscreenPresentation.preferences(app).edit().putInt(FullscreenPresentation.MOTION_KEY,previousMotion).commit();
            prefs.edit().putInt(FloatingHoldTimes.MENU_KEY,oldMenu)
                    .putInt(FloatingHoldTimes.HIDE_KEY,oldHide).commit();
            ui.setRotation(UiAutomation.ROTATION_UNFREEZE);
        }
    }

    private int dp(int value) { return Math.round(value * density); }

    private String shell(String command) throws IOException {
        try (InputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // UiAutomation runs as Android's shell UID. The isolated google_apis emulator has
    // the standard userdebug su binary. Its argv form avoids reliance on shell quoting.
    private String root(String command) {
        return "su 0 " + command.replace("'", "").replace(" 2>&1", "");
    }

    private String bridgeCommand() {
        return "/system/bin/env CLASSPATH=" + app.getApplicationInfo().sourceDir
                + " /system/bin/app_process /system/bin " + NativeTaskBridge.class.getName()
                + " list " + NativeTaskClient.USER;
    }

    private JSONObject state() throws Exception {
        String output = shell(root(bridgeCommand()));
        for (String line : output.split("\n")) {
            if (!line.startsWith(NativeTaskBridge.PREFIX)) continue;
            JSONObject result = new JSONObject(line.substring(NativeTaskBridge.PREFIX.length()));
            assertTrue(output, result.getBoolean("ok"));
            return result;
        }
        throw new AssertionError("No native bridge reply: " + output);
    }

    private JSONObject task(JSONObject doc) throws Exception {
        JSONArray rows = doc.getJSONArray("tasks");
        JSONObject found = null;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (PKG.equals(row.getString("pkg")) && row.getInt("type") == 1) {
                assertNull("Duplicate fixture task", found);
                found = row;
            }
        }
        return found;
    }

    private Rect decoration(JSONObject doc, String kind) throws Exception {
        JSONArray rows = doc.getJSONArray("decorations");
        Rect found = null;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (!row.getString("name").endsWith("Smart S freeform " + kind + " " + id)) continue;
            assertNull("Duplicate control " + kind, found);
            found = new Rect(row.getInt("l"), row.getInt("t"), row.getInt("r"), row.getInt("b"));
        }
        return found;
    }

    private Rect frame(JSONObject task) throws Exception {
        if (task == null || !task.has("vl")) return new Rect();
        return new Rect(task.getInt("vl"), task.getInt("vt"), task.getInt("vr"), task.getInt("vb"));
    }

    private Rect bounds(JSONObject task) throws Exception {
        return new Rect(task.getInt("l"), task.getInt("t"), task.getInt("r"), task.getInt("b"));
    }

    private interface Condition { boolean ready(JSONObject doc) throws Exception; }
    private JSONObject await(String description, Condition condition) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 18000L;
        JSONObject last = null;
        do {
            last = state();
            if (condition.ready(last)) return last;
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(description + ": " + last);
    }

    private boolean attached(JSONObject doc) throws Exception {
        JSONObject row = task(doc);
        if (row == null || row.getInt("id") != id || row.getInt("mode") != 5
                || !row.getBoolean("visible")) return false;
        Rect content = frame(row), title = decoration(doc, "title"), corner = decoration(doc, "corner");
        if (content.isEmpty() || title == null || corner == null) return false;
        Rect visible = new Rect(content);
        if (!visible.intersect(usable)) return false;
        return FreeformGeometry.near(title, FreeformGeometry.caption(visible, usable, dp(40)), dp(4))
                && FreeformGeometry.near(corner, FreeformGeometry.corner(visible, dp(30)), dp(4));
    }

    private Rect area() {
        android.hardware.display.DisplayManager dm = app.getSystemService(android.hardware.display.DisplayManager.class);
        Context wc = app.createDisplayContext(dm.getDisplay(Display.DEFAULT_DISPLAY))
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        WindowManager wm = wc.getSystemService(WindowManager.class);
        android.view.WindowMetrics metrics = wm.getMaximumWindowMetrics();
        Rect result = new Rect(metrics.getBounds());
        Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        result.inset(insets.left, insets.top, insets.right, insets.bottom);
        return result;
    }

    private void motion(int action, int x, int y) {
        if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try { assertTrue("Actual touch injection failed", ui.injectInputEvent(event, true)); }
        finally { event.recycle(); }
    }

    private void tap(int x, int y) {
        motion(MotionEvent.ACTION_DOWN, x, y);
        SystemClock.sleep(60);
        motion(MotionEvent.ACTION_UP, x, y);
    }

    private void evidence(String filename, Rect colorArea, boolean checkColor) throws Exception {
        Bitmap bitmap = ui.takeScreenshot();
        assertNotNull("No actual display screenshot", bitmap);
        try {
            File dir = new File(app.getFilesDir(), "freeform207-evidence");
            assertTrue(dir.isDirectory() || dir.mkdirs());
            try (FileOutputStream out = new FileOutputStream(new File(dir, filename))) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
            }
            if (checkColor && !filename.equals("fullscreen.png")) {
                int seen = 0;
                for (int side = 0; side < 4; side++) {
                    for (int d = -dp(2); d <= dp(5); d++) {
                        int x = side == 0 ? colorArea.left + d : side == 1 ? colorArea.right - 1 - d : colorArea.centerX();
                        int y = side == 2 ? colorArea.top + d : side == 3 ? colorArea.bottom - 1 - d : colorArea.centerY();
                        if (x < 0 || y < 0 || x >= bitmap.getWidth() || y >= bitmap.getHeight()) continue;
                        int pixel = bitmap.getPixel(x, y);
                        if (Color.green(pixel) > 140 && Color.blue(pixel) > 155) { seen++; break; }
                    }
                }
                assertEquals("Actual app content border missing on " + filename, 4, seen);
            }
            if (checkColor) {
                // Check rendered app pixels across the interior, not a reported windowing mode.
                int pass = 0, total = 0;
                for (int xf : new int[]{15, 50, 85}) for (int yf : new int[]{25, 50, 75}) {
                    int x = colorArea.left + colorArea.width() * xf / 100;
                    int y = colorArea.top + colorArea.height() * yf / 100;
                    if (x < 0 || y < 0 || x >= bitmap.getWidth() || y >= bitmap.getHeight()) continue;
                    int pixel = bitmap.getPixel(x, y); total++;
                    // The compositor can dim inactive freeform surfaces uniformly. Check
                    // both the fixture chroma and its luminance across the same nine points.
                    float brightness = Color.blue(pixel) / 214f;
                    if (brightness >= 0.82f && brightness <= 1.1f
                            && Math.abs(Color.red(pixel) - 189 * brightness) < 10
                            && Math.abs(Color.green(pixel) - 36 * brightness) < 10) pass++;
                }
                assertTrue("Actual app content is black/clipped/misaligned: " + pass + "/" + total,
                        total == 9 && pass >= 8);
            }
        } finally { bitmap.recycle(); }
    }

    private void settledEvidence(String filename, Rect bounds) throws Exception {
        // Task geometry can settle before the fullscreen transition finishes drawing.
        // Require two full-content frames and retain the last screenshot on timeout.
        long drawDeadline = SystemClock.elapsedRealtime() + 10000;
        int verifiedFrames = 0;
        while (verifiedFrames < 2) {
            try {
                evidence(filename, bounds, true);
                verifiedFrames++;
            } catch (AssertionError error) {
                if (error.getMessage() == null || !error.getMessage().startsWith("Actual app content")
                        || SystemClock.elapsedRealtime() >= drawDeadline) {
                    File dir = new File(app.getFilesDir(), "freeform207-evidence");
                    for (String service : new String[]{"activity activities", "window windows", "SurfaceFlinger --list"}) {
                        try (java.io.FileWriter log = new java.io.FileWriter(new File(dir, service.split(" ")[0] + ".txt"))) {
                            log.write(shell("dumpsys " + service));
                        }
                    }
                    throw new AssertionError(filename + ": " + error.getMessage(), error);
                }
                verifiedFrames = 0;
            }
            if (verifiedFrames < 2) SystemClock.sleep(120);
        }
    }

    private void installRootTransport() {
        FreeformTestTransport.install(new NativeTaskClient.Transport() {
            @Override public String read(String command) {
                try { return shell(root(command)); }
                catch (IOException e) { return ""; }
            }
            @Override public NativeTaskClient.Pipe open(String command) {
                ParcelFileDescriptor[] fds = ui.executeShellCommandRw(root(command));
                InputStream out = new ParcelFileDescriptor.AutoCloseInputStream(fds[0]);
                OutputStream in = new ParcelFileDescriptor.AutoCloseOutputStream(fds[1]);
                return new NativeTaskClient.Pipe() {
                    @Override public OutputStream input() { return in; }
                    @Override public InputStream output() { return out; }
                    @Override public boolean alive() { return true; }
                    @Override public void close() {
                        try { in.close(); } catch (IOException ignored) { }
                        try { out.close(); } catch (IOException ignored) { }
                    }
                };
            }
        });
    }

    private Rect liveOverlay(boolean small) throws Exception {
        long end=SystemClock.elapsedRealtime()+18000;
        while(SystemClock.elapsedRealtime()<end){
            Rect found=null;
            for(WindowFrameLookup.Window w:WindowFrameLookup.parse(shell("dumpsys window -a windows"))){
                if(!w.name.equals("Smart S live window "+id)||!w.valid())continue;
                assertNull("Duplicate live window container",found);
                found=new Rect(w.frame[0],w.frame[1],w.frame[2],w.frame[3]);
            }
            if(found!=null && (small?found.width()<=dp(126):found.width()>=dp(170)))return found;
            SystemClock.sleep(100);
        }
        throw new AssertionError("Live overlay did not reach "+(small?"miniature":"expanded")+" state");
    }

    private Rect liveTexture(Rect window,boolean small,android.util.Size size){
        Rect content=new Rect(window);content.inset(dp(2),dp(2));
        if(!small)content.top+=dp(36);
        float scale=Math.min((float)content.width()/size.getWidth(),(float)content.height()/size.getHeight());
        int w=Math.round(size.getWidth()*scale),h=Math.round(size.getHeight()*scale);
        return new Rect(content.centerX()-w/2,content.centerY()-h/2,
                content.centerX()-w/2+w,content.centerY()-h/2+h);
    }

    private void livePixels(String file,Rect texture) throws Exception {
        livePixels(file,texture,0xffbd24d6);
    }

    private void livePixels(String file,Rect texture,int expectedColor) throws Exception {
        long end=SystemClock.elapsedRealtime()+10000;
        int consecutive=0;
        while(SystemClock.elapsedRealtime()<end){
            Bitmap image=ui.takeScreenshot();assertNotNull(image);
            try{
                int seen=0;
                for(int x:new int[]{20,50,80})for(int y:new int[]{25,50,75}){
                    int px=texture.left+texture.width()*x/100,py=texture.top+texture.height()*y/100;
                    if(px<0||py<0||px>=image.getWidth()||py>=image.getHeight())continue;
                    int pixel=image.getPixel(px,py);
                    if(Math.abs(Color.red(pixel)-Color.red(expectedColor))<25
                            &&Math.abs(Color.green(pixel)-Color.green(expectedColor))<25
                            &&Math.abs(Color.blue(pixel)-Color.blue(expectedColor))<25)seen++;
                }
                if(seen>=8){if(++consecutive>=2){File dir=new File(app.getFilesDir(),"freeform207-evidence");
                    assertTrue(dir.isDirectory()||dir.mkdirs());try(FileOutputStream out=new FileOutputStream(new File(dir,file))){assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,out));}return;}}
                else consecutive=0;
            }finally{image.recycle();}
            SystemClock.sleep(100);
        }
        evidence(file,texture,false);
        File dir=new File(app.getFilesDir(),"freeform207-evidence");
        for(String service:new String[]{"activity activities","window windows","display","SurfaceFlinger --list"}){
            try(java.io.FileWriter log=new java.io.FileWriter(new File(dir,"live-"+service.split(" ")[0]+".txt"))){
                log.write(shell("dumpsys "+service));
            }
        }
        try(java.io.FileWriter log=new java.io.FileWriter(new File(dir,"live-task.json"))){log.write(state().toString(2));}
        try(java.io.FileWriter log=new java.io.FileWriter(new File(dir,"live-logcat.txt"))){log.write(shell("logcat -d -s SmartMini:V SmartMiniFixture:V"));}
        throw new AssertionError("Real live application pixels missing in "+file);
    }

    @Test public void liveMiniatureRetainsDisplayTaskPlaybackAndInteractiveWindow() throws Exception {
        assertEquals("0",shell("su 0 id -u").trim());
        assertTrue(Settings.canDrawOverlays(app));
        SharedPreferences prefs=PreferenceManager.getDefaultSharedPreferences(app);
        boolean previousRoot=prefs.getBoolean("root-mode",false), previousLive=FreeformMinimizeStyle.live(app);
        assertTrue(prefs.edit().putBoolean("root-mode",true).commit());
        installRootTransport();
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            usable=area();
            // Exercise the actual main-menu item and choice rather than only editing its preference.
            scenario.onActivity(activity->{
                android.widget.PopupMenu menu=new android.widget.PopupMenu(activity,new android.view.View(activity));
                menu.inflate(fr.neamar.kiss.R.menu.menu_main);
                android.view.MenuItem toggle=menu.getMenu().findItem(fr.neamar.kiss.R.id.miniature_transition_animations);
                assertNotNull("Miniature animation toggle must exist in main menu",toggle);
                assertTrue("Miniature animation toggle must be checkable",toggle.isCheckable());
                boolean previous=FullscreenBubbleService.miniatureAnimationsEnabled(activity);
                int previousDuration=FullscreenPresentation.motionDuration(activity);
                assertTrue("Launcher handles animation toggle",activity.onOptionsItemSelected(toggle));
                assertEquals(!previous,toggle.isChecked());
                assertEquals(!previous,FullscreenBubbleService.miniatureAnimationsEnabled(activity));
                assertTrue(activity.onOptionsItemSelected(toggle));
                assertEquals(previous,toggle.isChecked());
                assertEquals(previousDuration,FullscreenPresentation.motionDuration(activity));
                android.view.MenuItem style=menu.getMenu().findItem(fr.neamar.kiss.R.id.floating_minimize_style);
                assertNotNull("Floating window style is missing in launcher menu",style);
                assertTrue(activity.onOptionsItemSelected(style));
            });
            boolean selected=false;
            long choiceEnd=SystemClock.elapsedRealtime()+5000;
            while(!selected&&SystemClock.elapsedRealtime()<choiceEnd){
                android.view.accessibility.AccessibilityNodeInfo root=ui.getRootInActiveWindow();
                if(root!=null){
                    for(android.view.accessibility.AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByText(app.getString(fr.neamar.kiss.R.string.floating_style_live))){
                        if(node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)){selected=true;break;}
                        android.view.accessibility.AccessibilityNodeInfo parent=node.getParent();
                        if(parent!=null&&parent.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)){selected=true;break;}
                    }
                }
                if(!selected)SystemClock.sleep(100);
            }
            assertTrue("Select live miniature using launcher menu",selected);
            assertTrue(FreeformMinimizeStyle.live(app));
            scenario.onActivity(activity->assertTrue(FreeformOverlayService.prepare(activity)));
            shell("am force-stop "+PKG);
            shell("am start -W --windowingMode 5 -n "+COMPONENT);
            JSONObject original=task(await("original fixture",d->task(d)!=null));
            id=original.getInt("id");
            String pid=shell("pidof "+PKG).trim().split("\\s+")[0];
            assertEquals(FreeformOverlayService.OPEN_VERIFIED,FreeformOverlayService.openManaged(app,ComponentName.unflattenFromString(COMPONENT)));
            JSONObject parked=task(await("same task hosted on live display",d->task(d)!=null&&task(d).getInt("id")==id&&task(d).getInt("display")>0));
            int display=parked.getInt("display");
            assertEquals("Live display must contain a fullscreen app, not nested freeform",1,parked.getInt("mode"));
            NativeTaskClient.Task live=null;
            for(NativeTaskClient.Task row:new NativeTaskClient(app).list(false))if(row.id==id)live=row;
            assertNotNull(live);
            android.util.Size size=LiveBubbleDisplays.previewSize(live);assertNotNull(size);
            Rect expanded=liveOverlay(false);
            livePixels("live-expanded.png",liveTexture(expanded,false,size));
            String liveActivity=activityState(id,display,0);
            shell("logcat -c");
            Rect texture=liveTexture(expanded,false,size);
            tap(texture.centerX(),texture.centerY());
            // Submit another touch immediately instead of running a privileged task snapshot
            // between taps; verify the two actual target callbacks below.
            tap(texture.centerX(),texture.centerY());
            long repeatEnd=SystemClock.elapsedRealtime()+2500;
            String tapMarker="tap "+id+" "+display;
            String openMarker="open task="+id;
            String touchLogs="";
            do{
                touchLogs=shell("logcat -d -s SmartMiniFixture:I SmartLiveInput:I");
                if(touchLogs.split(java.util.regex.Pattern.quote(tapMarker),-1).length>=3)break;
                SystemClock.sleep(60);
            }while(SystemClock.elapsedRealtime()<repeatEnd);
            assertTrue("Consecutive touches reached the same live task",touchLogs.split(java.util.regex.Pattern.quote(tapMarker),-1).length>=3);
            assertEquals("No app_process restart for immediate repeat touch",2,touchLogs.split(java.util.regex.Pattern.quote(openMarker),-1).length);
            tap(expanded.right-dp(87),expanded.top+dp(20));
            Rect mini=liveOverlay(true);
            livePixels("live-miniature.png",liveTexture(mini,true,size));
            playingWhileBubbled(id);
            assertEquals(display,task(state()).getInt("display"));
            assertEquals(pid,shell("pidof "+PKG).trim().split("\\s+")[0]);
            int delta=mini.centerX()>usable.centerX()?-dp(30):dp(30);
            motion(MotionEvent.ACTION_DOWN,mini.centerX(),mini.centerY());
            motion(MotionEvent.ACTION_MOVE,mini.centerX()+delta,mini.centerY()+dp(30));
            motion(MotionEvent.ACTION_UP,mini.centerX()+delta,mini.centerY()+dp(30));
            Rect moved=liveOverlay(true);
            assertTrue("Miniature moves without replacing app",Math.abs(moved.left-mini.left)>=dp(15));
            tap(moved.centerX(),moved.centerY());
            Rect restored=liveOverlay(false);
            assertTrue("Previous size and position restored",FreeformGeometry.near(expanded,restored,dp(5)));
            livePixels("live-restored.png",liveTexture(restored,false,size));
            for(int cycle=0;cycle<2;cycle++){
                tap(restored.right-dp(87),restored.top+dp(20));
                Rect small=liveOverlay(true);tap(small.centerX(),small.centerY());restored=liveOverlay(false);
                assertEquals("Minimize/restore never changes display",display,task(state()).getInt("display"));
                assertEquals("Minimize/restore never changes PID",pid,shell("pidof "+PKG).trim().split("\\s+")[0]);
            }
            livePixels("live-repeated.png",liveTexture(restored,false,size));
            assertEquals("Same-display live miniature never recreates its Activity",liveActivity,activityState(id,display,0));
            long liveMaximizeStarted=SystemClock.elapsedRealtime();
            // Maximize and return to the selected presentation, without a duplicate task.
            tap(restored.right-dp(53),restored.top+dp(20));
            await("same task becomes fullscreen on phone",d->task(d)!=null&&task(d).getInt("id")==id
                    &&task(d).getInt("display")==0&&task(d).getInt("mode")==1&&task(d).getBoolean("visible"));
            livePixels("live-maximized.png",usable);
            assertEquals("Live window maximize retains Activity",liveActivity,activityState(id,0,liveMaximizeStarted));
            Rect fullscreenRestore=decoration(await("restore control on fullscreen live session",d->decoration(d,"restore")!=null),"restore");
            long liveReturnStarted=SystemClock.elapsedRealtime();
            tap(fullscreenRestore.centerX(),fullscreenRestore.centerY());
            restored=liveOverlay(false);
            assertTrue("Live presentation retained after maximizing",FreeformGeometry.near(expanded,restored,dp(5)));
            assertEquals("Same PID after maximize and restore",pid,shell("pidof "+PKG).trim().split("\\s+")[0]);
            livePixels("live-after-maximize.png",liveTexture(restored,false,size));
            assertEquals("Live window return retains Activity",liveActivity,activityState(id,display,liveReturnStarted));
            // Home after maximizing must return this exact managed task to a miniature.
            tap(restored.right-dp(53),restored.top+dp(20));
            await("fullscreen before actual Home",d->task(d)!=null&&task(d).getInt("id")==id
                    &&task(d).getInt("display")==0&&task(d).getInt("mode")==1&&task(d).getBoolean("focused"));
            long homeStart=SystemClock.elapsedRealtime();
            shell("input keyevent KEYCODE_HOME");
            Rect homeMini=liveOverlay(true);
            assertEquals("Home retains task",id,task(state()).getInt("id"));
            assertEquals("Home retains Activity",liveActivity,activityState(id,display,homeStart));
            tap(homeMini.centerX(),homeMini.centerY());
            restored=liveOverlay(false);
            assertTrue("Home restores last size",FreeformGeometry.near(expanded,restored,dp(5)));
            // The close button is in the same integrated window container.
            tap(restored.right-dp(19),restored.top+dp(20));
            await("close removes only selected live task",d->task(d)==null);

            // Regression: a session registered in icon mode before the preference
            // change must not silently continue minimizing to an icon.
            FreeformMinimizeStyle.set(app,false);
            // Real Home can recreate the original ActivityScenario's activity.
            // Reacquire the currently resumed Home, not the destroyed test handle.
            try(ActivityScenario<MainActivity> currentHome=ActivityScenario.launch(MainActivity.class)){
                currentHome.onActivity(activity->assertTrue(FreeformOverlayService.prepare(activity)));
                shell("am start -W --windowingMode 5 -n "+COMPONENT);
            id=task(await("new native task before style change",d->task(d)!=null)).getInt("id");
            assertEquals(FreeformOverlayService.OPEN_VERIFIED,FreeformOverlayService.openManaged(app,ComponentName.unflattenFromString(COMPONENT)));
            Rect nativeTitle=decoration(await("native window before changing style",this::attached),"title");
            FreeformMinimizeStyle.set(app,true);
            tap(nativeTitle.right-dp(100),nativeTitle.centerY());
            Rect converted=liveOverlay(true);
            NativeTaskClient.Task convertedTask=null;
            for(NativeTaskClient.Task row:new NativeTaskClient(app).list(false))if(row.id==id)convertedTask=row;
            assertNotNull(convertedTask);
            android.util.Size convertedSize=LiveBubbleDisplays.previewSize(convertedTask);
            assertNotNull("Existing task now owns a live display",convertedSize);
            livePixels("live-existing-session.png",liveTexture(converted,true,convertedSize));
            assertNull("No icon bubble for converted task",decoration(state(),"bubble"));
            tap(converted.centerX(),converted.centerY());
            Rect convertedExpanded=liveOverlay(false);
            livePixels("live-existing-restored.png",liveTexture(convertedExpanded,false,convertedSize));
            tap(convertedExpanded.right-dp(19),convertedExpanded.top+dp(20));
            await("converted task closes",d->task(d)==null);
            }
        }finally{
            try{shell("am force-stop "+PKG);}catch(IOException ignored){}
            app.stopService(new android.content.Intent(app,FreeformOverlayService.class));
            instrumentation.waitForIdleSync();
            FreeformTestTransport.install(null);
            prefs.edit().putBoolean("root-mode",previousRoot).commit();
            FreeformMinimizeStyle.set(app,previousLive);
        }
    }

    private void tapKeyboardKey(String label) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Rect> target = new java.util.concurrent.atomic.AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 4000;
        do {
            instrumentation.runOnMainSync(() -> {
                try {
                    java.lang.ref.WeakReference<?> ref = (java.lang.ref.WeakReference<?>) fieldValue(FreeformOverlayService.class, "active");
                    java.util.Map<?, ?> windows = (java.util.Map<?, ?>) fieldValue(ref.get(), "miniatures");
                    android.view.ViewGroup keyboard = (android.view.ViewGroup) fieldValue(windows.get(id), "keyboardPanel");
                    for (int i = 0; i < keyboard.getChildCount(); i++) {
                        android.view.ViewGroup row = (android.view.ViewGroup) keyboard.getChildAt(i);
                        for (int j = 0; j < row.getChildCount(); j++) {
                            android.widget.TextView key = (android.widget.TextView) row.getChildAt(j);
                            if (!label.contentEquals(key.getText())) continue;
                            Rect rect = new Rect();
                            if (key.isShown() && key.getWidth() > 0) {
                                int[] xy = new int[2];
                                key.getLocationOnScreen(xy);
                                rect.set(xy[0], xy[1], xy[0] + key.getWidth(), xy[1] + key.getHeight());
                                target.set(rect);
                            }
                        }
                    }
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
            });
            if (target.get() == null) SystemClock.sleep(70);
        } while (target.get() == null && SystemClock.elapsedRealtime() < deadline);
        assertNotNull("Visible live keyboard key " + label, target.get());
        tap(target.get().centerX(), target.get().centerY());
    }

    @Test public void keyboardAndHorizontalResizeKeepTheSameLiveWindow() throws Exception {
        SharedPreferences prefs=PreferenceManager.getDefaultSharedPreferences(app);
        boolean oldRoot=prefs.getBoolean("root-mode",false),oldLive=FreeformMinimizeStyle.live(app);
        assertTrue(prefs.edit().putBoolean("root-mode",true).commit());
        FreeformMinimizeStyle.set(app,true);installRootTransport();
        android.accessibilityservice.AccessibilityServiceInfo info=ui.getServiceInfo();
        int oldFlags=info.flags;
        info.flags|=android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ui.setServiceInfo(info);
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            usable=area();
            scenario.onActivity(activity->assertTrue(FreeformOverlayService.prepare(activity)));
            shell("am force-stop "+PKG);
            shell("am start -W --windowingMode 5 -n "+COMPONENT+" --ez keyboard_fixture true");
            id=task(await("keyboard fixture exists",d->task(d)!=null)).getInt("id");
            assertEquals(FreeformOverlayService.OPEN_VERIFIED,FreeformOverlayService.openManaged(app,ComponentName.unflattenFromString(COMPONENT)));
            Rect live=liveOverlay(false);
            JSONObject original=task(await("same task on virtual display",d->task(d)!=null && task(d).getInt("display")>0));
            int display=original.getInt("display");
            android.util.Size source=null;
            for (NativeTaskClient.Task row : new NativeTaskClient(app).list(false))
                if (row.id==id) source=LiveBubbleDisplays.previewSize(row);
            assertNotNull(source);
            // Wait for the actual editor coordinates on the virtual display and
            // use the same input mapping as the expanded preview.
            String editorPattern = "editor " + id + " " + display + " (\\d+) (\\d+) (\\d+) (\\d+)";
            Rect editor = null;
            long editorDeadline = SystemClock.elapsedRealtime() + 8000;
            do {
                java.util.regex.Matcher geometry = java.util.regex.Pattern.compile(editorPattern)
                        .matcher(shell("logcat -d -s SmartImeFixture:I"));
                while (geometry.find()) editor = new Rect(Integer.parseInt(geometry.group(1)),
                        Integer.parseInt(geometry.group(2)), Integer.parseInt(geometry.group(3)),
                        Integer.parseInt(geometry.group(4)));
                if (editor == null) SystemClock.sleep(100);
            } while (editor == null && SystemClock.elapsedRealtime() < editorDeadline);
            assertNotNull("The live app editor is laid out", editor);
            Rect preview = new Rect(live);
            preview.inset(dp(2), dp(2));
            preview.top += dp(36);
            tap(preview.left + preview.width() * editor.centerX() / source.getWidth(),
                    preview.top + preview.height() * editor.centerY() / source.getHeight());
            SystemClock.sleep(500);
            tap(live.right-dp(148),live.top+dp(20));
            await("keyboard leaves original task on the live display",d->task(d)!=null
                    &&task(d).getInt("id")==id&&task(d).getInt("display")==display);
            for (char character : "keyboard233".toCharArray()) {
                if (character == '2') tapKeyboardKey("123");
                tapKeyboardKey(String.valueOf(character));
            }
            long typedEnd=SystemClock.elapsedRealtime()+5000;
            boolean typed=false;
            do{
                typed=shell("logcat -d -s SmartImeFixture:I").contains("verified "+id);
                if(!typed)SystemClock.sleep(100);
            }while(!typed&&SystemClock.elapsedRealtime()<typedEnd);
            assertTrue("Text reached the same floating task. "
                    + shell("logcat -d -s SmartMini:V SmartImeFixture:V SmartLiveInput:V InputDispatcher:W"),typed);
            tap(live.right-dp(148),live.top+dp(20));
            await("task is still live after keyboard dismissal",d->task(d)!=null
                    &&task(d).getInt("id")==id&&task(d).getInt("display")==display);
            Rect before = liveOverlay(false);
            int dx = before.right + dp(28) < usable.right ? dp(28) : -dp(28);
            Rect grip = new Rect();
            instrumentation.runOnMainSync(() -> {
                try {
                    java.lang.ref.WeakReference<?> ref = (java.lang.ref.WeakReference<?>) fieldValue(FreeformOverlayService.class, "active");
                    java.util.Map<?, ?> windows = (java.util.Map<?, ?>) fieldValue(ref.get(), "miniatures");
                    android.view.View view = (android.view.View) fieldValue(windows.get(id), "grip");
                    int[] xy = new int[2];
                    view.getLocationOnScreen(xy);
                    grip.set(xy[0], xy[1], xy[0] + view.getWidth(), xy[1] + view.getHeight());
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
            });
            assertFalse("Live resize handle is laid out", grip.isEmpty());
            motion(MotionEvent.ACTION_DOWN, grip.centerX(), grip.centerY());
            SystemClock.sleep(80);
            motion(MotionEvent.ACTION_MOVE, grip.centerX()+dx, grip.centerY());
            SystemClock.sleep(120);
            motion(MotionEvent.ACTION_UP, grip.centerX()+dx, grip.centerY());
            long end = SystemClock.elapsedRealtime() + 5000;
            Rect after = before;
            while (after.width() == before.width() && SystemClock.elapsedRealtime() < end) {
                SystemClock.sleep(100);
                after = liveOverlay(false);
            }
            assertTrue("Horizontal-only gesture changes width", Math.abs(after.width()-before.width()) > dp(12));
            assertEquals("Horizontal-only gesture preserves height",before.height(),after.height());
        }finally{
            shell("am force-stop "+PKG);app.stopService(new android.content.Intent(app,FreeformOverlayService.class));
            instrumentation.waitForIdleSync();FreeformTestTransport.install(null);
            prefs.edit().putBoolean("root-mode",oldRoot).commit();FreeformMinimizeStyle.set(app,oldLive);
            info.flags=oldFlags;ui.setServiceInfo(info);
        }
    }

    @Test public void actualGestureKeepsAppAndControlsTogetherAndMaximizes() throws Exception {
        assertEquals("Root test transport is not available", "0", shell("su 0 id -u").trim());
        assertTrue("Overlay app-op not granted in isolated emulator", Settings.canDrawOverlays(app));
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app);
        boolean previousRoot = prefs.getBoolean("root-mode", false);
        assertTrue(prefs.edit().putBoolean("root-mode", true).commit());
        installRootTransport();
        boolean previousLive=FreeformMinimizeStyle.live(app);
        FreeformMinimizeStyle.set(app,false);
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            usable = area();
            assertFalse(usable.isEmpty());
            scenario.onActivity(activity -> assertTrue("Managed foreground service did not start",
                    FreeformOverlayService.prepare(activity)));
            shell("am force-stop " + PKG);
            String launch = shell("am start -W --windowingMode 5 -n " + COMPONENT);
            assertFalse(launch, launch.contains("Error"));
            JSONObject opened = await("fixture must actually be freeform", doc -> {
                JSONObject t = task(doc);
                return t != null && t.getInt("mode") == 5 && !frame(t).isEmpty();
            });
            id = task(opened).getInt("id");
            assertEquals("New centered geometry must be verified", FreeformOverlayService.OPEN_VERIFIED,
                    FreeformOverlayService.openManaged(app, ComponentName.unflattenFromString(COMPONENT)));
            Rect expected = FreeformGeometry.center(FreeformGeometry.contentArea(usable, dp(40)));
            JSONObject ready = await("centered app and attached decorations", doc ->
                    attached(doc) && FreeformGeometry.near(frame(task(doc)),expected,dp(10)));
            Rect initial = frame(task(ready));
            assertTrue("Initial popup must reserve caption space", FreeformGeometry.contentArea(usable, dp(40)).contains(initial));
            assertTrue("New popup should be centered", FreeformGeometry.near(initial, expected, dp(10)));
            settledEvidence("initial.png", initial);

            Rect title = decoration(ready, "title");
            int x = title.left + Math.min(dp(46), title.width()/4), y = title.centerY();
            int dx = Math.min(dp(34), usable.right - initial.right - dp(4));
            if (dx < dp(15)) dx = -Math.min(dp(34), initial.left - usable.left - dp(4));
            final int dragX = dx;
            assertTrue(Math.abs(dragX) >= dp(10));
            motion(MotionEvent.ACTION_DOWN, x, y);
            motion(MotionEvent.ACTION_MOVE, x + dragX, y);
            JSONObject moving;
            try {
                moving = await("app and both controls must move BEFORE ACTION_UP", doc ->
                        attached(doc) && Math.abs(frame(task(doc)).left - initial.left) >= Math.abs(dragX)/2);
                settledEvidence("mid-drag.png", frame(task(moving)));
            } finally { motion(MotionEvent.ACTION_UP, x + dragX, y); }
            JSONObject moved = await("final aligned drag", doc ->
                    attached(doc) && Math.abs(frame(task(doc)).left - initial.left) >= Math.abs(dragX)/2);
            Rect preResize = frame(task(moved)), handle = decoration(moved, "corner");
            SystemClock.sleep(1300);
            int rx = handle.centerX(), ry = handle.centerY(), shrink = dp(35);
            motion(MotionEvent.ACTION_DOWN, rx, ry);
            motion(MotionEvent.ACTION_MOVE, rx - shrink, ry - shrink);
            try {
                JSONObject resized = await("app and corner must resize BEFORE ACTION_UP", doc ->
                        attached(doc) && frame(task(doc)).width() < preResize.width() - dp(15));
                settledEvidence("mid-resize.png", frame(task(resized)));
            } finally { motion(MotionEvent.ACTION_UP, rx - shrink, ry - shrink); }
            JSONObject resized = await("final aligned resize", doc ->
                    attached(doc) && frame(task(doc)).width() < preResize.width() - dp(15));
            Rect saved = frame(task(resized));
            SystemClock.sleep(1300);
            title = decoration(resized, "title");
            title = decoration(await("current title at maximize tap", this::attached), "title");
            tap(title.right - dp(60), title.centerY());
            JSONObject full = await("normal fullscreen surface with no detached title or corner", doc -> {
                JSONObject t = task(doc);
                return t != null && t.getInt("id") == id && t.getInt("mode") == 1
                        && FreeformGeometry.fullscreen(frame(t), usable, dp(8))
                        && decoration(doc, "title") == null && decoration(doc, "corner") == null
                        && decoration(doc, "restore") != null;
            });
            settledEvidence("fullscreen.png", usable);
            Rect restore = decoration(full, "restore");
            tap(restore.centerX(), restore.centerY());
            JSONObject restored = await("same task restored with previous geometry", doc ->
                    attached(doc) && FreeformGeometry.near(frame(task(doc)), saved, dp(8)));
            settledEvidence("restored-from-fullscreen.png", saved);
            // The icon presentation must also work after maximizing and pressing real Home.
            Rect maximizeAgain=decoration(restored,"title");
            tap(maximizeAgain.right-dp(60),maximizeAgain.centerY());
            await("native maximized before Home",d->task(d)!=null&&task(d).getInt("id")==id
                    &&task(d).getInt("mode")==1&&task(d).getBoolean("focused"));
            shell("input keyevent KEYCODE_HOME");
            JSONObject homeBubble=await("Home returns native maximized task to its icon",d->task(d)!=null
                    &&task(d).getInt("id")==id&&task(d).getInt("display")>0&&decoration(d,"bubble")!=null);
            Rect homeIcon=decoration(homeBubble,"bubble");
            tap(homeIcon.centerX(),homeIcon.centerY());
            restored=await("Home icon restores previous popup",d->attached(d)
                    &&FreeformGeometry.near(frame(task(d)),saved,dp(8)));
            title = decoration(restored, "title");
            SystemClock.sleep(900);
            title = decoration(await("current title at minimize tap", this::attached), "title");
            tap(title.right - dp(100), title.centerY());
            JSONObject minimized = await("real minimized bubble and no detached decorations", doc ->
                    task(doc) != null && task(doc).getInt("id") == id && task(doc).getInt("display")>0
                            && decoration(doc, "bubble") != null && decoration(doc, "title") == null
                            && decoration(doc, "corner") == null);
            playingWhileBubbled(id);
            Rect bubble = decoration(minimized, "bubble");
            int bx = bubble.centerX(), by = bubble.centerY(), mx = bx > usable.centerX() ? -dp(38) : dp(38);
            motion(MotionEvent.ACTION_DOWN, bx, by);
            motion(MotionEvent.ACTION_MOVE, bx + mx, by);
            motion(MotionEvent.ACTION_UP, bx + mx, by);
            JSONObject bubbleMoved = await("bubble really moves on the display", doc -> {
                Rect now = decoration(doc, "bubble");
                return now != null && Math.abs(now.centerX() - bx) >= dp(20);
            });
            evidence("bubble.png", usable, false);
            Rect movedBubble = decoration(bubbleMoved, "bubble");
            SystemClock.sleep(900);
            longPressMenu(movedBubble);
            tap(movedBubble.centerX(),movedBubble.centerY());
            await("single tap after long press restores the same task", d -> attached(d) && decoration(d,"bubble") == null);
            settledEvidence("restored-after-tap.png",saved);
            Rect titleAgain = decoration(state(),"title");
            assertNotNull(titleAgain);
            tap(titleAgain.right - dp(100),titleAgain.centerY());
            JSONObject minimizedAgain = await("minimized again", d -> decoration(d,"bubble") != null);
            Rect action=longPressMenu(decoration(minimizedAgain,"bubble"));
            tap(action.centerX(),action.top+action.height()/8);
            await("bubble restores the same popup, not a duplicate", doc ->
                    attached(doc) && decoration(doc, "bubble") == null
                            && FreeformGeometry.near(frame(task(doc)), saved, dp(8)));
            settledEvidence("restored.png", saved);

            // Exercise a second immediate cycle without an arbitrary settling sleep.
            Rect quickTitle = decoration(await("current title for repeated cycle", this::attached), "title");
            tap(quickTitle.right - dp(100), quickTitle.centerY());
            JSONObject quickBubble = await("same task minimized again without stale controls", doc ->
                    task(doc) != null && task(doc).getInt("id") == id && task(doc).getInt("display") > 0
                            && decoration(doc, "bubble") != null && decoration(doc, "title") == null
                            && decoration(doc, "corner") == null);
            Rect quick = decoration(quickBubble, "bubble");
            long restoreStarted = SystemClock.elapsedRealtime();
            tap(quick.centerX(), quick.centerY());
            await("same task returns without duplicate bubble", doc -> attached(doc)
                    && task(doc).getInt("id") == id && decoration(doc, "bubble") == null);
            settledEvidence("restored-repeated.png", saved);
            long restoreElapsed = SystemClock.elapsedRealtime() - restoreStarted;
            android.util.Log.i("SmartSFreeform220", "Repeated bubble restore including pixel verification: "
                    + restoreElapsed + "ms");
            assertTrue("Repeated restore must complete before the 10-second draw timeout",
                    restoreElapsed < 10000L);

            // A real display rotation changes the coordinate space. Re-read usable bounds
            // from the rotated display and verify that the same task's title/corner follow it.
            assertTrue("Rotate the actual emulator display", ui.setRotation(UiAutomation.ROTATION_FREEZE_90));
            long rotationDeadline = SystemClock.elapsedRealtime() + 10000L;
            do {
                usable = area();
                if (usable.width() > usable.height()) break;
                SystemClock.sleep(150);
            } while (SystemClock.elapsedRealtime() < rotationDeadline);
            assertTrue("Display must actually rotate to landscape", usable.width() > usable.height());
            JSONObject rotated = await("rotation reattaches controls to same task in usable display", doc ->
                    attached(doc) && usable.contains(frame(task(doc)))
                            && usable.contains(decoration(doc, "title"))
                            && usable.contains(decoration(doc, "corner")));
            settledEvidence("rotated.png", frame(task(rotated)));
            shell("input keyevent KEYCODE_HOME");
            SystemClock.sleep(1500);
            JSONObject home = await("same floating window and controls above Home", this::attached);
            settledEvidence("above-home.png", frame(task(home)));
            String settings = shell("am start -W --windowingMode 1 -n com.tbzmike.shortcutfixture.icebox/com.tbzmike.shortcutfixture.FixtureFreeformActivity");
            assertTrue(settings, settings.contains("Status: ok"));
            SystemClock.sleep(1500);
            JSONObject overApp = await("same floating window and controls above the second fullscreen app", this::attached);
            settledEvidence("above-fullscreen.png", frame(task(overApp)));
            Rect closeTitle = decoration(overApp, "title");
            shell("logcat -c");
            tap(closeTitle.right - dp(140), closeTitle.centerY());
            await("Back delivered to exact floating fixture above the second fullscreen app", doc ->
                    attached(doc) && shell("logcat -d -s FreeformFixture:I").contains("Back received in task " + id));
            closeTitle = decoration(await("controls still attached after Back", this::attached), "title");
            tap(closeTitle.right - dp(20), closeTitle.centerY());
            await("explicit X closes the task", doc -> task(doc) == null);
            for (String pkg : new String[]{PKG,"com.tbzmike.shortcutfixture.icebox"}) {
                ComponentName comp=new ComponentName(pkg,"com.tbzmike.shortcutfixture.FixtureFreeformActivity");
                shell("am start -W --windowingMode 5 -n " + comp.flattenToString());
                assertEquals(FreeformOverlayService.OPEN_VERIFIED,FreeformOverlayService.openManaged(app,comp));
                NativeTaskClient.Task target=null;
                for (NativeTaskClient.Task item:new NativeTaskClient(app).list()) if (item.pkg.equals(pkg)) target=item;
                assertNotNull(target);
                assertTrue(FreeformSession.operate(app,target.id,target.component,"minimize",null,usable));
            }
            verifyExpandedMemberTap("windows");
            dropFolder("windows");
            await("both minimized windows closed", doc -> task(doc)==null && !doc.getJSONArray("tasks").toString().contains("com.tbzmike.shortcutfixture.icebox"));
            checkFullscreenSwitching();
        } finally {
            ui.setRotation(UiAutomation.ROTATION_FREEZE_0);
            ui.setRotation(UiAutomation.ROTATION_UNFREEZE);
            try { shell("am force-stop " + PKG); } catch (IOException ignored) { }
            // Stop the actual service while test transport is still installed.
            app.stopService(new android.content.Intent(app, FreeformOverlayService.class));
            instrumentation.waitForIdleSync();
            FreeformTestTransport.install(null);
            prefs.edit().putBoolean("root-mode", previousRoot).commit();
            FreeformMinimizeStyle.set(app,previousLive);
        }
    }
}
