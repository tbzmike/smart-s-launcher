package fr.neamar.kiss.freeform;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.*;
import androidx.annotation.RequiresApi;
import androidx.preference.PreferenceManager;
import fr.neamar.kiss.DataHandler;
import fr.neamar.kiss.KissApplication;
import fr.neamar.kiss.db.DBHelper;
import fr.neamar.kiss.db.HistoryMode;
import fr.neamar.kiss.db.ValuedHistoryRecord;
import fr.neamar.kiss.pojo.AppPojo;
import fr.neamar.kiss.pojo.Pojo;
import fr.neamar.kiss.result.AppResult;
import fr.neamar.kiss.result.Result;
import java.util.*;
 
 /** Main-thread overlay for the application process. Only an open panel
  * holds rows; the existing provider pool provides the indexed snapshot on demand. */
@RequiresApi(35)
public final class SmartFloatingSidebar {
    private static java.lang.ref.WeakReference<SmartFloatingSidebar> current = new java.lang.ref.WeakReference<>(null);

    static SmartFloatingSidebar current() { return current.get(); }

    public static void install(Context app) {
        if (current() != null) return;
        Context window = FreeformOverlayService.overlayContext(app);
        SmartFloatingSidebar sidebar = new SmartFloatingSidebar(window, window.getSystemService(WindowManager.class));
        current = new java.lang.ref.WeakReference<>(sidebar);
        android.content.IntentFilter filter = new android.content.IntentFilter();
        filter.addAction(android.content.Intent.ACTION_SCREEN_ON);
        filter.addAction(android.content.Intent.ACTION_SCREEN_OFF);
        filter.addAction(android.content.Intent.ACTION_USER_PRESENT);
        filter.addAction(android.content.Intent.ACTION_CONFIGURATION_CHANGED);
        app.registerReceiver(new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, android.content.Intent event) {
                if (android.content.Intent.ACTION_CONFIGURATION_CHANGED.equals(event.getAction())) sidebar.relayout();
                else sidebar.sync();
            }
        }, filter, Context.RECEIVER_NOT_EXPORTED);
        app.getSystemService(android.app.AppOpsManager.class).startWatchingMode(
                android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, app.getPackageName(),
                (op, pkg) -> sidebar.main.post(sidebar::sync));
        refreshHandle();
    }

    public static void setSettingsVisible(boolean visible) {
        SmartFloatingSidebar sidebar = current();
        if (sidebar != null) sidebar.settingsVisible(visible);
    }

    public static void refreshHandle() {
        SmartFloatingSidebar sidebar = current();
        if (sidebar != null) sidebar.sync();
    }

    private void requestRunningTasks() {
        final int request = generation;
        android.os.AsyncTask.THREAD_POOL_EXECUTOR.execute(() -> {
            List<NativeTaskClient.Task> tasks = new NativeTaskClient(context).list(false);
            main.post(() -> {
                if (generation == request && wantsRunningTasks() && tasks != null) updateTasks(tasks);
            });
        });
    }

    private final Context context;
    private final WindowManager wm;
     private final SharedPreferences prefs;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final SharedPreferences.OnSharedPreferenceChangeListener listener;
    private TextView handle;
    private LinearLayout panel;
    private ArrayAdapter<AppPojo> adapter;
    private List<AppPojo> all=Collections.emptyList();
    private Set<String> favorites=Collections.emptySet(),recent=Collections.emptySet(),running=Collections.emptySet();
    private final android.util.LruCache<String,android.graphics.drawable.Drawable> icons =
            new android.util.LruCache<>(96);
    private java.util.concurrent.FutureTask<Void> iconWork;
    private final Runnable loadVisibleIcons = this::startVisibleIconLoad;
    private android.graphics.drawable.Drawable iconPlaceholder;
    private String section="All",query="";
    private ListView sidebarList;
    private final Map<String,TextView> tabsByName=new LinkedHashMap<>();
    private int generation;
    private boolean destroyed,settingsVisible,removingHandle;
    private final Runnable recoverHandle=this::sync;
    private long lastLaunch;
    private int attachFailures;
    SmartFloatingSidebar(Context c,WindowManager wm){
        context=c;this.wm=wm;
        prefs=PreferenceManager.getDefaultSharedPreferences(c);
        listener=(p,key)->{if(key!=null&&(key.startsWith("smart-sidebar-")||key.equals("root-mode")))
            main.post(this::relayout);};
        prefs.registerOnSharedPreferenceChangeListener(listener);
    }
    private int dp(int n){return Math.round(n*context.getResources().getDisplayMetrics().density);}
    private boolean left(){return "left".equals(prefs.getString("smart-sidebar-side","right"));}
    private boolean allowed(){
        return !destroyed&&!settingsVisible&&prefs.getBoolean("smart-sidebar-enabled",false)
                &&context.getSystemService(PowerManager.class).isInteractive()
                &&!context.getSystemService(KeyguardManager.class).isKeyguardLocked()
                &&KissApplication.getApplication(context).getRootHandler().isRootActivated()
                &&Settings.canDrawOverlays(context)&&!TemporaryFloatingVisibility.hidden();
    }
    void sync(){
        if(!allowed()){if(panel!=null)close();if(handle!=null||main.hasCallbacks(recoverHandle))dropHandle();return;}
        if(handle!=null&&handle.isAttachedToWindow()){attachFailures=0;return;}
        if(handle!=null)dropHandle();
        TextView h=new TextView(context);
        h.setText(left()?"›":"‹");h.setTextSize(17);h.setGravity(Gravity.CENTER);h.setTextColor(Color.WHITE);
        h.setContentDescription("Open Smart S floating app sidebar");
        h.setBackground(shape(0xff334155));h.setAlpha(Math.max(10,Math.min(100,prefs.getInt("smart-sidebar-opacity",55)))/100f);
        h.setOnClickListener(v->toggle());
        h.setOnTouchListener(new View.OnTouchListener(){
            float x,y;
            public boolean onTouch(View v,MotionEvent e){
                switch(e.getActionMasked()){
                    case MotionEvent.ACTION_DOWN:x=e.getRawX();y=e.getRawY();return true;
                    case MotionEvent.ACTION_MOVE:return true;
                    case MotionEvent.ACTION_UP:
                        float dx=e.getRawX()-x,dy=e.getRawY()-y;
                        String mode=prefs.getString("smart-sidebar-gesture","both");
                        boolean tap=Math.hypot(dx,dy)<dp(12);
                        boolean swipe=(left()?dx:-dx)>dp(28)&&Math.abs(dx)>Math.abs(dy);
                        if((tap&&!"swipe".equals(mode))||(swipe&&!"tap".equals(mode)))v.performClick();
                        return true;
                    case MotionEvent.ACTION_CANCEL:return true;
                    default:return true;
                }
            }
        });
        WindowManager.LayoutParams p=params(dp(22),dp(Math.max(20,Math.min(120,prefs.getInt("smart-sidebar-length",45)))),false,"Smart S floating sidebar handle");
        p.gravity=(left()?Gravity.LEFT:Gravity.RIGHT)|Gravity.CENTER_VERTICAL;p.x=dp(8);
        h.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            public void onViewAttachedToWindow(View v){attachFailures=0;}
            public void onViewDetachedFromWindow(View v){
                if(handle==v){handle=null;if(!removingHandle)retryHandle();}
            }
        });
        try {
            TemporaryFloatingVisibility.add(wm,h,p);
            handle=h;
            if (!h.isAttachedToWindow()) retryHandle();
        } catch (RuntimeException unavailable) {
            android.util.Log.w("SmartSidebar","Handle unavailable",unavailable);
            retryHandle();
        }
    }
    private void retryHandle() {
        if (allowed() && attachFailures < 4 && !main.hasCallbacks(recoverHandle)) {
            main.postDelayed(recoverHandle, 250L << attachFailures++);
        }
    }
    private void dropHandle(){main.removeCallbacks(recoverHandle);removingHandle=true;
        View old=handle;handle=null;remove(old);removingHandle=false;}
    void settingsVisible(boolean visible){if(settingsVisible==visible)return;settingsVisible=visible;sync();}
    void relayout(){close();dropHandle();attachFailures=0;sync();}
    boolean wantsRunningTasks(){return panel!=null&&"Running".equals(section);}
    void updateTasks(List<NativeTaskClient.Task> tasks){
        if(!prefs.getBoolean("smart-sidebar-enabled",false))return;
        Set<String> next=new HashSet<>();
        for(NativeTaskClient.Task t:tasks)if(t.user==NativeTaskClient.USER&&t.type==1)next.add(t.pkg);
        if(!next.equals(running)){running=next;if(panel!=null&&"Running".equals(section)){rememberScroll();filter();restoreScroll();}}
        sync();
    }
    private WindowManager.LayoutParams params(int width,int height,boolean focus,String title){
        int flags=WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL|WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if(!focus)flags|=WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM;
        else flags|=WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        WindowManager.LayoutParams p=new WindowManager.LayoutParams(width,height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,flags,PixelFormat.TRANSLUCENT);
        p.setTitle(title);p.softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
        return p;
    }
    private GradientDrawable shape(int color){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(10));return d;
    }
    private void toggle(){if(panel!=null)close();else open();}
    private void open(){
        if(!allowed()||panel!=null)return;
        final int request=++generation;
        section=prefs.getString("sidebar-last-category","All");
        if(!Arrays.asList("All","Fav","Recent","Running","Frozen").contains(section))section="All";
        query="";lastLaunch=0;
        LinearLayout root=new LinearLayout(context){
            @Override public boolean dispatchKeyEvent(KeyEvent event){
                if(event.getKeyCode()==KeyEvent.KEYCODE_BACK&&event.getAction()==KeyEvent.ACTION_UP){close();return true;}
                return super.dispatchKeyEvent(event);
            }
        };
        root.setOrientation(LinearLayout.VERTICAL);root.setPadding(dp(8),dp(8),dp(8),dp(8));root.setBackground(shape(0xff1e293b));
        root.setFocusableInTouchMode(true);root.setOnTouchListener((v,e)->{if(e.getAction()==MotionEvent.ACTION_OUTSIDE){close();return true;}return false;});
        TextView title=new TextView(context);title.setText("Floating apps   ×");title.setTextColor(Color.WHITE);title.setTextSize(18);
        title.setPadding(dp(6),dp(8),dp(6),dp(8));title.setOnClickListener(v->close());root.addView(title);
        if(prefs.getBoolean("smart-sidebar-search",true)){
            EditText search=new EditText(context);search.setSingleLine();search.setHint("Search installed apps");search.setTextColor(Color.WHITE);search.setHintTextColor(0xffcbd5e1);
            root.addView(search,new LinearLayout.LayoutParams(-1,dp(48)));
            search.addTextChangedListener(new TextWatcher(){
                public void beforeTextChanged(CharSequence text,int start,int count,int after){}
                public void onTextChanged(CharSequence text,int start,int before,int count){query=text.toString();filter();}
                public void afterTextChanged(Editable editable){}
            });
        }
        LinearLayout tabs=new LinearLayout(context);tabs.setOrientation(LinearLayout.HORIZONTAL);
        for(String name:new String[]{"All","Fav","Recent","Running","Frozen"}){
            TextView tab=new TextView(context);tab.setText(name);tab.setTextColor(Color.WHITE);tab.setTextSize(11);tab.setGravity(Gravity.CENTER);
            tabsByName.put(name,tab);
            tab.setOnClickListener(v->{if(section.equals(name))return;rememberScroll();section=name;
                prefs.edit().putString("sidebar-last-category",section).apply();filter();restoreScroll();paintTabs();
                if(wantsRunningTasks())requestRunningTasks();});
            tabs.addView(tab,new LinearLayout.LayoutParams(0,dp(42),1));
        }root.addView(tabs);paintTabs();
        TextView empty=new TextView(context);empty.setText("Loading installed apps…");empty.setTextColor(Color.WHITE);empty.setPadding(dp(8),dp(8),dp(8),dp(8));root.addView(empty);
        ListView list=new ListView(context);sidebarList=list;list.setDividerHeight(0);root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        iconPlaceholder = context.getDrawable(android.R.drawable.sym_def_app_icon);
        if (iconPlaceholder == null) iconPlaceholder = new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);
        iconPlaceholder.setBounds(0, 0, dp(26), dp(26));
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int scrollState) {
                if (scrollState == SCROLL_STATE_IDLE) queueVisibleIconLoad();
            }
            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                if (visible > 0) queueVisibleIconLoad();
            }
        });
        adapter=new ArrayAdapter<AppPojo>(context,android.R.layout.simple_list_item_1,new ArrayList<>()){
            @Override public View getView(int position,View convert,ViewGroup parent){
                TextView row=(TextView)super.getView(position,convert,parent);
                AppPojo app=getItem(position);row.setText(app.getName()+(app.isDisabled()?"  · Frozen":""));row.setTextColor(Color.WHITE);
                row.setPadding(dp(8),dp(10),dp(8),dp(10));row.setCompoundDrawablePadding(dp(10));
                row.setTag(app);
                android.graphics.drawable.Drawable icon=icons.get(app.id);
                setRowIcon(row, icon == null ? iconPlaceholder : icon);
                if (icon == null) queueVisibleIconLoad();
                row.setAlpha(app.isDisabled()?0.72f:1f);
                return row;
            }
        };
        list.setAdapter(adapter);list.setEmptyView(empty);
        list.setOnItemClickListener((parent,v,position,id)->{
            if(!allowed()||adapter==null)return;
            long now=android.os.SystemClock.elapsedRealtime();if(lastLaunch!=0&&now-lastLaunch<1200)return;lastLaunch=now;
            AppPojo selected=adapter.getItem(position);if(selected==null)return;
            Pojo canonical=KissApplication.getApplication(context).getDataHandler().getPojo(selected.getHistoryId());
            AppResult result=(AppResult)Result.fromPojo(null,canonical instanceof AppPojo?canonical:selected);
            result.launchFromSidebar(context);
            if(prefs.getBoolean("smart-sidebar-autoclose",true))close();
        });
        Rect bounds=wm.getCurrentWindowMetrics().getBounds();
        WindowManager.LayoutParams p=params(Math.min(dp(300),bounds.width()*3/4),Math.min(dp(520),bounds.height()*2/3),true,"Smart S floating app sidebar");
        p.gravity=(left()?Gravity.LEFT:Gravity.RIGHT)|Gravity.CENTER_VERTICAL;p.x=dp(8);
        try{TemporaryFloatingVisibility.add(wm,root,p);panel=root;root.requestFocus();queueVisibleIconLoad();
            if(wantsRunningTasks())requestRunningTasks();}
        catch(RuntimeException failure){close();return;}
        // Reuse Android's existing provider loader pool, rather than blocking the native
        // task/gesture worker with PackageManager and catalog queries.
        android.os.AsyncTask.THREAD_POOL_EXECUTOR.execute(()->{
            try {
            DataHandler data=KissApplication.getApplication(context).getDataHandler();
            List<AppPojo> apps=data.getSidebarApplications();
            apps.sort(Comparator.comparing(AppPojo::getName,String.CASE_INSENSITIVE_ORDER));
            Set<String> fav=new HashSet<>(),rec=new LinkedHashSet<>();
            for(Pojo p0:data.getFavoritesIncludingDisabled())fav.add(p0.getHistoryId());
            for(ValuedHistoryRecord record:DBHelper.getHistory(context,80,HistoryMode.RECENCY))rec.add(record.record);
            main.post(()->{
                if(panel!=root||generation!=request)return;
                all=apps;favorites=fav;recent=rec;empty.setText("No matching installed apps");filter();restoreScroll();
            });
            }catch(RuntimeException unavailable){
                android.util.Log.w("SmartSidebar","Indexed application list unavailable",unavailable);
                main.post(()->{if(panel==root&&generation==request)empty.setText("App list unavailable. Close and reopen.");});
            }
        });
    }
    private void setRowIcon(TextView row, android.graphics.drawable.Drawable icon) {
        if (icon != null) icon.setBounds(0, 0, dp(26), dp(26));
        // Avoid triggering layout repeatedly when the same icon remains attached.
        if (row.getCompoundDrawablesRelative()[0] != icon) {
            row.setCompoundDrawablesRelative(icon, null, null, null);
        }
    }

    private void queueVisibleIconLoad() {
        if (panel != null && iconWork == null && !main.hasCallbacks(loadVisibleIcons)) {
            main.post(loadVisibleIcons);
        }
    }

    /** At most one batch, containing only currently visible rows. No icon Binder calls
     * or package resource inflation on the touch/scroll thread. Pending row bindings
     * are checked against the current identity instead of a recycled ListView row. */
    private void startVisibleIconLoad() {
        if (panel == null || sidebarList == null || iconWork != null) return;
        Map<String, android.content.ComponentName> wanted = new LinkedHashMap<>();
        for (int i = 0; i < sidebarList.getChildCount(); i++) {
            View child = sidebarList.getChildAt(i);
            if (!(child instanceof TextView) || !(child.getTag() instanceof AppPojo)) continue;
            AppPojo app = (AppPojo) child.getTag();
            android.graphics.drawable.Drawable cached = icons.get(app.id);
            if (cached != null) setRowIcon((TextView) child, cached);
            else wanted.put(app.id, app.getComponent());
        }
        if (wanted.isEmpty()) return;
        final int request = generation;
        iconWork = new java.util.concurrent.FutureTask<>(() -> {
            Map<String, android.graphics.drawable.Drawable> loaded = new LinkedHashMap<>();
            for (Map.Entry<String, android.content.ComponentName> entry : wanted.entrySet()) {
                if (Thread.currentThread().isInterrupted()) return null;
                android.graphics.drawable.Drawable icon;
                try {
                    icon = context.getPackageManager().getActivityIcon(entry.getValue());
                } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException ignored) {
                    icon = null;
                }
                // Null is recorded too: a missing package must not keep restarting the loader.
                loaded.put(entry.getKey(), icon);
            }
            main.post(() -> {
                if (generation != request || panel == null) return;
                iconWork = null;
                for (Map.Entry<String, android.graphics.drawable.Drawable> entry : loaded.entrySet()) {
                    android.graphics.drawable.Drawable icon = entry.getValue();
                    if (icon == null) icon = iconPlaceholder;
                    if (icon != null) icons.put(entry.getKey(), icon);
                }
                // Re-read the attached children after the batch. Never write old icons onto
                // recycled rows; if scrolling exposed new rows, fetch that new batch next.
                startVisibleIconLoad();
            });
            return null;
        });
        try {
            android.os.AsyncTask.THREAD_POOL_EXECUTOR.execute(iconWork);
        } catch (java.util.concurrent.RejectedExecutionException overloaded) {
            iconWork = null; // A later visible-row or scroll event can retry.
        }
    }

    private void filter(){
        if(adapter==null)return;
        String term=query.trim().toLowerCase(Locale.ROOT);
        List<AppPojo> selected=new ArrayList<>();
        for(AppPojo app:all){
            // Text search is global across installed apps, including frozen ones.
            if(term.isEmpty()){
                if("Fav".equals(section)&&!favorites.contains(app.getHistoryId()))continue;
                if("Recent".equals(section)&&!recent.contains(app.getHistoryId()))continue;
                if("Running".equals(section)&&!running.contains(app.packageName))continue;
            }
            if("Frozen".equals(section)&&!app.isDisabled())continue;
            if(!term.isEmpty()&&!app.getName().toLowerCase(Locale.ROOT).contains(term)&&!app.packageName.toLowerCase(Locale.ROOT).contains(term))continue;
            selected.add(app);
        }
        if(term.isEmpty()&&"Recent".equals(section)){
            Map<String,Integer> order=new HashMap<>();int i=0;for(String id:recent)order.put(id,i++);
            selected.sort(Comparator.comparingInt(app->order.getOrDefault(app.getHistoryId(),Integer.MAX_VALUE)));
        }
        adapter.setNotifyOnChange(false);adapter.clear();adapter.addAll(selected);adapter.notifyDataSetChanged();
    }
    private void remove(View view){if(view!=null&&view.getParent()!=null)try{wm.removeViewImmediate(view);}catch(RuntimeException ignored){}}
    private void paintTabs(){for(Map.Entry<String,TextView> entry:tabsByName.entrySet())
        entry.getValue().setBackgroundColor(section.equals(entry.getKey())?0xff2563eb:Color.TRANSPARENT);}
    private void rememberScroll(){
        if(sidebarList==null||adapter==null||adapter.isEmpty()||!query.isEmpty())return;
        int first=sidebarList.getFirstVisiblePosition();
        View row=sidebarList.getChildAt(0);
        prefs.edit().putInt("sidebar-scroll:"+section,first)
            .putInt("sidebar-offset:"+section,row==null?0:row.getTop()).apply();
    }
    private void restoreScroll(){
        if(sidebarList==null||adapter==null||adapter.isEmpty()||!query.isEmpty())return;
        sidebarList.setSelectionFromTop(Math.min(adapter.getCount()-1,prefs.getInt("sidebar-scroll:"+section,0)),
                prefs.getInt("sidebar-offset:"+section,0));
    }
    private void close(){
        rememberScroll();generation++;
        main.removeCallbacks(loadVisibleIcons);
        if (iconWork != null) { iconWork.cancel(true); iconWork = null; }
        View oldPanel = panel;panel=null;remove(oldPanel);
        sidebarList=null;tabsByName.clear();adapter=null;
        all=Collections.emptyList();favorites=Collections.emptySet();recent=Collections.emptySet();
        icons.evictAll();iconPlaceholder=null;
    }
    void destroy(){destroyed=true;prefs.unregisterOnSharedPreferenceChangeListener(listener);close();dropHandle();}
}
