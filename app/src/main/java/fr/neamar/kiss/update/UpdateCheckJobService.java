package fr.neamar.kiss.update;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;

import fr.neamar.kiss.utils.Log;

/** Fetches only release metadata, then releases the job; queues automatic transfer separately on unmetered connections. */
public final class UpdateCheckJobService extends JobService {
    private int generation;
    private Thread worker;

    @Override public boolean onStartJob(JobParameters params) {
        if (!PeriodicUpdateCheck.enabled(this) || (!AutomaticUpdateScheduler.enabled(this)
                && !PeriodicUpdateCheck.notificationsAllowed(this))) return false;
        final int run = ++generation;
        worker = new Thread(() -> {
            AppUpdater.ReleaseAsset result = null;
            try {
                result = AppUpdater.fetchLatestRelease();
            } catch (Exception error) {
                Log.w("UpdateCheckJobService", "Periodic update metadata unavailable", error);
            }
            final AppUpdater.ReleaseAsset release = result;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (generation != run) return;
                worker = null;
                try {
                    if (release != null) {
                        PeriodicUpdateCheck.considerRelease(this, release);
                        AutomaticUpdateScheduler.schedule(this, release);
                    }
                } finally {
                    jobFinished(params, false);
                }
            });
        }, "SmartS-update-metadata");
        worker.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        generation++;
        if (worker != null) worker.interrupt();
        worker = null;
        return PeriodicUpdateCheck.enabled(this);
    }
}
