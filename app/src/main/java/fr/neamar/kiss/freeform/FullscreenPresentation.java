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
                }).setNegativeButton(android.R.string.cancel,null).show();
    }
}
