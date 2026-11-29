package fr.neamar.kiss.freeform;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.preference.PreferenceManager;

/** Persisted whole-second gesture durations; one immutable snapshot per touch. */
public final class FloatingHoldTimes {
    public static final String MENU_KEY="floating-menu-hold-seconds";
    public static final String HIDE_KEY="floating-hide-hold-seconds";
    public static final int DEFAULT_MENU=3, DEFAULT_HIDE=5;
    public final int menuSeconds, hideSeconds;
    private FloatingHoldTimes(int menu,int hide){menuSeconds=menu;hideSeconds=hide;}
    public static boolean valid(int menu,int hide){
        return menu>=1&&menu<=9&&hide>=2&&hide<=10&&hide>menu;
    }
    public static FloatingHoldTimes read(Context context){
        SharedPreferences p=PreferenceManager.getDefaultSharedPreferences(context);
        int menu=DEFAULT_MENU,hide=DEFAULT_HIDE;
        try{menu=p.getInt(MENU_KEY,DEFAULT_MENU);hide=p.getInt(HIDE_KEY,DEFAULT_HIDE);}
        catch(ClassCastException invalid){return new FloatingHoldTimes(DEFAULT_MENU,DEFAULT_HIDE);}
        return valid(menu,hide)?new FloatingHoldTimes(menu,hide):new FloatingHoldTimes(DEFAULT_MENU,DEFAULT_HIDE);
    }
    public long menuMillis(){return menuSeconds*1000L;}
    public long hideMillis(){return hideSeconds*1000L;}
}
