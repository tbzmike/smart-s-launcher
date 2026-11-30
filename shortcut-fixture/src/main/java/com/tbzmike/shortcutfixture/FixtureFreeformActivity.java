package com.tbzmike.shortcutfixture;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/** Persistent, resizable test window. Existing shortcut fixtures intentionally finish immediately. */
public final class FixtureFreeformActivity extends Activity {
    private android.media.MediaPlayer player;
    private boolean resumed;
    private final String instanceToken=java.util.UUID.randomUUID().toString();
    private int newIntents;
    private void stateSample(){
        android.util.Log.i("SmartTaskState","state "+getTaskId()+" "+getDisplay().getDisplayId()+" "
                +instanceToken+" "+newIntents+" "+android.os.SystemClock.elapsedRealtime());
    }
    @Override protected void onNewIntent(android.content.Intent intent){
        super.onNewIntent(intent);newIntents++;stateSample();
    }
    @Override protected void onDestroy(){
        android.util.Log.i("SmartTaskState","destroy "+getTaskId()+" "+instanceToken);
        super.onDestroy();
    }
    private final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable sample=new Runnable(){
        public void run(){
            if(!resumed)return;
            stateSample();
            if(player!=null && player.isPlaying())android.util.Log.i("SmartBubbleMedia","tick "+getTaskId()+" "+getDisplay().getDisplayId()+" "+player.getCurrentPosition());
            handler.postDelayed(this,250);
        }
    };
    @Override protected void onResume(){super.onResume();resumed=true;android.util.Log.i("SmartBubbleMedia","resume "+getTaskId()+" "+getDisplay().getDisplayId());if(player!=null)player.start();handler.removeCallbacks(sample);handler.post(sample);}
    @Override protected void onPause(){resumed=false;android.util.Log.i("SmartBubbleMedia","pause "+getTaskId()+" "+getDisplay().getDisplayId());handler.removeCallbacks(sample);if(player!=null && player.isPlaying())player.pause();super.onPause();}
    @Override public boolean onKeyUp(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            android.util.Log.i("FreeformFixture", "Back received in task " + getTaskId());
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        android.util.Log.i("SmartTaskState","create "+getTaskId()+" "+instanceToken+" config="+getResources().getConfiguration());
        getWindow().setTitle("Freeform custom title " + getPackageName());
        TextView label = new TextView(this);
        label.setText("Native freeform fixture: " + getPackageName());
        label.setTextSize(20);
        label.setBackgroundColor(getPackageName().endsWith(".target") ? 0xffbd24d6 : 0xff11b8d5);
        label.setTextColor(android.graphics.Color.WHITE);
        label.setOnClickListener(v -> android.util.Log.i("SmartMiniFixture","tap "+getTaskId()+" "+getDisplay().getDisplayId()));
        android.widget.FrameLayout layout=new android.widget.FrameLayout(this);
        layout.addView(label,new android.widget.FrameLayout.LayoutParams(-1,-1));
        if(getIntent().getBooleanExtra("keyboard_fixture",false)){
            android.widget.EditText editor=new android.widget.EditText(this);
            editor.setSingleLine(true);editor.setHint("Keyboard input fixture");
            editor.setTextColor(android.graphics.Color.BLACK);editor.setBackgroundColor(android.graphics.Color.WHITE);
            int height=Math.round(56*getResources().getDisplayMetrics().density);
            layout.setFocusableInTouchMode(true);
            // Keep the input target inside the app surface, clear of system desktop caption buttons.
            layout.addView(editor,new android.widget.FrameLayout.LayoutParams(-1,height,android.view.Gravity.CENTER));
            layout.requestFocus();
            editor.getViewTreeObserver().addOnGlobalLayoutListener(()->{
                if(!editor.isShown()||editor.getWidth()<=0||editor.getHeight()<=0)return;
                int[] xy=new int[2];editor.getLocationOnScreen(xy);
                String geometry=getTaskId()+" "+getDisplay().getDisplayId()+" "+xy[0]+" "+xy[1]+" "
                        +(xy[0]+editor.getWidth())+" "+(xy[1]+editor.getHeight());
                if(!geometry.equals(editor.getTag())){
                    editor.setTag(geometry);android.util.Log.i("SmartImeFixture","editor "+geometry);
                }
            });
            editor.addTextChangedListener(new android.text.TextWatcher(){
                public void beforeTextChanged(CharSequence s,int start,int count,int after){}
                public void onTextChanged(CharSequence s,int start,int before,int count){
                    if("keyboard233".contentEquals(s))android.util.Log.i("SmartImeFixture","verified "+getTaskId());
                }
                public void afterTextChanged(android.text.Editable value){}
            });
        }
        setContentView(layout);
        int clip=getResources().getIdentifier("bubble_playback","raw",getPackageName());
        if(clip!=0){
            android.view.SurfaceView video=new android.view.SurfaceView(this);
            layout.addView(video,new android.widget.FrameLayout.LayoutParams(8,8));
            video.getHolder().addCallback(new android.view.SurfaceHolder.Callback(){
                public void surfaceCreated(android.view.SurfaceHolder holder){
                    android.util.Log.i("SmartBubbleMedia","surface created "+getTaskId()+" "+getDisplay().getDisplayId());
                    player=android.media.MediaPlayer.create(FixtureFreeformActivity.this,clip);
                    if(player!=null){player.setDisplay(holder);player.setLooping(true);player.setVolume(0.01f,0.01f);
                        if(resumed)player.start();}
                }
                public void surfaceChanged(android.view.SurfaceHolder holder,int format,int w,int h){}
                public void surfaceDestroyed(android.view.SurfaceHolder holder){android.util.Log.i("SmartBubbleMedia","surface destroyed "+getTaskId()+" "+getDisplay().getDisplayId());if(player!=null){player.release();player=null;}}
            });
        }
    }
}
