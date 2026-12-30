package fr.neamar.kiss;

import android.app.role.RoleManager;
import android.app.AlarmManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.DialogFragment;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceGroup;
import androidx.preference.PreferenceManager;
import androidx.preference.PreferenceScreen;
import androidx.preference.SeekBarPreference;
import androidx.preference.SwitchPreference;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import fr.neamar.kiss.broadcast.IncomingCallHandler;
import fr.neamar.kiss.power.AutoDataController;
import fr.neamar.kiss.dataprovider.simpleprovider.SearchProvider;
import fr.neamar.kiss.dataprovider.simpleprovider.TagsProvider;
import fr.neamar.kiss.forwarder.InterfaceTweaks;
import fr.neamar.kiss.pojo.Pojo;
import fr.neamar.kiss.pojo.TagDummyPojo;
import fr.neamar.kiss.preference.AddSearchProviderPreference;
import fr.neamar.kiss.preference.AddSearchProviderPreferenceDialogFragment;
import fr.neamar.kiss.preference.ColorPreference;
import fr.neamar.kiss.preference.ColorPreferenceDialogFragment;
import fr.neamar.kiss.preference.DefaultLauncherPreference;
import fr.neamar.kiss.preference.DefaultSearchProviderSelectPreference;
import fr.neamar.kiss.preference.DialogShowingPreference;
import fr.neamar.kiss.preference.DialogShowingPreferenceDialogFragment;
import fr.neamar.kiss.preference.BackupRestorePickerFragment;
import fr.neamar.kiss.preference.ExportSettingsPreference;
import fr.neamar.kiss.preference.ImportSettingsPreference;
import fr.neamar.kiss.preference.LaunchPojoSelectPreference;
import fr.neamar.kiss.preference.SelectCustomSearchProvidersPreference;
import fr.neamar.kiss.searcher.AppSourceMetadataUpdater;
import fr.neamar.kiss.searcher.QuerySearcher;
import fr.neamar.kiss.searcher.SemanticEmbeddingScorer;
import fr.neamar.kiss.searcher.SemanticHnswIndex;
import fr.neamar.kiss.ui.BuiltInKeyboardSizing;
import fr.neamar.kiss.ui.SearchEditText;
import fr.neamar.kiss.update.AppUpdater;
import fr.neamar.kiss.update.PeriodicUpdateCheck;
import fr.neamar.kiss.utils.DrawableUtils;
import fr.neamar.kiss.utils.Log;
import fr.neamar.kiss.utils.LauncherCrashJournal;
import fr.neamar.kiss.utils.Permission;
import fr.neamar.kiss.utils.ShortcutUtil;

public class SettingsFragment extends PreferenceFragmentCompat implements SharedPreferences.OnSharedPreferenceChangeListener, PreferenceFragmentCompat.OnPreferenceDisplayDialogCallback {
    private static final String TAG = SettingsFragment.class.getSimpleName();
    static final String ARG_APP_UPDATES_ONLY = "app_updates_only";
    private static final int REQUEST_CALL_SCREENING_APP = 1;
    private static final String DIALOG_FRAGMENT_TAG = "androidx.preference.PreferenceFragment.DIALOG";
    private static final String PREF_CHOOSE_SYSTEM_KEYBOARD = "choose-system-keyboard";

    private static final List<String> PREF_LISTS_WITH_DEPENDENCY = Arrays.asList(
            "gesture-up", "gesture-down",
            "gesture-left", "gesture-right",
            "gesture-long-press"
    );

    private SharedPreferences prefs;

    private Permission permissionManager;

    public SettingsFragment() {
        super();
    }

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        prefs = PreferenceManager.getDefaultSharedPreferences(requireContext());
        if (getArguments() != null && getArguments().getBoolean(ARG_APP_UPDATES_ONLY, false)) {
            // This is the same updater preference group, rendered as a focused notification
            // destination rather than making the user scroll through unrelated Advanced settings.
            PreferenceScreen page = getPreferenceManager().createPreferenceScreen(requireContext());
            page.setTitle("App updates");
            page.setKey("smart-app-update-panel");
            setPreferenceScreen(page);
            addAppUpdatePreferences("advanced");
            Preference check = findPreference("smart-check-for-update");
            String found = PeriodicUpdateCheck.lastNotifiedNewerVersion(requireContext());
            if (check != null && !found.isEmpty()) {
                check.setSummary("Version " + found + " was detected. Tap to check and download the latest verified release.");
            }
            permissionManager = new Permission(getActivity());
            return;
        }

        setPreferencesFromResource(R.xml.preferences, rootKey);
        bindMoreApps(rootKey);
        configureFloatingHoldTimes();
        Preference sidebarGroup=findPreference("smart-floating-sidebar-settings");
        if(sidebarGroup!=null)sidebarGroup.setVisible(Build.VERSION.SDK_INT>=35);
        Preference overlayAccess=findPreference("smart-sidebar-overlay-access");
        if(overlayAccess!=null)overlayAccess.setOnPreferenceClickListener(pref->{
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:"+requireContext().getPackageName())));
            return true;
        });
        Preference clearPins = findPreference("smart-launch-clear-all-floating");
        if (clearPins != null) clearPins.setOnPreferenceClickListener(pref -> {
            fr.neamar.kiss.freeform.SmartLaunchMemory.clearAll(requireContext());
            android.widget.Toast.makeText(requireContext(), R.string.floating_pins_cleared,
                    android.widget.Toast.LENGTH_SHORT).show();
            return true;
        });
        addPixelLauncherCleanupPreference(rootKey);
        addAppUpdatePreferences(rootKey);
        addAutoDataPreferences(rootKey);
        addCrashDiagnosticsPreference(rootKey);
        addSearchKeyboardPreferences();
        try {
            addSemanticSearchPreferences(rootKey);
        } catch (RuntimeException e) {
            Log.e(TAG, "Unable to create semantic search settings; keeping core settings available", e);
        }

        if (prefs.getStringSet("selected-search-provider-names", null) == null) {
            // If null, it means this setting has never been accessed before
            // In this case, null != [] ([] happens when the user manually unselected every single option)
            // So, when null, we know it's the first time opening this setting and we can write the default value.
            // note: other preferences are initialized automatically in MainActivity.onCreate() from the preferences XML,
            // but this preference isn't defined in the XML so can't be initialized that easily.
            prefs.edit().putStringSet("selected-search-provider-names", SearchProvider.getSelectedSearchProviders(prefs)).apply();
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            removePreference("gestures-holder", "double-tap");
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            removePreference("colors-section", "black-notification-icons");
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) {
            removePreference("advanced", "enable-notifications");
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            removePreference("icons-section", DrawableUtils.KEY_THEMED_ICONS);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            removePreference("colors-section", "notification-bar-color");
        }
        if (!ShortcutUtil.canDeviceShowShortcuts()) {
            removePreference("exclude_apps_category", "edit-excluded-app-shortcuts");
            removePreference("exclude_apps_category", "reset-excluded-app-shortcuts");
            removePreference("search-providers", "enable-shortcuts");
            removePreference("search-providers", "reset-shortcuts");
        }

        try {
            updateItemsToRun();
            fixSummaries();
            updateNightMode();
        } catch (RuntimeException e) {
            Log.e(TAG, "Non-critical Settings post-processing failed; keeping SettingsActivity open", e);
        }

        permissionManager = new Permission(getActivity());
    }

    /** Local recommendations only. Android opens a public release page on an explicit tap. */
    private void bindMoreApps(@Nullable String rootKey) {
        if (!"more-apps-by-tebza".equals(rootKey)) return;
        bindReleaseLink("more-apps-edgeswitch", "https://github.com/tbzmike/edgeswitch/releases/latest");
        bindReleaseLink("more-apps-tebza-ir", "https://github.com/tbzmike/PulseIR/releases/latest");
        bindReleaseLink("more-apps-tebza-toolbox", "https://github.com/tbzmike/TebzaToolbox/releases/latest");
    }

    private void bindReleaseLink(String preferenceKey, String url) {
        Preference link = findPreference(preferenceKey);
        if (link == null) return;
        link.setOnPreferenceClickListener(preference -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addCategory(Intent.CATEGORY_BROWSABLE));
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                Toast.makeText(requireContext(), "No browser is available to open GitHub.",
                        Toast.LENGTH_SHORT).show();
            }
            return true;
        });
    }

    private void configureFloatingHoldTimes(){
        Preference group=findPreference("floating-gesture-settings");
        if(group!=null)group.setVisible(Build.VERSION.SDK_INT>=35);
        SeekBarPreference menu=findPreference(fr.neamar.kiss.freeform.FloatingHoldTimes.MENU_KEY);
        SeekBarPreference hide=findPreference(fr.neamar.kiss.freeform.FloatingHoldTimes.HIDE_KEY);
        if(menu==null||hide==null)return;
        fr.neamar.kiss.freeform.FloatingHoldTimes current=
                fr.neamar.kiss.freeform.FloatingHoldTimes.read(requireContext());
        menu.setValue(current.menuSeconds);
        hide.setValue(current.hideSeconds);
        menu.setOnPreferenceChangeListener((pref,value)->validateFloatingHoldTimes((Integer)value,hide.getValue()));
        hide.setOnPreferenceChangeListener((pref,value)->validateFloatingHoldTimes(menu.getValue(),(Integer)value));
    }

    private boolean validateFloatingHoldTimes(int menu,int hide){
        boolean ok=fr.neamar.kiss.freeform.FloatingHoldTimes.valid(menu,hide);
        if(!ok)android.widget.Toast.makeText(requireContext(),
                "Hide hold must be longer than the floating menu hold. Adjust the other duration first.",
                android.widget.Toast.LENGTH_SHORT).show();
        return ok;
    }

    private void addPixelLauncherCleanupPreference(@Nullable String rootKey) {
        PreferenceGroup parent;
        if ("ui-holder".equals(rootKey)) {
            parent = getPreferenceScreen();
        } else {
            parent = findPreference("ui-holder");
        }
        if (parent == null || parent.findPreference("performance-background-category") != null) return;

        PreferenceCategory category = new PreferenceCategory(requireContext());
        category.setKey("performance-background-category");
        category.setTitle("Performance & background");
        parent.addPreference(category);

        SwitchPreference killPixelLauncher = new SwitchPreference(requireContext());
        killPixelLauncher.setKey(PixelLauncherScreenOffReceiver.PREFERENCE_KEY);
        killPixelLauncher.setTitle("Force-stop Pixel Launcher when screen turns off");
        killPixelLauncher.setSummary("Uses Smart S root access to stop com.google.android.apps.nexuslauncher on every screen-off event and release its background memory. No background service is kept running for this feature.");
        killPixelLauncher.setDefaultValue(false);
        category.addPreference(killPixelLauncher);
    }

    /**
     * Bind the XML-inflated Advanced controls. Constructing/attaching a dynamic
     * PreferenceCategory while a nested PreferenceScreen was initializing caused an
     * unstable dependency lookup on some devices. Dependencies now belong to the
     * XML hierarchy and cannot be resolved before attachment.
     */
    private void addAutoDataPreferences(@Nullable String rootKey) {
        SwitchPreference toggle = findPreference(AutoDataController.PREF_ENABLED);
        SeekBarPreference delay = findPreference(AutoDataController.PREF_DELAY);
        if (toggle == null || delay == null) {
            Log.e(TAG, "Advanced Auto Data settings missing from XML screen");
            return;
        }
        // AndroidX XML dependency wires enabled state correctly on all root screens,
        // including the nested Advanced screen and subsequent Activity recreation.
        Preference status = findPreference("smart-s-auto-data-status");
        if (status != null) status.setSummary(AutoDataController.getStatus(requireContext()));

        Preference root = findPreference("smart-s-auto-data-root-check");
        if (root != null) {
            root.setOnPreferenceClickListener(preference -> {
                AutoDataController.requestRootCheck(requireContext());
                if (status != null) status.setSummary("Checking root access…");
                return true;
            });
        }

        Preference permission = findPreference("smart-s-auto-data-alarm-permission");
        if (permission != null) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                permission.setVisible(false);
            } else {
                permission.setOnPreferenceClickListener(preference -> {
                    AlarmManager alarms =
                            (AlarmManager) requireContext().getSystemService(android.content.Context.ALARM_SERVICE);
                    if (alarms != null && !alarms.canScheduleExactAlarms()) {
                        Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
                        intent.setData(Uri.parse("package:" + requireContext().getPackageName()));
                        try { startActivity(intent); }
                        catch (RuntimeException unavailable) {
                            Toast.makeText(requireContext(), "Open Alarms & reminders under App settings.",
                                    Toast.LENGTH_LONG).show();
                        }
                    } else {
                        Toast.makeText(requireContext(), "Precise alarms are already allowed.",
                                Toast.LENGTH_SHORT).show();
                    }
                    return true;
                });
            }
        }
    }

    private void addCrashDiagnosticsPreference(@Nullable String rootKey) {
        PreferenceGroup parent = "advanced".equals(rootKey)
                ? getPreferenceScreen() : findPreference("advanced");
        if (parent == null || parent.findPreference("smart-s-last-crash-report") != null) return;
        Preference report = new Preference(requireContext());
        report.setKey("smart-s-last-crash-report");
        report.setTitle("Share last launcher crash report");
        report.setSummary("Share the last saved Java crash and recent Android process exits. A saved crash can be from an earlier date or app version.");
        report.setOnPreferenceClickListener(preference -> {
            String latest = LauncherCrashJournal.buildShareReport(requireContext());
            Intent message = new Intent(Intent.ACTION_SEND);
            message.setType("text/plain");
            message.putExtra(Intent.EXTRA_SUBJECT, "Smart S Launcher crash report");
            message.putExtra(Intent.EXTRA_TEXT, latest);
            startActivity(Intent.createChooser(message, "Share launcher crash report"));
            return true;
        });
        parent.addPreference(report);
    }

    private void addAppUpdatePreferences(@Nullable String rootKey) {
        PreferenceGroup parent;
        if ("advanced".equals(rootKey)) {
            parent = getPreferenceScreen();
        } else {
            parent = findPreference("advanced");
        }
        if (parent == null || parent.findPreference("smart-app-update-category") != null) return;

        PreferenceCategory category = new PreferenceCategory(requireContext());
        category.setKey("smart-app-update-category");
        category.setTitle("App updates");
        parent.addPreference(category);

        Preference check = new Preference(requireContext());
        check.setKey("smart-check-for-update");
        check.setTitle("Check for Smart S Launcher update");
        check.setSummary(AppUpdater.currentStatus(requireContext()));
        check.setOnPreferenceClickListener(preference -> {
            preference.setSummary("Checking the latest verified GitHub release…");
            AppUpdater.checkForUpdates(requireActivity(), true);
            return true;
        });
        category.addPreference(check);

        SwitchPreference automatic = new SwitchPreference(requireContext());
        automatic.setKey(PeriodicUpdateCheck.PREF_ENABLED);
        automatic.setTitle("Automatic update checks");
        automatic.setSummary("Check once a day when connected and notify only for newer stable versions. Automatic downloading follows the separate setting below.");
        automatic.setDefaultValue(true);
        automatic.setOnPreferenceChangeListener((preference, newValue) -> {
            PeriodicUpdateCheck.setEnabled(requireContext(), Boolean.TRUE.equals(newValue));
            if (Boolean.TRUE.equals(newValue)) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    if (isAdded()) PeriodicUpdateCheck.maybeRequestPermission(requireActivity());
                });
            }
            return true;
        });
        category.addPreference(automatic);

        Preference notifications = new Preference(requireContext());
        notifications.setKey("smart-update-notification-access");
        notifications.setTitle("Update notification permission");
        notifications.setSummary("Allow update notifications in Android settings.");
        notifications.setOnPreferenceClickListener(preference -> {
            PeriodicUpdateCheck.openNotificationSettings(requireActivity());
            return true;
        });
        category.addPreference(notifications);

        SwitchPreference autoDownload = new SwitchPreference(requireContext());
        autoDownload.setKey(AppUpdater.PREF_AUTO_DOWNLOAD);
        autoDownload.setTitle("Automatically download updates");
        autoDownload.setSummary("Downloads verified updates on unmetered connections. Manual downloads can use other connections. Android still asks before installation.");
        autoDownload.setDefaultValue(true);
        autoDownload.setOnPreferenceChangeListener((preference, value) -> {
            android.content.Context app = requireContext().getApplicationContext();
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                    fr.neamar.kiss.update.AutomaticUpdateScheduler.preferenceChanged(app, Boolean.TRUE.equals(value)));
            return true;
        });
        category.addPreference(autoDownload);

        Preference install = new Preference(requireContext());
        install.setKey("smart-install-downloaded-update");
        install.setTitle("Install downloaded update");
        install.setSummary("Re-verifies the APK package, signing certificate and version before opening Android's installer.");
        install.setOnPreferenceClickListener(preference -> {
            AppUpdater.installReadyUpdate(requireContext());
            return true;
        });
        category.addPreference(install);

        Preference cancel = new Preference(requireContext());
        cancel.setKey("smart-cancel-update-download");
        cancel.setTitle("Cancel update download");
        cancel.setSummary("Stops the updater and removes its partial APK.");
        cancel.setOnPreferenceClickListener(preference -> {
            AppUpdater.cancelDownload(requireContext());
            return true;
        });
        category.addPreference(cancel);
    }

    private void addSearchKeyboardPreferences() {
        PreferenceGroup keyboardOptions = findPreference("keyboard-options");
        if (keyboardOptions == null) return;

        ListPreference mode = new ListPreference(requireContext());
        mode.setKey(SearchEditText.PREF_SEARCH_KEYBOARD_MODE);
        mode.setTitle("Search keyboard");
        mode.setEntries(new CharSequence[]{"Built-in Smart S keyboard", "System keyboard"});
        mode.setEntryValues(new CharSequence[]{
                SearchEditText.KEYBOARD_MODE_BUILT_IN,
                SearchEditText.KEYBOARD_MODE_SYSTEM
        });
        mode.setDefaultValue(SearchEditText.KEYBOARD_MODE_BUILT_IN);
        mode.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
        keyboardOptions.addPreference(mode);

        addKeyboardSeekBar(
                keyboardOptions,
                BuiltInKeyboardSizing.PREF_HEIGHT_PERCENT,
                "Built-in keyboard height (% of screen)",
                "Resize only the keyboard height. Hard maximum is 50% of the available screen height.",
                BuiltInKeyboardSizing.MIN_HEIGHT_PERCENT,
                BuiltInKeyboardSizing.MAX_HEIGHT_PERCENT,
                BuiltInKeyboardSizing.DEFAULT_HEIGHT_PERCENT);

        addKeyboardSeekBar(
                keyboardOptions,
                BuiltInKeyboardSizing.PREF_WIDTH_PERCENT,
                "Built-in keyboard width (% of screen)",
                "Resize the whole keyboard horizontally without changing its height, buttons or letter size.",
                BuiltInKeyboardSizing.MIN_WIDTH_PERCENT,
                BuiltInKeyboardSizing.MAX_WIDTH_PERCENT,
                BuiltInKeyboardSizing.DEFAULT_WIDTH_PERCENT);

        addKeyboardSeekBar(
                keyboardOptions,
                BuiltInKeyboardSizing.PREF_BUTTON_PERCENT,
                "Built-in keyboard button size (%)",
                "Resize key/button surfaces independently from keyboard width, height and letter size.",
                BuiltInKeyboardSizing.MIN_BUTTON_PERCENT,
                BuiltInKeyboardSizing.MAX_BUTTON_PERCENT,
                BuiltInKeyboardSizing.DEFAULT_BUTTON_PERCENT);

        addKeyboardSeekBar(
                keyboardOptions,
                BuiltInKeyboardSizing.PREF_LABEL_SIZE_SP,
                "Built-in keyboard letter size (sp)",
                "Resize letters and key labels independently from the physical button size.",
                BuiltInKeyboardSizing.MIN_LABEL_SIZE_SP,
                BuiltInKeyboardSizing.MAX_LABEL_SIZE_SP,
                BuiltInKeyboardSizing.DEFAULT_LABEL_SIZE_SP);

        Preference chooser = new Preference(requireContext());
        chooser.setKey(PREF_CHOOSE_SYSTEM_KEYBOARD);
        chooser.setTitle("Choose installed system keyboard");
        chooser.setOnPreferenceClickListener(preference -> {
            InputMethodManager imm = ContextCompat.getSystemService(requireContext(), InputMethodManager.class);
            if (imm != null) imm.showInputMethodPicker();
            else Toast.makeText(requireContext(), "Android keyboard picker is unavailable", Toast.LENGTH_SHORT).show();
            return true;
        });
        keyboardOptions.addPreference(chooser);
        refreshSearchKeyboardPicker();
    }

    private void addKeyboardSeekBar(PreferenceGroup parent,
                                    String key,
                                    String title,
                                    String summary,
                                    int min,
                                    int max,
                                    int defaultValue) {
        if (parent.findPreference(key) != null) return;

        SeekBarPreference slider = new SeekBarPreference(requireContext());
        slider.setKey(key);
        slider.setTitle(title);
        slider.setSummary(summary);
        slider.setMin(min);
        slider.setMax(max);
        slider.setSeekBarIncrement(1);
        slider.setShowSeekBarValue(true);
        slider.setUpdatesContinuously(true);
        slider.setDefaultValue(defaultValue);
        parent.addPreference(slider);
    }

    private void refreshSearchKeyboardPicker() {
        Preference chooser = findPreference(PREF_CHOOSE_SYSTEM_KEYBOARD);
        if (chooser == null) return;
        boolean useSystem = SearchEditText.KEYBOARD_MODE_SYSTEM.equals(
                prefs.getString(SearchEditText.PREF_SEARCH_KEYBOARD_MODE,
                        SearchEditText.KEYBOARD_MODE_BUILT_IN));
        boolean useBuiltIn = !useSystem;

        chooser.setEnabled(useSystem);
        chooser.setSummary(useSystem
                ? "Tap to switch between keyboards installed and enabled in Android."
                : "Select System keyboard above to use an installed Android keyboard.");

        String[] builtInSizingKeys = {
                BuiltInKeyboardSizing.PREF_HEIGHT_PERCENT,
                BuiltInKeyboardSizing.PREF_WIDTH_PERCENT,
                BuiltInKeyboardSizing.PREF_BUTTON_PERCENT,
                BuiltInKeyboardSizing.PREF_LABEL_SIZE_SP
        };
        for (String key : builtInSizingKeys) {
            Preference sizing = findPreference(key);
            if (sizing != null) sizing.setEnabled(useBuiltIn);
        }
    }

    private void addSemanticSearchPreferences(@Nullable String rootKey) {
        // Use a real PreferenceScreen so this feature is manually discoverable and can be opened
        // safely from Settings search. 3.30.156 incorrectly targeted a PreferenceCategory.
        if (!"semantic-search-screen".equals(rootKey)) return;

        PreferenceGroup parent = getPreferenceScreen();
        if (parent == null || parent.findPreference("semantic-search-category") != null) return;

        PreferenceCategory category = new PreferenceCategory(requireContext());
        category.setKey("semantic-search-category");
        category.setTitle("Semantic engine");
        category.setSummary("On-device semantic retrieval with HNSW and per-app metadata context.");
        parent.addPreference(category);

        SwitchPreference enabled = new SwitchPreference(requireContext());
        enabled.setKey("semantic-search-enabled");
        enabled.setTitle("Enable semantic search");
        enabled.setSummary("Use on-device semantic embeddings together with normal lexical/fuzzy search.");
        enabled.setDefaultValue(false);
        category.addPreference(enabled);

        SwitchPreference hnsw = new SwitchPreference(requireContext());
        hnsw.setKey(SemanticHnswIndex.PREF_HNSW_ENABLED);
        hnsw.setTitle("HNSW fast semantic retrieval");
        hnsw.setSummary("Pre-index searchable records in the background and retrieve only nearest semantic candidates instead of scanning every record while you type.");
        hnsw.setDefaultValue(true);
        category.addPreference(hnsw);
        hnsw.setDependency("semantic-search-enabled");

        ListPreference hnswDepth = new ListPreference(requireContext());
        hnswDepth.setKey(SemanticHnswIndex.PREF_HNSW_EF_SEARCH);
        hnswDepth.setTitle("HNSW search depth");
        hnswDepth.setEntries(new CharSequence[]{
                "48 · fastest",
                "96 · balanced",
                "160 · higher recall",
                "224 · maximum recall"
        });
        hnswDepth.setEntryValues(new CharSequence[]{"48", "96", "160", "224"});
        hnswDepth.setDefaultValue("96");
        hnswDepth.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
        category.addPreference(hnswDepth);
        hnswDepth.setDependency(SemanticHnswIndex.PREF_HNSW_ENABLED);

        SwitchPreference sourceDescriptions = new SwitchPreference(requireContext());
        sourceDescriptions.setKey(AppSourceMetadataUpdater.PREF_USE_SOURCE_DESCRIPTIONS);
        sourceDescriptions.setTitle("Use app-store descriptions for semantic search");
        sourceDescriptions.setSummary("Add locally cached Play Store, F-Droid, Aptoide or other discovered catalog descriptions to each app's semantic vector. Search itself stays offline.");
        sourceDescriptions.setDefaultValue(true);
        category.addPreference(sourceDescriptions);
        sourceDescriptions.setDependency("semantic-search-enabled");

        Preference sourceStatus = new Preference(requireContext());
        sourceStatus.setKey("semantic-app-source-status");
        sourceStatus.setTitle("App source data");
        sourceStatus.setSummary(AppSourceMetadataUpdater.statusSummary(requireContext()));
        sourceStatus.setSelectable(false);
        category.addPreference(sourceStatus);

        Preference activityViewer = new Preference(requireContext());
        activityViewer.setKey("semantic-data-activity-viewer");
        activityViewer.setTitle("Data Activity Viewer");
        activityViewer.setSummary("See which apps have online descriptions, read the full description, check its source/time, see missing apps, and inspect HNSW app indexing.");
        activityViewer.setOnPreferenceClickListener(preference -> {
            startActivity(new Intent(requireContext(), DataActivityViewerActivity.class));
            return true;
        });
        category.addPreference(activityViewer);

        Preference updateSources = new Preference(requireContext());
        updateSources.setKey("semantic-update-all-app-source-data");
        updateSources.setTitle("Update all apps source data");
        updateSources.setSummary("Find descriptions by package name for installed apps, including frozen/disabled apps. Descriptions also refresh automatically after app installs and updates detected by Smart S App Usage/package monitoring. Manual update refreshes the full library.");
        updateSources.setOnPreferenceClickListener(preference -> {
            boolean started = AppSourceMetadataUpdater.refreshAll(
                    requireContext(),
                    getDataHandler(),
                    prefs,
                    () -> {
                        if (!isAdded()) return;
                        refreshAppSourceStatus();
                        refreshSemanticIndexStatus();
                        Toast.makeText(
                                requireContext(),
                                "App source data refresh finished",
                                Toast.LENGTH_SHORT).show();
                    });
            refreshAppSourceStatus();
            if (!started) {
                Toast.makeText(
                        requireContext(),
                        "App source data update is already running",
                        Toast.LENGTH_SHORT).show();
            }
            return true;
        });
        category.addPreference(updateSources);

        ListPreference model = new ListPreference(requireContext());
        model.setKey("semantic-model");
        model.setTitle("Embedding model");
        model.setEntries(new CharSequence[]{SemanticEmbeddingScorer.MODEL_NAME});
        model.setEntryValues(new CharSequence[]{SemanticEmbeddingScorer.MODEL_ID});
        model.setDefaultValue(SemanticEmbeddingScorer.MODEL_ID);
        model.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
        category.addPreference(model);
        model.setDependency("semantic-search-enabled");

        ListPreference dimensions = new ListPreference(requireContext());
        dimensions.setKey("semantic-embedding-dimensions");
        dimensions.setTitle("Embedding dimensions");
        dimensions.setEntries(new CharSequence[]{"64 · fastest", "128 · balanced", "256 · higher accuracy"});
        dimensions.setEntryValues(new CharSequence[]{"64", "128", "256"});
        dimensions.setDefaultValue("128");
        dimensions.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
        category.addPreference(dimensions);
        dimensions.setDependency("semantic-search-enabled");

        ListPreference threshold = new ListPreference(requireContext());
        threshold.setKey("semantic-threshold");
        threshold.setTitle("Semantic similarity threshold");
        threshold.setEntries(new CharSequence[]{"0.26 · broad", "0.34 · balanced", "0.42 · strict", "0.52 · very strict"});
        threshold.setEntryValues(new CharSequence[]{"0.26", "0.34", "0.42", "0.52"});
        threshold.setDefaultValue("0.34");
        threshold.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
        category.addPreference(threshold);
        threshold.setDependency("semantic-search-enabled");

        Preference status = new Preference(requireContext());
        status.setKey("semantic-hnsw-status");
        status.setTitle("Semantic index status");
        status.setSummary(SemanticHnswIndex.getInstance().statusSummary());
        status.setSelectable(false);
        category.addPreference(status);

        Preference rebuild = new Preference(requireContext());
        rebuild.setKey("semantic-hnsw-rebuild");
        rebuild.setTitle("Rebuild semantic HNSW index");
        rebuild.setSummary("Recompute candidate vectors and the HNSW graph now. Normal search remains available while the replacement index builds.");
        rebuild.setOnPreferenceClickListener(preference -> {
            SemanticHnswIndex.getInstance().scheduleRebuild(getDataHandler(), prefs);
            Preference currentStatus = findPreference("semantic-hnsw-status");
            if (currentStatus != null) {
                currentStatus.setSummary(SemanticHnswIndex.getInstance().statusSummary());
            }
            return true;
        });
        category.addPreference(rebuild);
        rebuild.setDependency("semantic-search-enabled");

        Preference info = new Preference(requireContext());
        info.setKey("semantic-model-info");
        info.setTitle("Embedding engine details");
        info.setSummary(SemanticEmbeddingScorer.MODEL_NAME
                + " · on-device · no network · candidate vectors are precomputed for HNSW");
        info.setSelectable(false);
        category.addPreference(info);
    }

    private void updateItemsToRun() {
        for (String key : PREF_LISTS_WITH_DEPENDENCY) {
            updateItemToRun(key);
        }
    }

    private void updateItemToRun(String key) {
        LaunchPojoSelectPreference preference = findPreference(key + "-launch-id");
        if (preference != null) {
            String value = prefs.getString(key, null);
            boolean isLaunchEnabled = "launch-pojo".equals(value);
            preference.setEnabled(isLaunchEnabled);
            preference.setVisible(isLaunchEnabled);
        }
    }

    private void removePreference(String parentKey, String key) {
        PreferenceGroup p = findPreference(parentKey);
        if (p != null) {
            Preference c = p.findPreference(key);
            if (c != null) {
                p.removePreference(c);
            } else {
                Log.d(TAG, "Preference to remove not found: " + parentKey + "/" + key);
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        prefs.registerOnSharedPreferenceChangeListener(this);
        refreshSearchKeyboardPicker();
        refreshSemanticIndexStatus();
        refreshAppSourceStatus();
        refreshAutoDataStatus();
    }

    private void refreshAutoDataStatus() {
        Preference status = findPreference("smart-s-auto-data-status");
        if (status != null) status.setSummary(AutoDataController.getStatus(requireContext()));
    }

    private void refreshAppSourceStatus() {
        Preference status = findPreference("semantic-app-source-status");
        if (status != null) {
            status.setSummary(AppSourceMetadataUpdater.statusSummary(requireContext()));
        }
        Preference update = findPreference("semantic-update-all-app-source-data");
        if (update != null) {
            update.setEnabled(!AppSourceMetadataUpdater.isRunning());
        }
    }

    private void refreshSemanticIndexStatus() {
        Preference status = findPreference("semantic-hnsw-status");
        if (status != null) {
            status.setSummary(SemanticHnswIndex.getInstance().statusSummary());
        }
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (key != null) {
            KissApplication.getApplication(requireContext()).getIconsHandler().onPrefChanged(sharedPreferences, key);

            if (AutoDataController.PREF_ENABLED.equals(key)
                    || AutoDataController.PREF_DELAY.equals(key)
                    || AutoDataController.PREF_STATUS.equals(key)) {
                refreshAutoDataStatus();
            }

            if (SearchEditText.PREF_SEARCH_KEYBOARD_MODE.equals(key)) {
                refreshSearchKeyboardPicker();
            }

            if ("semantic-search-enabled".equals(key)
                    || "semantic-model".equals(key)
                    || "semantic-embedding-dimensions".equals(key)
                    || SemanticHnswIndex.PREF_HNSW_ENABLED.equals(key)
                    || AppSourceMetadataUpdater.PREF_USE_SOURCE_DESCRIPTIONS.equals(key)) {
                SemanticHnswIndex.getInstance().scheduleRebuild(getDataHandler(), sharedPreferences);
                refreshSemanticIndexStatus();
                refreshAppSourceStatus();
            } else if (SemanticHnswIndex.PREF_HNSW_EF_SEARCH.equals(key)) {
                refreshSemanticIndexStatus();
            }

            if (PREF_LISTS_WITH_DEPENDENCY.contains(key)) {
                updateItemToRun(key);
            }

            if (key.equalsIgnoreCase("available-search-providers")) {
                refreshSelectSearchProvider();
                refreshDefaultSearchProvider();
                getDataHandler().reloadSearchProvider();
            } else if (key.equalsIgnoreCase("selected-search-provider-names")) {
                refreshDefaultSearchProvider();
                getDataHandler().reloadSearchProvider();
            } else if (key.equalsIgnoreCase("enable-phone-history")) {
                boolean enabled = sharedPreferences.getBoolean(key, false);
                if (enabled) ensurePhoneHistoryPermissions(key);
                else setPhoneHistoryEnabled(false);
            } else if (key.equalsIgnoreCase("primary-color")) {
                UIColors.clearColorCache();
            } else if (key.equalsIgnoreCase("number-of-search-results")
                    || key.equalsIgnoreCase("number-of-display-elements")) {
                QuerySearcher.clearMaxResultCountCache();
            } else if (key.equalsIgnoreCase("default-search-provider")) {
                getDataHandler().reloadSearchProvider();
            } else if ("pref-fav-tags-list".equals(key)) {
                getDataHandler().reloadTags();

                // after we edit the fav tags list update DataHandler
                Set<String> favTags = sharedPreferences.getStringSet(key, Collections.emptySet());
                DataHandler dh = getDataHandler();
                List<Pojo> favoritesPojo = dh.getFavorites();
                for (Pojo pojo : favoritesPojo)
                    if (pojo instanceof TagDummyPojo && !favTags.contains(pojo.getName()))
                        dh.removeFromFavorites(pojo.id);
                for (String tagName : favTags)
                    dh.addToFavorites(TagsProvider.generateUniqueId(tagName));
            } else if ("exclude-favorites-apps".equals(key)) {
                getDataHandler().reloadApps();
            } else if ("enable-notification-history".equals(key)) {
                boolean enabled = sharedPreferences.getBoolean(key, false);
                if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1
                        && !androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(requireContext())
                        .contains(requireContext().getPackageName())) {
                    startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                }
            } else if ("selected-contact-mime-types".equals(key)) {
                getDataHandler().reloadContactsProvider();
            } else if ("theme".equals(key)) {
                updateNightMode();
            } else if ("night-mode".equals(key)) {
                InterfaceTweaks.setDefaultNightMode(KissApplication.getApplication(requireContext()));
            }
        }
    }

    private void refreshSelectSearchProvider() {
        SelectCustomSearchProvidersPreference preference = findPreference("selected-search-provider-names");
        if (preference != null) {
            preference.refresh();
        }
    }

    private void refreshDefaultSearchProvider() {
        DefaultSearchProviderSelectPreference preference = findPreference("default-search-provider");
        if (preference != null) {
            preference.refresh();
        }
    }

    private void ensurePhoneHistoryPermissions(String preferenceKey) {
        if (!Permission.checkPermission(requireContext(), Permission.PERMISSION_READ_PHONE_STATE)) {
            Permission.askPermission(Permission.PERMISSION_READ_PHONE_STATE, new Permission.PermissionResultListener() {
                @Override
                public void onGranted() {
                    ensurePhoneHistoryPermissions(preferenceKey);
                }

                @Override
                public void onDenied() {
                    SwitchPreference p = findPreference(preferenceKey);
                    if (p != null) p.setChecked(false);
                    Toast.makeText(getContext(), R.string.permission_denied, Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }

        if (!Permission.checkPermission(requireContext(), Permission.PERMISSION_READ_CALL_LOG)) {
            Permission.askPermission(Permission.PERMISSION_READ_CALL_LOG, new Permission.PermissionResultListener() {
                @Override
                public void onGranted() {
                    setPhoneHistoryEnabled(true);
                }

                @Override
                public void onDenied() {
                    // Call screening still works without READ_CALL_LOG; only caller-name enrichment
                    // falls back to Contacts/number when Android does not grant the restricted permission.
                    setPhoneHistoryEnabled(true);
                    Toast.makeText(getContext(),
                            "Call log permission is needed for caller-ID names in phone history.",
                            Toast.LENGTH_LONG).show();
                }
            });
            return;
        }

        setPhoneHistoryEnabled(true);
    }

    protected void setPhoneHistoryEnabled(boolean enabled) {
        IncomingCallHandler.setEnabled(getContext(), enabled);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && enabled) {
            RoleManager roleManager = ContextCompat.getSystemService(requireContext(), RoleManager.class);
            Intent intent = roleManager.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING);
            startActivityForResult(intent, REQUEST_CALL_SCREENING_APP);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        prefs.unregisterOnSharedPreferenceChangeListener(this);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        permissionManager.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    private void fixSummaries() {
        int historyLength = getDataHandler().getHistoryLength();
        Preference resetHistory = findPreference("reset-history");
        if (resetHistory != null) resetHistory.setSummary(getString(R.string.items_title,
                fr.neamar.kiss.db.DBHelper.getResetHistoryCount(requireContext())));

        // Only display "rate the app" preference if the user has been using KISS long enough to enjoy it ;)
        Preference rateApp = findPreference("rate-app");
        if (rateApp != null) {
            if (historyLength < 300) {
                getPreferenceScreen().removePreference(rateApp);
            } else {
                rateApp.setOnPreferenceClickListener(preference -> {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setData(Uri.parse("market://details?id=" + getContext().getApplicationContext().getPackageName()));
                    startActivity(intent);

                    return true;
                });
            }
        }
    }

    private void updateNightMode() {
        boolean isAmoledTheme = "amoled-dark".equals(prefs.getString("theme", "transparent"));

        Preference darkMode = findPreference("night-mode");
        if (darkMode != null) {
            darkMode.setEnabled(!isAmoledTheme);
            darkMode.setVisible(!isAmoledTheme);
        }

        if (isAmoledTheme) {
            PreferenceManager.getDefaultSharedPreferences(requireContext()).edit()
                    .putString("night-mode", "yes").apply();
        }
    }

    /**
     * Override to catch an exception which can crash whole app.
     * This exception can occure when entries are added to/removed from preferences dynamically.
     *
     * @param key The key of the preference to retrieve.
     * @return The {@link Preference} with the key, or null.
     * @see PreferenceFragmentCompat#findPreference(CharSequence)
     */
    @Nullable
    @Override
    public <T extends Preference> T findPreference(@NonNull CharSequence key) {
        try {
            return super.findPreference(key);
        } catch (IndexOutOfBoundsException e) {
            Log.e(TAG, "Unable to find preference for key:" + key);
            return null;
        }
    }

    private DataHandler getDataHandler() {
        return KissApplication.getApplication(requireContext()).getDataHandler();
    }

    @Override
    public boolean onPreferenceDisplayDialog(@NonNull PreferenceFragmentCompat caller, @NonNull Preference pref) {
        DialogFragment dialogFragment = null;
        if (pref instanceof DialogShowingPreference) {
            dialogFragment = DialogShowingPreferenceDialogFragment.newInstance(pref.getKey(), this::onDialogClosed);
        } else if (pref instanceof ColorPreference) {
            dialogFragment = ColorPreferenceDialogFragment.newInstance(pref.getKey());
        } else if (pref instanceof AddSearchProviderPreference) {
            dialogFragment = AddSearchProviderPreferenceDialogFragment.newInstance(pref.getKey());
        }

        if (dialogFragment != null) {
            // check if dialog is already showing
            if (getParentFragmentManager().findFragmentByTag(DIALOG_FRAGMENT_TAG) != null) {
                return true;
            }
            dialogFragment.setTargetFragment(caller, 0);
            dialogFragment.show(getParentFragmentManager(), DIALOG_FRAGMENT_TAG);
            return true;
        }

        return false;
    }

    private void onDialogClosed(Preference pref, boolean positiveResult) {
        switch (pref.getKey()) {
            case "reset-history":
                if (positiveResult) {
                    KissApplication.getApplication(requireContext()).getDataHandler().clearHistory();
                    pref.setSummary(requireContext().getString(R.string.history_erased));
                    Toast.makeText(getContext(), R.string.history_erased, Toast.LENGTH_LONG).show();
                }
                break;
            case "reset-search-providers":
                if (positiveResult) {
                    PreferenceManager.getDefaultSharedPreferences(requireContext()).edit()
                            .remove("available-search-providers").apply();
                    KissApplication.getApplication(requireContext()).getDataHandler().reloadSearchProvider();
                    Toast.makeText(getContext(), R.string.search_provider_reset_done_desc, Toast.LENGTH_LONG).show();
                }
                break;
            case "reset-excluded-apps":
                if (positiveResult) {
                    PreferenceManager.getDefaultSharedPreferences(requireContext()).edit()
                            .putStringSet("excluded-apps", null).apply();
                    KissApplication.getApplication(requireContext()).getDataHandler().reloadApps();
                    Toast.makeText(getContext(), R.string.excluded_app_list_erased, Toast.LENGTH_LONG).show();
                }
                break;
            case "reset-excluded-from-history-apps":
                if (positiveResult) {
                    PreferenceManager.getDefaultSharedPreferences(requireContext()).edit()
                            .putStringSet("excluded-apps-from-history", null).apply();
                    KissApplication.getApplication(requireContext()).getDataHandler().reloadApps(); // reload because it's cached in AppPojo#excludedFromHistory
                    Toast.makeText(getContext(), R.string.excluded_app_list_erased, Toast.LENGTH_LONG).show();
                }
                break;
            case "reset-excluded-app-shortcuts":
                if (positiveResult) {
                    PreferenceManager.getDefaultSharedPreferences(requireContext()).edit()
                            .putStringSet(DataHandler.PREF_KEY_EXCLUDED_SHORTCUT_APPS, null).apply();
                    DataHandler dataHandler = KissApplication.getApplication(requireContext()).getDataHandler();
                    // Reload shortcuts to refresh the shortcuts shown in KISS
                    dataHandler.reloadShortcuts();
                    // Reload apps since the `AppPojo.isExcludedShortcuts` value also needs to be refreshed
                    dataHandler.reloadApps();
                    Toast.makeText(getContext(), R.string.excluded_app_list_erased, Toast.LENGTH_LONG).show();
                }
                break;
            case "reset-favorites":
                if (positiveResult) {
                    getDataHandler().resetFavorites();
                    Toast.makeText(getContext(), R.string.favorites_erased, Toast.LENGTH_LONG).show();
                }
                break;
            case "reset-shortcuts":
                if (positiveResult && android.os.Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // Remove all shortcuts
                    ShortcutUtil.removeAllShortcuts(getContext());
                    // Build all shortcuts
                    ShortcutUtil.addAllShortcuts(getContext());
                    Toast.makeText(getContext(), R.string.regenerate_shortcuts_done, Toast.LENGTH_LONG).show();
                }
                break;
            case "enable-notifications":
                if (positiveResult && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                }
                break;
            case "default-launcher":
                new DefaultLauncherPreference().onDialogClosed(getContext(), positiveResult);
                break;
            case "export-settings":
                if (positiveResult) BackupRestorePickerFragment.show(requireActivity(), false);
                break;
            case "import-settings":
                if (positiveResult) BackupRestorePickerFragment.show(requireActivity(), true);
                break;
            case "export-clipboard-settings":
                new ExportSettingsPreference().onDialogClosed(getContext(), positiveResult);
                break;
            case "import-clipboard-settings":
                new ImportSettingsPreference().onDialogClosed(getContext(), positiveResult);
                break;
            case "restart":
                if (positiveResult) {
                    System.exit(0);
                }
                break;
        }
    }
}
