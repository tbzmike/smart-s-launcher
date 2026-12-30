package fr.neamar.kiss.update;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.preference.PreferenceManager;

import fr.neamar.kiss.BuildConfig;
import fr.neamar.kiss.R;
import fr.neamar.kiss.SettingsActivity;

/** One persisted, non-exact daily OS job. Separate unmetered download job; no persistent worker or timer. */
public final class PeriodicUpdateCheck {
    public static final String PREF_ENABLED = "smart-periodic-update-check";
    static final int JOB_ID = 0x53535550; // SSUP
    static final int NOTIFICATION_ID = 0x5332;
    static final String CHANNEL_ID = "smart_s_update_available";
    static final String LAST_NOTIFIED = "last_notified_release";
    private static final String PERMISSION_ASKED = "update_notification_permission_asked";
    private static final long DAY_MS = 24L * 60 * 60 * 1000;
    private static final long FLEX_MS = 3L * 60 * 60 * 1000;
    private static boolean startupRepairQueued;

    private PeriodicUpdateCheck() {}

    public static boolean enabled(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(PREF_ENABLED, true);
    }

    public static void reconcile(Context context) {
        setEnabled(context, enabled(context));
        String notified = privatePrefs(context).getString(LAST_NOTIFIED, "");
        if (AppUpdater.compareVersions(BuildConfig.VERSION_NAME, notified) >= 0) {
            cancelNotification(context);
        }
    }

    /** Android can still be clearing a force-stopped package's jobs at process creation.
     * Reconcile from the visible activity as well, and check once more after startup.
     * This is one bounded check per process, not a background timer or a network request.
     */
    public static void reconcileFromForeground(Activity activity) {
        Context app = activity.getApplicationContext();
        reconcileSafely(app);
        if (!startupRepairQueued) {
            startupRepairQueued = true;
            new Handler(Looper.getMainLooper()).postDelayed(() -> reconcileSafely(app), 2_000L);
        }
    }

    private static void reconcileSafely(Context context) {
        try {
            setEnabled(context, enabled(context));
        } catch (RuntimeException error) {
            fr.neamar.kiss.utils.Log.w("PeriodicUpdateCheck", "Could not reconcile the update job", error);
        }
    }

    public static void setEnabled(Context context, boolean enabled) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) return;
        if (!enabled) {
            scheduler.cancel(JOB_ID);
            AutomaticUpdateScheduler.cancelQueued(context, true);
            cancelNotification(context);
            return;
        }
        // Don't reset the next check whenever the launcher starts or resumes.
        for (JobInfo existing : scheduler.getAllPendingJobs()) {
            if (existing.getId() == JOB_ID) return;
        }

        JobInfo.Builder builder = new JobInfo.Builder(JOB_ID,
                new ComponentName(context, UpdateCheckJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setPeriodic(DAY_MS, FLEX_MS);
        } else {
            builder.setPeriodic(DAY_MS);
        }
        if (scheduler.schedule(builder.build()) != JobScheduler.RESULT_SUCCESS) {
            fr.neamar.kiss.utils.Log.w("PeriodicUpdateCheck", "Android declined the update job; foreground recovery will reconcile it.");
        }
    }

    public static void maybeRequestPermission(Activity activity) {
        if (!enabled(activity) || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || ActivityCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) return;
        SharedPreferences prefs = privatePrefs(activity);
        if (prefs.getBoolean(PERMISSION_ASKED, false)) return;
        prefs.edit().putBoolean(PERMISSION_ASKED, true).apply();
        try {
            ActivityCompat.requestPermissions(activity, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 8462);
        } catch (RuntimeException ignored) {
            // Device policy or another permission request may prevent prompting. Settings remain available.
        }
    }

    public static void openNotificationSettings(Activity activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ActivityCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
            activity.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()));
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createChannel(activity);
            activity.startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())
                    .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_ID));
        } else {
            activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:" + activity.getPackageName())));
        }
    }

    private static SharedPreferences privatePrefs(Context context) {
        return context.getSharedPreferences(AppUpdater.PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Describes the last detected release when opening the dedicated notification page. */
    public static String lastNotifiedNewerVersion(Context context) {
        String latest = privatePrefs(context).getString(LAST_NOTIFIED, "");
        return shouldNotify(latest, BuildConfig.VERSION_NAME, "") ? latest : "";
    }

    /** Metadata-only evaluation, invoked after cancellation/permission checks. */
    static boolean shouldNotify(String latest, String installed, String notified) {
        return latest != null && latest.matches("[0-9]+[.][0-9]+[.][0-9]+")
                && AppUpdater.compareVersions(latest, installed) > 0
                && AppUpdater.compareVersions(latest, notified) > 0;
    }

    static boolean notificationsAllowed(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) return false;
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            NotificationChannel channel = nm.getNotificationChannel(CHANNEL_ID);
            if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
        }
        return true;
    }

    @android.annotation.SuppressLint("MissingPermission") // Explicitly checked before notify, caught if revoked.
    static void considerRelease(Context context, AppUpdater.ReleaseAsset release) {
        if (!enabled(context)) return;
        String latest = AppUpdater.assetVersion(release);
        String installed = BuildConfig.VERSION_NAME;
        if (AppUpdater.compareVersions(latest, installed) == 0) cancelNotification(context);
        SharedPreferences prefs = privatePrefs(context);
        if (!shouldNotify(latest, installed, prefs.getString(LAST_NOTIFIED, ""))) return;
        createChannel(context);
        if (!notificationsAllowed(context)) return;
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        Intent launch = new Intent(context, SettingsActivity.class)
                .putExtra(SettingsActivity.EXTRA_OPEN_APP_UPDATES, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent open = PendingIntent.getActivity(context, NOTIFICATION_ID, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_IMMUTABLE : 0));
        Notification notification = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Smart S Launcher update available")
                .setContentText("Version " + latest + " is available. Tap to view app updates.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build();
        try {
            nm.notify(NOTIFICATION_ID, notification);
            prefs.edit().putString(LAST_NOTIFIED, latest).apply();
        } catch (SecurityException ignored) {
            // Permission can be revoked during this call; do not mark as notified.
        }
    }

    private static void createChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "New app versions", NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("Notifies when a newer stable version is available; automatic downloads follow your download preference.");
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    static void cancelNotification(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
    }
}
