package fr.neamar.kiss.freeform;

import android.content.Context;
import androidx.preference.PreferenceManager;

/** Per-exact-history-ID preference. Full backups already include default shared preferences. */
public final class SmartLaunchMemory {
    public static final String ENABLED = "smart-launch-memory-enabled";
    private static final String PREFIX = "smart-launch-floating:";
    private SmartLaunchMemory() {}
    private static boolean valid(String id) { return id != null && !id.isEmpty(); }
    public static boolean enabled(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context).getBoolean(ENABLED, true);
    }
    public static boolean pinned(Context context, String id) {
        return valid(id) && PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREFIX+id, false);
    }
    public static boolean shouldFloat(Context context, String id) { return enabled(context) && pinned(context,id); }
    public static void remember(Context context, String id) {
        if (enabled(context) && valid(id))
            PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean(PREFIX+id,true).apply();
    }
    public static void clear(Context context, String id) {
        if (valid(id)) PreferenceManager.getDefaultSharedPreferences(context).edit().remove(PREFIX+id).apply();
    }
}
