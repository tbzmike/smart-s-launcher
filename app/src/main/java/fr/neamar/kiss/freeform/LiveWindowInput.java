package fr.neamar.kiss.freeform;

import android.content.Context;
import android.graphics.Matrix;
import android.os.Parcel;
import android.util.Base64;
import android.util.Size;
import android.view.MotionEvent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.*;

/** Shared, event-driven input worker. One task-scoped root stream, reused for nearby
 * gestures and closed after idle. No recurring work or per-window thread pool. */
@androidx.annotation.RequiresApi(35)
final class LiveWindowInput implements AutoCloseable {
    private static final long WARM_MILLIS=2500L;
    private static volatile long lastInput;
    static boolean recentInput(){return lastInput!=0 && android.os.SystemClock.elapsedRealtime()-lastInput<450L;}
    private static final ScheduledThreadPoolExecutor WORKER=new ScheduledThreadPoolExecutor(1,r->{
        Thread t=new Thread(r,"Smart S live input");t.setDaemon(true);return t;
    });
    static {
        WORKER.setRemoveOnCancelPolicy(true);
        WORKER.setKeepAliveTime(5,TimeUnit.SECONDS);
        WORKER.allowCoreThreadTimeOut(true);
    }
    // Only touched by WORKER. Never reuse a connection for another window or task.
    private static LiveWindowInput owner;
    private static NativeTaskClient.Pipe pipe;
    private static ScheduledFuture<?> idleClose;
    private final Context app;
    private final NativeTaskClient client;
    private final NativeTaskClient.Task task;
    private final Size size;
    private final ArrayDeque<Packet> queue=new ArrayDeque<>();
    private boolean scheduled,closed,touching;
    private static final class Packet {
        final MotionEvent event;final int w,h,action;
        final android.view.KeyEvent key;
        Packet(MotionEvent event,int w,int h){
            this.event=event;key=null;this.w=w;this.h=h;action=event==null?-1:event.getActionMasked();
        }
        Packet(android.view.KeyEvent key) {
            this.key = new android.view.KeyEvent(key);
            event = null;
            w = h = 0;
            action = -2;
        }
        void recycle(){if(event!=null)event.recycle();}
    }
    LiveWindowInput(Context c,NativeTaskClient.Task t,Size s){
        app=c.getApplicationContext();client=new NativeTaskClient(app);task=t;size=s;
    }
    synchronized void offer(MotionEvent source,int w,int h){
        if(closed||w<=0||h<=0)return;
        int action=source.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            if(!fr.neamar.kiss.KissApplication.getApplication(app).getRootHandler().isRootActivated()){cancel();return;}
            touching=true;
        }
        if(!touching)return;
        lastInput=android.os.SystemClock.elapsedRealtime();
        if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL)touching=false;
        // Coalesce before expensive conversion. The UI thread only copies the event.
        if(action==MotionEvent.ACTION_MOVE&&!queue.isEmpty()&&queue.peekLast().action==MotionEvent.ACTION_MOVE)
            queue.removeLast().recycle();
        if(queue.size()>=64){clearQueue();queue.add(new Packet(null,0,0));touching=false;enqueue();return;}
        queue.add(new Packet(MotionEvent.obtainNoHistory(source),w,h));enqueue();
    }
    void offerCharacter(char character) {
        android.view.KeyEvent[] keys = android.view.KeyCharacterMap.load(
                android.view.KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(new char[]{character});
        if (keys != null) offerKeys(keys);
    }

    void offerKeyCode(int code) {
        offerKeys(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code),
                new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code));
    }

    private synchronized void offerKeys(android.view.KeyEvent... keys) {
        if (closed || queue.size() + keys.length > 64) return;
        for (android.view.KeyEvent key : keys) queue.add(new Packet(key));
        enqueue();
    }
    private void clearQueue(){while(!queue.isEmpty())queue.removeFirst().recycle();}
    synchronized void cancel(){
        if(closed)return;
        touching=false;clearQueue();queue.add(new Packet(null,0,0));enqueue();
    }
    private synchronized void enqueue(){
        if(scheduled)return;scheduled=true;WORKER.execute(this::drain);
    }
    private void drain(){
        while(true){
            Packet p;
            synchronized(this){p=queue.poll();if(p==null){scheduled=false;return;}}
            try{
                if (p.key != null) {
                    if (owner != this || pipe == null || !pipe.alive()) {
                        end();
                        pipe = client.liveInputPipe(task);
                        owner = this;
                    }
                    android.view.KeyEvent key = p.key;
                    String line = "key " + key.getAction() + " " + key.getKeyCode() + " "
                            + key.getMetaState() + " " + key.getRepeatCount() + "\n";
                    pipe.input().write(line.getBytes(StandardCharsets.UTF_8));
                    pipe.input().flush();
                    cancelIdle();
                    idleClose = WORKER.schedule(LiveWindowInput::end, WARM_MILLIS, TimeUnit.MILLISECONDS);
                    continue;
                }
                if(p.action<0){if(owner==this)end();continue;}
                if(p.action==MotionEvent.ACTION_DOWN){
                    if(owner!=this||pipe==null||!pipe.alive()){
                        end();
                        pipe=client.liveInputPipe(task);owner=this;
                        if(fr.neamar.kiss.BuildConfig.DEBUG)android.util.Log.i("SmartLiveInput","open task="+task.id);
                    }
                    cancelIdle();
                }
                if(owner!=this||pipe==null)continue;
                Parcel parcel=Parcel.obtain();
                try{
                    Matrix matrix=new Matrix();matrix.setScale((float)size.getWidth()/p.w,(float)size.getHeight()/p.h);
                    p.event.transform(matrix);p.event.writeToParcel(parcel,0);
                    String data=Base64.encodeToString(parcel.marshall(),Base64.NO_WRAP);
                    pipe.input().write((data+"\n").getBytes(StandardCharsets.UTF_8));pipe.input().flush();
                }finally{parcel.recycle();}
                cancelIdle();
                long timeout=p.action==MotionEvent.ACTION_UP||p.action==MotionEvent.ACTION_CANCEL?WARM_MILLIS:10000L;
                idleClose=WORKER.schedule(LiveWindowInput::end,timeout,TimeUnit.MILLISECONDS);
            }catch(Exception unavailable){if(owner==this)end();}
            finally{p.recycle();}
        }
    }
    private static void cancelIdle(){if(idleClose!=null){idleClose.cancel(false);idleClose=null;}}
    private static void end(){
        cancelIdle();
        NativeTaskClient.Pipe prior=pipe;pipe=null;owner=null;
        if(prior==null)return;
        try{prior.input().write("end\n".getBytes(StandardCharsets.UTF_8));prior.input().flush();}
        catch(Exception ignored){}
        try{prior.input().close();}catch(Exception ignored){}
        try{prior.output().close();}catch(Exception ignored){}
    }
    @Override public synchronized void close(){
        if(closed)return;cancel();closed=true;
    }
}

