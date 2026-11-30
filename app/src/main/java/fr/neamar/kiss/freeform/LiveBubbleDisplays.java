package fr.neamar.kiss.freeform;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import androidx.annotation.RequiresApi;
import java.util.*;

/** A real display per bubbled task permits Android multi-resume without taking phone input focus.
 * The surface consumer discards buffers; it never maps, copies, records or exports pixels. */
@RequiresApi(35)
final class LiveBubbleDisplays {
    private static final Map<Integer, Lease> active=new HashMap<>();
    private static HandlerThread buffers;
    private static int retiring;
    // The display ID is deliberately reused across transfers. Use a distinct
    // generation to reject a snapshot that started before the most recent park.
    private static long nextGeneration;
    private static final class Lease {
        final VirtualDisplay display;
        final ImageReader surface;
        final int width, height;
        android.view.Surface preview;
        String family;
        final String component;
        boolean parked = true;
        boolean configPinned;
        long generation=++nextGeneration;
        int missingReads;
        Lease(VirtualDisplay d,ImageReader s,String f,String c,int w,int h){display=d;surface=s;family=f;component=c;width=w;height=h;}
        void release(){try { display.release(); } finally {surface.close();}}
    }
    private static boolean liveFamily(String family) { return "live".equals(family) || "fullscreen-live".equals(family); }
    static synchronized boolean park(Context app,NativeTaskClient client,NativeTaskClient.Task t,String family) {
        Lease existing = active.get(t.id);
        if (existing != null) {
            if (!existing.component.equals(t.component)) {
                release(t.id);
            } else {
                int destination = existing.display.getDisplay().getDisplayId();
                if (t.display == destination) {
                    if (liveFamily(family) && !liveFamily(existing.family)
                            && !client.moveToBubble(t,destination,family)) return false;
                    existing.family=family; existing.parked=true; existing.missingReads=0;
                    BubbleProcessPriority.hold(app,t); return true;
                }
                if (t.display != 0) return false;
                // Keep the same display container for this task's lifetime.
                // Destroying its old display after reparent can detach the task
                // leash on Android 16, even while WindowManager reports HAS_DRAWN.
                existing.generation=++nextGeneration;
                if (!client.moveToBubble(t,destination,family)) {
                    // An uncertain transfer can still have applied the override.
                    existing.configPinned|=client.parkedConfigPinned()||t.mode==1;
                    return false;
                }
                existing.configPinned=client.parkedConfigPinned();
                existing.family=family;
                existing.parked=true;
                existing.missingReads=0;
                BubbleProcessPriority.hold(app,t);
                return true;
            }
        }
        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
        android.view.Display phone = app.getSystemService(DisplayManager.class).getDisplay(0);
        if (phone == null) return false;
        // Match the phone's pixel size and density. Half-resolution displays
        // force the app through a second configuration and surface crop change.
        phone.getRealMetrics(metrics);
        int w = metrics.widthPixels, h = metrics.heightPixels;
        if (w <= 0 || h <= 0) return false;
        ImageReader surface=null; VirtualDisplay display=null;
        try {
            if(buffers==null){ buffers=new HandlerThread("Bubble surfaces");buffers.start(); }
            surface=ImageReader.newInstance(w,h,ImageFormat.PRIVATE,2,HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
            surface.setOnImageAvailableListener(r->{
                try(Image frame=r.acquireLatestImage()){ /* Release to keep the app's surface flowing. */ }
                catch(IllegalStateException closed){ /* Display was released. */ }
            },new Handler(buffers.getLooper()));
            VirtualDisplayConfig config=new VirtualDisplayConfig.Builder("Smart S live task "+t.id,w,h,metrics.densityDpi)
                    .setRequestedRefreshRate(liveFamily(family) ? 60f : 15f).setSurface(surface.getSurface())
                    .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
                    .build();
            display=app.getSystemService(DisplayManager.class).createVirtualDisplay(config);
            if(display==null)return false;
            int destination=display.getDisplay().getDisplayId();
            boolean moved=client.moveToBubble(t,destination,family);
            if(!moved){
                // Never destroy a producer while an uncertain transfer still owns it.
                List<NativeTaskClient.Task> current=client.list(false);
                if(current==null || current.stream().anyMatch(row->row.id==t.id
                        && row.component.equals(t.component)&&row.display==destination)){
                    Lease uncertain=new Lease(display,surface,family,t.component,w,h);
                    uncertain.configPinned=client.parkedConfigPinned()||t.mode==1;
                    active.put(t.id,uncertain);
                    display=null;surface=null;
                    BubbleProcessPriority.hold(app,t);
                }
                return false;
            }
            Lease lease=new Lease(display,surface,family,t.component,w,h);
            lease.configPinned=client.parkedConfigPinned();
            active.put(t.id,lease); display=null;surface=null;
            BubbleProcessPriority.hold(app, t);
            return true;
        } catch(RuntimeException unavailable){return false;}
        finally {
            if(display!=null)display.release();
            if(surface!=null)surface.close();
            stopIdleThread();
        }
    }
    // Render only the selected task's own virtual display, never the phone's screen.
    static synchronized android.util.Size previewSize(NativeTaskClient.Task task) {
        Lease lease=active.get(task.id);
        if (lease==null || !liveFamily(lease.family) || !lease.component.equals(task.component) || !lease.parked
                || task.display!=lease.display.getDisplay().getDisplayId()) return null;
        return new android.util.Size(lease.width,lease.height);
    }
    static synchronized boolean attachPreview(NativeTaskClient.Task task, android.view.Surface surface) {
        Lease lease=active.get(task.id);
        if (previewSize(task)==null || lease==null || !surface.isValid()) return false;
        try {
            lease.display.setSurface(surface);
            lease.preview=surface;
            return true;
        } catch (RuntimeException unavailable) { return false; }
    }
    static synchronized void detachPreview(int id, android.view.Surface surface) {
        Lease lease=active.get(id);
        if (lease==null || lease.preview!=surface) return;
        try { lease.display.setSurface(lease.surface.getSurface()); }
        catch (RuntimeException unavailable) { android.util.Log.w("SmartMini", "Display output unavailable", unavailable); }
        finally { lease.preview=null; }
    }
    static synchronized Map<Integer,Long> beforeRead(){
        Map<Integer,Long> ids=new HashMap<>();
        for(Map.Entry<Integer,Lease> e:active.entrySet())ids.put(e.getKey(),e.getValue().generation);
        return ids;
    }
    static synchronized long retainedGeneration(NativeTaskClient.Task task){
        Lease lease=active.get(task.id);
        return lease!=null&&lease.component.equals(task.component)&&lease.configPinned?lease.generation:0L;
    }
    static synchronized void configCleared(NativeTaskClient.Task task,long generation){
        Lease lease=active.get(task.id);
        if(lease!=null&&lease.generation==generation&&lease.component.equals(task.component))lease.configPinned=false;
    }
    static synchronized void reconcile(NativeTaskClient client,Map<Integer,Long> before, List<NativeTaskClient.Task> tasks, boolean withFrames) {
        // Identity snapshots can identify a closed task, but cannot confirm restoration.
        // Keep the display container while the task exists; no destruction based on
        // logical frame visibility alone (it did not prove the surface was attached).
        Set<Integer> seen = new HashSet<>();
        for (NativeTaskClient.Task t : tasks) {
            if (!before.containsKey(t.id)) continue;
            seen.add(t.id);
            Lease lease = active.get(t.id);
            if (lease == null || lease.generation != before.get(t.id)) continue;
            lease.missingReads = 0;
            // Recents or an external launch can return a task without our
            // restore command. Clear the scoped override once, using the same
            // existing worker and exact task identity, not a new monitor.
            if(t.display==0&&t.visible&&lease.configPinned&&lease.component.equals(t.component)){
                if(client.action("clearLiveConfig",t,null))lease.configPinned=false;
            }
            if (withFrames && t.display == 0 && t.visible && !t.frame.isEmpty() && lease.parked) {
                lease.parked=false;
                BubbleProcessPriority.drop(t.id);
            }
        }
        // Retire only after complete frame reads no longer contain the task.
        if (!withFrames) return;
        for (Map.Entry<Integer,Long> e : before.entrySet()) {
            if (seen.contains(e.getKey())) continue;
            Lease lease = active.get(e.getKey());
            if (lease != null && lease.generation == e.getValue()
                    && ++lease.missingReads >= 3) release(e.getKey());
        }
    }
    static synchronized void clearRetiredConfig(Context app,int id,String component){
        // A task may have acquired a new lease while the previous display was
        // retiring. Never reset a newer lease's resource configuration.
        if(!active.containsKey(id))new NativeTaskClient(app).clearReturnedConfig(id,component);
    }
    static synchronized void release(int id) { release(id,false); }
    private static synchronized void release(int id,boolean familyShutdown) {
        Lease lease = active.remove(id);
        if (lease != null) {
            BubbleProcessPriority.drop(id);
            // Shell may still animate the reparented surface on its former display.
            retiring++;
            new Handler(buffers.getLooper()).postDelayed(() -> {
                try { lease.release(); }
                finally {
                    if(familyShutdown&&lease.configPinned)
                        BubbleProcessPriority.clearRetiredConfig(id,lease.component);
                    synchronized (LiveBubbleDisplays.class) {
                        retiring--;
                        stopIdleThread();
                    }
                }
            }, 1800);
        }
        stopIdleThread();
    }
    static synchronized void releaseFamily(String family){
        for(int id:new ArrayList<>(active.keySet())) if(family.equals(active.get(id).family) || ("windows".equals(family) && "live".equals(active.get(id).family)) || ("fullscreen".equals(family) && "fullscreen-live".equals(active.get(id).family)))release(id,true);
    }
    private static void stopIdleThread(){if(active.isEmpty() && retiring == 0 && buffers!=null){buffers.quitSafely();buffers=null;}}
    private LiveBubbleDisplays(){}
}