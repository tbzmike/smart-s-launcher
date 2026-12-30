package fr.neamar.kiss.update;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import fr.neamar.kiss.BuildConfig;

/**
 * Smart S Launcher app updater.
 *
 * This intentionally mirrors the proven MarkVault updater architecture: query exactly one
 * published GitHub "latest release", select one fixed APK asset name, trust GitHub's advertised
 * SHA-256/size only after validating the release URL, compare that digest with the installed APK,
 * and verify package/signing/version again before Android is allowed to install the download.
 */
public final class AppUpdater {
    // Preserve the old explicit automatic-download preference independently of notifications.
    public static final String PREF_AUTO_DOWNLOAD = "smart-auto-update";
    static final String PREFS_NAME = "smart_s_app_update";
    private static final String PREF_LAST_CHECK_MS = "smart-update-last-check-ms";
    private static final long AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;

    static final String RELEASE_API =
            "https://api.github.com/repos/tbzmike/smart-s-launcher/releases/latest";
    static final String CHANNEL_MANIFEST_URL =
            "https://raw.githubusercontent.com/tbzmike/smart-s-launcher/updater-channel/latest-green.json";
    static final String DEBUG_ASSET_NAME = "SmartSLauncher-debug.apk";
    static final String RELEASE_ASSET_NAME = "SmartSLauncher.apk";
    private static final String EXPECTED_DOWNLOAD_HOST = "github.com";
    private static final String EXPECTED_DOWNLOAD_PATH_PREFIX =
            "/tbzmike/smart-s-launcher/releases/download/";

    private static final int METADATA_CONNECT_TIMEOUT_MS = 20_000;
    private static final int METADATA_READ_TIMEOUT_MS = 20_000;
    // Android DNS can occasionally outlive HttpURLConnection's connect timeout. The watchdog
    // guarantees the Settings UI can never remain in CHECKING forever, even if the worker thread
    // is stuck below Java in name resolution.
    private static final long CHECK_WATCHDOG_SECONDS = 30L;

    private static final String KEY_PHASE = "phase";
    private static final String KEY_MESSAGE = "message";
    private static final String KEY_BYTES = "bytes";
    private static final String KEY_TOTAL = "total";
    private static final String KEY_SPEED = "speed";
    private static final String KEY_UPDATED = "updated";
    private static final String KEY_URL = "url";
    private static final String KEY_SHA = "sha";
    private static final String KEY_ASSET = "asset";
    private static final String KEY_VERSION_NAME = "version_name";
    private static final String KEY_VERSION_CODE = "version_code";

    // MarkVault uses a shared IO pool rather than serializing every network request behind one
    // potentially stuck task. A cached pool gives repeated manual checks the same failure isolation.
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor();
    private static final AtomicLong CHECK_GENERATION = new AtomicLong();
    private static final AtomicLong ACTIVE_CHECK_GENERATION = new AtomicLong();

    static boolean metadataCheckInProgress() { return ACTIVE_CHECK_GENERATION.get() != 0L; }

    enum Phase {
        IDLE,
        CHECKING,
        UP_TO_DATE,
        AVAILABLE,
        DOWNLOADING,
        WAITING_NETWORK,
        VERIFYING,
        READY_TO_INSTALL,
        PAUSED_SYSTEM,
        CANCELED,
        ERROR
    }

    static final class UpdateState {
        final Phase phase;
        final String message;
        final long bytesDownloaded;
        final long totalBytes;
        final long bytesPerSecond;
        final String releaseUpdatedAt;
        final String assetUrl;
        final String expectedSha256;
        final String assetName;
        final String candidateVersionName;
        final long candidateVersionCode;

        UpdateState(Phase phase, String message, long bytesDownloaded, long totalBytes,
                    long bytesPerSecond, String releaseUpdatedAt, String assetUrl,
                    String expectedSha256, String assetName, String candidateVersionName,
                    long candidateVersionCode) {
            this.phase = phase;
            this.message = safe(message);
            this.bytesDownloaded = Math.max(0L, bytesDownloaded);
            this.totalBytes = Math.max(0L, totalBytes);
            this.bytesPerSecond = Math.max(0L, bytesPerSecond);
            this.releaseUpdatedAt = safe(releaseUpdatedAt);
            this.assetUrl = safe(assetUrl);
            this.expectedSha256 = safe(expectedSha256);
            this.assetName = safe(assetName);
            this.candidateVersionName = safe(candidateVersionName);
            this.candidateVersionCode = Math.max(0L, candidateVersionCode);
        }

        static UpdateState idle() {
            return new UpdateState(Phase.IDLE, "", 0L, 0L, 0L,
                    "", "", "", "", "", 0L);
        }

        boolean active() {
            return phase == Phase.DOWNLOADING || phase == Phase.WAITING_NETWORK
                    || phase == Phase.VERIFYING;
        }

        UpdateState withTransfer(Phase newPhase, String newMessage, long bytes, long speed) {
            return new UpdateState(newPhase, newMessage, bytes, totalBytes, speed,
                    releaseUpdatedAt, assetUrl, expectedSha256, assetName,
                    candidateVersionName, candidateVersionCode);
        }

        UpdateState withReady(String versionName, long versionCode) {
            return new UpdateState(Phase.READY_TO_INSTALL,
                    "Smart S Launcher " + versionName + " is verified and ready to install.",
                    totalBytes, totalBytes, 0L, releaseUpdatedAt, assetUrl,
                    expectedSha256, assetName, versionName, versionCode);
        }
    }

    static final class ReleaseAsset {
        final String name;
        final String downloadUrl;
        final long size;
        final String sha256;
        final String updatedAt;

        ReleaseAsset(String name, String downloadUrl, long size,
                     String sha256, String updatedAt) {
            this.name = name;
            this.downloadUrl = downloadUrl;
            this.size = size;
            this.sha256 = sha256;
            this.updatedAt = updatedAt;
        }
    }

    private AppUpdater() {
    }

    public static void maybeAutoUpdate(Context context) {
        Context app = context.getApplicationContext();
        reconcileInstalledUpdate(app);

        PeriodicUpdateCheck.reconcile(app);
    }

    /** A foreground metadata check may queue the same unmetered OS job. */
    public static void maybeForegroundAutoDownload(Activity activity) {
        Context app = activity.getApplicationContext();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app);
        if (!AutomaticUpdateScheduler.allowed(app) || AutomaticUpdateScheduler.pending(app) || AutomaticUpdateScheduler.manualInProgress()) return;
        long now = System.currentTimeMillis();
        long last = prefs.getLong(PREF_LAST_CHECK_MS, 0L);
        if (now >= last && now - last < AUTO_CHECK_INTERVAL_MS) return;
        prefs.edit().putLong(PREF_LAST_CHECK_MS, now).apply();
        checkForUpdates(activity, false);
    }

    public static void checkForUpdates(Context context, boolean userInitiated) {
        final Context app = context.getApplicationContext();
        final Activity activity = context instanceof Activity ? (Activity) context : null;
        final long generation;
        final UpdateState prior;
        synchronized (AutomaticUpdateScheduler.LOCK) {
            if (AutomaticUpdateScheduler.running() || AutomaticUpdateScheduler.manualInProgress()) {
                if (userInitiated) postToast(app, currentStatus(app));
                return;
            }
            if (AutomaticUpdateScheduler.pending(app)) {
                if (userInitiated && activity != null) {
                    UpdateState queued = current(app);
                    mainHandler().post(() -> showUpdateDialog(activity, queued));
                }
                return;
            }
            generation = CHECK_GENERATION.incrementAndGet();
            ACTIVE_CHECK_GENERATION.set(generation);
            prior = current(app);
            setState(app, new UpdateState(
                    Phase.CHECKING,
                    "Checking the latest successful Smart S Launcher release…",
                    0L, 0L, 0L, "", "", "", "", "", 0L));
        }

        WATCHDOG.schedule(() -> {
            if (CHECK_GENERATION.get() != generation) return;
            UpdateState state = current(app);
            if (state.phase != Phase.CHECKING) return;
            if (!CHECK_GENERATION.compareAndSet(generation, generation + 1L)) return;

            String message = "Update check timed out after 30 seconds. GitHub did not answer.";
            setState(app, new UpdateState(
                    Phase.ERROR, message,
                    0L, 0L, 0L, "", "", "", "", "", 0L));
            ACTIVE_CHECK_GENERATION.compareAndSet(generation, 0L);
            if (userInitiated) postToast(app, message);
        }, CHECK_WATCHDOG_SECONDS, TimeUnit.SECONDS);

        EXECUTOR.execute(() -> {
            try {
                ReleaseAsset release = fetchLatestRelease();
                if (CHECK_GENERATION.get() != generation) return;

                if (compareVersions(assetVersion(release), BuildConfig.VERSION_NAME) < 0) {
                    String message = "Update sources returned an older version. Check again when GitHub is refreshed.";
                    setState(app, new UpdateState(Phase.ERROR, message, 0L, 0L, 0L, "", "", "", "", "", 0L));
                    if (userInitiated) postToast(app, message);
                    return;
                }

                UpdateState previous = prior;
                if (!previous.expectedSha256.isEmpty()
                        && !previous.expectedSha256.equalsIgnoreCase(release.sha256)) {
                    clearDownloadedFiles(app);
                }

                // This is exactly how MarkVault decides whether its fixed latest-release asset is
                // already installed. It avoids relying on a moving tag or hand-parsed version text.
                String installedDigest = sha256Of(new File(app.getApplicationInfo().sourceDir));
                if (installedDigest.equalsIgnoreCase(release.sha256)) {
                    clearDownloadedFiles(app);
                    setState(app, new UpdateState(
                            Phase.UP_TO_DATE,
                            "Smart S Launcher " + BuildConfig.VERSION_NAME
                                    + " is already the latest successful release.",
                            release.size, release.size, 0L, release.updatedAt,
                            release.downloadUrl, release.sha256, release.name, "", 0L));
                    if (userInitiated) postToast(app,
                            "Smart S Launcher " + BuildConfig.VERSION_NAME + " is up to date");
                    return;
                }

                File downloaded = UpdateInstaller.finalApk(app);
                boolean downloadedMatches = downloaded.isFile()
                        && downloaded.length() == release.size
                        && sha256Of(downloaded).equalsIgnoreCase(release.sha256);
                if (downloadedMatches) {
                    UpdateInstaller.VerificationResult verification =
                            UpdateInstaller.verifyDownloadedApk(app, downloaded);
                    if (verification.valid) {
                        UpdateState ready = new UpdateState(
                                Phase.READY_TO_INSTALL,
                                "Smart S Launcher " + verification.versionName
                                        + " is already downloaded, verified, and ready to install.",
                                release.size, release.size, 0L, release.updatedAt,
                                release.downloadUrl, release.sha256, release.name,
                                verification.versionName, verification.versionCode);
                        setState(app, ready);
                        if (userInitiated) {
                            mainHandler().post(() -> installReadyUpdate(context));
                        }
                        return;
                    }
                    downloaded.delete();
                }

                UpdateState available = new UpdateState(
                        Phase.AVAILABLE,
                        "A newer successful Smart S Launcher release is available.",
                        0L, release.size, 0L, release.updatedAt, release.downloadUrl,
                        release.sha256, release.name, "", 0L);
                setState(app, available);

                if (userInitiated && activity != null) {
                    mainHandler().post(() -> showUpdateDialog(activity, available));
                } else if (!userInitiated) {
                    AutomaticUpdateScheduler.schedule(app, release);
                }
            } catch (Throwable t) {
                if (CHECK_GENERATION.get() != generation) return;
                String reason = safeMessage(t);
                setState(app, new UpdateState(
                        Phase.ERROR, "Update check failed: " + reason,
                        0L, 0L, 0L, "", "", "", "", "", 0L));
                if (userInitiated) postToast(app, "Update check failed: " + reason);
            } finally {
                ACTIVE_CHECK_GENERATION.compareAndSet(generation, 0L);
            }
        });
    }

    public static void startDownload(Context context) {
        Context app = context.getApplicationContext();
        UpdateState state = current(app);
        if (state.assetUrl.isEmpty() || state.expectedSha256.length() != 64
                || state.totalBytes <= 0L) {
            setState(app, state.withTransfer(
                    Phase.ERROR, "No verified release is selected. Check for updates again.", 0L, 0L));
            postToast(app, "Check for updates again before downloading");
            return;
        }

        if (!AutomaticUpdateScheduler.reserveManual(app)) {
            postToast(app, "Automatic download already in progress");
            return;
        }
        setState(app, state.withTransfer(
                Phase.DOWNLOADING, "Preparing Smart S Launcher update download…",
                Math.min(state.bytesDownloaded, state.totalBytes), 0L));
        Intent intent = new Intent(app, UpdateDownloadService.class)
                .setAction(UpdateDownloadService.ACTION_START_OR_RESUME);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(app, intent);
            } else {
                app.startService(intent);
            }
        } catch (RuntimeException e) {
            AutomaticUpdateScheduler.releaseManual();
            setState(app, state.withTransfer(
                    Phase.ERROR, "Unable to start update download: " + safeMessage(e), 0L, 0L));
            postToast(app, "Unable to start update download");
        }
    }

    public static void cancelDownload(Context context) {
        Context app = context.getApplicationContext();
        if (AutomaticUpdateScheduler.cancelByUser(app)) return;
        AutomaticUpdateScheduler.suppress(app, current(app).expectedSha256);
        Intent intent = new Intent(app, UpdateDownloadService.class)
                .setAction(UpdateDownloadService.ACTION_CANCEL);
        try {
            app.startService(intent);
        } catch (RuntimeException e) {
            clearDownloadedFiles(app);
            UpdateState state = current(app);
            setState(app, state.withTransfer(Phase.CANCELED, "Update download canceled.", 0L, 0L));
        }
    }

    public static void resumePendingDownload(Context context) {
        Context app = context.getApplicationContext();
        UpdateState state = current(app);
        if (!state.active() && state.phase != Phase.PAUSED_SYSTEM) return;
        if (AutomaticUpdateScheduler.pending(app)) return;
        if (AutomaticUpdateScheduler.automaticPartial(app, state.expectedSha256)) {
            if (AutomaticUpdateScheduler.allowed(app)) {
                AutomaticUpdateScheduler.schedule(app, new ReleaseAsset(state.assetName,
                        state.assetUrl, state.totalBytes, state.expectedSha256, state.releaseUpdatedAt));
            }
            return;
        }
        if (state.assetUrl.isEmpty() || state.expectedSha256.length() != 64) return;
        if (!AutomaticUpdateScheduler.reserveManual(app)) return;

        Intent intent = new Intent(app, UpdateDownloadService.class)
                .setAction(UpdateDownloadService.ACTION_START_OR_RESUME);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(app, intent);
            } else {
                app.startService(intent);
            }
        } catch (RuntimeException ignored) {
            AutomaticUpdateScheduler.releaseManual();
            // Persisted partial bytes remain resumable when the launcher next returns foreground.
        }
    }

    public static void installReadyUpdate(Context context) {
        Context app = context.getApplicationContext();
        File apk = UpdateInstaller.finalApk(app);
        UpdateState expected = current(app);
        try {
            if (expected.expectedSha256.length() != 64 || expected.totalBytes != apk.length()
                    || !expected.expectedSha256.equalsIgnoreCase(sha256Of(apk))) {
                postToast(app, "Downloaded update checksum could not be verified. Please download it again.");
                return;
            }
        } catch (IOException error) {
            postToast(app, "Downloaded update could not be read. Please download it again.");
            return;
        }
        UpdateInstaller.VerificationResult verification =
                UpdateInstaller.verifyDownloadedApk(app, apk);
        if (!verification.valid) {
            postToast(app, verification.message);
            return;
        }

        if (!UpdateInstaller.canRequestPackageInstalls(app)) {
            Intent settings = UpdateInstaller.unknownSourcesSettingsIntent(app);
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                app.startActivity(settings);
                postToast(app, "Allow Smart S Launcher to install updates, then tap Install again");
            } catch (RuntimeException e) {
                postToast(app, "Android could not open the install permission screen");
            }
            return;
        }

        try {
            app.startActivity(UpdateInstaller.installIntent(app));
        } catch (RuntimeException e) {
            postToast(app, "Unable to open Android package installer: " + safeMessage(e));
        }
    }

    public static String currentStatus(Context context) {
        UpdateState state = current(context.getApplicationContext());
        if (state.message.isEmpty()) return "No update check has run yet.";
        if (state.totalBytes > 0L && state.active()) {
            long percent = Math.min(100L, (state.bytesDownloaded * 100L) / state.totalBytes);
            return state.message + " " + percent + "%";
        }
        return state.message;
    }

    private static void showUpdateDialog(Activity activity, UpdateState state) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        new AlertDialog.Builder(activity)
                .setTitle("Smart S Launcher update")
                .setMessage("A verified newer Smart S Launcher release is available. Download it now?")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Download",
                        (dialog, which) -> startDownload(activity.getApplicationContext()))
                .show();
    }

    static UpdateState current(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Phase phase;
        try {
            phase = Phase.valueOf(prefs.getString(KEY_PHASE, Phase.IDLE.name()));
        } catch (RuntimeException e) {
            phase = Phase.IDLE;
        }
        return new UpdateState(
                phase,
                prefs.getString(KEY_MESSAGE, ""),
                prefs.getLong(KEY_BYTES, 0L),
                prefs.getLong(KEY_TOTAL, 0L),
                0L,
                prefs.getString(KEY_UPDATED, ""),
                prefs.getString(KEY_URL, ""),
                prefs.getString(KEY_SHA, ""),
                prefs.getString(KEY_ASSET, ""),
                prefs.getString(KEY_VERSION_NAME, ""),
                prefs.getLong(KEY_VERSION_CODE, 0L));
    }

    static void updateFromService(Context context, UpdateState state, boolean persist) {
        if (persist) setState(context.getApplicationContext(), state);
    }

    static File updateDirectory(Context context) {
        File dir = new File(context.getFilesDir(), "app_updates");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    static void clearDownloadedFiles(Context context) {
        File dir = updateDirectory(context);
        new File(dir, UpdateDownloadService.PART_FILE_NAME).delete();
        new File(dir, UpdateDownloadService.FINAL_FILE_NAME).delete();
    }

    private static void setState(Context context, UpdateState state) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_PHASE, state.phase.name())
                .putString(KEY_MESSAGE, state.message)
                .putLong(KEY_BYTES, state.bytesDownloaded)
                .putLong(KEY_TOTAL, state.totalBytes)
                .putLong(KEY_SPEED, 0L)
                .putString(KEY_UPDATED, state.releaseUpdatedAt)
                .putString(KEY_URL, state.assetUrl)
                .putString(KEY_SHA, state.expectedSha256)
                .putString(KEY_ASSET, state.assetName)
                .putString(KEY_VERSION_NAME, state.candidateVersionName)
                .putLong(KEY_VERSION_CODE, state.candidateVersionCode)
                .apply();
    }

    private static void reconcileInstalledUpdate(Context context) {
        UpdateState state = current(context);
        if (state.phase != Phase.READY_TO_INSTALL || state.candidateVersionCode <= 0L) return;
        if (installedVersionCode(context) < state.candidateVersionCode) return;

        clearDownloadedFiles(context);
        setState(context, new UpdateState(
                Phase.UP_TO_DATE,
                "Smart S Launcher " + BuildConfig.VERSION_NAME + " was updated successfully.",
                0L, 0L, 0L, state.releaseUpdatedAt, state.assetUrl,
                state.expectedSha256, state.assetName, "", 0L));
    }

    static long installedVersionCode(Context context) {
        try {
            android.content.pm.PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return info.getLongVersionCode();
            //noinspection deprecation
            return info.versionCode;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return 0L;
        }
    }

    static ReleaseAsset fetchLatestRelease() throws Exception {
        ReleaseAsset testAsset = AutomaticUpdateTransport.fixtureRelease();
        if (testAsset != null) return testAsset;
        Exception primaryFailure = null;
        ReleaseAsset primary = null;
        try {
            HttpURLConnection connection = openMetadataConnection(RELEASE_API);
            try {
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("GitHub release API returned HTTP " + code);
                }
                primary = parseGitHubLatestRelease(readAll(connection), BuildConfig.DEBUG);
                if (compareVersions(assetVersion(primary), BuildConfig.VERSION_NAME) > 0) return primary;
            } finally {
                connection.disconnect();
            }
        } catch (Exception error) {
            primaryFailure = error;
        }

        // Some carriers and DNS resolvers intermittently block api.github.com even
        // though the GitHub release CDN is reachable. The signed CI workflow updates
        // this manifest only after publishing BOTH app package/signing variants.
        try {
            HttpURLConnection connection = openMetadataConnection(CHANNEL_MANIFEST_URL, primary == null ? METADATA_CONNECT_TIMEOUT_MS : 5000);
            try {
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("Updater manifest returned HTTP " + code);
                }
                ReleaseAsset fallback = parseChannelManifest(readAll(connection), BuildConfig.DEBUG);
                return preferNewerAsset(primary, fallback);
            } finally {
                connection.disconnect();
            }
        } catch (Exception fallbackFailure) {
            if (primary != null) return primary;
            IOException failure = new IOException(
                    "Both update sources unavailable. GitHub: " + safeMessage(primaryFailure)
                            + "; updater channel: " + safeMessage(fallbackFailure));
            if (primaryFailure != null) failure.addSuppressed(primaryFailure);
            throw failure;
        }
    }

    static String assetVersion(ReleaseAsset asset) {
        String path = java.net.URI.create(asset.downloadUrl).getPath();
        String tag = path.substring(EXPECTED_DOWNLOAD_PATH_PREFIX.length(), path.lastIndexOf('/'));
        return tag.matches("v[0-9]+[.][0-9]+[.][0-9]+") ? normalizeVersion(tag) : "";
    }

    static ReleaseAsset preferNewerAsset(ReleaseAsset primary, ReleaseAsset fallback) {
        if (primary == null) return fallback;
        return compareVersions(assetVersion(fallback), assetVersion(primary)) > 0 ? fallback : primary;
    }

    private static HttpURLConnection openMetadataConnection(String url) throws IOException {
        return openMetadataConnection(url, METADATA_CONNECT_TIMEOUT_MS);
    }

    private static HttpURLConnection openMetadataConnection(String url, int timeout) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url + "?check=" + System.currentTimeMillis()).openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setUseCaches(false);
        connection.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0");
        connection.setRequestProperty("Pragma", "no-cache");
        connection.setConnectTimeout(timeout);
        connection.setReadTimeout(Math.min(timeout, METADATA_READ_TIMEOUT_MS));
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Accept", "application/vnd.github+json, application/json");
        connection.setRequestProperty("User-Agent",
                "Smart-S-Launcher-Android/" + BuildConfig.VERSION_NAME);
        connection.connect();
        return connection;
    }

    /** Parse a release without network access, so both signing channels can be tested. */
    static ReleaseAsset parseGitHubLatestRelease(String json, boolean debug) throws Exception {
        String expectedAssetName = expectedReleaseAssetName(debug);
        JSONObject root = new JSONObject(json);
        if (root.optBoolean("draft", false) || root.optBoolean("prerelease", false)) {
            throw new IOException("Latest release is not a published stable release");
        }
        JSONArray assets = root.optJSONArray("assets");
        if (assets == null) throw new IOException("Release has no APK assets");
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !expectedAssetName.equals(asset.optString("name"))
                    || !"uploaded".equals(asset.optString("state"))) continue;
            String digest = asset.optString("digest", "");
            if (!digest.toLowerCase(Locale.ROOT).startsWith("sha256:")) {
                throw new IOException("Release APK has no SHA-256 digest");
            }
            return verifiedReleaseAsset(expectedAssetName,
                    asset.optString("browser_download_url", ""),
                    asset.optLong("size", -1L),
                    digest.substring(digest.indexOf(':') + 1),
                    asset.optString("updated_at", ""));
        }
        throw new IOException("The latest release is missing the "
                + (debug ? "debug" : "production") + " APK (" + expectedAssetName + ")");
    }

    /** A separately published, digest-verified backup for GitHub API/DNS failures. */
    static ReleaseAsset parseChannelManifest(String json, boolean debug) throws Exception {
        JSONObject root = new JSONObject(json);
        String version = root.optString("version", "");
        if (!version.matches("[0-9]+[.][0-9]+[.][0-9]+")) {
            throw new IOException("Updater channel has an invalid release version");
        }
        JSONObject asset = root.optJSONObject(debug ? "debug" : "production");
        if (asset == null && !debug) asset = root; // Backward-compatible signed manifest
        if (asset == null) throw new IOException("Updater channel has no debug APK metadata");
        String expectedName = expectedReleaseAssetName(debug);
        if (!expectedName.equals(asset.optString("apkName", ""))) {
            throw new IOException("Updater channel has the wrong APK variant");
        }
        String url = asset.optString("apkUrl", "");
        String versionPath = "/download/v" + version + "/";
        if (!url.contains(versionPath)) {
            throw new IOException("Updater channel APK URL does not match release " + version);
        }
        return verifiedReleaseAsset(expectedName, url, asset.optLong("size", -1L),
                asset.optString("sha256", ""), root.optString("publishedAt", ""));
    }

    static ReleaseAsset verifiedReleaseAsset(String name, String url,
                                                     long size, String sha,
                                                     String updatedAt) throws IOException {
        if (size <= 0L) throw new IOException("Release APK has an invalid size");
        String normalizedSha = sha.toLowerCase(Locale.ROOT);
        if (!normalizedSha.matches("[0-9a-f]{64}")) {
            throw new IOException("Release APK has no valid SHA-256 digest");
        }
        validateDownloadUrl(url, name);
        return new ReleaseAsset(name, url, size, normalizedSha, updatedAt);
    }

    private static String readAll(HttpURLConnection connection) throws IOException {
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(connection.getInputStream(),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            StringBuilder result = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) result.append(line);
            return result.toString();
        }
    }

    private static void validateDownloadUrl(String raw, String assetName) throws IOException {
        final java.net.URI uri;
        try {
            uri = new java.net.URI(raw);
        } catch (java.net.URISyntaxException invalid) {
            throw new IOException("Malformed release URL", invalid);
        }
        boolean schemeOk = "https".equalsIgnoreCase(uri.getScheme());
        boolean hostOk = EXPECTED_DOWNLOAD_HOST.equalsIgnoreCase(uri.getHost());
        String path = uri.getPath() == null ? "" : uri.getPath();
        boolean pathOk = path.startsWith(EXPECTED_DOWNLOAD_PATH_PREFIX)
                && path.endsWith("/" + assetName);
        // No userinfo/ports/query/fragment: GitHub's release URL must be exact.
        if (!schemeOk || !hostOk || !pathOk || uri.getUserInfo() != null
                || uri.getPort() != -1 || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IOException("Release APK URL is not an approved Smart S Launcher GitHub release URL");
        }
    }

    static String sha256Of(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (FileInputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) > 0) digest.update(buffer, 0, read);
            }
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest.digest()) result.append(String.format(Locale.ROOT, "%02x", value));
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable", e);
        }
    }

    static String expectedReleaseAssetName(boolean debugBuild) {
        return debugBuild ? DEBUG_ASSET_NAME : RELEASE_ASSET_NAME;
    }

    // Retained as pure helpers for updater regression tests and future migration safety.
    static int compareVersions(String left, String right) {
        int[] a = numericVersion(left);
        int[] b = numericVersion(right);
        int length = Math.max(a.length, b.length);
        for (int i = 0; i < length; i++) {
            int av = i < a.length ? a[i] : 0;
            int bv = i < b.length ? b[i] : 0;
            if (av != bv) return Integer.compare(av, bv);
        }
        return 0;
    }

    private static int[] numericVersion(String version) {
        String normalized = normalizeVersion(version);
        String[] parts = normalized.split("\\.");
        int[] result = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String digits = parts[i].replaceFirst("[^0-9].*$", "");
            if (digits.isEmpty()) {
                result[i] = 0;
            } else {
                try {
                    result[i] = Integer.parseInt(digits);
                } catch (NumberFormatException ignored) {
                    result[i] = Integer.MAX_VALUE;
                }
            }
        }
        return result;
    }

    static String normalizeVersion(String version) {
        String value = version == null ? "" : version.trim();
        while (value.startsWith("v") || value.startsWith("V")) value = value.substring(1);
        return value;
    }

    private static Handler mainHandler() {
        return new Handler(Looper.getMainLooper());
    }

    private static void postToast(Context context, String message) {
        mainHandler().post(() -> Toast.makeText(
                context.getApplicationContext(), message, Toast.LENGTH_LONG).show());
    }

    private static String safeMessage(Throwable t) {
        String message = t == null ? null : t.getMessage();
        return message == null || message.trim().isEmpty()
                ? (t == null ? "Unknown error" : t.getClass().getSimpleName()) : message;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
