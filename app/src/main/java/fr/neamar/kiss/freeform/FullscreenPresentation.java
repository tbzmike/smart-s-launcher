package fr.neamar.kiss.freeform;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.widget.Toast;
import fr.neamar.kiss.R;

/** Independent preference for the Home/fullscreen switcher. */
@androidx.annotation.RequiresApi(35)
final class FullscreenPresentation {
    static final String KEY="live_cards";
    static final String MOTION_KEY="animation_ms";
    private static final String LAST_MOTION_KEY="last_animation_ms";
    static boolean motionEnabled(Context c){return motionDuration(c)>0;}
    static void setMotionEnabled(Context c,boolean enabled){
        SharedPreferences p=preferences(c);
        int current=motionDuration(c);
        if(enabled){
            if(current==0)p.edit().putInt(MOTION_KEY,Math.max(150,Math.min(400,p.getInt(LAST_MOTION_KEY,250)))).apply();
        }else if(current>0){
            p.edit().putInt(LAST_MOTION_KEY,current).putInt(MOTION_KEY,0).apply();
        }
    }
    static int motionDuration(Context c){
        int ms=preferences(c).getInt(MOTION_KEY,250);
        return ms==0?0:Math.max(150,Math.min(400,ms));
    }
    static void chooseMotion(Activity activity){
        int[] values={0,150,250,400};
        int checked=2;
        for(int i=0;i<values.length;i++)if(values[i]==motionDuration(activity))checked=i;
        new AlertDialog.Builder(activity).setTitle(R.string.fullscreen_motion_title)
                .setSingleChoiceItems(new CharSequence[]{activity.getText(R.string.fullscreen_motion_off),
                        "150 ms","250 ms","400 ms"},checked,(dialog,which)->{
                    int duration=values[which];
                    if(duration==0)setMotionEnabled(activity,false);
                    else preferences(activity).edit().putInt(MOTION_KEY,duration).putInt(LAST_MOTION_KEY,duration).apply();
                    dialog.dismiss();
                }).setNegativeButton(android.R.string.cancel,null).show();
    }
    private FullscreenPresentation(){}
    static SharedPreferences preferences(Context c){return c.getSharedPreferences("fullscreen-presentation",Context.MODE_PRIVATE);}
    static boolean live(Context c){return preferences(c).getBoolean(KEY,false);}
    static void set(Context c,boolean value){preferences(c).edit().putBoolean(KEY,value).apply();}
    static void choose(Activity activity){
        new AlertDialog.Builder(activity).setTitle(R.string.fullscreen_minimize_style)
                .setSingleChoiceItems(new CharSequence[]{activity.getText(R.string.fullscreen_style_bubbles),
                        activity.getText(R.string.fullscreen_style_cards)},live(activity)?1:0,(dialog,which)->{
                    set(activity,which==1);dialog.dismiss();
                    if(which==1)Toast.makeText(activity,R.string.fullscreen_style_hint,Toast.LENGTH_LONG).show();
                    if(!FullscreenBubbleService.enabled(activity))FullscreenBubbleService.toggle(activity);
                }).setNeutralButton(R.string.fullscreen_motion_title,(dialog,which)->chooseMotion(activity))
                .setNegativeButton(android.R.string.cancel,null).show();
    }
}
