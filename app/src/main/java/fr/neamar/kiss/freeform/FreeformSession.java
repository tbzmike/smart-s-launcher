package fr.neamar.kiss.freeform;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Rect;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.AtomicFile;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

import fr.neamar.kiss.KissApplication;

/**
 * One serialized registry of selected Android task IDs. Minimize recovery is written BEFORE
 * hiding a task. The journal lives in noBackupFilesDir and is scoped to this boot and profile.
 * All methods other than hasJournal run off the UI thread.
 */
@RequiresApi(35)
final class FreeformSession {
    private static final String FILE = "native-freeform-session.json";
    enum OpenResult { VERIFIED, REQUESTED_UNVERIFIED, AMBIGUOUS, FAILED }

    static final class Entry {
        final int id;
        final String component;
        final Rect popup;
        boolean minimized, liveWindow, temporarilyHidden;
        int missingReads;
        int bubbleX = -1, bubbleY = -1;
        Entry(int id, String component, Rect popup) {
            this.id = id; this.component = component; this.popup = new Rect(popup);
        }
        Entry(JSONObject row) throws org.json.JSONException {
            this(row.getInt("id"), row.getString("component"),
                    new Rect(row.getInt("l"), row.getInt("t"), row.getInt("r"), row.getInt("b")));
            minimized = row.getBoolean("minimized");
            liveWindow = row.optBoolean("liveWindow", false);
            temporarilyHidden=row.optBoolean("temporarilyHidden",false);
            missingReads = row.optInt("missingReads", 0);
            bubbleX = row.optInt("x", -1); bubbleY = row.optInt("y", -1);
        }
        JSONObject json() throws org.json.JSONException {
            return new JSONObject().put("id", id).put("component", component)
                    .put("l", popup.left).put("t", popup.top).put("r", popup.right).put("b", popup.bottom)
                    .put("minimized", minimized).put("liveWindow", liveWindow).put("temporarilyHidden",temporarilyHidden).put("missingReads", missingReads).put("x", bubbleX).put("y", bubbleY);
        }
    }

    static final class Snapshot {
        final List<NativeTaskClient.Task> tasks;
        final Map<Integer, Entry> entries;
        Snapshot(List<NativeTaskClient.Task> tasks, Map<Integer, Entry> entries) {
            this.tasks = tasks; this.entries = entries;
        }
    }

    static boolean hasJournal(Context context) {
        return new File(context.getNoBackupFilesDir(), FILE).exists()
                || new File(context.getNoBackupFilesDir(), FILE + ".bak").exists();
    }

    private static AtomicFile journal(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), FILE));
    }

    private static int boot(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), "boot_count", -1);
    }

    @Nullable private static Map<Integer, Entry> load(Context context) {
        Map<Integer, Entry> entries = new LinkedHashMap<>();
        if (!hasJournal(context)) return entries;
        try {
            JSONObject doc = new JSONObject(new String(journal(context).readFully(), StandardCharsets.UTF_8));
            if (boot(context) < 0 || doc.getInt("boot") != boot(context)
                    || doc.getInt("user") != NativeTaskClient.USER) {
                // Tasks cannot survive a real reboot. Never apply saved numeric IDs after it.
                if (boot(context) >= 0 && doc.getInt("boot") != boot(context)) {
                    journal(context).delete();
                    return entries;
                }
                return null;
            }
            JSONArray rows = doc.getJSONArray("entries");
            for (int i = 0; i < rows.length(); i++) {
                Entry entry = new Entry(rows.getJSONObject(i));
                entries.put(entry.id, entry);
            }
            return entries;
        } catch (Exception invalid) { return null; }
    }

    private static boolean save(Context context, Map<Integer, Entry> entries) {
        AtomicFile file = journal(context);
        FileOutputStream stream = null;
        try {
            if (entries.isEmpty()) { file.delete(); return true; }
            int boot = boot(context);
            if (boot < 0) return false;
            JSONArray rows = new JSONArray();
            for (Entry entry : entries.values()) rows.put(entry.json());
            JSONObject doc = new JSONObject().put("boot", boot)
                    .put("user", NativeTaskClient.USER).put("entries", rows);
            stream = file.startWrite();
            stream.write(doc.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(stream);
            return true;
        } catch (Exception error) {
            if (stream != null) file.failWrite(stream);
            return false;
        }
    }

    @Nullable private static NativeTaskClient.Task find(List<NativeTaskClient.Task> tasks, int id) {
        if (tasks == null) return null;
        for (NativeTaskClient.Task task : tasks) if (task.id == id) return task;
        return null;
    }

    @Nullable private static NativeTaskClient.Task exact(List<NativeTaskClient.Task> tasks, Entry entry) {
        NativeTaskClient.Task task = find(tasks, entry.id);
        return task != null && task.type == 1 && task.user == NativeTaskClient.USER
                && FreeformTaskPolicy.same(entry.id, entry.component, task.id, task.component)
                ? task : null;
    }

    private static int select(List<NativeTaskClient.Task> tasks, ComponentName component) {
        List<FreeformTaskPolicy.Candidate> candidates = new ArrayList<>();
        for (NativeTaskClient.Task task : tasks) {
            if (task.type == 1) candidates.add(new FreeformTaskPolicy.Candidate(
                    task.id, task.pkg, task.component));
        }
        return FreeformTaskPolicy.select(candidates, component.getPackageName(), component.flattenToString());
    }

    static Rect fit(Rect source, Rect area, int minimum) {
        return FreeformGeometry.fit(source, area, minimum);
    }

    private static android.content.SharedPreferences layouts(Context c){
        return androidx.preference.PreferenceManager.getDefaultSharedPreferences(c);
    }
    private static String layoutKey(String component){return "floating-layout:"+component;}
    static Rect defaultPopup(Context c,String component,Rect area){
        String raw=layouts(c).getString(layoutKey(component),null);
        if(raw!=null){Rect saved=Rect.unflattenFromString(raw);if(saved!=null&&!saved.isEmpty())return fit(saved,area,1);}
        return FreeformGeometry.center(area);
    }
    static void rememberPopup(Context c,Entry e){
        if(!e.popup.isEmpty())layouts(c).edit().putString(layoutKey(e.component),e.popup.flattenToString()).apply();
    }
    private static void restoreBubble(Context c,Entry e){
        String key=layoutKey(e.component);
        e.bubbleX=layouts(c).getInt(key+":x",-1);e.bubbleY=layouts(c).getInt(key+":y",-1);
    }
    private static void rememberBubble(Context c,Entry e){
        String key=layoutKey(e.component);
        layouts(c).edit().putInt(key+":x",e.bubbleX).putInt(key+":y",e.bubbleY).apply();
    }

    private static Rect popupArea(Context context, Rect area) {
        return FreeformGeometry.contentArea(area, Math.round(40 * context.getResources().getDisplayMetrics().density));
    }

    private static int tolerance(Context context) {
        return Math.max(8, Math.round(8 * context.getResources().getDisplayMetrics().density));
    }

    /** Reuse an existing exact task; never launch a second task if identity is ambiguous. */
    static synchronized OpenResult open(Context context, ComponentName component, Rect area, boolean register) {
        if (component.getPackageName().equals(context.getPackageName()) || area.isEmpty()) return OpenResult.FAILED;
        Map<Integer, Entry> entries = load(context);
        if (entries == null) return OpenResult.FAILED;
        NativeTaskClient client = new NativeTaskClient(context);
        List<NativeTaskClient.Task> tasks = client.list();
        if (tasks == null) return OpenResult.FAILED; // cannot safely deduplicate
        int id = select(tasks, component);
        if (id == FreeformTaskPolicy.AMBIGUOUS) return OpenResult.AMBIGUOUS;
        if (id == FreeformTaskPolicy.NONE) {
            if (!KissApplication.getApplication(context).getRootHandler().launchFreeform(
                    component.getPackageName(), component.getClassName(), NativeTaskClient.USER)) return OpenResult.FAILED;
            // One start request only. Observe asynchronous publication, never retry the launch.
            for (int attempt = 0; attempt < 4; attempt++) {
                if (attempt != 0) SystemClock.sleep(200L * attempt);
                tasks = client.list();
                if (tasks == null) continue;
                id = select(tasks, component);
                if (id == FreeformTaskPolicy.AMBIGUOUS) return OpenResult.REQUESTED_UNVERIFIED;
                NativeTaskClient.Task candidate = find(tasks, id);
                if (candidate != null && candidate.mode == 5 && candidate.visible
                        && !candidate.bounds.isEmpty()) {
                    if (!register) return OpenResult.VERIFIED;
                    Rect wanted = defaultPopup(context,candidate.component,popupArea(context, area));
                    Entry initial=new Entry(candidate.id,candidate.component,candidate.bounds);
                    restoreBubble(context,initial);entries.put(candidate.id,initial);
                    if(!save(context,entries))return OpenResult.REQUESTED_UNVERIFIED;
                    if (FreeformMinimizeStyle.live(context))
                        return startLive(context, client, candidate, entries, wanted);
                    NativeTaskClient.Task placed = null;
                    for (int placementAttempt = 0; placementAttempt < 2 && placed == null; placementAttempt++) {
                        if (client.action("resizePinned", candidate, wanted))
                            placed = awaitGeometry(client, candidate.id, candidate.component,
                                    5, wanted, tolerance(context), false);
                    }
                    if (placed == null) return OpenResult.REQUESTED_UNVERIFIED;
                    candidate = placed;
                    initial.popup.set(candidate.bounds);
                    boolean saved = save(context, entries);
                    return saved && FreeformGeometry.near(candidate.frame, wanted, tolerance(context))
                            ? OpenResult.VERIFIED : OpenResult.REQUESTED_UNVERIFIED;
                }
            }
            return OpenResult.REQUESTED_UNVERIFIED;
        }
        NativeTaskClient.Task task = find(tasks, id);
        if (task == null || (task.mode != 1 && task.mode != 5)) return OpenResult.FAILED;
        Entry entry = entries.get(id);
        if (entry != null && !FreeformTaskPolicy.same(entry.id, entry.component, task.id, task.component)) entry = null;
        Rect safe = popupArea(context, area);
        Rect popup = entry != null ? fit(entry.popup, safe, 1) : defaultPopup(context,task.component,safe);
        if(register&&entry==null&&task.mode==5&&task.visible&&!task.bounds.isEmpty()){
            Entry initial=new Entry(id,task.component,task.bounds);restoreBubble(context,initial);
            entries.put(id,initial);if(!save(context,entries))return OpenResult.REQUESTED_UNVERIFIED;
        }
        if (register && entry != null && entry.liveWindow && LiveBubbleDisplays.previewSize(task) != null) {
            entry.minimized = false;
            return save(context, entries) ? OpenResult.VERIFIED : OpenResult.REQUESTED_UNVERIFIED;
        }
        if (register && (FreeformMinimizeStyle.live(context)
                || (entry != null && entry.liveWindow && task.display == 0)))
            return startLive(context, client, task, entries, popup);
        boolean restoring = task.mode != 5 || (entry != null && entry.minimized) || !task.visible
                || (register && (entry == null || !safe.contains(task.bounds)));
        if (!restoring) {
            if (!client.action(register || entry != null ? "focusPinned" : "focus", task, null)) return OpenResult.FAILED;
        } else {
            if (!client.action(register || entry != null ? "restorePinned" : "restore", task, popup)) return OpenResult.FAILED;
        }
        NativeTaskClient.Task observed = restoring && register
                ? awaitGeometry(client, id, task.component, 5, popup, tolerance(context), false)
                : await(client, id, task.component, 5, true);
        if (restoring && register) {
            // A transient matching frame during launch is not enough. Repeat
            // native placement if the final observed geometry is not centered.
            for (int retry=0;retry<2;retry++) {
                if (observed != null) {
                    NativeTaskClient.Task settled=awaitGeometry(client,id,task.component,5,popup,tolerance(context),false);
                    if (settled!=null) { observed=settled; break; }
                    observed=null;
                }
                NativeTaskClient.Task current=find(client.list(false),id);
                if(current==null||!task.component.equals(current.component)||current.display!=0||current.mode!=5)break;
                if(client.action("resizePinned",current,popup))
                    observed=awaitGeometry(client,id,task.component,5,popup,tolerance(context),false);
            }
            if(observed==null)return OpenResult.REQUESTED_UNVERIFIED;
        } else if (observed == null && restoring) observed = await(client, id, task.component, 5, true);
        if (observed == null || observed.bounds.isEmpty()) return OpenResult.REQUESTED_UNVERIFIED;
        if (restoring && !popup.equals(observed.bounds) && client.action("resize", observed, popup)) {
            NativeTaskClient.Task resized = awaitGeometry(client, id, task.component, 5, popup,tolerance(context),false);
            if (resized != null && !resized.bounds.isEmpty()) observed = resized;
        }
        boolean exactBounds = !restoring || (popup.equals(observed.bounds)
                && (!register || FreeformGeometry.near(observed.frame, popup, tolerance(context))));
        Entry updated = new Entry(id, observed.component, observed.bounds);
        if (entry != null) { updated.bubbleX = entry.bubbleX; updated.bubbleY = entry.bubbleY; } else restoreBubble(context,updated);
        if (!register && entry == null) return exactBounds ? OpenResult.VERIFIED : OpenResult.REQUESTED_UNVERIFIED;
        entries.put(id, updated);
        return save(context, entries) && exactBounds ? OpenResult.VERIFIED : OpenResult.REQUESTED_UNVERIFIED;
    }

    private static OpenResult startLive(Context context, NativeTaskClient client, NativeTaskClient.Task task,
                                        Map<Integer, Entry> entries, Rect popup) {
        return startLive(context,client,task,entries,popup,false);
    }

    private static OpenResult startLive(Context context, NativeTaskClient client, NativeTaskClient.Task task,
                                        Map<Integer, Entry> entries, Rect popup, boolean minimized) {
        Entry prior = entries.get(task.id);
        Entry entry = new Entry(task.id, task.component, popup);
        if(prior!=null){entry.bubbleX=prior.bubbleX;entry.bubbleY=prior.bubbleY;}else restoreBubble(context,entry);
        entry.liveWindow = true;
        entry.minimized = minimized;
        entries.put(task.id, entry);
        if (!save(context, entries)) return OpenResult.FAILED;
        // The task is transferred only when entering this presentation mode, not
        // during miniature/expanded changes. Recovery is journaled before moving.
        if (LiveBubbleDisplays.park(context, client, task, "live"))
            return OpenResult.VERIFIED;
        NativeTaskClient.Task current = find(client.list(false), task.id);
        if (current != null && current.component.equals(task.component)) {
            if (current.display == 0) {
                if (prior == null) entries.remove(task.id); else entries.put(task.id, prior);
                save(context, entries);
            } else if (prior != null && prior.minimized && !prior.liveWindow
                    && LiveBubbleDisplays.previewSize(current) == null) {
                // An existing icon bubble remains recoverable if promotion fails.
                entries.put(task.id,prior);
                save(context,entries);
            }
        }
        return OpenResult.REQUESTED_UNVERIFIED;
    }

    @Nullable private static NativeTaskClient.Task await(NativeTaskClient client, int id,
            String component, int mode, boolean visible) {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) SystemClock.sleep(180L * attempt);
            NativeTaskClient.Task task = find(client.list(visible), id);
            if (task != null && task.component.equals(component) && task.mode == mode
                    && task.visible == visible && (!visible || (task.display == 0 && !task.frame.isEmpty()))) return task;
        }
        return null;
    }

    @Nullable private static NativeTaskClient.Task awaitGeometry(NativeTaskClient client, int id,
            String component, int mode, Rect wanted, int tolerance, boolean fullscreen) {
        int consecutive=0;
        for (int i = 0; i < 8; i++) {
            if (i != 0) SystemClock.sleep(150);
            NativeTaskClient.Task task = find(client.list(), id);
            if (task == null || task.display != 0 || !component.equals(task.component) || task.mode != mode || !task.visible) {
                consecutive=0; continue;
            }
            if (fullscreen ? FreeformGeometry.fullscreen(task.frame, wanted, tolerance)
                    : wanted.equals(task.bounds) && FreeformGeometry.near(task.frame, wanted, tolerance)) {
                if(++consecutive>=2)return task;
            } else consecutive=0;
        }
        return null;
    }

    /** Persist only the observed final geometry, never the finger's speculative rectangle. */
    static synchronized boolean finishGesture(Context context, NativeTaskClient.Task task, Rect wanted) {
        Map<Integer, Entry> entries = load(context);
        if (entries == null) return false;
        Entry entry = entries.get(task.id);
        if (entry == null || entry.minimized || !entry.component.equals(task.component)) return false;
        NativeTaskClient.Task observed = awaitGeometry(new NativeTaskClient(context), task.id,
                task.component, 5, wanted, tolerance(context), false);
        if (observed == null) return false;
        entry.popup.set(observed.bounds);
        if(!save(context,entries))return false;rememberPopup(context,entry);return true;
    }

    /** Allocate a stable, initially non-overlapping location, saved before the task is hidden. */
    private static void placeBubble(Context context, Entry target, Map<Integer, Entry> entries, Rect area) {
        if (target.bubbleX >= 0 && target.bubbleY >= 0) return;
        float density = context.getResources().getDisplayMetrics().density;
        int size = Math.max(1, Math.round(54 * density)), gap = Math.max(1, Math.round(8 * density));
        int step = size + gap;
        int start = Math.min(area.bottom - size, area.top + Math.round(64 * density));
        for (int x = area.right - size - gap; x >= area.left; x -= step) {
            for (int y = Math.max(area.top, start); y <= area.bottom - size; y += step) {
                Rect box = new Rect(x, y, x + size, y + size);
                boolean occupied = false;
                for (Entry other : entries.values()) {
                    if (other.id != target.id && other.minimized && other.bubbleX >= 0 && other.bubbleY >= 0) {
                        Rect used = new Rect(other.bubbleX, other.bubbleY,
                                other.bubbleX + size, other.bubbleY + size);
                        if (Rect.intersects(box, used)) { occupied = true; break; }
                    }
                }
                if (!occupied) { target.bubbleX = x; target.bubbleY = y; return; }
            }
        }
        target.bubbleX = Math.max(area.left, area.right - size);
        target.bubbleY = Math.max(area.top, start);
    }

    /** Park exact native tasks while preserving their existing recovery journal. */
    static synchronized void temporaryVisibility(Context context,Rect area,boolean hide){
        Map<Integer,Entry> entries=load(context);
        if(entries==null||entries.isEmpty()||area.isEmpty())return;
        if(!hide&&entries.values().stream().noneMatch(e->e.temporarilyHidden))return;
        NativeTaskClient client=new NativeTaskClient(context);
        List<NativeTaskClient.Task> tasks=client.list(false);
        if(tasks==null)return;
        if(!hide)java.util.Collections.reverse(tasks);
        for(NativeTaskClient.Task task:tasks){
            Entry e=entries.get(task.id);
            if(e==null||!e.component.equals(task.component))continue;
            if(hide){
                if(e.minimized||e.liveWindow||task.display!=0||task.mode!=5||!task.visible)continue;
                if(!task.bounds.isEmpty())e.popup.set(task.bounds);
                e.temporarilyHidden=true;
                if(!save(context,entries))return;
                client.park(task,"live");
            }else if(e.temporarilyHidden){
                if((task.display==0&&task.mode==5&&task.visible)
                        ||client.restoreObserved(task,fit(e.popup,popupArea(context,area),1))!=null){
                    e.temporarilyHidden=false;
                    if(!save(context,entries))return;
                }
            }
        }
    }

    @Nullable static synchronized Snapshot snapshot(Context context, Rect area, boolean normalize) {
        Map<Integer, Entry> entries = load(context);
        if (entries == null) return null;
        if (entries.isEmpty()) return new Snapshot(new ArrayList<>(), entries);
        List<NativeTaskClient.Task> tasks = new NativeTaskClient(context).list();
        if (tasks == null) return null;
        boolean changed = false;
        if (normalize && !area.isEmpty()) {
            Rect safe = popupArea(context, area);
            NativeTaskClient client = new NativeTaskClient(context);
            boolean requested = false;
            for (Entry entry : entries.values()) {
                NativeTaskClient.Task task = exact(tasks, entry);
                if (task == null || entry.liveWindow || entry.minimized || task.mode != 5 || !task.visible) continue;
                if (!safe.contains(task.bounds)) {
                    Rect next = fit(task.bounds, safe, 1);
                    if (client.action("resize", task, next)) requested = true;
                }
            }
            if (requested) {
                List<NativeTaskClient.Task> updated = client.list();
                if (updated != null) tasks = updated;
            }
        }
        for (Entry entry : new ArrayList<>(entries.values())) {
            NativeTaskClient.Task task = exact(tasks, entry);
            if (task == null) {
                if (++entry.missingReads >= 3) entries.remove(entry.id);
                changed = true;
            } else {
                if (entry.missingReads != 0) { entry.missingReads = 0; changed = true; }
                if (entry.liveWindow && task.display == 0 && entry.minimized) {
                    entry.minimized = false; changed = true;
                }
                // Keep the user's saved geometry. Native IME animations and temporary
                // layout changes must not become a new permanent popup size.
            }
        }
        if (changed && !save(context, entries)) return null;
        return new Snapshot(tasks, entries);
    }

    static boolean homeFocused(Snapshot snapshot){
        for(NativeTaskClient.Task t:snapshot.tasks)if(t.display==0&&t.type==2&&t.visible&&t.focused)return true;
        return false;
    }
    static synchronized boolean minimizeMaximizedOnHome(Context c,Rect area,Snapshot snapshot,
            @Nullable NativeTaskClient.Task explicitTarget){
        if(explicitTarget==null&&!homeFocused(snapshot))return false;
        boolean changed=false;
        for(NativeTaskClient.Task task:snapshot.tasks){
            Entry entry=snapshot.entries.get(task.id);
            boolean explicit=explicitTarget!=null&&task.id==explicitTarget.id
                    &&task.user==explicitTarget.user&&task.component.equals(explicitTarget.component);
            if(explicitTarget!=null&&!explicit)continue;
            if(entry==null||entry.minimized||entry.temporarilyHidden||task.display!=0||task.mode!=1
                    ||(!explicit&&task.focused)||!entry.component.equals(task.component))continue;
            changed|=operate(c,task.id,task.component,explicit?"explicitHomeMinimize":"homeMinimize",null,area);
        }
        return changed;
    }

    @Nullable static synchronized java.util.Set<Integer> managedIds(Context context) {
        Map<Integer, Entry> entries = load(context);
        return entries == null ? null : new java.util.HashSet<>(entries.keySet());
    }

    static synchronized boolean floatExact(Context c, NativeTaskClient.Task original, Rect area) {
        Map<Integer,Entry> entries=load(c);
        if(entries==null || entries.containsKey(original.id) || area.isEmpty())return false;
        NativeTaskClient client=new NativeTaskClient(c);
        NativeTaskClient.Task t=find(client.list(false),original.id);
        if(t==null || !original.component.equals(t.component) || (t.display==0 && t.mode!=1))return false;
        Rect popup=defaultPopup(c,t.component,popupArea(c,area));
        if (FreeformMinimizeStyle.live(c)) return startLive(c,client,t,entries,popup)==OpenResult.VERIFIED;
        Entry initial=new Entry(t.id,t.component,popup);restoreBubble(c,initial);entries.put(t.id,initial);
        if(!save(c,entries))return false;
        if(client.action("restorePinned",t,popup) && awaitGeometry(client,t.id,t.component,5,popup,tolerance(c),false)!=null)return true;
        client.action("maximize",t,null);
        entries.remove(t.id); save(c,entries); return false;
    }

    static synchronized boolean closeMinimized(Context context, NativeTaskClient.Task t, Rect area) {
        Map<Integer, Entry> entries = load(context);
        Entry e = entries == null ? null : entries.get(t.id);
        return e != null && e.minimized && e.component.equals(t.component)
                && operate(context,t.id,t.component,"close",null,area);
    }

    static synchronized boolean operate(Context context, int id, String component, String action,
                                         @Nullable Rect requested, Rect area) {
        Map<Integer, Entry> entries = load(context);
        if (entries == null) return false;
        Entry entry = entries.get(id);
        if (entry == null || !entry.component.equals(component)) return false;
        NativeTaskClient client = new NativeTaskClient(context);
        List<NativeTaskClient.Task> tasks = client.list(false);
        if (tasks == null) return false;
        NativeTaskClient.Task task = exact(tasks, entry);
        if (task == null) { entries.remove(id); save(context, entries); return false; }
        if("nativeInput".equals(action)){
            if(!entry.liveWindow||entry.minimized||task.display<=0)return false;
            Rect popup=fit(entry.popup,popupArea(context,area),1);
            NativeTaskClient.Task after=client.restoreObserved(task,popup);
            if(after==null)after=awaitGeometry(client,id,component,5,popup,tolerance(context),false);
            if(after==null||after.id!=id||!component.equals(after.component)||after.display!=0||after.mode!=5||!after.visible)return false;
            // A task transferred from a virtual display can be visible before
            // the real display grants input focus. Focus the exact existing task.
            if(!after.focused&&!client.action("focusPinned",after,null))return false;
            entry.liveWindow=false;entry.minimized=false;
            return save(context,entries);
        }
        if("homeMinimize".equals(action)||"explicitHomeMinimize".equals(action)){
            boolean explicit="explicitHomeMinimize".equals(action);
            if(task.display!=0||task.mode!=1||entry.minimized
                    ||(!explicit&&(!homeFocused(new Snapshot(tasks,entries))||task.focused)))return false;
            if(FreeformMinimizeStyle.live(context))
                return startLive(context,client,task,entries,fit(entry.popup,popupArea(context,area),1),true)==OpenResult.VERIFIED;
            boolean oldLive=entry.liveWindow;
            entry.liveWindow=false;entry.minimized=true;
            placeBubble(context,entry,entries,area);
            if(!save(context,entries))return false;
            if(client.park(task,"windows"))return true;
            NativeTaskClient.Task current=exact(client.list(false),entry);
            if(current!=null&&current.display==0){entry.liveWindow=oldLive;entry.minimized=false;save(context,entries);}
            return false;
        }
        if(entry.temporarilyHidden&&"restore".equals(action)){
            NativeTaskClient.Task restored=client.restoreObserved(task,fit(entry.popup,popupArea(context,area),1));
            if(restored==null)return false;
            entry.temporarilyHidden=false;
            return save(context,entries);
        }
        // Resolve the menu selection at the next minimize or restore, not only
        // when a task ID is first registered. Existing playback is never restarted.
        if (!entry.liveWindow && FreeformMinimizeStyle.live(context)
                && ("minimize".equals(action) || "restore".equals(action))) {
            Rect saved = !entry.popup.isEmpty()?entry.popup:task.bounds;
            return startLive(context,client,task,entries,fit(saved,popupArea(context,area),1),
                    "minimize".equals(action))==OpenResult.VERIFIED;
        }
        if (entry.liveWindow && task.display > 0 && LiveBubbleDisplays.previewSize(task)==null
                && "restore".equals(action)) {
            return startLive(context,client,task,entries,fit(entry.popup,popupArea(context,area),1))
                    ==OpenResult.VERIFIED;
        }
        if (entry.liveWindow && task.display == 0 && "restore".equals(action)) {
            return startLive(context,client,task,entries,fit(entry.popup,popupArea(context,area),1))==OpenResult.VERIFIED;
        }
        if (entry.liveWindow && task.display > 0 && !"close".equals(action)) {
            if ("minimize".equals(action)) {
                if (entry.minimized) return false;
                entry.minimized = true;
                // Retain the last user-positioned miniature.
                return save(context, entries);
            }
            if ("restore".equals(action)) {
                if (!entry.minimized) return true;
                entry.minimized = false;
                return save(context, entries);
            }
            if ("resize".equals(action) && requested != null && !entry.minimized) {
                entry.popup.set(fit(requested, popupArea(context, area), 1));
                if(!save(context,entries))return false;rememberPopup(context,entry);return true;
            }
            if ("back".equals(action)) return !entry.minimized && client.action("liveBack", task, null);
            if ("maximize".equals(action)) {
                if (!client.action("maximize", task, null)) return false;
                NativeTaskClient.Task restored = await(client, id, component, 1, true);
                if (restored == null) return false;
                // Keep the chosen presentation style after maximizing. The native
                // fullscreen restore control can return this same task to live mode.
                entry.minimized=false;
                return save(context,entries);
            }
            return false;
        }
        if ("back".equals(action)) return !entry.minimized && task.mode == 5 && client.action("back", task, null);
        if ("close".equals(action)) {
            if (!client.action("close", task, null)) return false;
            List<NativeTaskClient.Task> after = client.list();
            if (after == null || exact(after, entry) != null) return false;
            LiveBubbleDisplays.release(id);
            entries.remove(id); return save(context, entries);
        }
        if ("minimize".equals(action)) {
            if (entry.minimized || (task.mode != 5 && task.mode != 1) || entry.popup.isEmpty()) return false;
            if (entry.popup.isEmpty() && task.mode == 5 && !task.bounds.isEmpty()) entry.popup.set(task.bounds);
            placeBubble(context, entry, entries, area);
            entry.minimized = true;
            if (!save(context, entries)) return false; // Never hide an unjournaled task.
            if (client.park(task,"windows")) return true;
            // Never silently turn a live bubble into an ordinary hidden/cached task.
            // If the ROM cannot park the task on a live display, restore the window instead.
            // A failed/uncertain minimize must not strand a hidden task. Retain the recovery
            // record unless the same task is observed restored and visible.
            Rect popup = fit(entry.popup, popupArea(context, area), 1);
            NativeTaskClient.Task current = find(client.list(), id);
            if (current != null && component.equals(current.component) && current.display == 0
                    && current.mode == 5 && current.visible && !current.frame.isEmpty()) {
                entry.minimized = false;
                save(context, entries);
            } else if (client.action("restorePinned", task, popup)
                    && awaitGeometry(client, id, component, 5, popup, tolerance(context), false) != null) {
                entry.minimized = false;
                save(context, entries);
            }
            return false;
        }
        if ("restore".equals(action)) {
            Rect popup = fit(entry.popup, popupArea(context, area), 1);
            NativeTaskClient.Task after = client.restoreObserved(task, popup);
            // The bridge already observes the exact task after its transition. Reuse that
            // result instead of issuing another root command and speculative resize.
            if (after == null || after.id != id || !component.equals(after.component)
                    || after.display != 0 || after.mode != 5 || !after.visible
                    || !popup.equals(after.bounds)
                    || !FreeformGeometry.near(after.frame, popup, tolerance(context))) {
                after = awaitGeometry(client, id, component, 5, popup, tolerance(context), false);
            }
            if (after == null) return false;
            // A fresh service snapshot confirms the visible frame before retiring
            // the previous display producer. Keep the lease through the reparent.
            entry.minimized = false;
            entry.popup.set(popup);
            return save(context, entries);
        }
        if ("maximize".equals(action)) {
            if(entry.minimized&&task.display>0){
                if(!client.action("maximize",task,null)||await(client,id,component,1,true)==null)return false;
                entry.minimized=false;entry.temporarilyHidden=false;return save(context,entries);
            }
            if (entry.minimized || task.mode != 5) return false;
            if(entry.popup.isEmpty())entry.popup.set(task.bounds);
            if (!save(context, entries)) return false;
            // Android 15 can retain the old freeform compositor crop even after
            // the native resize and fullscreen bounds have been verified. Use the
            // same task-preserving display transfer as live-window maximize on
            // this version, without changing the user's icon-bubble preference.
            if (android.os.Build.VERSION.SDK_INT == 35) {
                Rect previous = new Rect(entry.popup);
                // Expand the *native freeform* surface before changing its
                // display or mode. The old freeform crop can survive reparent
                // even when the destination reports full logical bounds.
                // Preserve the original popup in the recovery journal.
                if (client.action("resize",task,area)) {
                    NativeTaskClient.Task expanded=awaitGeometry(client,id,component,5,area,tolerance(context),false);
                    if(expanded!=null)task=expanded;
                    else {
                        NativeTaskClient.Task fresh=exact(client.list(false),entry);
                        if(fresh!=null&&fresh.display==0&&fresh.mode==5)task=fresh;
                    }
                }
                entry.minimized = true;
                if (!save(context, entries)) return false;
                boolean parked = client.park(task, "live");
                NativeTaskClient.Task current = exact(client.list(false), entry);
                if (current != null && current.display > 0) {
                    if (parked && client.action("maximize", current, null)
                            && awaitGeometry(client, id, component, 1, area, tolerance(context), true) != null) {
                        entry.minimized = false;
                        return save(context, entries);
                    }
                    // Keep the recovery journal if the transfer or return is uncertain.
                    current = exact(client.list(false), entry);
                    if (current != null && current.display == 0 && current.mode == 1
                            && awaitGeometry(client,id,component,1,area,tolerance(context),true)!=null) {
                        entry.minimized=false;
                        return save(context,entries);
                    }
                    if (current != null && client.action("restorePinned",current,previous)
                            && awaitGeometry(client,id,component,5,previous,tolerance(context),false)!=null) {
                        entry.minimized=false;
                        save(context,entries);
                    }
                    return false;
                }
                if (current == null || current.display != 0 || current.mode != 5) return false;
                entry.minimized=false;
                if (!save(context,entries)) return false;
                task=current;
            }
            if (!client.action("maximize", task, null)) return false;
            if (awaitGeometry(client, id, component, 1, area, tolerance(context), true) != null) return true;
            // Desktop policy may have left another task in front after the transition.
            // Re-focus only the same verified fullscreen task before considering rollback.
            List<NativeTaskClient.Task> latest = client.list(false);
            NativeTaskClient.Task current = latest == null ? null : exact(latest, entry);
            if (current != null && current.mode == 1 && !current.focused
                    && client.action("focus", current, null)
                    && awaitGeometry(client, id, component, 1, area, tolerance(context), true) != null) return true;
            // A mode flag alone is insufficient. Restore the known popup if the surface
            // never actually becomes fullscreen, so no clipped pseudo-fullscreen is retained.
            client.action("restorePinned", task, fit(entry.popup, popupArea(context, area), 1));
            awaitGeometry(client, id, component, 5, entry.popup, tolerance(context), false);
            return false;
        }
        if ("resize".equals(action)) {
            if (entry.minimized || task.mode != 5 || requested == null) return false;
            Rect wanted = fit(requested, popupArea(context, area), 1);
            if (!client.action("resize", task, wanted)) return false;
            NativeTaskClient.Task after = awaitGeometry(client, id, component, 5, wanted, tolerance(context), false);
            if (after == null) return false;
            entry.popup.set(after.bounds);
            if(!save(context,entries))return false;rememberPopup(context,entry);return true;
        }
        return "focus".equals(action) && !entry.minimized && client.action("focusPinned", task, null);
    }

    static synchronized boolean moveBubble(Context context, int id, String component, int x, int y) {
        Map<Integer, Entry> entries = load(context);
        if (entries == null) return false;
        Entry entry = entries.get(id);
        if (entry == null || !entry.minimized || !entry.component.equals(component)) return false;
        entry.bubbleX = x; entry.bubbleY = y;
        if(!save(context,entries))return false;rememberBubble(context,entry);return true;
    }

    /** Restore hidden tasks before intentionally stopping controls; do not close any other app. */
    static synchronized boolean restoreAllAndForget(Context context, Rect area) {
        if (area.isEmpty()) return false;
        Map<Integer, Entry> entries = load(context);
        if (entries == null) return false;
        if (entries.isEmpty()) return true;
        NativeTaskClient client = new NativeTaskClient(context);
        List<NativeTaskClient.Task> tasks = client.list();
        if (tasks == null) return false;
        for (Entry entry : new ArrayList<>(entries.values())) {
            NativeTaskClient.Task task = exact(tasks, entry);
            if (task == null) { entries.remove(entry.id); continue; }
            if (entry.liveWindow && task.display > 0) {
                if (client.action("maximize",task,null) && await(client,entry.id,entry.component,1,true)!=null)
                    entries.remove(entry.id);
                continue;
            }
            if (!entry.minimized&&!entry.temporarilyHidden) {
                if (client.action("unpin", task, null)) entries.remove(entry.id);
                continue;
            }
            if (client.action("restore", task, fit(entry.popup, popupArea(context, area), 1))
                    && await(client, entry.id, entry.component, 5, true) != null) entries.remove(entry.id);
        }
        return save(context, entries) && entries.isEmpty();
    }
}
