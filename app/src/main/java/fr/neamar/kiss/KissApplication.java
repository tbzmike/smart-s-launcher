package fr.neamar.kiss;

import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;

import fr.neamar.kiss.db.DBHelper;
import fr.neamar.kiss.backup.PortableTagLinks;
import fr.neamar.kiss.appusage.AppUsageTracker;
import fr.neamar.kiss.forwarder.InterfaceTweaks;
import fr.neamar.kiss.notification.MediaHistoryCoordinator;
import fr.neamar.kiss.notification.NotificationAvatarSupport;
import fr.neamar.kiss.social.SocialContactIndexService;
import fr.neamar.kiss.ui.GlobalTextStyler;
import fr.neamar.kiss.update.AppUpdater;
import fr.neamar.kiss.utils.AppIconMemoryCache;
import fr.neamar.kiss.utils.FrozenAppPreferences;
import fr.neamar.kiss.utils.IconPackCache;
import fr.neamar.kiss.utils.Log;
import fr.neamar.kiss.utils.LauncherCrashJournal;

public class KissApplication extends Application {

    private static final String TAG = KissApplication.class.getSimpleName();

    /**
     * Number of ms to wait, after a click occurred, to record a launch
     * Setting this value to 0 removes all animations
     */
    public static final int TOUCH_DELAY = 120;
    private volatile DataHandler dataHandler;
    private volatile RootHandler rootHandler;
    private volatile IconsHandler iconsPackHandler;
    private final IconPackCache mIconPackCache = new IconPackCache();
    private final MimeTypeCache mimeTypeCache = new MimeTypeCache();
    @SuppressWarnings("FieldCanBeLocal")
    private GlobalTextStyler globalTextStyler;

    public static KissApplication getApplication(Context context) {
        if (context instanceof KissApplication) {
            return (KissApplication) context;
        } else {
            return (KissApplication) context.getApplicationContext();
        }
    }

    public static IconPackCache iconPackCache(Context ctx) {
        return getApplication(ctx).mIconPackCache;
    }

    public DataHandler getDataHandler() {
        if (dataHandler == null) {
            synchronized (this) {
                if (dataHandler == null) {
                    dataHandler = new DataHandler(this);
                }
            }
        }
        return dataHandler;
    }

    public RootHandler getRootHandler() {
        if (rootHandler == null) {
            synchronized (this) {
                if (rootHandler == null) {
                    rootHandler = new RootHandler(this);
                }
            }
        }
        return rootHandler;
    }

    public void resetRootHandler(Context ctx) {
        rootHandler.resetRootHandler(ctx);
    }

    public void initDataHandler() {
        if (dataHandler != null) {
            Log.w(TAG, "dataHandler already instantiated");
        }
        getDataHandler();
    }

    public IconsHandler getIconsHandler() {
        if (iconsPackHandler == null) {
            synchronized (this) {
                if (iconsPackHandler == null) {
                    iconsPackHandler = new IconsHandler(this);
                }
            }
        }

        return iconsPackHandler;
    }

    public void resetIconsHandler() {
        iconsPackHandler = new IconsHandler(this);
    }

    public static MimeTypeCache getMimeTypeCache(Context ctx) {
        return getApplication(ctx).mimeTypeCache;
    }

    /**
     * Release rebuildable working state before the launcher reaches OOM territory, without treating
     * the normal UI_HIDDEN callback as memory pressure. UI_HIDDEN is intentionally excluded so a
     * routine app launch from Home does not force a cold launcher rebuild.
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);

        boolean runningLow = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW;
        boolean runningCritical = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL;
        boolean backgroundSevere = level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE;

        if (runningLow || runningCritical || backgroundSevere) {
            SQLiteDatabase.releaseMemory();
            mimeTypeCache.clearCache();
            NotificationAvatarSupport.trimMemory(runningCritical || backgroundSevere);
            if (runningCritical || backgroundSevere) {
                fr.neamar.kiss.notification.MediaNotificationSupport.clearMemoryCache();
            }
        }

        if (runningCritical || backgroundSevere) {
            AppIconMemoryCache.clear();
            mIconPackCache.clearCache(this);
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        SQLiteDatabase.releaseMemory();
        NotificationAvatarSupport.trimMemory(true);
        fr.neamar.kiss.notification.MediaNotificationSupport.clearMemoryCache();
        AppIconMemoryCache.clear();
        mIconPackCache.clearCache(this);
        mimeTypeCache.clearCache();
    }

    /** Optional integrations must never prevent a Home Activity from launching. */
    private void initializeOptional(String name, Runnable startup) {
        try {
            startup.run();
        } catch (RuntimeException e) {
            Log.e(TAG, "Optional startup failed: " + name, e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        LauncherCrashJournal.install(this);
        if (android.os.Build.VERSION.SDK_INT >= 35)
            initializeOptional("floating sidebar", () -> fr.neamar.kiss.freeform.SmartFloatingSidebar.install(this));
        initializeOptional("screen-off receiver", () -> PixelLauncherScreenOffReceiver.register(this));
        initializeOptional("Auto Data screen/power controls",
                () -> fr.neamar.kiss.power.AutoDataController.install(this));

        // The core SQLite store and Home UI remain strict: don't silently hide a
        // broken primary database behind a deceptively empty launcher.
        DBHelper.initDatabase(this);
        initializeOptional("portable tag links", () -> PortableTagLinks.repairPending(this));
        InterfaceTweaks.setDefaultNightMode(this);
        FrozenAppPreferences.migrateLegacyPowerPolling(this);
        initializeOptional("usage regression migration",
                () -> AppUsageTracker.repairPerformanceRegression(this));
        initializeOptional("optional feature controls",
                () -> fr.neamar.kiss.notification.NotificationWorkPolicy.install(this));
        globalTextStyler = GlobalTextStyler.install(this);
        initializeOptional("media history", () -> MediaHistoryCoordinator.install(this));
        initializeOptional("social suggestions", () -> SocialContactIndexService.maybePrompt(this));
        initializeOptional("update check", () -> AppUpdater.maybeAutoUpdate(this));
    }
}
