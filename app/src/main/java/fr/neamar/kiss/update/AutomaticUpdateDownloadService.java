package fr.neamar.kiss.update;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;

import androidx.core.app.NotificationCompat;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;
import fr.neamar.kiss.R;
import fr.neamar.kiss.SettingsActivity;

/** Transfers one verified newer APK under JobScheduler's unmetered-network constraint. */
public final class AutomaticUpdateDownloadService extends JobService {
    private static final String CHANNEL = "smart_s_app_updates";
    private static final int NOTIFICATION = 0x5331;
    private Run current;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private static final class Run {
        final JobParameters params;
        final AppUpdater.ReleaseAsset asset;
        final AtomicBoolean stopped = new AtomicBoolean();
        volatile HttpURLConnection connection;
        Thread thread;
        Run(JobParameters params, AppUpdater.ReleaseAsset asset) { this.params = params; this.asset = asset; }
    }

    @Override public boolean onStartJob(JobParameters params) {
        PersistableBundle x = params.getExtras();
        final AppUpdater.ReleaseAsset asset;
        try {
            asset = AutomaticUpdateScheduler.validate(new AppUpdater.ReleaseAsset(
                    x.getString("name", ""), x.getString("url", ""), x.getLong("size", -1),
                    x.getString("sha", ""), x.getString("updated", "")));
        } catch (Exception invalid) { return false; }
        if (!AutomaticUpdateScheduler.claim(this, asset.sha256)) {
            if (!AutomaticUpdateScheduler.wanted(this, asset.sha256)) return false;
            handler.post(() -> jobFinished(params, true));
            return true;
        }
        Run run = new Run(params, asset);
        current = run;
        run.thread = new Thread(() -> transfer(run), "SmartS-auto-update");
        run.thread.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        Run run = current;
        if (run == null || run.params != params) return false;
        current = null;
        stop(run);
        synchronized (AutomaticUpdateScheduler.LOCK) {
            boolean retry = AutomaticUpdateScheduler.owns(this, run.asset.sha256);
            if (retry) progress(run, AppUpdater.Phase.PAUSED_SYSTEM,
                    "Automatic update paused; waiting for an unmetered connection.",
                    AutomaticUpdateScheduler.partialFile(this).length(), 0);
            return retry;
        }
    }

    @Override public void onDestroy() {
        if (current != null) stop(current);
        super.onDestroy();
    }

    private static void stop(Run run) {
        run.stopped.set(true);
        if (run.thread != null) run.thread.interrupt();
        // Disconnect on a separate short-lived task: some platform HTTP implementations block.
        HttpURLConnection conn = run.connection;
        if (conn != null) new Thread(conn::disconnect, "SmartS-update-disconnect").start();
    }

    private Network unmetered(Run run) throws IOException {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) throw new IOException("Network unavailable");
        if (Build.VERSION.SDK_INT >= 23) {
            Network network = Build.VERSION.SDK_INT >= 28 ? run.params.getNetwork() : null;
            if (network == null) network = cm.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                throw new IOException("Waiting for an unmetered network");
            return network;
        }
        if (cm.isActiveNetworkMetered()) throw new IOException("Waiting for an unmetered network");
        return null;
    }

    private boolean alive(Run run) {
        return !run.stopped.get() && AutomaticUpdateScheduler.owns(this, run.asset.sha256);
    }

    private void transfer(Run run) {
        boolean retry = false;
        File part = AutomaticUpdateScheduler.partialFile(this);
        File verified = AutomaticUpdateScheduler.verifiedFile(this);
        try {
            if (!alive(run)) return;
            Network network = unmetered(run);
            if (part.length() > run.asset.size) part.delete();
            long start = part.length();
            if (start < run.asset.size) {
                progress(run, AppUpdater.Phase.DOWNLOADING, "Downloading update automatically…", start, 0);
                HttpURLConnection connection = AutomaticUpdateTransport.open(network, run.asset.downloadUrl);
                run.connection = connection;
                connection.setConnectTimeout(20000);
                connection.setReadTimeout(30000);
                connection.setRequestProperty("Accept-Encoding", "identity");
                connection.setRequestProperty("User-Agent", "Smart-S-Launcher-Android");
                if (start > 0) connection.setRequestProperty("Range", "bytes=" + start + "-");
                int code = connection.getResponseCode();
                if (!"https".equalsIgnoreCase(connection.getURL().getProtocol())) throw new InvalidUpdate("Update server did not retain HTTPS");
                if (start > 0 && code == 200) start = 0;
                else if (start > 0 && (code != 206 ||
                        !validRange(connection.getHeaderField("Content-Range"), start, run.asset.size)))
                    throw new IOException("Invalid resumed range");
                else if (start == 0 && code != 200) throw new IOException("HTTP " + code);

                try (InputStream input = connection.getInputStream();
                     FileOutputStream out = new FileOutputStream(part, start > 0)) {
                    byte[] buffer = new byte[64 * 1024];
                    long bytes = start, last = System.currentTimeMillis(), prev = bytes;
                    int n;
                    while ((n = input.read(buffer)) != -1) {
                        if (!alive(run)) return;
                        unmetered(run);
                        if (n > run.asset.size - bytes) throw new InvalidUpdate("Downloaded APK exceeds expected size");
                        out.write(buffer, 0, n);
                        bytes += n;
                        long now = System.currentTimeMillis();
                        if (now - last >= 1000) {
                            progress(run, AppUpdater.Phase.DOWNLOADING, "Downloading update automatically…",
                                    bytes, (bytes-prev)*1000/Math.max(1, now-last));
                            last = now; prev = bytes;
                        }
                    }
                    out.getFD().sync();
                    if (bytes != run.asset.size) throw new IOException("Incomplete download");
                } finally { connection.disconnect(); run.connection = null; }
            }
            if (!alive(run)) return;
            progress(run, AppUpdater.Phase.VERIFYING, "Verifying update signature and checksum…", run.asset.size, 0);
            if (part.length() != run.asset.size ||
                    !run.asset.sha256.equalsIgnoreCase(AppUpdater.sha256Of(part)))
                throw new InvalidUpdate("Update checksum does not match. Manual retry is available.");
            verified.delete();
            if (!part.renameTo(verified)) throw new IOException("Could not stage update");
            UpdateInstaller.VerificationResult result = UpdateInstaller.verifyDownloadedApk(this, verified);
            if (!result.valid) throw new InvalidUpdate(result.message);
            if (!AppUpdater.assetVersion(run.asset).equals(result.versionName)) throw new InvalidUpdate("APK version does not match the stable release tag");
            synchronized (AutomaticUpdateScheduler.LOCK) {
                if (!alive(run)) return;
                File destination = UpdateInstaller.finalApk(this);
                if (destination.exists() && !destination.delete()) throw new IOException("Could not replace old update");
                if (!verified.renameTo(destination)) throw new IOException("Could not save verified update");
                AppUpdater.UpdateState ready = AppUpdater.current(this).withReady(result.versionName, result.versionCode);
                AppUpdater.updateFromService(this, ready, true);
                notifyProgress(this, ready);
                PeriodicUpdateCheck.cancelNotification(this);
            }
        } catch (InvalidUpdate invalid) {
            synchronized (AutomaticUpdateScheduler.LOCK) {
                if (alive(run)) {
                    progress(run, AppUpdater.Phase.ERROR, invalid.getMessage(), 0, 0);
                    AutomaticUpdateScheduler.suppress(this, run.asset.sha256);
                }
            }
        } catch (Exception error) {
            synchronized (AutomaticUpdateScheduler.LOCK) {
                if (alive(run)) {
                    retry = AutomaticUpdateScheduler.recordNetworkFailure(this, run.asset.sha256);
                    progress(run, retry ? AppUpdater.Phase.PAUSED_SYSTEM : AppUpdater.Phase.ERROR,
                            retry ? "Automatic update paused; Android will retry on an unmetered connection."
                                    : "Automatic update could not finish. Tap Check for updates to retry manually.",
                            part.length(), 0);
                    if (!retry) AutomaticUpdateScheduler.suppress(this, run.asset.sha256);
                }
            }
        } finally {
            HttpURLConnection conn = run.connection;
            if (conn != null) conn.disconnect();
            verified.delete();
            boolean reschedule = retry || (run.stopped.get() &&
                    AutomaticUpdateScheduler.wanted(this, run.asset.sha256));
            AutomaticUpdateScheduler.release(this, run.asset.sha256, reschedule);
            handler.post(() -> {
                if (current != run) return;
                current = null;
                jobFinished(run.params, reschedule);
            });
        }
    }

    private static boolean validRange(String value, long start, long total) {
        if (value == null) return false;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)").matcher(value);
        if (!m.matches()) return false;
        try { return Long.parseLong(m.group(1)) == start && Long.parseLong(m.group(2)) == total - 1
                && Long.parseLong(m.group(3)) == total; }
        catch (NumberFormatException invalid) { return false; }
    }

    private void progress(Run run, AppUpdater.Phase phase, String message, long bytes, long speed) {
        synchronized (AutomaticUpdateScheduler.LOCK) {
            if (!AutomaticUpdateScheduler.owns(this, run.asset.sha256)) return;
            AppUpdater.UpdateState state = AppUpdater.current(this).withTransfer(phase, message, bytes, speed);
            AppUpdater.updateFromService(this, state, true);
            notifyProgress(this, state);
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    static void notifyProgress(Context context, AppUpdater.UpdateState state) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
                new NotificationChannel(CHANNEL, "Smart S Launcher app updates", NotificationManager.IMPORTANCE_LOW));
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent open = PendingIntent.getActivity(context, 5331, new Intent(context, SettingsActivity.class)
                .putExtra(SettingsActivity.EXTRA_OPEN_APP_UPDATES, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags);
        NotificationCompat.Builder b = new NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher).setContentTitle("Smart S Launcher update")
                .setContentText(state.message).setContentIntent(open).setOnlyAlertOnce(true)
                .setOngoing(state.active()).setAutoCancel(!state.active());
        if (state.phase == AppUpdater.Phase.DOWNLOADING && state.totalBytes > 0)
            b.setProgress(100, (int)(state.bytesDownloaded*100/state.totalBytes), false);
        if (state.phase == AppUpdater.Phase.VERIFYING) b.setProgress(0, 0, true);
        if (state.active() || state.phase == AppUpdater.Phase.PAUSED_SYSTEM) {
            PendingIntent cancel = PendingIntent.getBroadcast(context, 5333,
                    new Intent(context, UpdateInstallReceiver.class).setAction(UpdateInstallReceiver.ACTION_CANCEL_AUTO), flags);
            b.addAction(0, "Cancel", cancel);
        }
        if (state.phase == AppUpdater.Phase.READY_TO_INSTALL) {
            PendingIntent install = PendingIntent.getBroadcast(context, 5334,
                    new Intent(context, UpdateInstallReceiver.class).setAction(UpdateInstallReceiver.ACTION_INSTALL), flags);
            b.addAction(0, "Install", install);
        }
        try { nm.notify(NOTIFICATION, b.build()); } catch (SecurityException ignored) {}
    }

    private static final class InvalidUpdate extends IOException {
        InvalidUpdate(String message) { super(message); }
    }
}
