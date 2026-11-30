package fr.neamar.kiss.freeform;

import android.content.Context;
import androidx.preference.PreferenceManager;

/** Per-exact-history-ID preference. Full backups already include default shared preferences. */
public final class SmartLaunchMemory {
    public static final String ENABLED = "smart-launch-memory-enabled";
    private static final String PREFIX = "smart-launch-floating:";
    private static final String SIDEBAR_PREFIX = "smart-launch-sidebar:";
    private SmartLaunchMemory() {}
    private static boolean valid(String id) { return id != null && !id.isEmpty(); }
    public static boolean enabled(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context).getBoolean(ENABLED, true);
    }
    public static boolean pinned(Context context, String id) {
        return valid(id) && (PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREFIX+id, false)
                || sidebarPinned(context,id));
    }
    private static boolean sidebarPinned(Context context,String id){
        return valid(id)&&PreferenceManager.getDefaultSharedPreferences(context).getBoolean(SIDEBAR_PREFIX+id,false);
    }
    public static boolean shouldFloat(Context context, String id) {
        return sidebarPinned(context,id)||(enabled(context)&&pinned(context,id));
    }
    /** Selecting an app from the floating sidebar explicitly requests persistent floating mode. */
    public static void rememberSidebar(Context context,String id){
        if(valid(id))PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean(SIDEBAR_PREFIX+id,true).apply();
    }
    public static void remember(Context context, String id) {
        if (enabled(context) && valid(id))
            PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean(PREFIX+id,true).apply();
    }
    public static void clear(Context context, String id) {
        if (valid(id)) PreferenceManager.getDefaultSharedPreferences(context).edit()
                .remove(PREFIX+id).remove(SIDEBAR_PREFIX+id).apply();
    }
}
