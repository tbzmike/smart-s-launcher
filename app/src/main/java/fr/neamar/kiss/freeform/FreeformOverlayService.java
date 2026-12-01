package fr.neamar.kiss.freeform;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import fr.neamar.kiss.KissApplication;
import fr.neamar.kiss.MainActivity;
import fr.neamar.kiss.R;

/**
 * Explicitly started only for managed freeform sessions. Controls are small, separate overlays;
 * the application content remains the real Android task. No screen capture or accessibility
 * service. Reconciliation is paused when the screen is off/locked and ends when no tasks remain.
 */
@RequiresApi(35)
public final class FreeformOverlayService extends Service {
    public static final int OPEN_FAILED = 0, OPEN_VERIFIED = 1, OPEN_UNVERIFIED = 2, OPEN_AMBIGUOUS = -2;
    private static final String CHANNEL = "smart-native-freeform";
    private static final int NOTIFICATION_ID = 20615;
    private static final String STOP = "fr.neamar.kiss.freeform.RESTORE_AND_STOP";
    private static final AtomicInteger PENDING_OPEN = new AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicLong OPEN_GENERATION = new java.util.concurrent.atomic.AtomicLong();
    private int latestStartId;
    private static volatile java.lang.ref.WeakReference<FreeformOverlayService> active =
            new java.lang.ref.WeakReference<>(null);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<View> overlays = new ArrayList<>();
    private final java.util.Map<Integer, LiveMiniWindow> miniatures = new java.util.LinkedHashMap<>();
    private final java.util.Map<Integer, Decoration> decorations = new java.util.HashMap<>();
    private final java.util.Map<View, android.graphics.Point> overlayOrigins = new java.util.IdentityHashMap<>();
    @Nullable private GestureRun activeGesture;
    private boolean normalizeOnRefresh = true;
    private int pendingNormalizationRetries;
    private final Rect lastDisplayArea=new Rect();
    private boolean visibilityPending=true;
    private static long homeUntil;
    // Only an explicit Home delivery may authorize parking the last verified
    // managed fullscreen task even if the ROM keeps that task focused.
    private NativeTaskClient.Task lastMaximized;
    private NativeTaskClient.Task maximizing;
    private NativeTaskClient.Task homeTarget;
    public static void onHomePressed(Context context){
        homeUntil=SystemClock.elapsedRealtime()+10000;
        FreeformOverlayService service=active.get();
        if(service!=null&&!service.destroyed){
            NativeTaskClient.Task target = service.maximizing != null ? service.maximizing : service.lastMaximized;
            if(target!=null)service.homeTarget=target;
            service.requestRefresh();
        }
        else if(FreeformSession.hasJournal(context))resumeIfNeeded(context);
    }
    static void onHomeWindowObserved(){
        FreeformOverlayService service=active.get();
        if(service!=null&&!service.destroyed&&service.lastMaximized!=null
                &&SystemClock.elapsedRealtime()>=homeUntil){
            // An observed Home window is not an explicit key event. It must
            // still satisfy the normal focused-Home gate on the worker.
            homeUntil=SystemClock.elapsedRealtime()+6000;
            service.requestRefresh();
        }
    }
    static void nativeWindowFocusChanged() {
        FreeformOverlayService service = active.get();
        if (service != null && service.hasOverlappingNativeWindows && !service.busy && service.dragging == 0)
            service.requestRefresh();
    }

    static void temporaryVisibilityChanged(){
        FreeformOverlayService service=active.get();
        if(service!=null&&!service.destroyed){
            if(TemporaryFloatingVisibility.hidden())
                for(LiveMiniWindow mini:service.miniatures.values())mini.input.cancel();
            service.visibilityPending=true;
            service.requestRefresh();
        }
    }
    private final Runnable poll = this::refresh;
    private long periodicDeadline;
    private final Runnable periodicPoll=this::periodicRefresh;
    private void periodicRefresh(){
        if(LiveWindowInput.recentInput() && android.os.SystemClock.elapsedRealtime()<periodicDeadline){
            main.postDelayed(periodicPoll,250);return;
        }
        refresh();
    }
    private Context windowContext;
    private BubbleFolder folder;
    private WindowManager wm;
    private boolean destroyed, busy, refreshing, stopping, receiverRegistered, screenReady;
    private int dragging;
    private long lastOpen;
    private String signature = "";
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(intent.getAction())) {
                if ("homekey".equals(intent.getStringExtra("reason"))) onHomePressed(context);
                return;
            }
            screenReady = isScreenReady();
            if (!screenReady) { main.removeCallbacks(poll); main.removeCallbacks(periodicPoll); removeOverlays(); }
            else requestRefresh();
        }
    };

    /** This is an ordinary user-granted Android overlay permission, not silently granted by root. */
    public static void askPermission(Context context, Runnable basicLaunch) {
        new AlertDialog.Builder(context)
                .setTitle(R.string.freeform_overlay_title)
                .setMessage(R.string.freeform_overlay_explanation)
                .setPositiveButton(R.string.freeform_allow_controls, (dialog, which) -> {
                    try {
                        context.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + context.getPackageName())));
                        Toast.makeText(context, R.string.freeform_permission_retry, Toast.LENGTH_LONG).show();
                    } catch (RuntimeException unavailable) {
                        Toast.makeText(context, R.string.freeform_control_failed, Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton(R.string.freeform_basic_launch, (dialog, which) -> basicLaunch.run())
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    /** Called on the visible launcher before handing control to another app. */
    public static boolean prepare(Context context) {
        if (!Settings.canDrawOverlays(context)) return false;
        PENDING_OPEN.incrementAndGet();
        OPEN_GENERATION.incrementAndGet();
        try {
            ContextCompat.startForegroundService(context, new Intent(context, FreeformOverlayService.class));
            return true;
        } catch (RuntimeException failure) {
            PENDING_OPEN.decrementAndGet();
            return false;
        }
    }

    /** Balance a successfully prepared launch when its exact frozen target cannot be enabled. */
    public static void cancelPreparedOpen(){
        PENDING_OPEN.decrementAndGet();
        FreeformOverlayService service=active.get();
        if(service!=null)service.main.post(service::requestRefresh);
    }

    /** Called by the existing app-launch worker; no repeated start on verification failure. */
    static boolean floatExact(Context c,NativeTaskClient.Task t){
        if(!prepare(c))return false;
        try { return FreeformSession.floatExact(c,t,displayArea(c)); }
        finally {
            PENDING_OPEN.decrementAndGet();
            FreeformOverlayService service=active.get();
            if(service!=null)service.main.post(service::requestRefresh);
        }
    }

    public static int openManaged(Context context, ComponentName component) {
        try {
            FreeformSession.OpenResult result = FreeformSession.open(context, component, displayArea(context), true);
            switch (result) {
                case VERIFIED: return OPEN_VERIFIED;
                case REQUESTED_UNVERIFIED: return OPEN_UNVERIFIED;
                case AMBIGUOUS: return OPEN_AMBIGUOUS;
                default: return OPEN_FAILED;
            }
        } catch (RuntimeException failure) {
            return OPEN_FAILED;
        } finally {
            PENDING_OPEN.decrementAndGet();
            FreeformOverlayService service = active.get();
            if (service != null) service.main.post(() -> {
                service.lastOpen = SystemClock.elapsedRealtime();
                service.requestRefresh();
            });
        }
    }

    /** Permission-denied basic mode still deduplicates via the same task-ID bridge. */
    public static int openBasic(Context context, ComponentName component) {
        try {
            FreeformSession.OpenResult result = FreeformSession.open(context, component, displayArea(context), false);
            switch (result) {
                case VERIFIED: return OPEN_UNVERIFIED; // No overlay controls were requested.
                case REQUESTED_UNVERIFIED: return OPEN_UNVERIFIED;
                case AMBIGUOUS: return OPEN_AMBIGUOUS;
                default: return OPEN_FAILED;
            }
        } catch (RuntimeException failure) { return OPEN_FAILED; }
    }

    /** Recover a same-boot journal after process death. Nothing starts on a clean install/boot. */
    public static void resumeIfNeeded(Context context) {
        FreeformOverlayService service = active.get();
        if (service != null) {
            service.requestRefresh();
            return;
        }
        if (!FreeformSession.hasJournal(context)
                || !KissApplication.getApplication(context).getRootHandler().isRootActivated()) return;
        try { ContextCompat.startForegroundService(context, new Intent(context, FreeformOverlayService.class)); }
        catch (RuntimeException ignored) { /* The journal is retained for the next explicit launch. */ }
    }

    static Context overlayContext(Context context) {
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) throw new IllegalStateException("No default display");
        return context.createDisplayContext(display)
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
    }

    private static Rect displayArea(Context context) {
        WindowManager manager = overlayContext(context).getSystemService(WindowManager.class);
        return displayAreaFor(manager);
    }

    private static Rect displayAreaFor(@Nullable WindowManager manager) {
        if (manager == null) return new Rect();
        WindowMetrics metrics = manager.getMaximumWindowMetrics();
        Rect area = new Rect(metrics.getBounds());
        Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        area.inset(insets.left, insets.top, insets.right, insets.bottom);
        return area;
    }

    @Override public void onCreate() {
        super.onCreate();
        active = new java.lang.ref.WeakReference<>(this);
        lastOpen = SystemClock.elapsedRealtime();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.freeform_overlay_title), NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, FreeformOverlayService.class).setAction(STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 2061, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 2062, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle(getString(R.string.freeform_overlay_title))
                .setContentText(getString(R.string.freeform_overlay_notification))
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, getString(R.string.freeform_restore_all), stopIntent).build())
                .build();
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        try {
            windowContext = overlayContext(this);
            wm = windowContext.getSystemService(WindowManager.class);
            folder = new BubbleFolder(windowContext, wm, true, new BubbleFolder.Actions() {
                public void open(NativeTaskClient.Task t) { operate(t,"restore",null); }
                public void floating(NativeTaskClient.Task t) { operate(t,"restore",null); }
                public void fullscreen(NativeTaskClient.Task t) { operate(t,"maximize",null); }
                public void close(java.util.List<NativeTaskClient.Task> selected) {
                    if (busy || stopping || destroyed) return;
                    Rect area = displayAreaFor(wm);
                    busy = true;
                    worker.execute(() -> {
                        boolean all = true;
                        try {
                            for (NativeTaskClient.Task t : selected)
                                all &= FreeformSession.closeMinimized(FreeformOverlayService.this,t,area);
                        } finally {
                            final boolean result = all;
                            main.post(() -> complete(result));
                        }
                    });
                }
            }, () -> { signature = ""; requestRefresh(); });
        } catch (RuntimeException unavailable) {
            // Keep recovery available through the notification even if overlay setup fails.
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
        screenReady = isScreenReady();
    }

    @Override public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        latestStartId=startId;
        lastOpen = SystemClock.elapsedRealtime();
        if (intent != null && STOP.equals(intent.getAction())) stopAndRestore();
        else requestRefresh();
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        signature = "";
        // The overlay WindowManager can report the old metrics during this callback.
        normalizeOnRefresh = true;
        if (activeGesture != null) activeGesture.cancel();
        if (dragging == 0) requestRefresh();
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (folder != null) folder.destroy();
        main.removeCallbacksAndMessages(null);
        removeOverlays();
        LiveBubbleDisplays.releaseFamily("windows");
        if (receiverRegistered) unregisterReceiver(screen);
        worker.shutdown();
        if (active.get() == this) active.clear();
        super.onDestroy();
    }

    private boolean isScreenReady() {
        PowerManager power = getSystemService(PowerManager.class);
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        return power != null && power.isInteractive() && keyguard != null && !keyguard.isKeyguardLocked();
    }

    private void requestRefresh() {
        main.removeCallbacks(poll); main.removeCallbacks(periodicPoll);
        if (!destroyed && !stopping) main.post(poll);
    }

    private void later(long millis) {
        main.removeCallbacks(poll); main.removeCallbacks(periodicPoll);
        if (!destroyed && !stopping && screenReady) {
            periodicDeadline=SystemClock.elapsedRealtime()+millis+1500;
            main.postDelayed(periodicPoll,millis);
        }
    }

    private void refresh() {
        if (destroyed || stopping) return;
        screenReady = isScreenReady();
        if (!screenReady) { removeOverlays(); return; }
        if (PENDING_OPEN.get() > 0 || busy || refreshing || dragging > 0) { later(650); return; }
        if (!KissApplication.getApplication(this).getRootHandler().isRootActivated()) {
            removeOverlays();
            return;
        }
        if (!Settings.canDrawOverlays(this) || wm == null) {
            stopAndRestore();
            return;
        }
        if (!FreeformSession.hasJournal(this)) {
            if (SystemClock.elapsedRealtime() - lastOpen > 6000 && PENDING_OPEN.get()==0
                    && !FreeformSession.hasJournal(this)) { stopSelf(latestStartId); return; }
            later(1000); return;
        }
        Rect area = displayAreaFor(wm);
        if (!area.equals(lastDisplayArea)) pendingNormalizationRetries = 3;
        boolean normalize = normalizeOnRefresh || pendingNormalizationRetries > 0;
        lastDisplayArea.set(area);
        normalizeOnRefresh = false;
        final long generation=OPEN_GENERATION.get();
        final boolean visibilityChange=visibilityPending;
        final boolean hide=TemporaryFloatingVisibility.hidden();
        final long homeRequest=homeUntil;
        final boolean home=SystemClock.elapsedRealtime()<homeRequest;
        final NativeTaskClient.Task target=home?homeTarget:null;
        visibilityPending=false;
        refreshing = true;
        worker.execute(() -> {
            FreeformSession.Snapshot snapshot;
            try {
                if(visibilityChange)FreeformSession.temporaryVisibility(this,area,hide);
                snapshot = FreeformSession.snapshot(this, area, normalize);
       	        if(home&&snapshot!=null&&(target!=null||FreeformSession.homeFocused(snapshot))){
                    if(FreeformSession.minimizeMaximizedOnHome(this,area,snapshot,target))
                        snapshot=FreeformSession.snapshot(this,area,false);
                }
            }
            catch (RuntimeException failure) { snapshot = null; }
            final FreeformSession.Snapshot state = snapshot;
            main.post(() -> {
                if (destroyed) return;
                refreshing = false;
                // A touch or command can start during a background read. Its worker is queued
                // after this read; never replace controls or clear command ownership mid-gesture.
                if (busy || dragging > 0 || stopping || PENDING_OPEN.get() > 0
                        || generation!=OPEN_GENERATION.get()) {
                    if (normalize) normalizeOnRefresh = true;
                    later(650);
                    return;
                }
                if (state == null) {
                    if(visibilityChange)visibilityPending=true;
                    // Commands recheck task identity. Tolerate a single transient read failure.
                    if (++failedSnapshots >= 2) removeOverlays();
                    later(failedSnapshots == 1 ? 300 : 1800);
                    return;
                }
                failedSnapshots = 0;
                if (!area.equals(displayAreaFor(wm))) {
                    normalizeOnRefresh = true;
                    requestRefresh();
                    return;
                }
                if (state.entries.isEmpty()) {
                    // An empty read started before a new launch must never stop
                    // the service or remove its newly registered decorations.
                    if(FreeformSession.hasJournal(this)){requestRefresh();return;}
                    removeOverlays();
                    if(SystemClock.elapsedRealtime()-lastOpen>6000 && PENDING_OPEN.get()==0)
                        stopSelf(latestStartId);
                    else later(1000);
                    return;
                }
                if(home&&homeUntil==homeRequest){
                    FreeformSession.Entry pending=target==null?null:state.entries.get(target.id);
                    if((target!=null&&(pending==null||pending.minimized))
                            ||(target==null&&FreeformSession.homeFocused(state))){
                        homeUntil=0;homeTarget=null;
                    }
                }
                if(homeUntil<=SystemClock.elapsedRealtime())homeTarget=null;
                if (screenReady && dragging == 0) render(state);
                if (normalize && pendingNormalizationRetries > 0) {
                    Rect safe = FreeformGeometry.contentArea(area, dp(40));
                    boolean outside = state.tasks.stream().anyMatch(task -> {
                        FreeformSession.Entry entry = state.entries.get(task.id);
                        return entry != null && entry.component.equals(task.component) && !entry.minimized
                                && !entry.liveWindow && task.display == 0 && task.mode == 5 && task.visible
                                && !safe.contains(task.bounds);
                    });
                    if (outside) {
                        pendingNormalizationRetries--;
                        later(350);
                        return;
                    }
                    pendingNormalizationRetries = 0;
                }
                if(visibilityPending){requestRefresh();return;}
                if(homeUntil>SystemClock.elapsedRealtime()){later(250);return;}
                boolean visible = false;
                for (NativeTaskClient.Task task : state.tasks) {
                    FreeformSession.Entry entry = state.entries.get(task.id);
                    if (entry != null && !entry.minimized && task.visible) { visible = true; break; }
                }
                later(hasOverlappingNativeWindows ? 1200 : visible ? 1800 : 8000);
            });
        });
    }

    private void stopAndRestore() {
        if (destroyed || stopping) return;
        if (busy || refreshing || PENDING_OPEN.get() > 0 || dragging > 0) {
            main.postDelayed(this::stopAndRestore, 500);
            return;
        }
        stopping = true;
        main.removeCallbacks(poll); main.removeCallbacks(periodicPoll);
        removeOverlays();
        worker.execute(() -> {
            boolean restored;
            try { restored = !FreeformSession.hasJournal(this)
                    || FreeformSession.restoreAllAndForget(this, wm == null ? displayArea(this) : displayAreaFor(wm)); }
            catch (RuntimeException failure) { restored = false; }
            final boolean ok = restored;
            main.post(() -> {
                if (destroyed) return;
                if (ok) { stopSelf(); return; }
                stopping = false;
                Toast.makeText(this, R.string.freeform_recovery_pending, Toast.LENGTH_LONG).show();
                // Recovery journal stays intact. Don't poll or repeatedly ask for root if the
                // permission was revoked; the notification still offers a manual retry.
                if (Settings.canDrawOverlays(this)) later(6000);
            });
        });
    }

    private int dp(float value) {
        Context context = windowContext == null ? this : windowContext;
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private void removeOverlays() {
        if (folder != null) folder.clear();
        for (int id : new ArrayList<>(miniatures.keySet())) removeMiniature(id);
        removeWindowControls();
    }

    private void removeWindowControls() {
        for (View view : new ArrayList<>(overlays)) {
            if (miniatures.values().stream().anyMatch(mini -> mini.view == view)) continue;
            try { if (wm != null) wm.removeViewImmediate(view); }
            catch (RuntimeException ignored) { }
        }
        overlays.removeIf(view -> miniatures.values().stream().noneMatch(mini -> mini.view == view));
        decorations.clear();
        hasOverlappingNativeWindows = false;
        overlayOrigins.keySet().retainAll(overlays);
        if (activeGesture != null) activeGesture.cancel();
        signature = "";
        dragging = 0;
    }

    @SuppressLint("RtlHardcoded") // Native bounds are absolute screen coordinates, not RTL offsets.
    private WindowManager.LayoutParams params(int width, int height, int x, int y) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.x = x; lp.y = y;
        lp.setFitInsetsTypes(0);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("Smart S native freeform control");
        return lp;
    }

    private boolean add(View view, WindowManager.LayoutParams lp) {
        try { TemporaryFloatingVisibility.add(wm,view, lp); overlays.add(view); return true; }
        catch (RuntimeException failure) { return false; }
    }

    private GradientDrawable background(boolean round) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(0xff20252e);
        drawable.setStroke(dp(1), 0xff8ca9df);
        if (round) drawable.setShape(GradientDrawable.OVAL);
        else drawable.setCornerRadius(dp(9));
        return drawable;
    }

    private Drawable nativeIcon(NativeTaskClient.Task task) {
        PackageManager pm = getPackageManager();
        ComponentName component = ComponentName.unflattenFromString(task.component);
        if (component != null) {
            try { return pm.getActivityIcon(component); }
            catch (PackageManager.NameNotFoundException ignored) { }
        }
        try { return pm.getApplicationIcon(task.pkg); }
        catch (PackageManager.NameNotFoundException ignored) { return pm.getDefaultActivityIcon(); }
    }

    private CharSequence nativeLabel(NativeTaskClient.Task task) {
        try { return getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(task.pkg, 0)); }
        catch (PackageManager.NameNotFoundException ignored) { return task.pkg; }
    }

    private TextView control(String glyph, int label, Runnable action) {
        TextView button = new TextView(windowContext);
        button.setText(glyph);
        button.setTextColor(Color.WHITE);
        button.setTextSize(20f);
        button.setGravity(Gravity.CENTER);
        button.setContentDescription(getString(label));
        android.util.TypedValue feedback = new android.util.TypedValue();
        if (windowContext.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, feedback, true)
                && feedback.resourceId != 0) button.setBackgroundResource(feedback.resourceId);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private boolean hasOverlappingNativeWindows;
    private int failedSnapshots;
    private final java.util.List<Occluder> occluders = new ArrayList<>();

    private static final class Occluder {
        final int order;
        final boolean focused;
        final int layer;
        final Rect frame;
        final Rect caption;
        Occluder(int order, boolean focused, int layer, Rect frame, Rect caption) {
            this.order = order;
            this.focused = focused;
            this.layer = layer;
            this.frame = frame;
            this.caption = caption;
        }
    }

    private void render(FreeformSession.Snapshot state) {
        if (destroyed || stopping || !screenReady || wm == null || dragging > 0) return;
        Rect area;
        try { area = displayAreaFor(wm); }
        catch (RuntimeException unavailable) { return; }
        if (area.isEmpty()) return;
        syncMiniatures(state,area);
        lastMaximized=null;
        for(NativeTaskClient.Task t:state.tasks){
            FreeformSession.Entry entry=state.entries.get(t.id);
            if(entry!=null&&entry.component.equals(t.component)&&!entry.minimized
                    &&t.display==0&&t.mode==1&&t.focused&&t.visible){lastMaximized=t;break;}
        }
        StringBuilder key = new StringBuilder(area.toString());
        int freeformCount = 0;
        for (NativeTaskClient.Task task : state.tasks) if (task.display == 0 && task.mode == 5 && task.visible) freeformCount++;
        for (NativeTaskClient.Task task : state.tasks) {
            if (!state.entries.containsKey(task.id)
                    && (task.display != 0 || !task.visible || task.mode != 5)) continue;
            key.append('|').append(task.id).append(':').append(task.component)
                    .append(':').append(task.display).append(':').append(task.mode).append(':')
                    .append(task.visible).append(':').append(freeformCount > 1 && task.focused).append(':').append(task.bounds)
                    .append(':').append(task.frame).append(':').append(task.layerOrder);
        }
        for (FreeformSession.Entry e : state.entries.values()) {
            key.append('|').append(e.id).append(':').append(e.component).append(':')
                    .append(e.minimized).append(':').append(e.liveWindow).append(':').append(e.bubbleX).append(':').append(e.bubbleY);
        }
        for (LiveMiniWindow live : miniatures.values()) {
            if (!live.miniature) key.append('|').append(live.task.id).append(':').append(live.bounds);
        }
        String next = key.toString();
        if (next.equals(signature) && overlays.stream().allMatch(View::isAttachedToWindow)) return;
        removeWindowControls();
        signature = next;
        occluders.clear();
        for (int i = 0; i < state.tasks.size(); i++) {
            NativeTaskClient.Task t = state.tasks.get(i);
            if (t.display != 0 || !t.visible || t.mode != 5) continue;
            Rect frame = new Rect(t.frame.isEmpty() ? t.bounds : t.frame);
            if (!frame.intersect(area)) continue;
            FreeformSession.Entry owner = state.entries.get(t.id);
            Rect caption = owner != null && !owner.minimized && owner.component.equals(t.component)
                    ? FreeformGeometry.caption(frame, area, dp(40)) : new Rect();
            for (Occluder previous : occluders) {
                if (Rect.intersects(previous.frame, frame) || Rect.intersects(previous.caption, frame)
                        || Rect.intersects(previous.frame, caption)) hasOverlappingNativeWindows = true;
            }
            occluders.add(new Occluder(i, t.focused, t.layerOrder, frame, caption));
        }
        boolean ok = true;
        int bubbleIndex = 0;
        // Back-to-front order keeps controls available for each visible managed app.
        for (int i = state.tasks.size() - 1; i >= 0; i--) {
            NativeTaskClient.Task task = state.tasks.get(i);
            FreeformSession.Entry entry = state.entries.get(task.id);
            if (entry == null || !entry.component.equals(task.component) || entry.minimized
                    || task.display != 0 || !task.visible || (task.mode != 5 && task.mode != 1)) continue;
            // Never put a caption at a guessed task/configuration rectangle. Use the actual
            // visible application frame, including compositor position, in display coordinates.
            Rect frame = new Rect(task.frame.isEmpty()&&task.mode==5?task.bounds:task.frame);
            if (frame.isEmpty() || !frame.intersect(area)) continue;
            if (task.mode == 1) {
                if (FreeformGeometry.fullscreen(task.frame, area, dp(8))) ok &= addFullscreenRestore(task, area);
                continue;
            }
            Rect title = FreeformGeometry.caption(frame, area, dp(40));
            Rect handle = FreeformGeometry.corner(frame, dp(30));
            Decoration decor = new Decoration();
            decorations.put(task.id, decor);
            decor.frame.set(frame);
            decor.focused = task.focused;
            decor.order = i;
            decor.layer = task.layerOrder;
            // Keep the controls as a pair; never leave an orphan title or resize handle.
            // The focused task is in front even when a ROM reports stale task ordering.
            // Keep each visible managed window controllable; build back-to-front.
            ok &= addTitle(task, title, area, decor);
            ok &= addResize(task, handle, area, decor);
        }
        ok &= updateBorders();
        java.util.List<NativeTaskClient.Task> minimized = new java.util.ArrayList<>();
        for (NativeTaskClient.Task task : state.tasks) {
            FreeformSession.Entry e = state.entries.get(task.id);
            if (e != null && e.component.equals(task.component)
                    && ((e.temporarilyHidden && task.display>0) || (e.minimized && !e.liveWindow) || (e.liveWindow && task.display>0
                    && LiveBubbleDisplays.previewSize(task)==null))) minimized.add(task);
        }
        boolean grouped = folder != null && folder.show(minimized,area);
        // Individual controls keep their existing behavior in separate mode.
        for (NativeTaskClient.Task task : state.tasks) {
            FreeformSession.Entry entry = state.entries.get(task.id);
            if (grouped || entry == null || !entry.component.equals(task.component)) continue;
            boolean recoverLive=task.display>0&&(entry.temporarilyHidden||(entry.liveWindow&&LiveBubbleDisplays.previewSize(task)==null));
            if (!recoverLive && (!entry.minimized || entry.liveWindow)) continue;
            int sameApp = 0;
            for (NativeTaskClient.Task other : state.tasks) {
                if (task.pkg.equals(other.pkg) && state.entries.containsKey(other.id)) sameApp++;
            }
            ok &= addBubble(task, entry, area, bubbleIndex++, sameApp > 1);
        }
        if (!ok) {
            // Retry the missing attachment on the next snapshot. Retain working windows.
            signature = "";
        }
    }

    private void removeMiniature(int id) {
        LiveMiniWindow mini=miniatures.remove(id);
        if(mini==null)return;
        mini.destroy();
        overlays.remove(mini.view);overlayOrigins.remove(mini.view);
        try{wm.removeViewImmediate(mini.view);}catch(RuntimeException ignored){}
    }

    private void syncMiniatures(FreeformSession.Snapshot state,Rect area) {
        java.util.Set<Integer> wanted=new java.util.HashSet<>();
        for(NativeTaskClient.Task task:state.tasks){
            FreeformSession.Entry entry=state.entries.get(task.id);
            if(entry==null || !entry.liveWindow || task.display<=0 || !entry.component.equals(task.component))continue;
            android.util.Size size=LiveBubbleDisplays.previewSize(task);
            if(size==null)continue;
            wanted.add(task.id);
            LiveMiniWindow mini=miniatures.get(task.id);
            if(mini!=null && (mini.view.getParent()==null || mini.task.display!=task.display || !mini.task.component.equals(task.component))){
                removeMiniature(task.id);mini=null;
            }
            if(mini==null){
                mini=new LiveMiniWindow(task,size);
                miniatures.put(task.id,mini);
                if(!add(mini.view,mini.lp)){
                    removeMiniature(task.id);
                    Toast.makeText(this,R.string.freeform_live_unavailable,Toast.LENGTH_LONG).show();
                    continue;
                }
            }
            mini.update(entry,area);
        }
        for(int id:new ArrayList<>(miniatures.keySet()))if(!wanted.contains(id))removeMiniature(id);
    }

    /** One view, one texture and one exact virtual display. Hang-up is a layout-only operation. */
    @SuppressLint("ClickableViewAccessibility") // Expanded touch is forwarded to the real app; miniature uses performClick.
    private final class LiveMiniWindow {
        final NativeTaskClient.Task task;
        final android.util.Size size;
        final LinearLayout view, bar;
        final android.widget.FrameLayout content;
        final android.view.TextureView texture;
        final TextView grip;
        final View keyboardTarget;
        final WindowManager.LayoutParams lp;
        final LiveWindowInput input;
        final Rect screen=new Rect(), bounds=new Rect();
        android.view.Surface surface;
        boolean miniature, initialized, dead, keyboardRequested;
         LiveMiniWindow(NativeTaskClient.Task task,android.util.Size size){
            this.task=task;this.size=size;
            input=new LiveWindowInput(FreeformOverlayService.this,task,size);
            view=new LinearLayout(windowContext);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setBackground(background(false));
            view.setPadding(dp(2),dp(2),dp(2),dp(2));
            bar=new LinearLayout(windowContext);bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setBackgroundColor(0xff20252e);
            ImageView icon=new ImageView(windowContext);icon.setImageDrawable(nativeIcon(task));
            bar.addView(icon,new LinearLayout.LayoutParams(dp(20),dp(36)));
            TextView label=new TextView(windowContext);label.setText(nativeLabel(task));label.setTextColor(Color.WHITE);
            label.setSingleLine(true);label.setEllipsize(TextUtils.TruncateAt.END);
            bar.addView(label,new LinearLayout.LayoutParams(0,dp(36),1f));
            for(TextView button:new TextView[]{control("‹",R.string.freeform_back,()->operate(task,"back",null)),
                    control("−",R.string.freeform_miniaturize,()->operate(task,"minimize",null)),
                    control("□",R.string.freeform_maximize,()->operate(task,"maximize",null)),
                    control("×",R.string.freeform_close,()->operate(task,"close",null))})
                bar.addView(button,new LinearLayout.LayoutParams(dp(34),dp(36)));
            view.addView(bar,new LinearLayout.LayoutParams(-1,dp(36)));
            content=new FrameLayout(windowContext);content.setBackgroundColor(Color.BLACK);
            texture=new android.view.TextureView(windowContext);texture.setOpaque(true);
            texture.setSurfaceTextureListener(new android.view.TextureView.SurfaceTextureListener(){
                public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture t,int w,int h){
                    if(dead)return;
                    t.setDefaultBufferSize(size.getWidth(),size.getHeight());
                    surface=new android.view.Surface(t);
                    if(!LiveBubbleDisplays.attachPreview(task,surface)){
                        surface.release();surface=null;
                        Toast.makeText(FreeformOverlayService.this,R.string.freeform_live_unavailable,Toast.LENGTH_LONG).show();
                    }
                }
                public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture t,int w,int h){
                    t.setDefaultBufferSize(size.getWidth(),size.getHeight());
                }
                public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture t){detach();return true;}
                public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture t){}
            });
            content.addView(texture,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
            content.addOnLayoutChangeListener((v,left,top,right,bottom,ol,ot,or,ob)->{
                updatePreviewSize(right-left,bottom-top);
            });
            grip=control("◢",R.string.freeform_resize,()->{});
            grip.setBackground(background(false));
            content.addView(grip,new FrameLayout.LayoutParams(dp(28),dp(28),Gravity.BOTTOM|Gravity.END));
            view.addView(content,new LinearLayout.LayoutParams(-1,0,1f));
            lp=params(dp(180),dp(300),0,0);
            lp.flags|=WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
            lp.setTitle("Smart S live window "+task.id);
            keyboardTarget = new View(windowContext) {
                @Override public boolean onCheckIsTextEditor() { return true; }

                @Override public android.view.inputmethod.InputConnection onCreateInputConnection(
                        android.view.inputmethod.EditorInfo info) {
                    info.inputType = android.text.InputType.TYPE_CLASS_TEXT;
                    info.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                            | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                            | android.view.inputmethod.EditorInfo.IME_ACTION_NONE;
                    return new android.view.inputmethod.BaseInputConnection(this, false) {
                        @Override public boolean sendKeyEvent(android.view.KeyEvent event) {
                            return input.offerKey(event);
                        }
                    };
                }

                @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
                    if (!keyboardRequested || event.getKeyCode() == android.view.KeyEvent.KEYCODE_BACK)
                        return super.dispatchKeyEvent(event);
                    return input.offerKey(event);
                }

                @Override public void onWindowFocusChanged(boolean focused) {
                    super.onWindowFocusChanged(focused);
                    if (focused && keyboardRequested) post(() -> {
                        android.view.WindowInsetsController controller = getWindowInsetsController();
                        if (keyboardRequested && controller != null) controller.show(WindowInsets.Type.ime());
                    });
                }
            };
            keyboardTarget.setFocusableInTouchMode(true);
            // A non-clickable input target shares the existing overlay, leaving preview taps intact.
            content.addView(keyboardTarget, 0, new FrameLayout.LayoutParams(1, 1));
            TextView keyboard=control("⌨",R.string.freeform_keyboard,this::toggleKeyboard);
            bar.addView(keyboard,2,new LinearLayout.LayoutParams(dp(20),dp(36)));
            View.OnTouchListener move=TemporaryFloatingVisibility.hideHold(localGesture(false,false));
            icon.setOnTouchListener(move);label.setOnTouchListener(move);
            grip.setOnTouchListener(localGesture(true,false));
            texture.setOnClickListener(v->{if(miniature)operate(task,"restore",null);});
            View.OnTouchListener miniatureGesture=BubbleMenu.miniature(texture,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    menuActions(task),miniTouch,true);
            texture.setOnTouchListener((v,e)->{
                if(dead||stopping||TemporaryFloatingVisibility.hidden()){input.cancel();return true;}
                // An unrelated task operation must not swallow a gesture already in flight.
                if(busy&&e.getActionMasked()==MotionEvent.ACTION_DOWN)return true;
                if(miniature)return miniatureGesture.onTouch(v,e);
                input.offer(e,texture.getWidth(),texture.getHeight());
                if (e.getActionMasked() == MotionEvent.ACTION_UP) main.post(this::bringForward);
                return true;
            });
        }
        private void updatePreviewSize(int width, int height) {
            if (width <= 0 || height <= 0) return;
            float scale = Math.min((float) width / size.getWidth(), (float) height / size.getHeight());
            int previewWidth = miniature ? Math.max(1, Math.round(size.getWidth() * scale)) : width;
            int previewHeight = miniature ? Math.max(1, Math.round(size.getHeight() * scale)) : height;
            FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams) texture.getLayoutParams();
            if (layout.width != previewWidth || layout.height != previewHeight) {
                layout.width = previewWidth;
                layout.height = previewHeight;
                texture.setLayoutParams(layout);
            }
        }

        private void toggleKeyboard() {
            if (dead || miniature || !view.isAttachedToWindow()) return;
            if (keyboardRequested && view.getRootWindowInsets() != null
                    && view.getRootWindowInsets().isVisible(WindowInsets.Type.ime())) {
                closeKeyboard();
                return;
            }
            for (LiveMiniWindow other : miniatures.values()) {
                if (other != this && other.keyboardRequested) other.closeKeyboard();
            }
            bringForward();
            keyboardRequested = true;
            lp.flags &= ~(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
            TemporaryFloatingVisibility.update(wm, view, lp);
            keyboardTarget.requestFocus();
            keyboardTarget.post(() -> {
                android.view.WindowInsetsController controller = keyboardTarget.getWindowInsetsController();
                if (keyboardRequested && controller != null) controller.show(WindowInsets.Type.ime());
            });
        }

        private void closeKeyboard() {
            if (!keyboardRequested) return;
            keyboardRequested = false;
            android.view.WindowInsetsController controller = keyboardTarget.getWindowInsetsController();
            if (controller != null) controller.hide(WindowInsets.Type.ime());
            lp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM;
            if (view.isAttachedToWindow()) TemporaryFloatingVisibility.update(wm, view, lp);
        }

        void bringForward() {
            if (dead || miniature || stopping || !view.isAttachedToWindow()) return;
            LiveMiniWindow front = null;
            for (LiveMiniWindow window : miniatures.values()) {
                if (!window.miniature && window.view.isAttachedToWindow()) front = window;
            }
            if (front == this || keyboardRequested) return;
            // Android assigns overlay order on attach. The task and its display lease stay alive.
            try {
                wm.removeViewImmediate(view);
            } catch (RuntimeException unavailable) {
                return;
            }
            overlays.remove(view);
            overlayOrigins.remove(view);
            if (add(view, lp)) {
                TemporaryFloatingVisibility.mark(view, false, TemporaryFloatingVisibility.taskKey(task));
                miniatures.remove(task.id);
                miniatures.put(task.id, this);
                alignAfterLayout(view, lp, new Rect(bounds));
            } else {
                requestRefresh();
            }
        }

        private final View.OnTouchListener miniTouch=localGesture(false,true);
        void update(FreeformSession.Entry entry,Rect area){
            if(dead)return;
            // Never rescale a live surface in response to transient phone IME insets.
            screen.set(area);
            if(dragging>0)return;
            boolean small=entry.minimized;
            if(initialized && miniature!=small)input.cancel();
            if (small) closeKeyboard();
            miniature=small;
            updatePreviewSize(content.getWidth(), content.getHeight());
            TemporaryFloatingVisibility.mark(view,small,TemporaryFloatingVisibility.taskKey(task));
            bar.setVisibility(small?View.GONE:View.VISIBLE);
            grip.setVisibility(small?View.GONE:View.VISIBLE);
            Rect target;
            if(small){
                int w=Math.min(dp(120),Math.max(1,area.width()/3));
                int h=Math.max(1,Math.round(w*(float)size.getHeight()/size.getWidth()));
                if(h>area.height()/3){h=Math.max(1,area.height()/3);w=Math.max(1,Math.round(h*(float)size.getWidth()/size.getHeight()));}
                int x=entry.bubbleX<0?area.right-w-dp(4):entry.bubbleX;
                int y=entry.bubbleY<0?area.top+dp(4):entry.bubbleY;
                target=FreeformGeometry.fit(new Rect(x,y,x+w,y+h),area,1);
            }else{
                target=FreeformGeometry.fit(new Rect(entry.popup.left,entry.popup.top-dp(36),
                        entry.popup.right,entry.popup.bottom),area,1);
            }
            if(!initialized){
                initialized=true;bounds.set(target);
                lp.width=target.width();lp.height=target.height();lp.x=target.left;lp.y=target.top;
                try{TemporaryFloatingVisibility.update(wm,view,lp);}catch(RuntimeException ignored){}
                alignAfterLayout(view,lp,target);
            }else if(!bounds.equals(target)){bounds.set(target);align(view,lp,target);}
        }
        private View.OnTouchListener localGesture(boolean resize,boolean tapRestore){
            return new View.OnTouchListener(){
                float x,y;Rect start=new Rect();boolean moved,down;
                @Override public boolean onTouch(View v,MotionEvent e){
                    if(dead)return true;
                    switch(e.getActionMasked()){
                        case MotionEvent.ACTION_DOWN:
                            if(busy||stopping||dragging>0)return true;
                            x=e.getRawX();y=e.getRawY();start.set(bounds);moved=false;down=true;dragging++;return true;
                        case MotionEvent.ACTION_MOVE:
                        case MotionEvent.ACTION_UP:
                            if(!down)return true;
                            int dx=Math.round(e.getRawX()-x),dy=Math.round(e.getRawY()-y);
                            int slop=ViewConfiguration.get(windowContext).getScaledTouchSlop();
                            moved|=Math.abs(dx)>slop||Math.abs(dy)>slop;
                            if(moved){
                                Rect target=new Rect(start);
                                if (resize) {
                                    target.right = Math.min(screen.right, Math.max(target.left + dp(180), start.right + dx));
                                    target.bottom = Math.min(screen.bottom, Math.max(target.top + dp(200), start.bottom + dy));
                                }
                                else target.offset(dx,dy);
                                bounds.set(FreeformGeometry.fit(target,screen,1));align(view,lp,bounds);
                            }
                            if(e.getActionMasked()==MotionEvent.ACTION_UP){
                                down=false;dragging=0;
                                if(!moved&&tapRestore){v.performClick();}
                                else if(moved&&miniature)moveBubble(task,bounds.left,bounds.top);
                                else if(moved)operate(task,"resize",new Rect(bounds.left,bounds.top+dp(36),bounds.right,bounds.bottom));
                                else bringForward();
                            }
                            return true;
                        case MotionEvent.ACTION_CANCEL:
                            if(down){down=false;dragging=0;bounds.set(start);align(view,lp,bounds);requestRefresh();}
                            return true;
                        default:return true;
                    }
                }
            };
        }
        private void detach(){
            if(surface!=null){LiveBubbleDisplays.detachPreview(task.id,surface);surface.release();surface=null;}
        }
        void destroy(){closeKeyboard();dead=true;input.close();detach();}
    }

    private static final class Decoration {
        final Rect frame = new Rect();
        final java.util.List<View> borders = new java.util.ArrayList<>();
        int order, layer;
        boolean focused;
        FrameLayout title, corner;
        WindowManager.LayoutParams titleParams, cornerParams;
    }

    private void subtractFrontWindows(android.graphics.Region visible, Decoration current) {
        for (Occluder other : occluders) {
            if (other.order == current.order) continue;
            boolean inFront = current.layer >= 0 && other.layer >= 0
                    ? other.layer < current.layer
                    : !current.focused && (other.focused || other.order < current.order);
            if (!inFront) continue;
            visible.op(other.frame, android.graphics.Region.Op.DIFFERENCE);
            visible.op(other.caption, android.graphics.Region.Op.DIFFERENCE);
        }
        for (LiveMiniWindow live : miniatures.values()) {
            if (!live.miniature && live.view.isAttachedToWindow())
                visible.op(live.bounds, android.graphics.Region.Op.DIFFERENCE);
        }
    }

    // Crop the actual input window along with its pixels. The exposed drag area remains usable.
    private Rect exposedControl(Rect target, Decoration owner) {
        android.graphics.Region region = new android.graphics.Region(target);
        subtractFrontWindows(region, owner);
        return largestExposedPart(region);
    }

    static Rect largestExposedPart(android.graphics.Region region) {
        android.graphics.RegionIterator pieces = new android.graphics.RegionIterator(region);
        Rect piece = new Rect(), largest = new Rect();
        while (pieces.next(piece)) {
            if ((long) piece.width() * piece.height() > (long) largest.width() * largest.height())
                largest.set(piece);
        }
        return largest;
    }

    private void positionControl(FrameLayout host, WindowManager.LayoutParams lp, Rect target, Decoration owner) {
        Rect exposed = exposedControl(target, owner);
        if (exposed.isEmpty()) {
            host.setVisibility(View.INVISIBLE);
            return;
        }
        host.setVisibility(View.VISIBLE);
        View content = host.getChildAt(0);
        FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams) content.getLayoutParams();
        if (layout.width != target.width() || layout.height != target.height()) {
            layout.width = target.width();
            layout.height = target.height();
            content.setLayoutParams(layout);
        }
        content.setTranslationX(target.left - exposed.left);
        content.setTranslationY(target.top - exposed.top);
        if (host.isAttachedToWindow()) align(host, lp, exposed);
        else {
            lp.x = exposed.left; lp.y = exposed.top;
            lp.width = exposed.width(); lp.height = exposed.height();
        }
    }

    @SuppressLint("RtlHardcoded") // Task coordinates are in physical screen space.
    private FrameLayout controlHost(View content, Rect size) {
        FrameLayout host = new FrameLayout(windowContext);
        host.addView(content, new FrameLayout.LayoutParams(size.width(), size.height(), Gravity.TOP | Gravity.LEFT));
        return host;
    }

    // Draw only exposed edges. Separate thin, non-touchable strips keep the app interior clear.
    private boolean updateBorders() {
        for (java.util.Map.Entry<Integer, Decoration> item : decorations.entrySet()) {
            Decoration current = item.getValue();
            Rect frame = current.frame;
            int width = Math.min(dp(3), Math.min(frame.width(), frame.height()) / 2);
            Rect[] edges = {
                    new Rect(frame.left, frame.top, frame.right, frame.top + width),
                    new Rect(frame.left, frame.bottom - width, frame.right, frame.bottom),
                    new Rect(frame.left, frame.top + width, frame.left + width, frame.bottom - width),
                    new Rect(frame.right - width, frame.top + width, frame.right, frame.bottom - width)
            };
            int used = 0;
            for (int edge = 0; edge < edges.length; edge++) {
                android.graphics.Region visible = new android.graphics.Region(edges[edge]);
                subtractFrontWindows(visible, current);
                android.graphics.RegionIterator pieces = new android.graphics.RegionIterator(visible);
                Rect part = new Rect();
                while (pieces.next(part)) {
                    View strip;
                    if (used < current.borders.size()) {
                        strip = current.borders.get(used);
                        align(strip, (WindowManager.LayoutParams) strip.getLayoutParams(), part);
                    } else {
                        strip = new View(windowContext);
                        strip.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                        WindowManager.LayoutParams lp = params(part.width(), part.height(), part.left, part.top);
                        lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                        lp.alpha = Math.min(0.8f, getSystemService(android.hardware.input.InputManager.class)
                                .getMaximumObscuringOpacityForTouch());
                        lp.setTitle("Smart S freeform border " + item.getKey());
                        if (!add(strip, lp)) return false;
                        current.borders.add(strip);
                        alignAfterLayout(strip, lp, new Rect(part));
                    }
                    if (!Integer.valueOf(edge).equals(strip.getTag())) {
                        GradientDrawable.Orientation[] directions = {GradientDrawable.Orientation.TOP_BOTTOM,
                                GradientDrawable.Orientation.BOTTOM_TOP, GradientDrawable.Orientation.LEFT_RIGHT,
                                GradientDrawable.Orientation.RIGHT_LEFT};
                        strip.setBackground(new GradientDrawable(directions[edge], new int[]{
                                0xff101824, 0xff101824, current.focused ? 0xff59e8ff : 0xffedf3ff, 0xffffffff}));
                        strip.setTag(edge);
                    }
                    used++;
                }
            }
            while (current.borders.size() > used) {
                View extra = current.borders.remove(current.borders.size() - 1);
                overlays.remove(extra);
                overlayOrigins.remove(extra);
                wm.removeViewImmediate(extra);
            }
        }
        return true;
    }

    private void align(View view, WindowManager.LayoutParams lp, Rect target) {
        if (view == null || lp == null || !view.isAttachedToWindow()) return;
        // Android may translate overlay gravity into its own containing-frame origin. Measure
        // that offset from the actual attached view instead of assuming an origin of (0,0).
        android.graphics.Point origin = overlayOrigins.get(view);
        if (origin == null) {
            if (view.getWidth() <= 0 || view.getHeight() <= 0) return;
            int[] actual = new int[2];
            view.getLocationOnScreen(actual);
            origin = new android.graphics.Point(actual[0] - lp.x, actual[1] - lp.y);
            overlayOrigins.put(view, origin);
        }
        // Use one measured origin per attached view. Never accumulate corrections from a
        // pending layout while processing rapid drag events.
        int nextX = target.left - origin.x;
        int nextY = target.top - origin.y;
        if (nextX == lp.x && nextY == lp.y && lp.width == target.width()
                && lp.height == target.height()) return;
        lp.x = nextX; lp.y = nextY; lp.width = target.width(); lp.height = target.height();
        try { TemporaryFloatingVisibility.update(wm,view, lp); } catch (RuntimeException ignored) { }
    }

    private void alignAfterLayout(View view, WindowManager.LayoutParams lp, Rect target) {
        view.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                 int ol, int ot, int or, int ob) {
                if (v.getWidth() <= 0 || v.getHeight() <= 0) return;
                v.removeOnLayoutChangeListener(this);
                v.post(() -> { if (!destroyed && overlays.contains(v)) align(v, lp, target); });
            }
        });
        view.post(() -> { if (!destroyed && overlays.contains(view)) align(view, lp, target); });
    }

    private void alignDecoration(int id, Rect frame, Rect area) {
        Decoration decor = decorations.get(id);
        if (decor == null || frame.isEmpty()) return;
        Rect shown = new Rect(frame);
        if (!shown.intersect(area)) return;
        decor.frame.set(shown);
        for (Occluder occluder : occluders) {
            if (occluder.order == decor.order) {
                occluder.frame.set(shown);
                occluder.caption.set(FreeformGeometry.caption(shown, area, dp(40)));
            }
        }
        updateBorders();
        for (Decoration d : decorations.values()) {
            positionControl(d.title, d.titleParams, FreeformGeometry.caption(d.frame, area, dp(40)), d);
            positionControl(d.corner, d.cornerParams, FreeformGeometry.corner(d.frame, dp(30)), d);
        }
    }

    private boolean addFullscreenRestore(NativeTaskClient.Task task, Rect area) {
        // Fullscreen content must not retain the detached title bar or resize handle.
        TextView restore = control("▣", R.string.freeform_restore, () -> operate(task, "restore", null));
        restore.setTextSize(18f);
        restore.setBackground(background(true));
        int size = dp(38);
        Rect target = new Rect(area.right - size - dp(4), area.top + dp(4),
                area.right - dp(4), area.top + dp(4) + size);
        WindowManager.LayoutParams lp = params(size, size, target.left, target.top);
        lp.setTitle("Smart S freeform restore " + task.id);
        boolean added = add(restore, lp);
        if (added) alignAfterLayout(restore, lp, target);
        return added;
    }

    private boolean addTitle(NativeTaskClient.Task task, Rect title, Rect area, Decoration decor) {
        LinearLayout bar = new LinearLayout(windowContext);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(background(false));
        ImageView icon = new ImageView(windowContext);
        icon.setImageDrawable(nativeIcon(task));
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setPadding(dp(4), dp(4), dp(4), dp(4));
        int buttonWidth = Math.min(dp(40), Math.max(1, title.width() / 6));
        bar.addView(icon, new LinearLayout.LayoutParams(Math.min(dp(30), buttonWidth), title.height()));
        TextView label = new TextView(windowContext);
        label.setText(nativeLabel(task));
        label.setTextColor(Color.WHITE);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setTextSize(12f);
        label.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(label, new LinearLayout.LayoutParams(0, title.height(), 1f));
        WindowManager.LayoutParams lp = params(title.width(), title.height(), title.left, title.top);
        lp.setTitle("Smart S freeform title " + task.id);
        bar.addView(control("‹", R.string.freeform_back, () -> operate(task, "back", null)),
                new LinearLayout.LayoutParams(buttonWidth, title.height()));
        bar.addView(control("−", R.string.freeform_minimize,
                () -> operate(task, "minimize", null)), new LinearLayout.LayoutParams(buttonWidth, title.height()));
        if (task.mode == 5) {
            label.setOnClickListener(v -> operate(task, "focus", null));
            drag(label, bar, lp, task, area, 0);
            icon.setOnClickListener(v -> operate(task, "focus", null));
            drag(icon, bar, lp, task, area, 0);
        }
        bar.addView(control("□", R.string.freeform_maximize,
                () -> operate(task, "maximize", null)),
                new LinearLayout.LayoutParams(buttonWidth, title.height()));
        bar.addView(control("×", R.string.freeform_close, () -> operate(task, "close", null)),
                new LinearLayout.LayoutParams(buttonWidth, title.height()));
        FrameLayout host = controlHost(bar, title);
        decor.title = host; decor.titleParams = lp;
        positionControl(host, lp, title, decor);
        boolean added = add(host, lp);
        if (added && host.getVisibility() == View.VISIBLE) alignAfterLayout(host, lp, exposedControl(title, decor));
        return added;
    }

    private boolean addResize(NativeTaskClient.Task task, Rect handle, Rect area, Decoration decor) {
        TextView view = control("◢", R.string.freeform_resize, () -> {});
        view.setTextSize(16f);
        view.setBackground(background(false));
        WindowManager.LayoutParams lp = params(handle.width(), handle.height(), handle.left, handle.top);
        lp.setTitle("Smart S freeform corner " + task.id);
        drag(view, view, lp, task, area, 1);
        FrameLayout host = controlHost(view, handle);
        decor.corner = host; decor.cornerParams = lp;
        positionControl(host, lp, handle, decor);
        boolean added = add(host, lp);
        if (added && host.getVisibility() == View.VISIBLE) alignAfterLayout(host, lp, exposedControl(handle, decor));
        return added;
    }

    private boolean addBubble(NativeTaskClient.Task task, FreeformSession.Entry entry,
                              Rect area, int index, boolean numbered) {
        int size = dp(54);
        int x = entry.bubbleX < 0 ? area.right - size - dp(6) : entry.bubbleX;
        int y = entry.bubbleY < 0 ? area.top + dp(64 + index * 62) : entry.bubbleY;
        x = FreeformTaskPolicy.clamp(x, area.left, area.right - size);
        y = FreeformTaskPolicy.clamp(y, area.top, area.bottom - size);
        FrameLayout bubble = new FrameLayout(windowContext);
        bubble.setBackground(background(true));
        ImageView image = new ImageView(windowContext);
        image.setImageDrawable(nativeIcon(task)); // Exact activity icon, then package icon; no icon pack.
        image.setPadding(dp(7), dp(7), dp(7), dp(7));
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bubble.addView(image, new FrameLayout.LayoutParams(size, size));
        if (numbered) {
            TextView badge = new TextView(windowContext);
            badge.setText(String.valueOf(task.id));
            badge.setTextSize(9f); badge.setTextColor(Color.WHITE);
            badge.setGravity(Gravity.CENTER); badge.setBackground(background(false));
            bubble.addView(badge, new FrameLayout.LayoutParams(dp(25), dp(16), Gravity.BOTTOM | Gravity.END));
        }
        bubble.setContentDescription(getString(R.string.freeform_restore_app, nativeLabel(task), task.id));
        bubble.setOnClickListener(v -> operate(task, "restore", null));
        WindowManager.LayoutParams lp = params(size, size, x, y);
        lp.setTitle("Smart S freeform bubble " + task.id);
        drag(bubble, bubble, lp, task, area, 2);
        boolean added = add(bubble, lp);
        if (added) {TemporaryFloatingVisibility.mark(bubble,true,TemporaryFloatingVisibility.taskKey(task));alignAfterLayout(bubble, lp, new Rect(x, y, x + size, y + size));}
        return added;
    }

    /**
     * A gesture owns one task and one bounded root process. Motion events coalesce into the
     * latest desired rectangle; the UI moves BOTH controls only on observed surface geometry.
     * No speculative title/corner movement or unbounded command queue.
     */
    private final class GestureRun implements Runnable {
        final NativeTaskClient.Task task;
        final Rect area;
        private Rect wanted;
        private boolean finished, cancelled;
        GestureRun(NativeTaskClient.Task task, Rect area) {
            this.task = task; this.area = new Rect(area);
        }
        synchronized void offer(Rect bounds, boolean end) {
            if (cancelled) return;
            wanted = new Rect(bounds); finished = end; notifyAll();
        }
        synchronized void cancel() { cancelled = true; notifyAll(); }
        @Override public void run() {
            boolean success = false;
            try (NativeTaskClient.Gesture pipe = new NativeTaskClient(FreeformOverlayService.this).new Gesture(task)) {
                while (true) {
                    Rect next; boolean end;
                    synchronized (this) {
                        // Prevent an orphan process/worker if Android never sends ACTION_UP.
                        long deadline = SystemClock.elapsedRealtime() + 15000;
                        while (wanted == null && !cancelled) {
                            long left = deadline - SystemClock.elapsedRealtime();
                            if (left <= 0) { cancelled = true; break; }
                            wait(left);
                        }
                        if (cancelled) break;
                        next = wanted; wanted = null; end = finished;
                    }
                    NativeTaskClient.Task observed = pipe.send(next, end);
                    if (observed == null || observed.id != task.id || !task.component.equals(observed.component)) break;
                    Rect frame = new Rect(observed.frame);
                    main.post(() -> {
                        if (!destroyed && screenReady && activeGesture == this)
                            alignDecoration(task.id, frame, area);
                    });
                    if (end) {
                        success = FreeformSession.finishGesture(FreeformOverlayService.this, observed, next);
                        break;
                    }
                }
            } catch (Exception failure) { /* Report only after reconciling actual task state. */ }
            final boolean ok = success;
            main.post(() -> {
                if (destroyed || activeGesture != this) return;
                activeGesture = null;
                dragging = 0;
                complete(ok);
            });
        }
    }

    private void drag(View target, View window, WindowManager.LayoutParams lp,
                      NativeTaskClient.Task task, Rect area, int kind) {
        View.OnTouchListener touch = new View.OnTouchListener() {
            float downX, downY;
            int initialX, initialY, dx, dy;
            boolean moved, down;
            GestureRun gesture;
            final int slop = ViewConfiguration.get(windowContext).getScaledTouchSlop();
            Rect desired() {
                Rect next = new Rect(task.bounds);
                Rect safe = FreeformGeometry.contentArea(area, dp(40));
                if (kind == 0) next.offset(dx, dy);
                else {
                    next.right = Math.max(next.left + dp(150), next.right + dx);
                    next.bottom = Math.max(next.top + dp(180), next.bottom + dy);
                    next.right = Math.min(next.right, safe.right);
                    next.bottom = Math.min(next.bottom, safe.bottom);
                }
                return FreeformGeometry.fit(next, safe, dp(150));
            }
            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        if (busy || stopping || destroyed || dragging > 0) return false;
                        down = true; moved = false; dx = 0; dy = 0; gesture = null;
                        downX = event.getRawX(); downY = event.getRawY();
                        int[] actual = new int[2]; window.getLocationOnScreen(actual);
                        initialX = actual[0]; initialY = actual[1];
                        dragging++;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                    case MotionEvent.ACTION_UP:
                        if (!down) return false;
                        dx = Math.round(event.getRawX() - downX);
                        dy = Math.round(event.getRawY() - downY);
                        if (Math.abs(dx) > slop || Math.abs(dy) > slop) moved = true;
                        boolean end = event.getActionMasked() == MotionEvent.ACTION_UP;
                        if (!moved) {
                            if (end) { down = false; dragging = 0; view.performClick(); }
                            return true;
                        }
                        if (kind == 2) {
                            int x = FreeformTaskPolicy.clamp(initialX + dx, area.left, area.right - lp.width);
                            int y = FreeformTaskPolicy.clamp(initialY + dy, area.top, area.bottom - lp.height);
                            align(window, lp, new Rect(x, y, x + lp.width, y + lp.height));
                            if (end) { down = false; dragging = 0; moveBubble(task, x, y); }
                            return true;
                        }
                        if (gesture == null) {
                            gesture = new GestureRun(task, area);
                            activeGesture = gesture; busy = true;
                            worker.execute(gesture);
                        }
                        gesture.offer(desired(), end);
                        if (end) down = false;
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        if (!down) return false;
                        down = false;
                        if (gesture != null) gesture.cancel();
                        else { dragging = 0; if(kind!=2)signature = ""; requestRefresh(); }
                        return true;
                    default: return true;
                }
            }
        };
        if(kind==2)BubbleMenu.install(target,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                menuActions(task),touch,true);
        else target.setOnTouchListener(kind==0?TemporaryFloatingVisibility.hideHold(touch):touch);
    }

    private BubbleMenu.Actions menuActions(NativeTaskClient.Task task){
        return new BubbleMenu.Actions(()->operate(task,"restore",null),()->operate(task,"maximize",null),
                ()->TemporaryFloatingVisibility.hideOne(TemporaryFloatingVisibility.taskKey(task)),
                ()->operate(task,"close",null));
    }
    private void moveBubble(NativeTaskClient.Task task, int x, int y) {
        if (busy || stopping || destroyed) return;
        busy = true;
        worker.execute(() -> {
            boolean ok = FreeformSession.moveBubble(this, task.id, task.component, x, y);
            main.post(() -> complete(ok));
        });
    }

    private NativeTaskClient.Task pendingClose;

    private void operate(NativeTaskClient.Task task, String action, @Nullable Rect bounds) {
        if (stopping || destroyed) return;
        if (busy) {
            if ("close".equals(action)) pendingClose = task;
            return;
        }
        Rect area;
        try { area = displayAreaFor(wm); }
        catch (RuntimeException unavailable) { return; }
        if (area.isEmpty()) return;
        busy = true;
        if ("maximize".equals(action)) maximizing = task;
        LiveMiniWindow live=miniatures.get(task.id);
        if(live!=null)live.input.cancel();
        main.removeCallbacks(poll); main.removeCallbacks(periodicPoll);
        // Do not leave standalone border strips on the old surface while Android reparents it.
        if ("minimize".equals(action) || "maximize".equals(action) || "close".equals(action)) {
            Decoration decor = decorations.remove(task.id);
            if (decor != null) {
                java.util.ArrayList<View> old = new java.util.ArrayList<>(decor.borders);
                if (decor.title != null) old.add(decor.title);
                if (decor.corner != null) old.add(decor.corner);
                for (View view : old) {
                    overlays.remove(view);
                    overlayOrigins.remove(view);
                    try { wm.removeViewImmediate(view); } catch (RuntimeException ignored) { }
                }
                signature = "";
            }
        }
        worker.execute(() -> {
            boolean ok;
            try { ok = FreeformSession.operate(this, task.id, task.component, action, bounds, area); }
            catch (RuntimeException failure) { ok = false; }
            final boolean result = ok;
            main.post(() -> {
                if ("maximize".equals(action)) {
                    if (result) lastMaximized = task;
                    maximizing = null;
                }
                complete(result, false);
            });
        });
    }

    private void complete(boolean ok) { complete(ok, true); }

    private void complete(boolean ok, boolean rebuild) {
        if (destroyed) return;
        busy = false;
        if (pendingClose != null) {
            NativeTaskClient.Task next = pendingClose;
            pendingClose = null;
            operate(next, "close", null);
            return;
        }
        if (!ok) Toast.makeText(this, R.string.freeform_operation_unverified, Toast.LENGTH_LONG).show();
        if (rebuild) signature = "";
        requestRefresh();
    }
}
