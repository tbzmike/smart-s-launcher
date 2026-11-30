package fr.neamar.kiss.freeform;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import androidx.annotation.RequiresApi;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;

/** Main-thread visibility state. Keep live textures attached, with transparent
 * non-touchable windows while hidden. No new polling or background thread. */
@RequiresApi(35)
public final class TemporaryFloatingVisibility {
    private static volatile boolean hidden;
    private static boolean miniaturesHidden;
    private static final java.util.Set<String> hiddenKeys=new java.util.HashSet<>();
    private static final Map<View,Window> windows=new IdentityHashMap<>();
    private static final class Window {
        final WindowManager wm;
        WindowManager.LayoutParams desired, applied;
        boolean miniature;String key;
        Window(WindowManager wm,WindowManager.LayoutParams p){this.wm=wm;desired=p;}
    }
    private TemporaryFloatingVisibility(){}
    static boolean hidden(){return hidden;}
    public static void restoreOnHome(){
        boolean selective=miniaturesHidden||!hiddenKeys.isEmpty();
        miniaturesHidden=false;hiddenKeys.clear();
        if(hidden)setHidden(false);else if(selective)refreshVisibility();
    }
    static void hideMiniatures(){if(!miniaturesHidden){miniaturesHidden=true;refreshVisibility();}}
    static void hideOne(String key){if(key!=null&&hiddenKeys.add(key))refreshVisibility();}
    static String taskKey(NativeTaskClient.Task task){return task.id+"|"+task.component;}
    static void mark(View view,boolean miniature,String key){
        Window w=windows.get(view);if(w==null)return;
        if(w.miniature==miniature&&java.util.Objects.equals(w.key,key))return;
        boolean before=invisible(w);w.miniature=miniature;w.key=key;
        if(before!=invisible(w))try{apply(view,w);}catch(RuntimeException ignored){}
    }
    private static boolean invisible(Window w){return hidden||(w.miniature&&(miniaturesHidden||hiddenKeys.contains(w.key)));}
    static void hide(){setHidden(true);}
    private static void setHidden(boolean value){
        if(hidden==value)return;
        hidden=value;refreshVisibility();
        FreeformOverlayService.temporaryVisibilityChanged();
        FullscreenBubbleService.sidebarVisibilityChanged();
    }
    private static void refreshVisibility(){
        for(Map.Entry<View,Window> e:new ArrayList<>(windows.entrySet())){
            try{apply(e.getKey(),e.getValue());}catch(RuntimeException ignored){}
        }
    }
    private static WindowManager.LayoutParams effective(Window w){
        if(!invisible(w))return w.desired;
        WindowManager.LayoutParams p=new WindowManager.LayoutParams();
        p.copyFrom(w.desired);
        p.alpha=0f;p.flags|=WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        return p;
    }
    private static void apply(View view,Window w){
        WindowManager.LayoutParams p=effective(w);w.applied=p;w.wm.updateViewLayout(view,p);
    }
    static void add(WindowManager wm,View view,WindowManager.LayoutParams p){
        Window w=new Window(wm,p);w.applied=effective(w);
        wm.addView(view,w.applied);windows.put(view,w);
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            public void onViewAttachedToWindow(View v){}
            public void onViewDetachedFromWindow(View v){windows.remove(v);v.removeOnAttachStateChangeListener(this);}
        });
    }
    static void update(WindowManager wm,View view,WindowManager.LayoutParams p){
        Window w=windows.get(view);
        if(w==null){wm.updateViewLayout(view,p);return;}
        if(p==w.applied&&p!=w.desired){
            float alpha=w.desired.alpha;int touch=w.desired.flags&WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            w.desired.copyFrom(p);w.desired.alpha=alpha;
            w.desired.flags=(w.desired.flags&~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)|touch;
        }else w.desired=p;
        apply(view,w);
    }
    static void cancel(View v,View.OnTouchListener listener){
        long now=android.os.SystemClock.uptimeMillis();
        MotionEvent event=MotionEvent.obtain(now,now,MotionEvent.ACTION_CANCEL,0,0,0);
        try{listener.onTouch(v,event);}finally{event.recycle();}
        v.cancelLongPress();v.setPressed(false);
    }
    static View.OnTouchListener hideHold(View.OnTouchListener delegate){
        return new View.OnTouchListener(){
            boolean tracking,fired;float x,y;View anchor;
            final Runnable hold=()->{
                if(!tracking||anchor==null||!anchor.isAttachedToWindow())return;
                fired=true;tracking=false;cancel(anchor,delegate);hide();
            };
            public boolean onTouch(View v,MotionEvent e){
                switch(e.getActionMasked()){
                    case MotionEvent.ACTION_DOWN:
                        v.removeCallbacks(hold);anchor=v;fired=false;tracking=true;
                        x=e.getRawX();y=e.getRawY();
                        boolean accepted=delegate.onTouch(v,e);
                        if(accepted)v.postDelayed(hold,FloatingHoldTimes.read(v.getContext()).hideMillis());else tracking=false;
                        return accepted;
                    case MotionEvent.ACTION_MOVE:
                        if(Math.hypot(e.getRawX()-x,e.getRawY()-y)>ViewConfiguration.get(v.getContext()).getScaledTouchSlop()){
                            tracking=false;v.removeCallbacks(hold);
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                    case MotionEvent.ACTION_POINTER_DOWN:
                        tracking=false;v.removeCallbacks(hold);break;
                    default:break;
                }
                return fired||delegate.onTouch(v,e);
            }
        };
    }
}
