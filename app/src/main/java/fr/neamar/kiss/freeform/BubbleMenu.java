package fr.neamar.kiss.freeform;

import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.view.*;
import android.widget.TextView;
import androidx.annotation.RequiresApi;

/** One recognizer for standalone and folder-member bubbles. */
@RequiresApi(35)
final class BubbleMenu {
    private static final java.util.WeakHashMap<View,View> menus = new java.util.WeakHashMap<>();
    static boolean showingFor(View panel) {
        return panel != null && menus.containsKey(panel.getRootView());
    }
    private BubbleMenu() {}
    static final class Actions {
        final Runnable open,fullscreen,hide,close;
        Actions(Runnable open,Runnable fullscreen,Runnable hide,Runnable close){
            this.open=open;this.fullscreen=fullscreen;this.hide=hide;this.close=close;
        }
    }
    static void install(View anchor,int type,Actions actions,View.OnTouchListener drag,boolean swipe){
        anchor.setOnTouchListener(miniature(anchor,type,actions,drag,swipe));
    }
    static void install(View anchor, int type, Runnable open, View.OnTouchListener drag) {
        install(anchor,type,new Actions(open,null,null,null),drag,false);
    }
    private static View.OnTouchListener recognizer(View anchor,View.OnTouchListener drag,Runnable[] dismiss,boolean swipe){
        return new View.OnTouchListener() {
            boolean tracking, moved, held;
            float startX, startY;
            long started;
            final int slop = ViewConfiguration.get(anchor.getContext()).getScaledTouchSlop();
            void cancelDrag() {
                long now = android.os.SystemClock.uptimeMillis();
                MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
                try { drag.onTouch(anchor, cancel); } finally { cancel.recycle(); }
                anchor.setPressed(false);
            }
            final Runnable hold = () -> {
                if (!tracking || moved || !anchor.isAttachedToWindow()) return;
                held = true;
                cancelDrag();
                anchor.performLongClick();
            };
            final Runnable hideHold=()->{
                if(!tracking||moved||!anchor.isAttachedToWindow())return;
                if(dismiss[0]!=null)dismiss[0].run();
                if(!held)cancelDrag();
                held=true;tracking=false;
                TemporaryFloatingVisibility.hide();
            };
            public boolean onTouch(View view, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    view.removeCallbacks(hold);view.removeCallbacks(hideHold);
                    if (dismiss[0] != null) dismiss[0].run();
                    tracking = true;
                    moved = held = false;
                    started=event.getEventTime();
                    startX = event.getRawX();
                    startY = event.getRawY();
                    drag.onTouch(view, event);
                    view.setPressed(true);
                    FloatingHoldTimes timing=FloatingHoldTimes.read(view.getContext());
                    view.postDelayed(hold,timing.menuMillis());
                    view.postDelayed(hideHold,timing.hideMillis());
                    return true;
                }
                if (!tracking) return true;
                if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
                    view.removeCallbacks(hold);view.removeCallbacks(hideHold);
                    tracking = false;
                    if (!held) cancelDrag();
                    return true;
                }
                if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_MOVE) return true;
                if (Math.hypot(event.getRawX() - startX, event.getRawY() - startY) > slop) {
                    moved = true;
                    view.removeCallbacks(hold);view.removeCallbacks(hideHold);
                }
                if (action == MotionEvent.ACTION_UP) {
                    view.removeCallbacks(hold);view.removeCallbacks(hideHold);
                    tracking = false;
                    view.setPressed(false);
                    float dx=event.getRawX()-startX,dy=event.getRawY()-startY;
                    if(!held&&swipe&&quickUp(dx,dy,event.getEventTime()-started,view.getResources().getDisplayMetrics().density)){
                        cancelDrag();TemporaryFloatingVisibility.hideMiniatures();return true;
                    }
                    if (!held && !moved) {
                        cancelDrag();
                        view.performClick();
                    } else if (!held) drag.onTouch(view, event);
                } else if (moved && !held) drag.onTouch(view, event);
                return true;
            }
        };
    }

    static boolean quickUp(float dx,float dy,long duration,float density){
        return duration>0&&duration<=350&&-dy>=80*density&&-dy>=2*Math.abs(dx)
                &&-dy/duration>=0.55f*density;
    }
    static View.OnTouchListener miniature(View anchor,int type,Runnable open,View.OnTouchListener drag){
        return miniature(anchor,type,new Actions(open,null,null,null),drag,true);
    }
    static View.OnTouchListener miniature(View anchor,int type,Actions actions,View.OnTouchListener drag,boolean swipe){
        final Runnable[] dismiss={null};
        anchor.setOnLongClickListener(view->{
            if(dismiss[0]!=null)dismiss[0].run();
            show(view,type,actions,dismiss);return true;
        });
        return recognizer(anchor,drag,dismiss,swipe);
    }

    private static void show(View anchor,int type,Actions actions,Runnable[] activeDismiss) {
        WindowManager wm=anchor.getContext().getSystemService(WindowManager.class);
        if(wm==null || !anchor.isAttachedToWindow()) return;
        float d=anchor.getResources().getDisplayMetrics().density;
        Rect area=wm.getCurrentWindowMetrics().getBounds();
        String[] labels={"Open in floating window","Open in fullscreen","Hide temporarily","Close window"};
        Runnable[] callbacks={actions.open,actions.fullscreen,actions.hide,actions.close};
        int count=0;for(Runnable callback:callbacks)if(callback!=null)count++;
        int w=Math.min(area.width(),Math.round(220*d)), h=Math.min(area.height(),Math.round(48*d)*count);
        int[] at=new int[2]; anchor.getLocationOnScreen(at);
        View owner = anchor.getRootView();
        int[] rootAt = new int[2];
        owner.getLocationOnScreen(rootAt);
        android.widget.LinearLayout button=new android.widget.LinearLayout(anchor.getContext());
        button.setOrientation(android.widget.LinearLayout.VERTICAL);
        GradientDrawable bg=new GradientDrawable(); bg.setColor(0xff253240); bg.setCornerRadius(12*d);
        button.setBackground(bg);
        WindowManager.LayoutParams lp=new WindowManager.LayoutParams(w,h,type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL |
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.setFitInsetsTypes(0);
        lp.gravity=Gravity.TOP|Gravity.LEFT;
        lp.x=Math.max(area.left,Math.min(at[0],area.right-w));
        lp.y=at[1]+anchor.getHeight()+h<=area.bottom ? at[1]+anchor.getHeight() : Math.max(area.top,at[1]-h);
        // Place the action outside the expanded grid so its other members stay tappable.
        if (owner != anchor) {
            int below = rootAt[1] + owner.getHeight();
            if (below + h <= area.bottom) lp.y = below;
            else if (rootAt[1] - h >= area.top) lp.y = rootAt[1] - h;
        }
        lp.setTitle("Smart S bubble menu");
        View.OnAttachStateChangeListener lifetime=new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {}
            public void onViewDetachedFromWindow(View v) {
                if (menus.get(owner) == button) menus.remove(owner); activeDismiss[0] = null;
                anchor.removeOnAttachStateChangeListener(this);
                if (button.getParent() != null) wm.removeViewImmediate(button);
            }
        };
        Runnable dismiss=()->{if (menus.get(owner) == button) menus.remove(owner); activeDismiss[0] = null;anchor.removeOnAttachStateChangeListener(lifetime);
            if (button.getParent() != null) wm.removeViewImmediate(button);};
        for(int i=0;i<callbacks.length;i++){
            Runnable callback=callbacks[i];if(callback==null)continue;
            TextView item=new TextView(anchor.getContext());item.setText(labels[i]);item.setTextSize(15);
            item.setTextColor(0xffffffff);item.setGravity(Gravity.CENTER);
            button.addView(item,new android.widget.LinearLayout.LayoutParams(-1,0,1));
            item.setOnClickListener(v->{dismiss.run();callback.run();});
        }
        button.setOnTouchListener((v,e)->{
            if(e.getActionMasked()==MotionEvent.ACTION_OUTSIDE){dismiss.run();return true;}
            return false;
        });
        try { TemporaryFloatingVisibility.add(wm,button,lp);menus.put(owner,button);activeDismiss[0] = dismiss;anchor.addOnAttachStateChangeListener(lifetime); }
        catch(WindowManager.BadTokenException ignored) { }
    }
}