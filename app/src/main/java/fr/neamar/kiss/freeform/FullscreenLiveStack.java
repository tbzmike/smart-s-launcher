package fr.neamar.kiss.freeform;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.annotation.RequiresApi;
import java.util.*;

/** One movable overlay, one persistent texture per exact task. Swiping only changes z-order. */
@RequiresApi(35)
@SuppressLint({"RtlHardcoded","ClickableViewAccessibility"})
final class FullscreenLiveStack {
    interface Actions{
        void restore(NativeTaskClient.Task task);
        void close(NativeTaskClient.Task task);
        void floating(NativeTaskClient.Task task);
    }
    private final Context context;
    private final WindowManager wm;
    private final SharedPreferences saved;
    private final Actions actions;
    private final LinkedHashMap<Integer,Card> cards=new LinkedHashMap<>();
    private final ArrayList<Integer> order=new ArrayList<>();
    private final Rect usable=new Rect();
    private FrameLayout root;
    private TextView handle,close;
    private WindowManager.LayoutParams lp;
    private int selected=-1;
    private int width,height,peek,header;
    private boolean touching,changedWhileTouch;
    private List<NativeTaskClient.Task> deferred;
    private Rect deferredArea;
    FullscreenLiveStack(Context context,WindowManager wm,SharedPreferences saved,Actions actions){
        this.context=context;this.wm=wm;this.saved=saved;this.actions=actions;
    }
    private int dp(int value){return Math.round(value*context.getResources().getDisplayMetrics().density);}
    private GradientDrawable shape(int color){
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(color);bg.setCornerRadius(dp(7));bg.setStroke(dp(1),0xff81f4db);return bg;
    }
    private static int clamp(int value,int min,int max){return Math.max(min,Math.min(value,Math.max(min,max)));}
    void show(List<NativeTaskClient.Task> tasks,Rect area){
        if(tasks.isEmpty()||area.isEmpty()){clear();return;}
        if(touching){changedWhileTouch=true;deferred=new ArrayList<>(tasks);deferredArea=new Rect(area);return;}
        usable.set(area);
        boolean changed=false;
        Set<Integer> wanted=new HashSet<>();
        for(NativeTaskClient.Task task:tasks){
            Size size=LiveBubbleDisplays.previewSize(task);
            if(size==null)continue;
            wanted.add(task.id);
            Card old=cards.get(task.id);
            if(old!=null && (old.task.display!=task.display || !old.task.component.equals(task.component))){
                removeCard(task.id);old=null;changed=true;
            }
            if(old==null){
                if(root==null)create();
                Card card=new Card(task,size);cards.put(task.id,card);
                root.addView(card.container,new FrameLayout.LayoutParams(1,1));
                order.add(task.id);selected=task.id;changed=true;
            }
        }
        for(int id:new ArrayList<>(cards.keySet()))if(!wanted.contains(id)){removeCard(id);changed=true;}
        if(order.isEmpty()){clear();return;}
        if(!cards.containsKey(selected)){selected=order.get(order.size()-1);changed=true;}
        layout(changed);
    }
    private void create(){
        root=new FrameLayout(context);
        root.setClipChildren(false);
        root.setContentDescription("Fullscreen live miniature card stack");
        root.setOnClickListener(v->{Card card=cards.get(selected);if(card!=null)actions.restore(card.task);});
        root.setOnLongClickListener(v->{Card card=cards.get(selected);if(card!=null)actions.floating(card.task);return card!=null;});
        root.setOnTouchListener(gesture(false));
        handle=new TextView(context);handle.setTextColor(Color.WHITE);handle.setTextSize(11);
        handle.setGravity(Gravity.CENTER);handle.setBackground(shape(0xff20342f));
        handle.setContentDescription("Drag fullscreen card stack");
        handle.setOnTouchListener(gesture(true));
        root.addView(handle,new FrameLayout.LayoutParams(1,1));
        close=new TextView(context);close.setText("×");close.setTextColor(Color.WHITE);close.setGravity(Gravity.CENTER);
        close.setTextSize(17);close.setBackground(shape(0xff7a3035));close.setContentDescription("Close selected fullscreen app");
        close.setOnClickListener(v->{Card card=cards.get(selected);if(card!=null)actions.close(card.task);});
        root.addView(close,new FrameLayout.LayoutParams(1,1));
        int initialWidth=Math.max(1,Math.min(dp(120),usable.width()/3));
        int initialHeight=Math.max(1,Math.min(initialWidth*16/9,usable.height()/3))+dp(24);
        lp=new WindowManager.LayoutParams(initialWidth,initialHeight,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        |WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN|WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity=Gravity.TOP|Gravity.LEFT;lp.setFitInsetsTypes(0);lp.setTitle("Smart S fullscreen live stack");
        lp.x=clamp(saved.getInt("live-stack-x",usable.right-initialWidth-dp(4)),usable.left,usable.right-initialWidth);
        lp.y=clamp(saved.getInt("live-stack-y",usable.top+dp(4)),usable.top,usable.bottom-initialHeight);
        try{wm.addView(root,lp);}catch(RuntimeException failure){root=null;throw failure;}
    }
    private void layout(boolean changed){
        int oldWidth=width,oldHeight=height,oldPeek=peek,oldHeader=header;
        width=Math.max(1,Math.min(dp(120),usable.width()/3));header=dp(24);peek=dp(12);
        Size size=cards.get(selected).size;
        height=Math.max(1,Math.min(Math.round(width*(float)size.getHeight()/size.getWidth()),usable.height()/3));
        int extra=Math.min(3,order.size()-1)*peek;
        int totalW=width+extra,totalH=height+extra+header;
        if(changed||oldWidth!=width||oldHeight!=height||oldPeek!=peek||oldHeader!=header){
            int index=order.indexOf(selected);
            // Oldest visible cards are behind the selected card; cycle without recreating a texture.
            for(int k=order.size()-1;k>=1;k--){
                int id=order.get((index+k)%order.size());
                Card card=cards.get(id);int depth=Math.min(3,k);
                position(card.container,extra-depth*peek,header+extra-depth*peek,width,height);
                card.container.bringToFront();
            }
            Card front=cards.get(selected);
            position(front.container,extra,header+extra,width,height);
            front.container.bringToFront();
            handle.setText("≡  "+(index+1)+"/"+order.size());
            position(handle,0,0,Math.max(1,totalW-header),header);handle.bringToFront();
            position(close,totalW-header,0,header,header);close.bringToFront();
            root.setContentDescription("Fullscreen live miniature card stack, "+(index+1)+" of "+order.size());
        }
        int x=clamp(saved.getInt("live-stack-x",usable.right-totalW-dp(4)),usable.left,usable.right-totalW);
        int y=clamp(saved.getInt("live-stack-y",usable.top+dp(4)),usable.top,usable.bottom-totalH);
        if(lp.width!=totalW||lp.height!=totalH||lp.x!=x||lp.y!=y){
            lp.width=totalW;lp.height=totalH;lp.x=x;lp.y=y;update();
        }
    }
    private void position(View v,int x,int y,int w,int h){
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(w,h,Gravity.TOP|Gravity.LEFT);
        p.leftMargin=x;p.topMargin=y;v.setLayoutParams(p);
    }
    private void update(){try{if(root!=null)wm.updateViewLayout(root,lp);}catch(RuntimeException ignored){}}
    private View.OnTouchListener gesture(boolean dragHandle){
        return new View.OnTouchListener(){
            float startX,startY;int left,top,kind;long started;
            @Override public boolean onTouch(View v,MotionEvent event){
                if(root==null)return false;
                switch(event.getActionMasked()){
                    case MotionEvent.ACTION_DOWN:
                        touching=true;kind=0;startX=event.getRawX();startY=event.getRawY();
                        left=lp.x;top=lp.y;started=event.getEventTime();return true;
                    case MotionEvent.ACTION_MOVE:
                    case MotionEvent.ACTION_UP:
                        float dx=event.getRawX()-startX,dy=event.getRawY()-startY;
                        int slop=ViewConfiguration.get(context).getScaledTouchSlop();
                        if(kind==0&&Math.hypot(dx,dy)>slop)
                            kind=dragHandle||Math.abs(dy)>Math.abs(dx)?1:2;
                        if(kind==1){lp.x=clamp(left+Math.round(dx),usable.left,usable.right-lp.width);lp.y=clamp(top+Math.round(dy),usable.top,usable.bottom-lp.height);update();}
                        if(event.getActionMasked()==MotionEvent.ACTION_UP){
                            if(kind==1)saved.edit().putInt("live-stack-x",lp.x).putInt("live-stack-y",lp.y).apply();
                            else if(kind==2&&order.size()>1){
                                int index=order.indexOf(selected);
                                selected=order.get((index+(dx<0?1:order.size()-1))%order.size());layout(true);
                            }else if(kind==0&&!dragHandle){
                                if(event.getEventTime()-started>=ViewConfiguration.getLongPressTimeout())root.performLongClick();
                                else root.performClick();
                            }
                            finishTouch();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:finishTouch();return true;
                    default:return true;
                }
            }
        };
    }
    private void finishTouch(){
        touching=false;
        if(changedWhileTouch){changedWhileTouch=false;List<NativeTaskClient.Task> next=deferred;Rect a=deferredArea;deferred=null;deferredArea=null;if(next!=null)show(next,a);}
    }
    private void removeCard(int id){
        Card c=cards.remove(id);order.remove(Integer.valueOf(id));
        if(c!=null){c.detach();if(root!=null)root.removeView(c.container);}
    }
    void clear(){
        touching=false;changedWhileTouch=false;deferred=null;deferredArea=null;
        for(int id:new ArrayList<>(cards.keySet()))removeCard(id);
        if(root!=null){try{wm.removeViewImmediate(root);}catch(RuntimeException ignored){}}
        root=null;handle=null;close=null;lp=null;selected=-1;
    }
    private final class Card implements TextureView.SurfaceTextureListener{
        final NativeTaskClient.Task task;final Size size;final FrameLayout container;final TextureView texture;
        Surface surface;
        Card(NativeTaskClient.Task task,Size size){
            this.task=task;this.size=size;
            container=new FrameLayout(context);container.setBackground(shape(Color.BLACK));container.setPadding(dp(2),dp(2),dp(2),dp(2));
            texture=new TextureView(context);texture.setOpaque(true);texture.setSurfaceTextureListener(this);
            container.addView(texture,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
            container.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
                int w=r-l-dp(4),h=b-t-dp(4);if(w<=0||h<=0)return;
                float scale=Math.min((float)w/size.getWidth(),(float)h/size.getHeight());
                int tw=Math.max(1,Math.round(size.getWidth()*scale)),th=Math.max(1,Math.round(size.getHeight()*scale));
                FrameLayout.LayoutParams p=(FrameLayout.LayoutParams)texture.getLayoutParams();
                if(p.width!=tw||p.height!=th){p.width=tw;p.height=th;texture.setLayoutParams(p);}
            });
        }
        public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){
            if(cards.get(task.id)!=this)return;
            t.setDefaultBufferSize(size.getWidth(),size.getHeight());
            surface=new Surface(t);
            if(!LiveBubbleDisplays.attachPreview(task,surface)){surface.release();surface=null;}
        }
        public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){t.setDefaultBufferSize(size.getWidth(),size.getHeight());}
        public boolean onSurfaceTextureDestroyed(SurfaceTexture t){detach();return true;}
        public void onSurfaceTextureUpdated(SurfaceTexture t){}
        void detach(){if(surface!=null){LiveBubbleDisplays.detachPreview(task.id,surface);surface.release();surface=null;}}
    }
}
