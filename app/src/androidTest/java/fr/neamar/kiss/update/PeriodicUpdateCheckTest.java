package fr.neamar.kiss.update;

import static org.junit.Assert.*;

import android.app.NotificationManager;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.Context;
import android.content.SharedPreferences;
import android.service.notification.StatusBarNotification;

import androidx.preference.PreferenceManager;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import java.util.Arrays;

import org.junit.Test;
import org.junit.runner.RunWith;

import fr.neamar.kiss.BuildConfig;

@RunWith(AndroidJUnit4.class)
public class PeriodicUpdateCheckTest {
    @Test public void schedulerAndRealNotificationNeverDownload() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SharedPreferences options = PreferenceManager.getDefaultSharedPreferences(context);
        SharedPreferences history = context.getSharedPreferences(AppUpdater.PREFS_NAME, Context.MODE_PRIVATE);
        options.edit().remove(PeriodicUpdateCheck.PREF_ENABLED).commit();
        history.edit().remove(PeriodicUpdateCheck.LAST_NOTIFIED).commit();
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        scheduler.cancel(PeriodicUpdateCheck.JOB_ID);
        manager.cancel(PeriodicUpdateCheck.NOTIFICATION_ID);

        assertTrue(PeriodicUpdateCheck.enabled(context));
        PeriodicUpdateCheck.reconcile(context);
        JobInfo job = scheduler.getPendingJob(PeriodicUpdateCheck.JOB_ID);
        assertNotNull(job);
        assertTrue(job.isPersisted());
        assertTrue(job.isPeriodic());
        assertEquals(24L * 60 * 60 * 1000, job.getIntervalMillis());
        PeriodicUpdateCheck.reconcile(context);
        assertEquals(job.getIntervalMillis(), scheduler.getPendingJob(PeriodicUpdateCheck.JOB_ID).getIntervalMillis());
        assertTrue(PeriodicUpdateCheck.notificationsAllowed(context));

        AppUpdater.UpdateState before = AppUpdater.current(context);
        AppUpdater.ReleaseAsset same = asset(BuildConfig.VERSION_NAME);
        PeriodicUpdateCheck.considerRelease(context, same);
        assertFalse(hasNotification(manager));

        String future = "3.30.999";
        AppUpdater.ReleaseAsset newer = asset(future);
        PeriodicUpdateCheck.considerRelease(context, newer);
        for (int attempt = 0; attempt < 20 && !hasNotification(manager); attempt++) Thread.sleep(100);
        assertTrue(hasNotification(manager));
        StatusBarNotification posted = Arrays.stream(manager.getActiveNotifications())
                .filter(n -> n.getId() == PeriodicUpdateCheck.NOTIFICATION_ID).findFirst().get();
        assertNotNull(posted.getNotification().contentIntent);
        assertEquals(future, history.getString(PeriodicUpdateCheck.LAST_NOTIFIED, ""));
        manager.cancel(PeriodicUpdateCheck.NOTIFICATION_ID);
        for (int attempt = 0; attempt < 20 && hasNotification(manager); attempt++) Thread.sleep(100);
        PeriodicUpdateCheck.considerRelease(context, newer);
        assertFalse(hasNotification(manager)); // no duplicate after dismissing
        assertEquals(before.phase, AppUpdater.current(context).phase); // never starts an updater download

        options.edit().putBoolean(PeriodicUpdateCheck.PREF_ENABLED, false).commit();
        PeriodicUpdateCheck.reconcile(context);
        assertNull(scheduler.getPendingJob(PeriodicUpdateCheck.JOB_ID));
        PeriodicUpdateCheck.considerRelease(context, asset("3.31.0"));
        assertFalse(hasNotification(manager));
        options.edit().putBoolean(PeriodicUpdateCheck.PREF_ENABLED, true).commit();
        PeriodicUpdateCheck.reconcile(context);
        assertNotNull(scheduler.getPendingJob(PeriodicUpdateCheck.JOB_ID));
        history.edit().remove(PeriodicUpdateCheck.LAST_NOTIFIED).commit();
    }

    private static AppUpdater.ReleaseAsset asset(String version) {
        String name = AppUpdater.expectedReleaseAssetName(BuildConfig.DEBUG);
        return new AppUpdater.ReleaseAsset(name,
                "https://github.com/tbzmike/smart-s-launcher/releases/download/v" + version + "/" + name,
                1024, "a".repeat(64), "");
    }

    private static boolean hasNotification(NotificationManager manager) {
        return Arrays.stream(manager.getActiveNotifications())
                .anyMatch(n -> n.getId() == PeriodicUpdateCheck.NOTIFICATION_ID);
    }
}
