package fr.neamar.kiss.freeform;

import android.annotation.SuppressLint;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.animation.PathInterpolator;
import android.content.Context;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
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
    // The stack stays in this single window. During fullscreen motion only its
    // transparent viewport grows; the same live card TextureView is transformed.
    private FrameLayout viewport,root;
    private ValueAnimator motion;
    private Card motionCard;
    private int awaitingRestore=-1;
    private int awaitingClose=-1;
    private boolean expandedViewport;
    private final android.os.Handler main=new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable motionStartTimeout;
    private View.OnLayoutChangeListener motionLayoutListener;
    private static final String MOTION_TAG="SmartSCardMotion";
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
        if(area.isEmpty()){clear();return;}
        if(touching||motion!=null||awaitingRestore>=0){
            changedWhileTouch=true;deferred=new ArrayList<>(tasks);deferredArea=new Rect(area);return;
        }
        if(tasks.isEmpty()){clear();return;}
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
    private boolean motionEnabled(){
        return FullscreenPresentation.motionDuration(context)>0&&ValueAnimator.areAnimatorsEnabled();
    }
    private BubbleMenu.Actions menuActions(){
        return new BubbleMenu.Actions(()->{Card c=cards.get(selected);if(c!=null&&!motionBusy())actions.floating(c.task);},
                ()->{Card c=cards.get(selected);if(c!=null&&!motionBusy())restoreAnimated(c);},
                ()->TemporaryFloatingVisibility.hideOne("fullscreen-live-stack"),
                ()->{Card c=cards.get(selected);if(c!=null&&!motionBusy())closeAnimated(c);});
    }
    private void create(){
        viewport=new FrameLayout(context);
        viewport.setClipChildren(false);viewport.setClipToPadding(false);
        root=new FrameLayout(context);
        root.setClipChildren(false);root.setClipToPadding(false);
        viewport.addView(root,new FrameLayout.LayoutParams(-1,-1,Gravity.TOP|Gravity.LEFT));
        root.setContentDescription("Fullscreen live miniature card stack");
        root.setOnClickListener(v->{Card card=cards.get(selected);if(card!=null)restoreAnimated(card);});
        BubbleMenu.install(root,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,menuActions(),gesture(false),true);
        handle=new TextView(context);handle.setTextColor(Color.WHITE);handle.setTextSize(11);
        handle.setGravity(Gravity.CENTER);handle.setBackground(shape(0xff20342f));
        handle.setPadding(dp(4),0,dp(4),0);
        handle.setCompoundDrawablePadding(dp(3));
        handle.setContentDescription("Drag fullscreen card stack");
        BubbleMenu.install(handle,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,menuActions(),gesture(true),false);
        root.addView(handle,new FrameLayout.LayoutParams(1,1));
        close=new TextView(context);close.setText("×");close.setTextColor(Color.WHITE);close.setGravity(Gravity.CENTER);
        close.setTextSize(17);close.setBackground(shape(0xff7a3035));close.setContentDescription("Close selected fullscreen app");
        close.setOnClickListener(v->{Card card=cards.get(selected);if(card!=null&&!motionBusy())closeAnimated(card);});
        root.addView(close,new FrameLayout.LayoutParams(1,1));
        int initialWidth=Math.max(1,Math.min(dp(120),usable.width()/3));
        int initialHeight=Math.max(1,Math.min(initialWidth*16/9,usable.height()/3))+dp(24);
        lp=new WindowManager.LayoutParams(initialWidth,initialHeight,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM|WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        |WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN|WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.gravity=Gravity.TOP|Gravity.LEFT;lp.setFitInsetsTypes(0);lp.setTitle("Smart S fullscreen live stack");
        lp.x=clamp(saved.getInt("live-stack-x",usable.right-initialWidth-dp(4)),usable.left,usable.right-initialWidth);
        lp.y=clamp(saved.getInt("live-stack-y",usable.top+dp(4)),usable.top,usable.bottom-initialHeight);
        try{TemporaryFloatingVisibility.add(wm,viewport,lp);TemporaryFloatingVisibility.mark(viewport,true,"fullscreen-live-stack");}catch(RuntimeException failure){root=null;viewport=null;throw failure;}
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
            handle.setCompoundDrawablesRelative(front.icon,null,null,null);
            handle.setContentDescription("Drag fullscreen card stack: "+front.task.pkg);
            position(handle,0,0,Math.max(1,totalW-header),header);handle.bringToFront();
            position(close,totalW-header,0,header,header);close.bringToFront();
            root.setContentDescription("Fullscreen live miniature card stack, "+(index+1)+" of "+order.size());
        }
        int x=clamp(saved.getInt("live-stack-x",usable.right-totalW-dp(4)),usable.left,usable.right-totalW);
        int y=clamp(saved.getInt("live-stack-y",usable.top+dp(4)),usable.top,usable.bottom-totalH);
        if(!expandedViewport&&(lp.width!=totalW||lp.height!=totalH||lp.x!=x||lp.y!=y)){
            lp.width=totalW;lp.height=totalH;lp.x=x;lp.y=y;update();
        }
    }
    private void position(View v,int x,int y,int w,int h){
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(w,h,Gravity.TOP|Gravity.LEFT);
        p.leftMargin=x;p.topMargin=y;v.setLayoutParams(p);
    }
    private void update(){try{if(viewport!=null)TemporaryFloatingVisibility.update(wm,viewport,lp);}catch(RuntimeException ignored){}}
    private boolean motionBusy(){return motion!=null||awaitingRestore>=0||awaitingClose>=0;}
    private int stackX,stackY,stackWidth,stackHeight;
    private void expandViewport(Rect full){
        stackX=lp.x;stackY=lp.y;stackWidth=lp.width;stackHeight=lp.height;
        // Keep the real stack geometry fixed, with an offset inside the
        // fullscreen animation window. No per-frame WindowManager relayout.
        FrameLayout.LayoutParams child=new FrameLayout.LayoutParams(stackWidth,stackHeight,Gravity.TOP|Gravity.LEFT);
        child.leftMargin=stackX-full.left;child.topMargin=stackY-full.top;
        root.setLayoutParams(child);
        lp.x=full.left;lp.y=full.top;lp.width=full.width();lp.height=full.height();
        lp.flags|=WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        expandedViewport=true;update();
    }
    private void setChromeAlpha(float alpha){
        if(handle!=null)handle.setAlpha(alpha);
        if(close!=null)close.setAlpha(alpha);
    }
    private void resetCard(Card card){
        if(card==null)return;
        View v=card.container;v.setScaleX(1);v.setScaleY(1);
        v.setTranslationX(0);v.setTranslationY(0);v.setAlpha(1);
        setChromeAlpha(1f);
    }
    private void collapseViewport(){
        if(!expandedViewport||root==null)return;
        expandedViewport=false;
        root.setLayoutParams(new FrameLayout.LayoutParams(-1,-1,Gravity.TOP|Gravity.LEFT));
        lp.x=stackX;lp.y=stackY;lp.width=stackWidth;lp.height=stackHeight;
        lp.flags&=~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;update();
    }
    private void restoreAnimated(Card card) {
        if (motionBusy()) return;
        if (!motionEnabled() || !card.hasFrame || root == null
                || card.texture.getWidth() == 0 || card.texture.getHeight() == 0) {
            awaitingRestore = card.task.id;
            actions.restore(card.task);
            return;
        }
        // Use the existing texture and compositor transforms, never capture the
        // screen or create a second display/surface producer.
        View v=card.container;
        v.animate().cancel();resetCard(card);
        Rect full = wm.getMaximumWindowMetrics().getBounds();
        int left = lp.x + v.getLeft(), top = lp.y + v.getTop();
        float scaleX = (float) full.width() / card.texture.getWidth();
        float scaleY = (float) full.height() / card.texture.getHeight();
        float dx = full.left - card.texture.getLeft() * scaleX - left;
        float dy = full.top - card.texture.getTop() * scaleY - top;
        v.setPivotX(0);
        v.setPivotY(0);
        expandViewport(full);
        motionCard = card;
        v.bringToFront();
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        motion = animator;
        animator.setDuration(FullscreenPresentation.motionDuration(context));
        animator.setInterpolator(new PathInterpolator(.22f, .68f, .26f, 1f));
        if (fr.neamar.kiss.BuildConfig.DEBUG)
            android.util.Log.i(MOTION_TAG, "begin expand task=" + card.task.id);
        final boolean[] intermediate = {false};
        final int[] frames = {0};
        animator.addUpdateListener(animation -> {
            float progress = (Float) animation.getAnimatedValue();
            v.setScaleX(1 + (scaleX - 1) * progress);
            v.setScaleY(1 + (scaleY - 1) * progress);
            v.setTranslationX(dx * progress);
            v.setTranslationY(dy * progress);
            setChromeAlpha(1 - progress);
            frames[0]++;
            if (progress > .02f && progress < .98f) intermediate[0] = true;
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (motion != animator) return;
                motion = null;
                if (fr.neamar.kiss.BuildConfig.DEBUG)
                    android.util.Log.i(MOTION_TAG, "expand task=" + card.task.id
                            + " frames=" + frames[0] + " intermediate=" + intermediate[0]);
                awaitingRestore = card.task.id;
                actions.restore(card.task);
            }
        });
        // WindowManager relayout is asynchronous; a posted animation callback
        // alone can fire while the old miniature-sized viewport is still in use.
        final FrameLayout window=viewport;
        Runnable start=()->{
            if(motion!=animator||animator.isStarted())return;
            clearMotionStart();
            v.setAlpha(1f);
            animator.start();
        };
        motionLayoutListener=(view,l,t,r,b,ol,ot,or,ob)->{
            if(r-l==full.width()&&b-t==full.height())window.postOnAnimation(start);
        };
        window.addOnLayoutChangeListener(motionLayoutListener);
        motionStartTimeout=()->{
            if(motion!=animator)return;
            if(window.getWidth()==full.width()&&window.getHeight()==full.height())start.run();
            else {
                clearMotionStart();motion=null;motionCard=null;resetCard(card);collapseViewport();layout(true);
                awaitingRestore = card.task.id;
                actions.restore(card.task);
            }
        };
        main.postDelayed(motionStartTimeout,1200);
        if(window.getWidth()==full.width()&&window.getHeight()==full.height())window.postOnAnimation(start);
    }
    private void clearMotionStart(){
        if(motionLayoutListener!=null&&viewport!=null)viewport.removeOnLayoutChangeListener(motionLayoutListener);
        motionLayoutListener=null;
        if(motionStartTimeout!=null)main.removeCallbacks(motionStartTimeout);
        motionStartTimeout=null;
    }
    void completeRestore(int id,boolean ok){
        if(awaitingRestore!=id)return;
        awaitingRestore=-1;
        Card old=motionCard;
        motionCard=null;
        if(ok){
            removeCard(id);
            if(!cards.containsKey(selected))selected=order.isEmpty()?-1:order.get(order.size()-1);
        }else resetCard(old);
        setChromeAlpha(1f);
        collapseViewport();
        // The service will request a fresh task snapshot after handover. Any
        // deferred snapshot was captured before the transfer and is stale.
        deferred=null;deferredArea=null;changedWhileTouch=false;
        if(order.isEmpty())clear();else layout(true);
    }
    private void closeAnimated(Card card){
        awaitingClose=card.task.id;
        if(!motionEnabled()){actions.close(card.task);return;}
        card.container.animate().cancel();resetCard(card);
        card.container.animate().alpha(0f).scaleX(.9f).scaleY(.9f)
                .setDuration(Math.min(150,FullscreenPresentation.motionDuration(context)))
                .withEndAction(()->{
                    if(awaitingClose==card.task.id&&cards.get(card.task.id)==card)actions.close(card.task);
                }).start();
    }
    void completeClose(int id,boolean ok){
        if(awaitingClose!=id)return;
        awaitingClose=-1;
        Card card=cards.get(id);
        if(ok){removeCard(id);if(order.isEmpty()){clear();return;}
            if(!cards.containsKey(selected))selected=order.get(order.size()-1);
            layout(true);
        }else resetCard(card);
        deferred=null;deferredArea=null;changedWhileTouch=false;
    }
    private void swipeAnimated(int direction){
        Card front=cards.get(selected);
        if(front==null||!motionEnabled())return;
        front.container.setTranslationX(direction*dp(18));front.container.setAlpha(.75f);
        front.container.animate().translationX(0).alpha(1).setDuration(
                Math.min(180,FullscreenPresentation.motionDuration(context))).start();
    }
    private View.OnTouchListener gesture(boolean dragHandle){
        return new View.OnTouchListener(){
            float startX,startY;int left,top,kind;long started;
            @Override public boolean onTouch(View v,MotionEvent event){
                if(root==null)return false;
                if(motionBusy())return true;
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
                                swipeAnimated(dx<0?1:-1);
                            }else if(kind==0&&!dragHandle){
                                if(event.getEventTime()-started>=ViewConfiguration.getLongPressTimeout())root.performLongClick();
                                else root.performClick();
                            }
                            finishTouch();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:if(kind==1){lp.x=left;lp.y=top;update();}finishTouch();return true;
                    default:return true;
                }
            }
        };
    }
    private void finishTouch(){
        touching=false;flushDeferred();
    }
    private void flushDeferred(){
        if(motionBusy()||touching)return;
        if(changedWhileTouch){changedWhileTouch=false;List<NativeTaskClient.Task> next=deferred;Rect a=deferredArea;deferred=null;deferredArea=null;if(next!=null&&a!=null)show(next,a);}
    }
    private void removeCard(int id){
        Card c=cards.remove(id);order.remove(Integer.valueOf(id));
        if(awaitingClose==id)awaitingClose=-1;
        if(c!=null){c.container.animate().cancel();c.detach();if(root!=null)root.removeView(c.container);}
    }
    void clear(){
        clearMotionStart();
        ValueAnimator old=motion;motion=null;if(old!=null)old.cancel();
        awaitingRestore=-1;awaitingClose=-1;motionCard=null;expandedViewport=false;
        touching=false;changedWhileTouch=false;deferred=null;deferredArea=null;
        for(int id:new ArrayList<>(cards.keySet()))removeCard(id);
        if(viewport!=null){try{wm.removeViewImmediate(viewport);}catch(RuntimeException ignored){}}
        viewport=null;root=null;handle=null;close=null;lp=null;selected=-1;
    }
    // One small native app icon per card, cached for its lifetime. It is
    // drawn in the existing header, never over the live TextureView.
    private Drawable loadCardIcon(NativeTaskClient.Task task){
        PackageManager pm=context.getPackageManager();
        Drawable icon=null;
        ComponentName component=ComponentName.unflattenFromString(task.component);
        if(component!=null)try{icon=pm.getActivityIcon(component);}
        catch(PackageManager.NameNotFoundException ignored){ }
        if(icon==null)try{icon=pm.getApplicationIcon(task.pkg);}
        catch(PackageManager.NameNotFoundException ignored){ }
        if(icon==null)icon=pm.getDefaultActivityIcon();
        icon=icon.mutate();
        icon.setBounds(0,0,dp(16),dp(16));
        return icon;
    }
    private final class Card implements TextureView.SurfaceTextureListener{
        final NativeTaskClient.Task task;final Size size;final FrameLayout container;final TextureView texture;
        final Drawable icon;
        Surface surface;boolean hasFrame;
        private Runnable previewRetry;
        private int previewAttempts;
        private static final int MAX_PREVIEW_ATTEMPTS=3;
        Card(NativeTaskClient.Task task,Size size){
            this.task=task;this.size=size;this.icon=loadCardIcon(task);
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
            previewAttempts=0;
            attachAndWatch();
        }
        private void attachAndWatch(){
            if(cards.get(task.id)!=this||surface==null||!surface.isValid()||hasFrame)return;
            previewAttempts++;
            boolean attached=LiveBubbleDisplays.attachPreview(task,surface);
            if(fr.neamar.kiss.BuildConfig.DEBUG)
                android.util.Log.i(MOTION_TAG,"Preview attach task="+task.id+" attempt="+previewAttempts+" attached="+attached);
            if(previewAttempts>=MAX_PREVIEW_ATTEMPTS)return;
            previewRetry=()->{
                previewRetry=null;
                if(cards.get(task.id)!=this||surface==null||hasFrame)return;
                // Restore the existing discard consumer before retrying the same
                // producer. No new display, bitmap, or duplicate live window.
                LiveBubbleDisplays.detachPreview(task.id,surface);
                attachAndWatch();
            };
            main.postDelayed(previewRetry,attached?900:200);
        }
        private void cancelPreviewRetry(){
            if(previewRetry!=null){main.removeCallbacks(previewRetry);previewRetry=null;}
        }
        public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){t.setDefaultBufferSize(size.getWidth(),size.getHeight());}
        public boolean onSurfaceTextureDestroyed(SurfaceTexture t){detach();return true;}
        public void onSurfaceTextureUpdated(SurfaceTexture t){
            if(!hasFrame){hasFrame=true;cancelPreviewRetry();}
        }
        void detach(){cancelPreviewRetry();hasFrame=false;if(surface!=null){LiveBubbleDisplays.detachPreview(task.id,surface);surface.release();surface=null;}}
    }
}

