package fr.neamar.kiss;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.UserManager;
import android.text.TextUtils;
import android.util.Pair;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import fr.neamar.kiss.broadcast.ProfileChangedHandler;
import fr.neamar.kiss.dataprovider.AppProvider;
import fr.neamar.kiss.dataprovider.ContactsProvider;
import fr.neamar.kiss.dataprovider.IProvider;
import fr.neamar.kiss.dataprovider.Provider;
import fr.neamar.kiss.dataprovider.ShortcutsProvider;
import fr.neamar.kiss.dataprovider.simpleprovider.CalculatorProvider;
import fr.neamar.kiss.dataprovider.simpleprovider.PhoneProvider;
import fr.neamar.kiss.dataprovider.simpleprovider.SearchProvider;
import fr.neamar.kiss.dataprovider.simpleprovider.SettingsProvider;
import fr.neamar.kiss.dataprovider.simpleprovider.TagsProvider;
import fr.neamar.kiss.dataprovider.simpleprovider.TimerProvider;
import fr.neamar.kiss.db.AppCatalogRecord;
import fr.neamar.kiss.db.AppSourceMetadataRecord;
import fr.neamar.kiss.db.DBHelper;
import fr.neamar.kiss.db.HistoryMode;
import fr.neamar.kiss.db.ShortcutRecord;
import fr.neamar.kiss.db.SemanticActivityRecord;
import fr.neamar.kiss.db.SmartStateStore;
import fr.neamar.kiss.db.ValuedHistoryRecord;
import fr.neamar.kiss.pojo.AppPojo;
import fr.neamar.kiss.pojo.DisabledAppPojo;
import fr.neamar.kiss.pojo.NameComparator;
import fr.neamar.kiss.pojo.Pojo;
import fr.neamar.kiss.pojo.ShortcutPojo;
import fr.neamar.kiss.searcher.Searcher;
import fr.neamar.kiss.utils.AppIdentityResolver;
import fr.neamar.kiss.utils.AppLaunchUtils;
import fr.neamar.kiss.utils.FrozenAppPreferences;
import fr.neamar.kiss.utils.Log;
import fr.neamar.kiss.utils.PackageManagerUtils;
import fr.neamar.kiss.utils.RecentLaunchTracker;
import fr.neamar.kiss.utils.ShortcutUtil;
import fr.neamar.kiss.utils.UserHandle;

public class DataHandler implements SharedPreferences.OnSharedPreferenceChangeListener {
    protected static final String TAG = DataHandler.class.getSimpleName();

    /**
     * Package the providers reside in
     */
    private static final String PROVIDER_PREFIX = IProvider.class.getPackage().getName() + ".";
    /**
     * List all known providers
     */
    private static final List<String> PROVIDER_NAMES = Arrays.asList(
            "app", "contacts", "shortcuts"
    );

    /**
     * Key for a preference that holds a String set of apps which are excluded from showing shortcuts.
     * Each string in the set is the packageName of an app which may not show shortcuts.
     */
    public final static String PREF_KEY_EXCLUDED_SHORTCUT_APPS = "excluded-shortcut-apps";

    private TagsHandler tagsHandler;
    final private Context context;
    private String currentQuery;
    private final Map<String, ProviderEntry> providers = new HashMap<>();

    /**
     * Initialize all providers
     */
    public DataHandler(Context context) {
        // Make sure we are in the context of the main application
        // (otherwise we might receive an exception about broadcast listeners not being able
        //  to bind to services)
        this.context = context.getApplicationContext();

        Intent startLoad = MainActivity.internalBroadcast(this.context, MainActivity.START_LOAD);
        this.context.sendBroadcast(startLoad);

        // Monitor changes for profiles
        ProfileChangedHandler profileChangedHandler = new ProfileChangedHandler();
        profileChangedHandler.register(this.context.getApplicationContext());

        // Monitor changes for service preferences (to automatically start and stop services)
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        prefs.registerOnSharedPreferenceChangeListener(this);

        // Connect to initial providers
        // Those are the complex providers, that are defined as Android services
        // to survive even if the app's UI is killed
        // (this way, we don't need to reload the app list everytime for instance)
        for (String providerName : PROVIDER_NAMES) {
            if (prefs.getBoolean("enable-" + providerName, true)) {
                this.connectToProvider(providerName, 0);
            }
        }

        // Some basic providers are defined directly,
        // as we don't need the overhead of a service for them
        // Those providers don't expose a service connection,
        // and you can't bind / unbind to them dynamically.
        ProviderEntry calculatorEntry = new ProviderEntry();
        calculatorEntry.provider = new CalculatorProvider();
        this.providers.put("calculator", calculatorEntry);

        ProviderEntry timerEntry = new ProviderEntry();
        timerEntry.provider = new TimerProvider(context);
        this.providers.put("timer", timerEntry);

        ProviderEntry phoneEntry = new ProviderEntry();
        phoneEntry.provider = new PhoneProvider(context);
        this.providers.put("phone", phoneEntry);
        ProviderEntry searchEntry = new ProviderEntry();
        searchEntry.provider = new SearchProvider(context);
        this.providers.put("search", searchEntry);
        ProviderEntry settingsEntry = new ProviderEntry();
        settingsEntry.provider = new SettingsProvider(context);
        this.providers.put("settings", settingsEntry);
        ProviderEntry tagsEntry = new ProviderEntry();
        tagsEntry.provider = new TagsProvider();
        this.providers.put("tags", tagsEntry);

        // Some basic providers already loaded! We need to fire the LOAD_OVER event.
        Intent loadOver = MainActivity.internalBroadcast(this.context, MainActivity.LOAD_OVER);
        this.context.sendBroadcast(loadOver);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (key != null && key.startsWith("enable-")) {
            String providerName = key.substring(7);
            if (PROVIDER_NAMES.contains(providerName)) {
                if (sharedPreferences.getBoolean(key, true)) {
                    this.connectToProvider(providerName, 0);
                } else {
                    this.disconnectFromProvider(providerName);
                }
            }
        }
    }

    /**
     * Generate an intent that can be used to start or stop the given provider
     *
     * @param name The name of the provider
     * @return Android intent for this provider
     */
    private Intent providerName2Intent(String name) {
        // Build expected fully-qualified provider class name
        StringBuilder className = new StringBuilder(50);
        className.append(PROVIDER_PREFIX);
        className.append(Character.toUpperCase(name.charAt(0)));
        className.append(name.substring(1).toLowerCase(Locale.ROOT));
        className.append("Provider");

        // Try to create reflection class instance for class name
        try {
            return new Intent(this.context, Class.forName(className.toString()));
        } catch (ClassNotFoundException e) {
            Log.e(TAG, "Unable to get intent for provider name: " + name, e);
            return null;
        }
    }

    /**
     * Require the data handler to be connected to the data provider with the given name
     *
     * @param name Data provider name (i.e.: `ContactsProvider` → `"contacts"`)
     */
    protected void connectToProvider(final String name, final int counter) {
        // Do not continue if this provider has already been connected to
        if (this.providers.containsKey(name)) {
            return;
        }

        Log.v(TAG, "Connecting to " + name);

        // Find provider class for the given service name
        final Intent intent = this.providerName2Intent(name);
        if (intent == null) {
            return;
        }

        try {
            // Send "start service" command first so that the service can run independently
            // of the activity
            this.context.startService(intent);
        } catch (IllegalStateException e) {
            // When KISS is the default launcher,
            // the system will try to start KISS in the background after a reboot
            // however at this point we're not allowed to start services, and an IllegalStateException will be thrown
            // We'll then add a broadcast receiver for the next time the user turns his screen on
            // (or passes the lockscreen) to retry at this point
            // https://github.com/Neamar/KISS/issues/1130
            // https://github.com/Neamar/KISS/issues/1154
            Log.w(TAG, "Unable to start service for " + name + ". KISS is probably not in the foreground. Service will automatically be started when KISS gets to the foreground.");

            if (counter > 20) {
                Log.e(TAG, "Already tried and failed twenty times to start service. Giving up.");
                return;
            }

            // Add a receiver to get notified next time the screen is on
            // or next time the users successfully dismisses his lock screen
            IntentFilter intentFilter = new IntentFilter();
            intentFilter.addAction(Intent.ACTION_SCREEN_ON);
            intentFilter.addAction(Intent.ACTION_USER_PRESENT);
            context.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(final Context context, Intent intent) {
                    // Is there a lockscreen still visible to the user?
                    // If yes, we can't start background services yet, so we'll need to wait until we get ACTION_USER_PRESENT
                    KeyguardManager myKM = ContextCompat.getSystemService(context, KeyguardManager.class);
                    boolean isPhoneLocked = myKM.inKeyguardRestrictedInputMode();
                    if (!isPhoneLocked) {
                        context.unregisterReceiver(this);
                        final Handler handler = new Handler(Looper.getMainLooper());
                        // Even when all the stars are aligned,
                        // starting the service needs to be slightly delayed because the Intent is fired *before* the app is considered in the foreground.
                        // Each new release of Android manages to make the developer life harder.
                        // Can't wait for the next one.
                        handler.postDelayed(() -> {
                            Log.i(TAG, "Screen turned on or unlocked, retrying to start background services");
                            connectToProvider(name, counter + 1);
                        }, 10);
                    }
                }
            }, intentFilter);

            // Stop here for now, the Receiver will re-trigger the whole flow when services can be started.
            return;
        }

        // Add empty provider object to list of providers
        final ProviderEntry entry = new ProviderEntry();
        this.providers.put(name, entry);

        // Connect and bind to provider service
        this.context.bindService(intent, new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName className, IBinder service) {
                // We've bound to LocalService, cast the IBinder and get LocalService instance
                Provider<?>.LocalBinder binder = (Provider<?>.LocalBinder) service;

                // Update provider info so that it contains something useful
                entry.provider = binder.getService();
                entry.connection = this;
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        }, Context.BIND_AUTO_CREATE);
    }

    /**
     * Terminate any connection between the data handler and the data provider with the given name
     *
     * @param name Data provider name (i.e.: `AppProvider` → `"app"`)
     */
    private void disconnectFromProvider(String name) {
        // Remove provider from list
        ProviderEntry entry = this.providers.remove(name);

        // Skip already disconnected services
        if (entry == null) {
            return;
        }

        // Disconnect from provider service
        if (entry.connection != null) {
            this.context.unbindService(entry.connection);
        }

        // Stop provider service
        if (entry.provider != null) {
            this.context.stopService(new Intent(this.context, entry.provider.getClass()));
        }

        // Providers changed! We need to fire the LOAD_OVER event.
        Intent loadOver = MainActivity.internalBroadcast(this.context, MainActivity.LOAD_OVER);
        this.context.sendBroadcast(loadOver);
    }

    public boolean isAllProvidersLoaded() {
        for (ProviderEntry entry : this.providers.values()) {
            if (entry.provider == null || !entry.provider.isLoaded()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Get records for this query.
     *
     * @param query    query to run
     * @param searcher the searcher currently running
     */
    public void requestResults(String query, Searcher searcher) {
        currentQuery = query;
        for (ProviderEntry entry : this.providers.values()) {
            if (searcher.isCancelled())
                break;
            if (entry.provider == null)
                continue;
            // Retrieve results for query:
            entry.provider.requestResults(query, searcher);
            if (searcher instanceof fr.neamar.kiss.searcher.QuerySearcher
                    && !searcher.isCancelled()) {
                ((fr.neamar.kiss.searcher.QuerySearcher) searcher).publishProviderProgress();
            }
        }
    }

    /**
     * Get records for this query.
     *
     * @param searcher the searcher currently running
     */
    public void requestAllRecords(Searcher searcher) {
        for (ProviderEntry entry : this.providers.values()) {
            if (searcher.isCancelled())
                break;
            if (entry.provider == null)
                continue;

            List<? extends Pojo> pojos = entry.provider.getPojos();
            if (pojos != null) searcher.addResults(pojos);
            if (searcher.isCancelled()) return;
        }
    }

    /**
     * Stable provider snapshot for background semantic indexing.
     *
     * <p>Unlike requestAllRecords(), this does not route every record through the active query or
     * mutate relevance. The HNSW builder reads this copy on its own low-priority worker, so typing
     * never performs a whole-provider semantic scan.</p>
     */
    @NonNull
    public List<Pojo> getSemanticIndexSnapshot() {
        List<Pojo> snapshot = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (ProviderEntry entry : this.providers.values()) {
            if (entry.provider == null || !entry.provider.isLoaded()) continue;
            List<? extends Pojo> pojos = entry.provider.getPojos();
            if (pojos == null || pojos.isEmpty()) continue;

            for (Pojo pojo : pojos) {
                if (pojo == null || pojo.id == null || !seen.add(pojo.id)) continue;
                snapshot.add(pojo);
            }
        }

        // Frozen/disabled apps can disappear from LauncherApps while their package and remembered
        // launcher identity still exist. Add those remembered app identities to the background
        // semantic snapshot so cached descriptions can still produce HNSW app vectors. Interactive
        // search continues to apply the user's frozen-app visibility policy before showing results.
        UserManager userManager = ContextCompat.getSystemService(context, UserManager.class);
        if (userManager != null) {
            Set<String> excludedApps = getExcluded();
            Set<String> excludedHistory = getExcludedFromHistory();
            Set<String> excludedShortcuts = getExcludedShortcutApps();
            PackageManager packageManager = context.getPackageManager();

            for (android.os.UserHandle profile : userManager.getUserProfiles()) {
                long serial = userManager.getSerialNumberForUser(profile);
                if (serial < 0L) continue;
                UserHandle user = new UserHandle(context, profile);

                for (AppCatalogRecord record : SmartStateStore.getRememberedApps(context, serial)) {
                    if (record == null
                            || TextUtils.isEmpty(record.packageName)
                            || TextUtils.isEmpty(record.activityName)) continue;

                    String id = user.addUserSuffixToString(
                            "app://" + record.packageName + "/" + record.activityName, '/');
                    if (!seen.add(id)) continue;

                    boolean disabled = false;
                    if (profile.equals(android.os.Process.myUserHandle())) {
                        try {
                            ApplicationInfo info = packageManager.getApplicationInfo(
                                    record.packageName, PackageManager.MATCH_DISABLED_COMPONENTS);
                            int state = packageManager.getApplicationEnabledSetting(record.packageName);
                            disabled = !info.enabled
                                    || PackageManagerUtils.isAppSuspended(info)
                                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
                        } catch (PackageManager.NameNotFoundException | IllegalArgumentException e) {
                            // Keep the remembered identity in the semantic graph. IceBox and similar
                            // tools can temporarily hide the package from normal PackageManager APIs.
                            disabled = true;
                        }
                    }

                    boolean excluded = excludedApps.contains(
                            AppPojo.getComponentName(
                                    record.packageName, record.activityName, user));
                    AppPojo app = new AppPojo(
                            id,
                            record.packageName,
                            record.activityName,
                            user,
                            excluded,
                            excludedHistory.contains(id),
                            excludedShortcuts.contains(record.packageName),
                            disabled);
                    app.setName(TextUtils.isEmpty(record.label)
                            ? record.packageName : record.label);
                    app.setTags(getTagsHandler().getTags(id));
                    snapshot.add(app);
                }
            }
        }

        return snapshot;
    }

    @NonNull
    public Map<String, AppSourceMetadataRecord> getAppSourceMetadataRecords() {
        return DBHelper.getAppSourceMetadata(context);
    }

    public void logSemanticActivity(@NonNull SemanticActivityRecord record) {
        DBHelper.insertSemanticActivity(context, record);
    }

    public void logSemanticActivities(@NonNull List<SemanticActivityRecord> records) {
        DBHelper.insertSemanticActivities(context, records);
    }

    /**
     * Package-keyed source/catalog text loaded once per semantic index rebuild.
     * This keeps SQLite completely out of the interactive query path.
     */
    @NonNull
    public synchronized Map<String, String> getAppSourceSemanticTextByPackage() {
        if (cachedAppSourceSemanticText != null) return cachedAppSourceSemanticText;
        Map<String, AppSourceMetadataRecord> stored = DBHelper.getAppSourceMetadata(context);
        Map<String, String> semanticText = new HashMap<>(stored.size());
        for (Map.Entry<String, AppSourceMetadataRecord> entry : stored.entrySet()) {
            AppSourceMetadataRecord record = entry.getValue();
            if (record == null) continue;
            String text = record.semanticText();
            if (!TextUtils.isEmpty(text)) semanticText.put(entry.getKey(), text);
        }
        cachedAppSourceSemanticText = Collections.unmodifiableMap(semanticText);
        return cachedAppSourceSemanticText;
    }

    private Map<String, String> cachedAppSourceSemanticText;

    public synchronized void invalidateAppSourceSemanticText() {
        cachedAppSourceSemanticText = null;
    }

    /**
     * Return previously selected items.<br />
     * May return null if no items were ever selected (app first use)<br />
     * May return an empty set if the providers are not done building records,
     * in this case it is probably a good idea to call this function 500ms after
     *
     * @param context            android context
     * @param itemCount          max number of items to retrieve, total number may be less (search or calls are not returned for instance)
     * @param itemsToExcludeById Items to exclude from history by their id
     * @return pojos in recent history
     */
    public List<Pojo> getHistory(Context context, int itemCount, Set<String> itemsToExcludeById) {
        // Pre-allocate array slots that are likely to be used based on the current maximum item
        // count
        List<Pojo> history = new ArrayList<>(Math.min(itemCount, 256));

        // Max sure that we get enough items, regardless of how many may be excluded
        int extendedItemCount = itemCount + itemsToExcludeById.size();

        // Read history
        HistoryMode historyMode = getHistoryMode();
        List<ValuedHistoryRecord> ids = DBHelper.getHistory(context, extendedItemCount, historyMode);

        // Find associated items
        int size = ids.size();
        for (int i = 0; i < ids.size(); i++) {
            // Ask all providers if they know this id
            String historyId = ids.get(i).record;
            Pojo pojo = getPojo(historyId);
            if (pojo == null) pojo = RecentLaunchTracker.resolve(historyId);
            if (pojo == null) pojo = resolveRememberedAppHistory(historyId);

            if (pojo == null) {
                continue;
            }
            if (!FrozenAppPreferences.keepInHistoryAndFavorites(context, pojo)) {
                continue;
            }

            if (itemsToExcludeById.contains(pojo.id)) {
                continue;
            }

            if (historyMode == HistoryMode.ALPHABETICALLY) {
                pojo.relevance = 0;
            } else {
                pojo.relevance = size - i;
            }
            history.add(pojo);
        }

        if (historyMode == HistoryMode.ALPHABETICALLY) {
            Collections.sort(history, new NameComparator());
        }

        // return only needed items
        return history.subList(0, Math.min(itemCount, history.size()));
    }

    /**
     * Apply relevance from history to given pojos.
     *
     * @param pojos       which needs to have relevance set
     * @param historyMode
     */
    public void applyRelevanceFromHistory(List<? extends Pojo> pojos, HistoryMode historyMode) {
        if (HistoryMode.ALPHABETICALLY == historyMode) {
            // "alphabetically" is special case because relevance needs to be set for all pojos instead of these from history.
            // This is done by setting all relevance to zero which results in order by name from used comparator.
            for (Pojo pojo : pojos) {
                pojo.relevance = 0;
            }
        } else {
            // Get length of history, this is needed so there are no entries missed.
            // If only number of displayed elements is used, this will result in more entries to be sorted by name.
            int historyLength = getHistoryLength();

            Map<String, Integer> relevance = new HashMap<>();
            List<ValuedHistoryRecord> ids = DBHelper.getHistory(context, historyLength, historyMode);
            int size = ids.size();
            for (int i = 0; i < size; i++) {
                relevance.put(ids.get(i).record, size - i);
            }

            for (Pojo pojo : pojos) {
                Integer calculated = relevance.get(pojo.id);
                pojo.relevance = calculated != null ? calculated : 0;
            }
        }
    }

    /**
     * @return history mode from settings: Recency vs Frecency vs Frequency vs Adaptive vs Alphabetically
     */
    public HistoryMode getHistoryMode() {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        return HistoryMode.valueById(prefs.getString("history-mode", "recency"));
    }

    public int getHistoryLength() {
        return DBHelper.getHistoryLength(this.context);
    }

    @Nullable
    public Pojo getItemById(String id) {
        return getPojo(id);
    }

    public void clearHistory() {
        DBHelper.clearHistory(this.context);
    }

    /**
     * Remove shortcut for given {@link ShortcutPojo}
     * This is used for remove of shortcut from gui.
     *
     * @param shortcut shortcut to be removed
     */
    private void removeShortcut(ShortcutPojo shortcut) {
        boolean shortcutUpdated = removeShortcut(shortcut.id, shortcut.packageName, shortcut.intentUri);
        if (shortcutUpdated) {
            reloadShortcuts();
        }
    }

    /**
     * Pin shortcut for given {@link ShortcutPojo}
     * This is used for pinning dynamic shortcut.
     *
     * @param shortcut shortcut to be pinned
     * @return true, if shortcut was pinned
     */
    public boolean pinShortcut(ShortcutPojo shortcut) {
        synchronized (ShortcutUtil.class) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            LauncherApps launcherApps = ContextCompat.getSystemService(context, LauncherApps.class);
            if (shortcut.isOreoShortcut() &&
                    launcherApps.hasShortcutHostPermission() &&
                    !PackageManagerUtils.isPrivateProfile(launcherApps, shortcut.getUserHandle().getRealHandle())) {
                ShortcutInfo shortcutToPin = ShortcutUtil.getShortCut(context, shortcut.getUserHandle().getRealHandle(), shortcut.packageName, shortcut.getOreoId());
                if (shortcutToPin != null) {
                    List<ShortcutInfo> shortcutInfos = ShortcutUtil.getShortcuts(context, shortcut.packageName);
                    List<String> pinnedShortcutIds = shortcutInfos.stream()
                            .filter(ShortcutInfo::isPinned)
                            .filter(shortcutInfo -> shortcutInfo.getUserHandle().equals(shortcutToPin.getUserHandle()))
                            .map(ShortcutInfo::getId)
                            .collect(Collectors.toList());
                    pinnedShortcutIds.add(shortcutToPin.getId());

                    launcherApps.pinShortcuts(shortcut.packageName, pinnedShortcutIds, shortcutToPin.getUserHandle());
                    updateShortcut(shortcutToPin, false);
                    return true;
                }
            }
        }
        return false;
        }
    }

    /**
     * Unpin shortcut for given {@link ShortcutPojo}
     * This is used for unpinning shortcut.
     *
     * @param shortcut shortcut to be unpinned
     * @return true, if shortcut was unpinned
     */
    public boolean unpinShortcut(ShortcutPojo shortcut) {
        synchronized (ShortcutUtil.class) {
        if (!shortcut.isOreoShortcut()) {
            removeShortcut(shortcut);
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            LauncherApps launcherApps = ContextCompat.getSystemService(context, LauncherApps.class);
            if (shortcut.isOreoShortcut() &&
                    launcherApps.hasShortcutHostPermission() &&
                    !PackageManagerUtils.isPrivateProfile(launcherApps, shortcut.getUserHandle().getRealHandle())) {
                ShortcutInfo shortcutToUnpin = ShortcutUtil.getShortCut(context, shortcut.getUserHandle().getRealHandle(), shortcut.packageName, shortcut.getOreoId());
                if (shortcutToUnpin != null) {
                    List<ShortcutInfo> shortcutInfos = ShortcutUtil.getShortcuts(context, shortcut.packageName);
                    List<String> pinnedShortcutIds = shortcutInfos.stream()
                            .filter(ShortcutInfo::isPinned)
                            .filter(shortcutInfo -> shortcutInfo.getUserHandle().equals(shortcutToUnpin.getUserHandle()))
                            .map(ShortcutInfo::getId)
                            .collect(Collectors.toList());
                    pinnedShortcutIds.remove(shortcutToUnpin.getId());

                    launcherApps.pinShortcuts(shortcut.packageName, pinnedShortcutIds, shortcutToUnpin.getUserHandle());
                    removeShortcut(shortcut.id, shortcut.packageName, shortcut.intentUri);
                    return true;
                }
            }
        }
        return false;
        }
    }

    /**
     * Update DB with given {@link ShortcutRecord}.
     *
     * @param shortcutInfo       the shortcut to update.
     * @param includePackageName include package name in shortcut name
     * @return true if update was successful
     */
    public boolean updateShortcut(ShortcutInfo shortcutInfo, boolean includePackageName) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false;
        }

        // Create Pojo
        ShortcutRecord shortcutRecord = ShortcutUtil.createShortcutRecord(context, shortcutInfo, includePackageName);

        if (shortcutRecord == null) {
            return false;
        }

        if (shortcutInfo.isEnabled()) {
            Log.d(TAG, "Adding shortcut for " + shortcutRecord.packageName);
            return DBHelper.insertShortcut(this.context, shortcutRecord);
        } else {
            Log.d(TAG, "Removing shortcut for " + shortcutRecord.packageName);
            String id = ShortcutUtil.generateShortcutId(new UserHandle(context, shortcutInfo.getUserHandle()), shortcutRecord);
            return removeShortcut(id, shortcutRecord.packageName, shortcutRecord.intentUri);
        }
    }

    /**
     * Remove given shortcut from favorites and from DB
     *
     * @param id          KISS shortcut id, same as {@link ShortcutPojo#id}
     * @param packageName package name, same as {@link ShortcutPojo#packageName}
     * @param intentUri   intent to be called, same as {@link ShortcutPojo#intentUri}
     * @return true, if shortcut was removed
     */
    private boolean removeShortcut(String id, String packageName, String intentUri) {
        Log.d(TAG, "Removing shortcut for " + packageName);
        // Also remove shortcut from favorites
        removeFromFavorites(id);
        return DBHelper.removeShortcut(this.context, packageName, intentUri);
    }

    /**
     * Removes all stored shortcuts for given packageName.
     *
     * @param packageName
     */
    public void removeShortcuts(String packageName) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }

        // Remove all shortcuts from favorites for given package name
        List<ShortcutRecord> shortcutsList = DBHelper.getShortcuts(context, packageName);
        for (ShortcutRecord shortcutRecord : shortcutsList) {
            UserManager manager = ContextCompat.getSystemService(context, UserManager.class);
            for (android.os.UserHandle user : manager.getUserProfiles()) {
                String id = ShortcutUtil.generateShortcutId(new UserHandle(context, user), shortcutRecord);
                removeFromFavorites(id);
            }
            String id = ShortcutUtil.generateShortcutId(null, shortcutRecord);
            removeFromFavorites(id);
        }

        DBHelper.removeShortcuts(this.context, packageName);

        reloadShortcuts();
    }

    @NonNull
    public Set<String> getExcludedFromHistory() {
        Set<String> excluded = PreferenceManager.getDefaultSharedPreferences(context).getStringSet("excluded-apps-from-history", null);
        if (excluded != null) {
            return new HashSet<>(excluded);
        } else {
            Set<String> defaultExcluded = new HashSet<>(1);
            defaultExcluded.add("app://" + AppPojo.getComponentName(context.getPackageName(), MainActivity.class.getName(), UserHandle.OWNER));
            return defaultExcluded;
        }
    }

    @NonNull
    public Set<String> getExcluded() {
        Set<String> excluded = PreferenceManager.getDefaultSharedPreferences(context).getStringSet("excluded-apps", null);
        if (excluded != null) {
            return new HashSet<>(excluded);
        } else {
            Set<String> defaultExcluded = new HashSet<>(1);
            defaultExcluded.add(AppPojo.getComponentName(context.getPackageName(), MainActivity.class.getName(), UserHandle.OWNER));
            return defaultExcluded;
        }
    }

    /**
     * Get ids of favorites that should be excluded from apps/shortcuts
     *
     * @return set of favorite ids
     */
    @NonNull
    public Set<String> getExcludedFavorites() {
        Set<String> excludedFavorites = new HashSet<>();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        if (prefs.getBoolean("exclude-favorites-apps", false)) {
            excludedFavorites.addAll(getFavoriteIds());
        }
        return excludedFavorites;
    }

    @NonNull
    public Set<String> getExcludedShortcutApps() {
        Set<String> excluded = PreferenceManager.getDefaultSharedPreferences(context).getStringSet(PREF_KEY_EXCLUDED_SHORTCUT_APPS, null);
        if (excluded != null) {
            return new HashSet<>(excluded);
        } else {
            return new HashSet<>();
        }
    }

    public void addToExcludedFromHistory(AppPojo app) {
        Set<String> excluded = getExcludedFromHistory();
        excluded.add(app.id);
        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet("excluded-apps-from-history", excluded).apply();
        app.setExcludedFromHistory(true);
        // Exclusion is immediate: remove already-persisted rows as well as blocking future writes.
        DBHelper.removeFromHistory(context, app.id);
    }

    public void removeFromExcludedFromHistory(AppPojo app) {
        Set<String> excluded = getExcludedFromHistory();
        excluded.remove(app.id);
        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet("excluded-apps-from-history", excluded).apply();
        app.setExcludedFromHistory(false);
    }

    public void addToExcluded(AppPojo app) {
        Set<String> excluded = getExcluded();
        excluded.add(app.getComponentName());
        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet("excluded-apps", excluded).apply();
        app.setExcluded(true);

        // Ensure it's removed from favorites too
        removeFromFavorites(app.id);

        // Exclude shortcuts for this app
        removeShortcuts(app.packageName);
    }

    /**
     * Add app as an app which is not allowed to show shortcuts
     */
    public void addToExcludedShortcutApps(AppPojo app) {
        Set<String> excluded = getExcludedShortcutApps();
        excluded.add(app.packageName);
        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet(PREF_KEY_EXCLUDED_SHORTCUT_APPS, excluded).apply();
        app.setExcludedShortcuts(true);
        reloadShortcuts();
    }

    public void removeFromExcluded(AppPojo app) {
        Set<String> excluded = getExcluded();
        excluded.remove(app.getComponentName());
        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet("excluded-apps", excluded).apply();
        app.setExcluded(false);

        // Add shortcuts for this app
        reloadShortcuts();
    }

    public void removeFromExcluded(String packageName) {
        Set<String> excluded = getExcluded();
        Set<String> newExcluded = new HashSet<>(excluded.size());
        for (String excludedItem : excluded) {
            if (!excludedItem.contains(packageName + "/")) {
                newExcluded.add(excludedItem);
            }
        }

        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet("excluded-apps", newExcluded).apply();
    }

    public void removeFromExcluded(UserHandle user) {
        // This is only intended for apps from foreign-profiles
        if (user.isCurrentUser()) {
            return;
        }

        Set<String> excluded = getExcluded();
        Set<String> newExcluded = new HashSet<>(excluded.size());
        for (String excludedItem : excluded) {
            if (!user.hasStringUserSuffix(excludedItem, '#')) {
                newExcluded.add(excludedItem);
            }
        }

        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet("excluded-apps", newExcluded).apply();
    }

    /**
     * Remove app from the apps which are not allowed to show shortcuts -
     * that is to say, this app may show shortcuts
     */
    public void removeFromExcludedShortcutApps(AppPojo app) {
        Set<String> excluded = getExcludedShortcutApps();
        excluded.remove(app.packageName);
        PreferenceManager.getDefaultSharedPreferences(context).edit().putStringSet(PREF_KEY_EXCLUDED_SHORTCUT_APPS, excluded).apply();
        app.setExcludedShortcuts(false);
        reloadShortcuts();
    }

    /**
     * Return all applications (including excluded)
     *
     * @return pojos for all applications
     */
    @Nullable
    public List<AppPojo> getApplications() {
        AppProvider appProvider = getAppProvider();
        return appProvider != null ? appProvider.getAllApps() : null;
    }

    /**
     * Return all applications
     *
     * @return pojos for all applications
     */
    @Nullable
    public List<AppPojo> getApplicationsWithoutExcluded() {
        AppProvider appProvider = getAppProvider();
        return appProvider != null ? appProvider.getAllAppsWithoutExcluded() : null;
    }

    /** Read-only provider snapshot; sidebar recovery runs on its existing worker. */
    public List<AppPojo> getSidebarApplications() {
        AppProvider provider=getAppProvider();
        return fr.neamar.kiss.loader.LoadAppPojos.sidebarSnapshot(context,
                provider==null?null:provider.snapshotForSidebar());
    }

    /**
     * Return all pinned shortcuts
     *
     * @return pojos for all pinned shortcuts
     */
    @Nullable
    public List<ShortcutPojo> getPinnedShortcuts() {
        ShortcutsProvider shortcutsProvider = getShortcutsProvider();
        return shortcutsProvider != null ? shortcutsProvider.getPinnedShortcuts() : null;
    }


    @Nullable
    public ContactsProvider getContactsProvider() {
        ProviderEntry entry = this.providers.get("contacts");
        return (entry != null) ? ((ContactsProvider) entry.provider) : null;
    }

    public void reloadContactsProvider() {
        ContactsProvider contactsProvider = getContactsProvider();
        if (contactsProvider != null) {
            contactsProvider.reload();
        }
    }

    @Nullable
    public ShortcutsProvider getShortcutsProvider() {
        ProviderEntry entry = this.providers.get("shortcuts");
        return (entry != null) ? ((ShortcutsProvider) entry.provider) : null;
    }

    public void reloadShortcuts() {
        ShortcutsProvider shortcutsProvider = getShortcutsProvider();
        if (shortcutsProvider != null) {
            shortcutsProvider.reload();
        }
    }

    @Nullable
    public AppProvider getAppProvider() {
        ProviderEntry entry = this.providers.get("app");
        return (entry != null) ? ((AppProvider) entry.provider) : null;
    }

    public void reloadApps() {
        AppProvider appProvider = getAppProvider();
        if (appProvider != null) {
            appProvider.reload();
        }
    }

    @Nullable
    public SearchProvider getSearchProvider() {
        ProviderEntry entry = this.providers.get("search");
        return (entry != null) ? ((SearchProvider) entry.provider) : null;
    }

    public void reloadSearchProvider() {
        SearchProvider searchProvider = getSearchProvider();
        if (searchProvider != null) {
            searchProvider.reload();
        }
    }

    /**
     * @return list with favorite ids
     */
    private List<String> getFavoriteIds() {
        String favoriteIds = PreferenceManager.getDefaultSharedPreferences(this.context).
                getString("favorite-apps-list", "");
        return new ArrayList<>(Arrays.asList(favoriteIds.split(";")));
    }

    /**
     * This method is used to set favorite ids
     */
    private void setFavoriteIds(List<String> favoriteIds) {
        String favoriteIdsString = TextUtils.join(";", favoriteIds);
        PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putString("favorite-apps-list", favoriteIdsString + ";").apply();

        boolean excludedApps = PreferenceManager.getDefaultSharedPreferences(context).
                getBoolean("exclude-favorites-apps", false);
        if (excludedApps) {
            reloadApps();
        }
        refreshFavorites();
    }

    /**
     * Return most used items.<br />
     * May return null if no items were ever selected (app first use)
     *
     * @return favorites' pojo
     */
    public List<Pojo> getFavorites() {
        List<String> favoriteIds = getFavoriteIds();
        List<Pojo> favorites = new ArrayList<>(favoriteIds.size());
        // Find associated items. Provider reloads must not make a configured frozen favorite
        // disappear: recover the exact remembered app identity while the provider is rebuilding.
        for (int i = 0; i < favoriteIds.size(); i++) {
            String id = favoriteIds.get(i);
            Pojo pojo = getPojo(id);
            if (pojo == null) pojo = RecentLaunchTracker.resolve(id);
            if (pojo == null) pojo = resolveRememberedAppHistory(id);
            if (pojo != null
                    && FrozenAppPreferences.keepInHistoryAndFavorites(context, pojo)) {
                favorites.add(pojo);
            }
        }

        return favorites;
    }

    /**
     * Pixel mode must retain a pinned app when that app is frozen. Standard mode deliberately keeps
     * using getFavorites() unchanged; this method is only the Pixel-mode source.
     */
    public List<Pojo> getFavoritesIncludingDisabled() {
        List<String> favoriteIds = getFavoriteIds();
        List<Pojo> favorites = new ArrayList<>(favoriteIds.size());
        for (String id : favoriteIds) {
            Pojo pojo = getPojo(id);
            if (pojo == null) pojo = RecentLaunchTracker.resolve(id);
            if (pojo == null) pojo = resolveRememberedAppHistory(id);
            if (pojo != null) favorites.add(pojo);
        }
        return favorites;
    }

    /**
     * This method is used to set the specific position of an app in the fav array.
     *
     * @param positions the new positions for favorites
     */
    public void setFavoritePositions(List<Pair<String, Integer>> positions) {
        List<String> favoriteIds = getFavoriteIds();

        positions.stream()
                .sorted(Comparator.comparingInt(tuple -> tuple.second))
                .forEach(tuple -> {
                    String id = tuple.first;
                    int position = tuple.second;

                    int currentPos = favoriteIds.indexOf(id);
                    if (currentPos >= 0) {
                        favoriteIds.remove(currentPos);
                    }
                    // Clamp the position so we don't just extend past the end of the array.
                    position = Math.min(position, favoriteIds.size());
                    favoriteIds.add(position, id);
                });

        setFavoriteIds(favoriteIds);
    }

    public void addToFavorites(String id) {
        List<String> favoriteIds = getFavoriteIds();

        // Check if we are already a fav icon
        if (TextUtils.isEmpty(id) || favoriteIds.contains(id)) {
            return;
        }

        favoriteIds.add(id);
        setFavoriteIds(favoriteIds);
    }

    public void removeFromFavorites(String id) {
        List<String> favoriteIds = getFavoriteIds();

        // Check if we are not already a fav icon
        if (!favoriteIds.contains(id)) {
            return;
        }

        favoriteIds.remove(id);
        setFavoriteIds(favoriteIds);
    }

    public void removeFromFavorites(UserHandle user) {
        // This is only intended for apps from foreign-profiles
        if (user.isCurrentUser()) {
            return;
        }

        List<String> favoriteIds = getFavoriteIds();
        List<String> newFavoriteIds = new ArrayList<>();
        for (String favoriteId : favoriteIds) {
            if (!favoriteId.startsWith("app://") || !user.hasStringUserSuffix(favoriteId, '/')) {
                newFavoriteIds.add(favoriteId);
            }
        }

        setFavoriteIds(newFavoriteIds);
    }

    public void resetFavorites() {
        setFavoriteIds(Collections.emptyList());
    }

    /**
     * Insert launching activity of package into history
     *
     * @param context     context
     * @param userHandle  user
     * @param packageName packageName
     */
    public void addPackageToHistory(Context context, UserHandle userHandle, String packageName) {
        ComponentName componentName = PackageManagerUtils.getLaunchingComponent(context, packageName, userHandle);
        if (componentName != null) {
            // add new package to history
            String pojoID = userHandle.addUserSuffixToString("app://" + componentName.getPackageName() + "/" + componentName.getClassName(), '/');
            addToHistory(pojoID);
        }
    }

    /**
     * Insert specified ID (probably a pojo.id) into history
     *
     * @param id pojo.id of item to record
     */
    public void addToHistory(String id) {
        if (TextUtils.isEmpty(id)) {
            return;
        }

        boolean frozen = PreferenceManager.getDefaultSharedPreferences(context).
                getBoolean("freeze-history", false);
        if (frozen) return;

        Set<String> excludedFromHistory = getExcludedFromHistory();
        if (excludedFromHistory.contains(id)) return;

        // A wrapper shortcut such as "Ice Box: Facebook" is a launch route to Facebook, not a
        // second application. Record the canonical app:// identity when it can be resolved so all
        // future recency/frequency/launch counts naturally accumulate under one app.
        Pojo launchedPojo = getPojo(id);
        if (launchedPojo == null) launchedPojo = RecentLaunchTracker.resolve(id);
        String canonicalId = AppIdentityResolver.canonicalHistoryId(
                this.context, this, launchedPojo);
        if (TextUtils.isEmpty(canonicalId)) canonicalId = id;

        // Persist enough app identity to reconstruct the row even when LauncherApps/provider state
        // changes immediately after launch (for example IceBox freeze/unfreeze or package reload).
        // This does not add a background worker; it piggy-backs on the same explicit launch event
        // that already writes the history row.
        rememberLaunchedAppIdentity(launchedPojo);

        // If an IceBox/wrapper shortcut is being recorded under the real app:// identity, also keep
        // that canonical AppPojo warm and persist its app catalog entry. Previously only the wrapper
        // shortcut itself was remembered. As soon as IceBox froze the target package, the provider
        // could stop resolving the canonical app id and the authoritative refresh could drop it.
        if (!TextUtils.equals(canonicalId, id)) {
            Pojo canonicalPojo = getPojo(canonicalId);
            if (canonicalPojo == null) canonicalPojo = RecentLaunchTracker.resolve(canonicalId);
            if (canonicalPojo == null && canonicalId.startsWith("app://")) {
                canonicalPojo = resolveRememberedAppHistory(canonicalId);
            }
            if (canonicalPojo != null) {
                RecentLaunchTracker.remember(canonicalPojo);
                rememberLaunchedAppIdentity(canonicalPojo);
            }
        }

        // Respect exclusions on either representation. Canonicalization must never bypass a user's
        // explicit history privacy choice.
        if (excludedFromHistory.contains(canonicalId)) return;

        // Write only the canonical identity for this launch. Legacy wrapper rows are merged
        // read-only by LaunchStatsProvider, avoiding any extra database rewrite on the launch path.
        DBHelper.insertHistory(this.context, currentQuery, canonicalId);
    }

    /** Notification receipts are events, not app launches; respect the same privacy controls. */
    public boolean canAddNotificationToHistory(String id, long postTime) {
        return !TextUtils.isEmpty(id) && postTime > 0L
                && PreferenceManager.getDefaultSharedPreferences(context)
                        .getBoolean("enable-notification-history", false)
                && !PreferenceManager.getDefaultSharedPreferences(context)
                        .getBoolean("freeze-history", false)
                && !getExcludedFromHistory().contains(id)
                && !fr.neamar.kiss.notification.NotificationTimelineState.isHiddenOrEarlierFromHistory(
                        context, id, postTime);
    }

    public boolean addNotificationToHistory(String id, long postTime) {
        if (!canAddNotificationToHistory(id, postTime)) return false;
        return DBHelper.insertNotificationHistory(context, id, postTime);
    }

    private void rememberLaunchedAppIdentity(@Nullable Pojo pojo) {
        UserManager userManager = ContextCompat.getSystemService(context, UserManager.class);
        if (userManager == null || pojo == null) return;

        if (pojo instanceof AppPojo) {
            AppPojo app = (AppPojo) pojo;
            long serial = userManager.getSerialNumberForUser(app.userHandle.getRealHandle());
            if (serial >= 0L) {
                SmartStateStore.rememberApp(context, app.packageName, app.activityName,
                        TextUtils.isEmpty(app.getName()) ? app.packageName : app.getName(), serial);
            }
            return;
        }

        if (pojo instanceof DisabledAppPojo) {
            DisabledAppPojo app = (DisabledAppPojo) pojo;
            long serial = userManager.getSerialNumberForUser(UserHandle.OWNER.getRealHandle());
            if (serial >= 0L) {
                SmartStateStore.rememberApp(context, app.targetPackage, app.activityName,
                        TextUtils.isEmpty(app.getName()) ? app.targetPackage : app.getName(), serial);
            }
        }
    }

    /**
     * Resolve an app:// history identity from the persistent app catalog when the live app provider
     * temporarily cannot see it. This keeps a successfully launched app on History across provider
     * reloads, freezes and disabled-package transitions.
     */
    @Nullable
    public AppPojo resolveRememberedAppHistory(@Nullable String requestedId) {
        if (TextUtils.isEmpty(requestedId) || !requestedId.startsWith("app://")) return null;

        UserManager userManager = ContextCompat.getSystemService(context, UserManager.class);
        if (userManager == null) return null;

        // First prefer the persistent catalog because it preserves the exact launcher label/activity
        // even when Android temporarily hides the disabled package.
        for (android.os.UserHandle profile : userManager.getUserProfiles()) {
            long serial = userManager.getSerialNumberForUser(profile);
            if (serial < 0L) continue;
            UserHandle user = new UserHandle(context, profile);
            for (AppCatalogRecord record : SmartStateStore.getRememberedApps(context, serial)) {
                if (record == null || TextUtils.isEmpty(record.packageName)
                        || TextUtils.isEmpty(record.activityName)) continue;
                String historyId = user.addUserSuffixToString(
                        "app://" + record.packageName + "/" + record.activityName, '/');
                if (!requestedId.equals(historyId)) continue;
                return buildRecoveredApp(requestedId, user, record.packageName,
                        record.activityName, record.label);
            }
        }

        // The history id itself contains package/activity identity. Do not make History depend on a
        // second cache entry surviving a freezer/package callback. This fallback is what guarantees
        // a frozen installed app can still render (grey when configured) instead of disappearing.
        for (android.os.UserHandle profile : userManager.getUserProfiles()) {
            long serial = userManager.getSerialNumberForUser(profile);
            if (serial < 0L) continue;
            UserHandle user = new UserHandle(context, profile);
            String base = requestedId;
            if (!user.isCurrentUser()) {
                String suffix = "/" + serial;
                if (!base.endsWith(suffix)) continue;
                base = base.substring(0, base.length() - suffix.length());
            }
            if (!base.startsWith("app://")) continue;
            String body = base.substring("app://".length());
            int slash = body.indexOf('/');
            if (slash <= 0 || slash >= body.length() - 1) continue;
            String packageName = body.substring(0, slash);
            String activityName = body.substring(slash + 1);

            try {
                PackageManager pm = context.getPackageManager();
                ApplicationInfo info = pm.getApplicationInfo(
                        packageName, PackageManager.MATCH_DISABLED_COMPONENTS);
                CharSequence label = pm.getApplicationLabel(info);
                return buildRecoveredApp(requestedId, user, packageName, activityName,
                        label == null ? packageName : label.toString());
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                // A genuinely uninstalled package is not reconstructed.
            }
        }
        return null;
    }

    @Nullable
    private AppPojo buildRecoveredApp(@NonNull String requestedId,
                                      @NonNull UserHandle user,
                                      @NonNull String packageName,
                                      @NonNull String activityName,
                                      @Nullable String label) {
        boolean disabled = user.isCurrentUser()
                && !AppLaunchUtils.isPackageEnabled(context, packageName);
        if (disabled && !FrozenAppPreferences.detect(context)) return null;

        boolean excludedFromHistory = getExcludedFromHistory().contains(requestedId);
        AppPojo app = new AppPojo(requestedId, packageName, activityName, user,
                false, excludedFromHistory, false, disabled);
        app.setName(TextUtils.isEmpty(label) ? packageName : label);
        app.setTags(getTagsHandler().getTags(app.id));
        RecentLaunchTracker.remember(app);
        return app;
    }

    public Pojo getPojo(String id) {
        // Ask all providers if they know this id
        for (ProviderEntry entry : this.providers.values()) {
            if (entry.provider != null && entry.provider.mayFindById(id)) {
                return entry.provider.findById(id);
            }
        }

        return null;
    }

    public TagsHandler getTagsHandler() {
        if (tagsHandler == null) {
            tagsHandler = new TagsHandler(context);
        }
        return tagsHandler;
    }

    @Nullable
    private TagsProvider getTagsProvider() {
        ProviderEntry entry = this.providers.get("tags");
        return (entry != null) ? ((TagsProvider) entry.provider) : null;
    }

    public void reloadTags() {
        TagsProvider tagsProvider = getTagsProvider();
        if (tagsProvider != null) {
            tagsProvider.reload();
        }
    }

    public void refreshFavorites() {
        Intent startLoad = MainActivity.internalBroadcast(this.context, MainActivity.REFRESH_FAVORITES);
        context.sendBroadcast(startLoad);
    }

    public void resetTagsHandler() {
        tagsHandler = new TagsHandler(this.context);
    }

    public void renameApp(String componentName, String newName) {
        DBHelper.addCustomAppName(context, componentName, newName);
    }

    public void removeRenameApp(String componentName) {
        DBHelper.removeCustomAppName(context, componentName);
    }

    @Deprecated
    public long removeCustomAppIcon(String componentName) {
        return DBHelper.removeCustomAppIcon(context, componentName);
    }

    static final class ProviderEntry {
        public IProvider<?> provider = null;
        ServiceConnection connection = null;
    }
}
