package fr.neamar.kiss.update;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PersistableBundle;

import androidx.preference.PreferenceManager;

import java.io.File;
import java.io.IOException;

import fr.neamar.kiss.BuildConfig;

/** Bounded, persisted OS-managed download; never launches a service from the background. */
public final class AutomaticUpdateScheduler {
    static final int DOWNLOAD_JOB_ID = 0x5353444c; // SSDL
    static final String AUTO_PART = "SmartSLauncher.apk.auto.part";
    static final String AUTO_VERIFIED = "SmartSLauncher.auto.apk";
    private static final String PENDING_SHA = "automatic_pending_sha";
    private static final String PART_SHA = "automatic_partial_sha";
    private static final String SUPPRESSED_SHA = "automatic_suppressed_sha";
    private static final String ATTEMPTS = "automatic_attempts";
    static final Object LOCK = new Object();
    private static String runningSha = "";
    private static boolean manualReserved;

    private AutomaticUpdateScheduler() {}

    public static boolean enabled(Context context) {
        // New/default-unset installs download automatically. Preserve every existing false value.
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(AppUpdater.PREF_AUTO_DOWNLOAD, true);
    }

    static boolean allowed(Context context) {
        return enabled(context) && PeriodicUpdateCheck.enabled(context);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(AppUpdater.PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static JobScheduler jobs(Context context) {
        return (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
    }

    public static boolean running() {
        synchronized (LOCK) { return !runningSha.isEmpty(); }
    }

    static boolean manualInProgress() { synchronized (LOCK) { return manualReserved; } }
    static boolean automaticPartial(Context context, String sha) {
        return !sha.isEmpty() && sha.equals(prefs(context).getString(PART_SHA, ""));
    }
    static boolean pending(Context context) {
        synchronized (LOCK) {
            if (!runningSha.isEmpty()) return true;
            JobScheduler scheduler = jobs(context);
            if (scheduler == null) return false;
            for (JobInfo job : scheduler.getAllPendingJobs()) {
                if (job.getId() == DOWNLOAD_JOB_ID) return true;
            }
            return false;
        }
    }

    static AppUpdater.ReleaseAsset validate(AppUpdater.ReleaseAsset asset) throws IOException {
        if (!AppUpdater.expectedReleaseAssetName(BuildConfig.DEBUG).equals(asset.name)) {
            throw new IOException("Incorrect update variant");
        }
        AppUpdater.ReleaseAsset verified = AppUpdater.verifiedReleaseAsset(
                asset.name, asset.downloadUrl, asset.size, asset.sha256, asset.updatedAt);
        if (AppUpdater.compareVersions(AppUpdater.assetVersion(verified), BuildConfig.VERSION_NAME) <= 0) {
            throw new IOException("Not a newer stable release");
        }
        return verified;
    }

    static boolean schedule(Context context, AppUpdater.ReleaseAsset raw) {
        if (!allowed(context)) return false;
        final AppUpdater.ReleaseAsset asset;
        try { asset = validate(raw); }
        catch (Exception ignored) { return false; }
        synchronized (LOCK) {
            if (manualReserved || !runningSha.isEmpty()) return false;
            SharedPreferences p = prefs(context);
            if (asset.sha256.equals(p.getString(SUPPRESSED_SHA, ""))) return false;
            AppUpdater.UpdateState current = AppUpdater.current(context);
            if (current.phase == AppUpdater.Phase.CHECKING && AppUpdater.metadataCheckInProgress()) return false;
            if (current.phase == AppUpdater.Phase.READY_TO_INSTALL
                    && asset.sha256.equals(current.expectedSha256)
                    && UpdateInstaller.finalApk(context).length() == asset.size) return true;

            if (asset.sha256.equals(p.getString(PENDING_SHA, "")) && pending(context)) return true;
            JobScheduler scheduler = jobs(context);
            if (scheduler == null) return false;
            scheduler.cancel(DOWNLOAD_JOB_ID);
            if (!asset.sha256.equals(p.getString(PART_SHA, ""))) {
                clearPartial(context);
                p.edit().putString(PART_SHA, asset.sha256).putInt(ATTEMPTS, 0).apply();
            }
            if (!current.expectedSha256.isEmpty() && !asset.sha256.equals(current.expectedSha256)) {
                // No active transfer owns the old metadata. Never combine bytes from different versions.
                AppUpdater.clearDownloadedFiles(context);
            }
            PersistableBundle extras = new PersistableBundle();
            extras.putString("name", asset.name);
            extras.putString("url", asset.downloadUrl);
            extras.putString("sha", asset.sha256);
            extras.putString("updated", asset.updatedAt);
            extras.putLong("size", asset.size);
            JobInfo.Builder builder = new JobInfo.Builder(DOWNLOAD_JOB_ID,
                    new ComponentName(context, AutomaticUpdateDownloadService.class))
                    .setExtras(extras)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setPersisted(true)
                    .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) builder.setRequiresBatteryNotLow(true);
            p.edit().putString(PENDING_SHA, asset.sha256).apply();
            AppUpdater.updateFromService(context, new AppUpdater.UpdateState(
                    AppUpdater.Phase.AVAILABLE,
                    "Update queued for automatic download on an unmetered connection.",
                    partialFile(context).length(), asset.size, 0L, asset.updatedAt,
                    asset.downloadUrl, asset.sha256, asset.name, "", 0L), true);
            try {
                if (scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS) return true;
            } catch (RuntimeException ignored) { }
            p.edit().remove(PENDING_SHA).apply();
            AppUpdater.updateFromService(context, AppUpdater.current(context).withTransfer(
                    AppUpdater.Phase.AVAILABLE, "Update available. Tap Check for updates to download manually.",
                    partialFile(context).length(), 0L), true);
            return false;
        }
    }

    static boolean claim(Context context, String sha) {
        synchronized (LOCK) {
            if (manualReserved || !runningSha.isEmpty() || !wanted(context, sha)) return false;
            runningSha = sha;
            return true;
        }
    }

    static boolean wanted(Context context, String sha) {
        return allowed(context) && sha.equals(prefs(context).getString(PENDING_SHA, ""))
                && !sha.equals(prefs(context).getString(SUPPRESSED_SHA, ""));
    }

    static boolean owns(Context context, String sha) {
        synchronized (LOCK) {
            return sha.equals(runningSha) && wanted(context, sha) && !manualReserved
                    && sha.equals(AppUpdater.current(context).expectedSha256);
        }
    }

    static void release(Context context, String sha, boolean retry) {
        synchronized (LOCK) {
            if (!sha.equals(runningSha)) return;
            runningSha = "";
            if (!retry && sha.equals(prefs(context).getString(PENDING_SHA, ""))) {
                prefs(context).edit().remove(PENDING_SHA).apply();
            }
            if (sha.equals(prefs(context).getString(SUPPRESSED_SHA, ""))) clearPartial(context);
        }
    }

    static boolean recordNetworkFailure(Context context, String sha) {
        synchronized (LOCK) {
            if (!owns(context, sha)) return false;
            SharedPreferences p = prefs(context);
            int count = p.getInt(ATTEMPTS, 0) + 1;
            p.edit().putInt(ATTEMPTS, count).apply();
            return count < 4;
        }
    }

    static void suppress(Context context, String sha) {
        synchronized (LOCK) {
            prefs(context).edit().putString(SUPPRESSED_SHA, sha).remove(PENDING_SHA).apply();
        }
    }

    static boolean reserveManual(Context context) {
        synchronized (LOCK) {
            if (!runningSha.isEmpty()) return false;
            // A manual check/download is a deliberate user action and may supersede the queued job.
            cancelQueued(context, false);
            prefs(context).edit().remove(PART_SHA).apply();
            clearPartial(context);
            manualReserved = true;
            return true;
        }
    }

    static void releaseManual() {
        synchronized (LOCK) { manualReserved = false; }
    }

    static void cancelQueued(Context context, boolean announce) {
        synchronized (LOCK) {
            SharedPreferences p = prefs(context);
            boolean wasPending = !p.getString(PENDING_SHA, "").isEmpty();
            p.edit().remove(PENDING_SHA).apply();
            JobScheduler scheduler = jobs(context);
            if (scheduler != null) scheduler.cancel(DOWNLOAD_JOB_ID);
            if (announce && wasPending) {
                AppUpdater.UpdateState current = AppUpdater.current(context);
                AppUpdater.UpdateState paused = current.withTransfer(AppUpdater.Phase.AVAILABLE,
                        "Automatic download paused. Manual download remains available.",
                        partialFile(context).length(), 0L);
                AppUpdater.updateFromService(context, paused, true);
                AutomaticUpdateDownloadService.notifyProgress(context, paused);
            }
        }
    }

    static boolean cancelByUser(Context context) {
        synchronized (LOCK) {
            String sha = prefs(context).getString(PENDING_SHA, "");
            if (sha.isEmpty()) sha = runningSha;
            if (sha.isEmpty()) return false;
            suppress(context, sha);
            JobScheduler scheduler = jobs(context);
            if (scheduler != null) scheduler.cancel(DOWNLOAD_JOB_ID);
            if (runningSha.isEmpty()) clearPartial(context);
            AppUpdater.UpdateState canceled = AppUpdater.current(context).withTransfer(
                    AppUpdater.Phase.CANCELED, "Automatic update download canceled.", 0L, 0L);
            AppUpdater.updateFromService(context, canceled, true);
            AutomaticUpdateDownloadService.notifyProgress(context, canceled);
            return true;
        }
    }

    public static void preferenceChanged(Context context, boolean enabled) {
        if (!enabled) cancelQueued(context, true);
        else if (PeriodicUpdateCheck.enabled(context)) {
            prefs(context).edit().remove(SUPPRESSED_SHA).apply();
            AppUpdater.checkForUpdates(context, false);
        }
    }

    static File partialFile(Context context) { return new File(AppUpdater.updateDirectory(context), AUTO_PART); }
    static File verifiedFile(Context context) { return new File(AppUpdater.updateDirectory(context), AUTO_VERIFIED); }
    static void clearPartial(Context context) {
        partialFile(context).delete();
        verifiedFile(context).delete();
    }
}
