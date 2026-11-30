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
import java.util.concurrent.Executor;

 /** Main-thread overlay owned by the existing accessibility service. Only an open panel
  * holds rows; the existing task worker provides the indexed snapshot on demand. */
@RequiresApi(35)
final class SmartFloatingSidebar {
    private final Context context;
    private final WindowManager wm;
    private final Executor worker;
    private final SharedPreferences prefs;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final SharedPreferences.OnSharedPreferenceChangeListener listener;
    private TextView handle;
    private LinearLayout panel;
    private ArrayAdapter<AppPojo> adapter;
    private List<AppPojo> all=Collections.emptyList();
    private Set<String> favorites=Collections.emptySet(),recent=Collections.emptySet(),running=Collections.emptySet();
    private final Map<String,android.graphics.drawable.Drawable> icons=new HashMap<>();
    private String section="All",query="";
    private int generation;
    private boolean destroyed;
    private long lastLaunch;
    SmartFloatingSidebar(Context c,WindowManager wm,Executor worker){
        context=c;this.wm=wm;this.worker=worker;
        prefs=PreferenceManager.getDefaultSharedPreferences(c);
        listener=(p,key)->{if(key!=null&&(key.startsWith("smart-sidebar-")||key.equals("root-mode")))
            main.post(this::relayout);};
        prefs.registerOnSharedPreferenceChangeListener(listener);
    }
    private int dp(int n){return Math.round(n*context.getResources().getDisplayMetrics().density);}
    private boolean left(){return "left".equals(prefs.getString("smart-sidebar-side","right"));}
    private boolean allowed(){
        return !destroyed&&prefs.getBoolean("smart-sidebar-enabled",false)
                &&context.getSystemService(PowerManager.class).isInteractive()
                &&!context.getSystemService(KeyguardManager.class).isKeyguardLocked()
                &&KissApplication.getApplication(context).getRootHandler().isRootActivated()
                &&Settings.canDrawOverlays(context)&&!TemporaryFloatingVisibility.hidden();
    }
    void sync(){
        if(!allowed()){close();remove(handle);handle=null;return;}
        if(handle!=null)return;
        TextView h=new TextView(context);
        h.setText(left()?"›":"‹");h.setTextSize(17);h.setGravity(Gravity.CENTER);h.setTextColor(Color.WHITE);
        h.setContentDescription("Open Smart S floating app sidebar");
        h.setBackground(shape(0xff334155));h.setAlpha(Math.max(10,Math.min(100,prefs.getInt("smart-sidebar-opacity",55)))/100f);
        h.setOnClickListener(v->toggle());
        h.setOnTouchListener(TemporaryFloatingVisibility.hideHold(new View.OnTouchListener(){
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
        }));
        WindowManager.LayoutParams p=params(dp(22),dp(Math.max(20,Math.min(120,prefs.getInt("smart-sidebar-length",45)))),false,"Smart S floating sidebar handle");
        p.gravity=(left()?Gravity.LEFT:Gravity.RIGHT)|Gravity.CENTER_VERTICAL;p.x=dp(8);
        try{TemporaryFloatingVisibility.add(wm,h,p);handle=h;}catch(RuntimeException unavailable){android.util.Log.w("SmartSidebar","Handle unavailable",unavailable);}
    }
    void relayout(){close();remove(handle);handle=null;sync();}
    void updateTasks(List<NativeTaskClient.Task> tasks){
        if(!prefs.getBoolean("smart-sidebar-enabled",false))return;
        Set<String> next=new HashSet<>();
        for(NativeTaskClient.Task t:tasks)if(t.user==NativeTaskClient.USER&&t.type==1)next.add(t.pkg);
        if(!next.equals(running)){running=next;if(panel!=null&&"Running".equals(section))filter();}
        sync();
    }
    private WindowManager.LayoutParams params(int width,int height,boolean focus,String title){
        int flags=WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL|WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if(!focus)flags|=WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM;
        else flags|=WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        WindowManager.LayoutParams p=new WindowManager.LayoutParams(width,height,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,flags,PixelFormat.TRANSLUCENT);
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
        section="All";query="";lastLaunch=0;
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
            tab.setOnClickListener(v->{section=name;filter();});
            tabs.addView(tab,new LinearLayout.LayoutParams(0,dp(42),1));
        }root.addView(tabs);
        TextView empty=new TextView(context);empty.setText("Loading installed apps…");empty.setTextColor(Color.WHITE);empty.setPadding(dp(8),dp(8),dp(8),dp(8));root.addView(empty);
        ListView list=new ListView(context);list.setDividerHeight(0);root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        adapter=new ArrayAdapter<AppPojo>(context,android.R.layout.simple_list_item_1,new ArrayList<>()){
            @Override public View getView(int position,View convert,ViewGroup parent){
                TextView row=(TextView)super.getView(position,convert,parent);
                AppPojo app=getItem(position);row.setText(app.getName()+(app.isDisabled()?"  · Frozen":""));row.setTextColor(Color.WHITE);
                row.setPadding(dp(8),dp(10),dp(8),dp(10));row.setCompoundDrawablePadding(dp(10));
                android.graphics.drawable.Drawable icon=icons.get(app.id);
                if(icon==null){
                    try{icon=context.getPackageManager().getActivityIcon(app.getComponent());}
                    catch(android.content.pm.PackageManager.NameNotFoundException ignored){icon=context.getPackageManager().getDefaultActivityIcon();}
                    if(icon!=null){icon.setBounds(0,0,dp(26),dp(26));icons.put(app.id,icon);}
                }
                row.setCompoundDrawablesRelative(icon,null,null,null);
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
            if(prefs.getBoolean("smart-sidebar-autoclose",true))close();
            result.launchFromSidebar(context);
        });
        Rect bounds=wm.getCurrentWindowMetrics().getBounds();
        WindowManager.LayoutParams p=params(Math.min(dp(300),bounds.width()*3/4),Math.min(dp(520),bounds.height()*2/3),true,"Smart S floating app sidebar");
        p.gravity=(left()?Gravity.LEFT:Gravity.RIGHT)|Gravity.CENTER_VERTICAL;p.x=dp(8);
        try{TemporaryFloatingVisibility.add(wm,root,p);panel=root;root.requestFocus();}
        catch(RuntimeException failure){adapter=null;return;}
        worker.execute(()->{
            try {
            DataHandler data=KissApplication.getApplication(context).getDataHandler();
            List<AppPojo> source=data.getSidebarApplications();
            List<AppPojo> apps=new ArrayList<>();
            if(source!=null)for(AppPojo app:source)if(app.userHandle.isCurrentUser()&&!app.packageName.equals(context.getPackageName())){
                boolean disabled=!fr.neamar.kiss.utils.AppLaunchUtils.isActivityEnabledNow(context,app.getComponent());
                AppPojo row=new AppPojo(app.id,app.packageName,app.activityName,app.userHandle,
                        app.isExcluded(),app.isExcludedFromHistory(),app.isExcludedShortcuts(),disabled);
                row.setName(app.getName());
                apps.add(row);
            }
            apps.sort(Comparator.comparing(AppPojo::getName,String.CASE_INSENSITIVE_ORDER));
            Set<String> fav=new HashSet<>(),rec=new LinkedHashSet<>();
            for(Pojo p0:data.getFavoritesIncludingDisabled())fav.add(p0.getHistoryId());
            for(ValuedHistoryRecord record:DBHelper.getHistory(context,80,HistoryMode.RECENCY))rec.add(record.record);
            main.post(()->{
                if(panel!=root||generation!=request)return;
                all=apps;favorites=fav;recent=rec;empty.setText("No matching installed apps");filter();
            });
            }catch(RuntimeException unavailable){
                android.util.Log.w("SmartSidebar","Indexed application list unavailable",unavailable);
                main.post(()->{if(panel==root&&generation==request)empty.setText("App list unavailable. Close and reopen.");});
            }
        });
    }
    private void filter(){
        if(adapter==null)return;
        String term=query.trim().toLowerCase(Locale.ROOT);
        List<AppPojo> selected=new ArrayList<>();
        for(AppPojo app:all){
            if("Fav".equals(section)&&!favorites.contains(app.getHistoryId()))continue;
            if("Recent".equals(section)&&!recent.contains(app.getHistoryId()))continue;
            if("Running".equals(section)&&!running.contains(app.packageName))continue;
            if("Frozen".equals(section)&&!app.isDisabled())continue;
            if(!term.isEmpty()&&!app.getName().toLowerCase(Locale.ROOT).contains(term)&&!app.packageName.toLowerCase(Locale.ROOT).contains(term))continue;
            selected.add(app);
        }
        if("Recent".equals(section)){
            Map<String,Integer> order=new HashMap<>();int i=0;for(String id:recent)order.put(id,i++);
            selected.sort(Comparator.comparingInt(app->order.getOrDefault(app.getHistoryId(),Integer.MAX_VALUE)));
        }
        adapter.setNotifyOnChange(false);adapter.clear();adapter.addAll(selected);adapter.notifyDataSetChanged();
    }
    private void remove(View view){if(view!=null&&view.getParent()!=null)try{wm.removeViewImmediate(view);}catch(RuntimeException ignored){}}
    private void close(){generation++;remove(panel);panel=null;adapter=null;all=Collections.emptyList();favorites=Collections.emptySet();recent=Collections.emptySet();icons.clear();}
    void destroy(){destroyed=true;prefs.unregisterOnSharedPreferenceChangeListener(listener);close();remove(handle);handle=null;}
}
