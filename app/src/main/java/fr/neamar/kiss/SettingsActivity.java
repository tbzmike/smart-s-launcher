package fr.neamar.kiss;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SearchView;
import androidx.appcompat.widget.Toolbar;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceManager;
import androidx.preference.PreferenceScreen;

import java.util.Arrays;
import java.util.List;

import fr.neamar.kiss.appusage.AppUsageTracker;
import fr.neamar.kiss.forwarder.ExperienceTweaks;
import fr.neamar.kiss.forwarder.InterfaceTweaks;
import fr.neamar.kiss.preference.UiEditLock;
import fr.neamar.kiss.ui.SettingsSearchIndex;
import fr.neamar.kiss.utils.Log;
import fr.neamar.kiss.utils.SystemUiVisibilityHelper;

public class SettingsActivity extends AppCompatActivity implements SharedPreferences.OnSharedPreferenceChangeListener, PreferenceFragmentCompat.OnPreferenceStartScreenCallback, FragmentManager.OnBackStackChangedListener, PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {
    private static final String TAG = SettingsActivity.class.getSimpleName();
    public static final String ARG_SHOW_FRAGMENT = "show_fragment";
    public static final String EXTRA_OPEN_APP_UPDATES = "open_app_updates";
    private static final int MENU_APP_USAGE_TIMELINE = 0x535501;
    private static final int MENU_APP_USAGE_TOGGLE = 0x535502;
    private static final int MENU_SETTINGS_SEARCH = 0x535503;

    private static final List<String> SETTINGS_REQUIRING_RESTART = Arrays.asList("primary-color", "transparent-search", "transparent-favorites",
            "pref-rounded-list", "pref-rounded-bars", "pref-swap-kiss-button-with-menu", "pref-hide-circle", "history-hide",
            "enable-favorites-bar", "notification-bar-color", "black-notification-icons", "icons-pack", "theme-shadow",
            "theme-separator", "theme-result-color", "large-favorites-bar", "pref-hide-search-bar-hint", "theme-wallpaper",
            "theme-bar-color", "results-size", "smart-text-overflow-mode", "large-result-list-margins", "themed-icons", "icons-hide",
            "pref-fav-tags-drawable", null);
    private static final List<String> SETTINGS_REQUIRING_RESTART_FOR_SETTINGS_ACTIVITY = Arrays.asList("theme", "force-portrait", "night-mode", null);

    private boolean requireFullRestart = false;
    private boolean suppressSearchCallback = false;
    private boolean pendingOpenUpdates;
    private SharedPreferences prefs;
    private SystemUiVisibilityHelper systemUiVisibilityHelper;
    private SearchView settingsSearchView;
    private MenuItem settingsSearchItem;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        prefs = PreferenceManager.getDefaultSharedPreferences(this);
        InterfaceTweaks.applySettingsTheme(this, prefs);
        systemUiVisibilityHelper = new SystemUiVisibilityHelper(this);
        ExperienceTweaks.setRequestedOrientation(this, prefs);

        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_toolbar_content);

        Toolbar toolbar = findViewById(R.id.main_toolbar);
        toolbar.setPopupTheme(R.style.SettingsPopupTheme);
        setSupportActionBar(toolbar);

        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) {
            actionBar.setHomeButtonEnabled(true);
            actionBar.setDisplayHomeAsUpEnabled(true);
        }

        getSupportFragmentManager().addOnBackStackChangedListener(this);
        Fragment fragment = getSupportFragmentManager().findFragmentByTag(ARG_SHOW_FRAGMENT);
        boolean openUpdates = getIntent().getBooleanExtra(EXTRA_OPEN_APP_UPDATES, false);
        if (openUpdates) {
            getIntent().removeExtra(EXTRA_OPEN_APP_UPDATES);
            fragment = appUpdateSettingsFragment();
        } else if (fragment == null) fragment = new SettingsFragment();
        getSupportFragmentManager().beginTransaction()
                .replace(R.id.content_container, fragment, ARG_SHOW_FRAGMENT)
                .commit();
        if (openUpdates) scrollToAppUpdates((PreferenceFragmentCompat) fragment);
    }

    private static SettingsFragment appUpdateSettingsFragment() {
        SettingsFragment fragment = new SettingsFragment();
        Bundle args = new Bundle();
        args.putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, "advanced");
        args.putBoolean(SettingsFragment.ARG_APP_UPDATES_ONLY, true);
        fragment.setArguments(args);
        return fragment;
    }

    private void scrollToAppUpdates(PreferenceFragmentCompat updates) {
        getSupportFragmentManager().executePendingTransactions();
        if (updates.getView() != null) {
            updates.getListView().post(() -> updates.scrollToPreference("smart-check-for-update"));
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra(EXTRA_OPEN_APP_UPDATES, false)) {
            intent.removeExtra(EXTRA_OPEN_APP_UPDATES);
            pendingOpenUpdates = true;
        }
        setIntent(intent);
        if (!getSupportFragmentManager().isStateSaved()) openPendingAppUpdates();
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        fr.neamar.kiss.update.PeriodicUpdateCheck.reconcileFromForeground(this);
        openPendingAppUpdates();
    }

    private void openPendingAppUpdates() {
        if (pendingOpenUpdates && !getSupportFragmentManager().isStateSaved()) {
            pendingOpenUpdates = false;
            if (settingsSearchView != null) {
                suppressSearchCallback = true;
                settingsSearchView.setQuery("", false);
                settingsSearchView.clearFocus();
                suppressSearchCallback = false;
            }
            getSupportFragmentManager().popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE);
            SettingsFragment fragment = appUpdateSettingsFragment();
            getSupportFragmentManager().beginTransaction()
                    .replace(R.id.content_container, fragment, ARG_SHOW_FRAGMENT).commit();
            scrollToAppUpdates(fragment);
        }
    }

    @Override
    protected void onTitleChanged(CharSequence title, int color) {
        super.onTitleChanged(title, color);
        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) actionBar.setTitle(title);
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        MenuInflater inflater = getMenuInflater();
        inflater.inflate(R.menu.menu_settings, menu);
        MenuItem unlock = menu.findItem(R.id.unlock_ui);
        if (unlock != null) unlock.setVisible(UiEditLock.isLocked(this));

        settingsSearchItem = menu.add(Menu.NONE, MENU_SETTINGS_SEARCH, Menu.NONE, "Search settings");
        settingsSearchItem.setIcon(android.R.drawable.ic_menu_search);
        settingsSearchItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS | MenuItem.SHOW_AS_ACTION_COLLAPSE_ACTION_VIEW);
        settingsSearchView = new SearchView(this);
        settingsSearchView.setQueryHint("Find any setting…");
        settingsSearchView.setMaxWidth(Integer.MAX_VALUE);
        settingsSearchView.setIconifiedByDefault(false);
        settingsSearchView.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            @Override public boolean onQueryTextSubmit(String query) {
                settingsSearchView.clearFocus();
                return true;
            }

            @Override public boolean onQueryTextChange(String newText) {
                if (suppressSearchCallback) return true;
                String query = newText == null ? "" : newText.trim();
                if (query.isEmpty()) exitSettingsSearch();
                else showSettingsSearch(query);
                return true;
            }
        });
        settingsSearchItem.setActionView(settingsSearchView);
        settingsSearchItem.setOnActionExpandListener(new MenuItem.OnActionExpandListener() {
            @Override public boolean onMenuItemActionExpand(MenuItem item) { return true; }
            @Override public boolean onMenuItemActionCollapse(MenuItem item) {
                exitSettingsSearch();
                return true;
            }
        });
        settingsSearchItem.expandActionView();
        settingsSearchView.clearFocus();

        MenuItem appUsageTimeline = menu.add(Menu.NONE, MENU_APP_USAGE_TIMELINE, Menu.NONE,
                "App usage timeline");
        appUsageTimeline.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);

        MenuItem appUsageToggle = menu.add(Menu.NONE, MENU_APP_USAGE_TOGGLE, Menu.NONE,
                "Track app usage (365 days)");
        appUsageToggle.setCheckable(true);
        appUsageToggle.setChecked(AppUsageTracker.isEnabled(this));
        appUsageToggle.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        return true;
    }

    private void showSettingsSearch(@NonNull String query) {
        Fragment current = getSupportFragmentManager().findFragmentByTag(ARG_SHOW_FRAGMENT);
        if (current instanceof SettingsSearchFragment) {
            ((SettingsSearchFragment) current).setQuery(query);
            return;
        }
        getSupportFragmentManager().beginTransaction()
                .replace(R.id.content_container, SettingsSearchFragment.newInstance(query), ARG_SHOW_FRAGMENT)
                .commit();
        setTitle("Search settings");
    }

    private void exitSettingsSearch() {
        Fragment current = getSupportFragmentManager().findFragmentByTag(ARG_SHOW_FRAGMENT);
        if (!(current instanceof SettingsSearchFragment)) return;
        getSupportFragmentManager().beginTransaction()
                .replace(R.id.content_container, new SettingsFragment(), ARG_SHOW_FRAGMENT)
                .commit();
        setTitle(R.string.activity_setting);
    }

    public void openSettingsSearchResult(@NonNull SettingsSearchIndex.Entry entry) {
        clearSearchWithoutNavigation();
        switch (entry.destination) {
            case BATTERY_MONITOR:
                startActivity(new Intent(this, BatteryMonitorActivity.class));
                return;
            case INDEXING_SETTINGS:
                startActivity(new Intent(this, IndexingSettingsActivity.class));
                return;
            case APP_USAGE:
                startActivity(new Intent(this, AppUsageActivity.class));
                return;
            case DATA_ACTIVITY:
                startActivity(new Intent(this, DataActivityViewerActivity.class));
                return;
            case SMART_SECTION: {
                SmartFeaturesSettingsFragment fragment = new SmartFeaturesSettingsFragment();
                Bundle args = new Bundle();
                args.putString(SmartFeaturesSettingsFragment.ARG_SECTION, entry.section);
                fragment.setArguments(args);
                replaceFromSearch(fragment, "settings-search-smart-" + entry.section, null);
                return;
            }
            case SMART_FEATURES: {
                SmartFeaturesSettingsFragment fragment = new SmartFeaturesSettingsFragment();
                replaceFromSearch(fragment, "settings-search-smart", entry.key);
                return;
            }
            case STANDARD:
            default:
                openStandardSearchResult(entry);
        }
    }

    private void openStandardSearchResult(SettingsSearchIndex.Entry entry) {
        String rootKey = entry.opensScreen ? entry.key : entry.rootKey;
        String targetKey = entry.opensScreen ? null : entry.key;

        // Search results may point at a PreferenceCategory for indexing purposes, but
        // PreferenceFragmentCompat can only inflate PreferenceScreen roots. Normalize known
        // category keys defensively so a bad/stale search index can never crash Settings.
        if ("search-providers".equals(rootKey) || "web-providers".equals(rootKey)) {
            rootKey = "providers";
        }
        SettingsFragment fragment = isSmartCategory(rootKey)
                ? new SmartCategorySettingsFragment()
                : new SettingsFragment();
        if (!TextUtils.isEmpty(rootKey)) {
            Bundle args = new Bundle();
            args.putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, rootKey);
            fragment.setArguments(args);
        }
        replaceFromSearch(fragment, "settings-search-" + (entry.key == null ? "root" : entry.key), targetKey);
    }

    private void replaceFromSearch(@NonNull Fragment fragment, @NonNull String backStackName,
                                   String targetKey) {
        getSupportFragmentManager().beginTransaction()
                .replace(R.id.content_container, fragment, ARG_SHOW_FRAGMENT)
                .addToBackStack(backStackName)
                .commit();
        getSupportFragmentManager().executePendingTransactions();

        if (targetKey == null || !(fragment instanceof PreferenceFragmentCompat)) return;
        PreferenceFragmentCompat preferenceFragment = (PreferenceFragmentCompat) fragment;
        preferenceFragment.getListView().postDelayed(() -> {
            try {
                preferenceFragment.scrollToPreference(targetKey);
                // Retry the pulse briefly because RecyclerView may still be laying out the row
                // after scrollToPreference(). This makes search -> setting navigation reliable.
                androidx.preference.Preference target = preferenceFragment.findPreference(targetKey);
                if (target != null) {
                    pulsePreferenceRow(
                            preferenceFragment.getListView(),
                            target.getTitle(),
                            0);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to scroll to searched setting: " + targetKey);
            }
        }, 80L);
    }

    private static void pulsePreferenceRow(
            androidx.recyclerview.widget.RecyclerView list,
            CharSequence targetTitle,
            int attempt) {
        if (list == null || TextUtils.isEmpty(targetTitle)) return;

        for (int i = 0; i < list.getChildCount(); i++) {
            android.view.View row = list.getChildAt(i);
            if (!rowContainsText(row, targetTitle)) continue;

            android.graphics.drawable.Drawable previous = row.getBackground();
            row.setBackgroundColor(0x5564B5F6);
            row.postDelayed(() -> row.setBackground(previous), 1800L);
            return;
        }

        if (attempt < 5) {
            list.postDelayed(() -> pulsePreferenceRow(list, targetTitle, attempt + 1), 140L);
        }
    }

    private static boolean rowContainsText(android.view.View view, CharSequence target) {
        if (view == null || TextUtils.isEmpty(target)) return false;
        if (view instanceof android.widget.TextView) {
            CharSequence text = ((android.widget.TextView) view).getText();
            return target.equals(text);
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (rowContainsText(group.getChildAt(i), target)) return true;
            }
        }
        return false;
    }

    private void clearSearchWithoutNavigation() {
        if (settingsSearchView == null) return;
        suppressSearchCallback = true;
        settingsSearchView.setQuery("", false);
        settingsSearchView.clearFocus();
        suppressSearchCallback = false;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        if (item.getItemId() == R.id.unlock_ui) {
            UiEditLock.unlock(this);
            invalidateOptionsMenu();
            Toast.makeText(this, "Launcher UI unlocked", Toast.LENGTH_SHORT).show();
            Fragment current = getSupportFragmentManager().findFragmentByTag(ARG_SHOW_FRAGMENT);
            if (current instanceof PreferenceFragmentCompat) {
                PreferenceScreen screen = ((PreferenceFragmentCompat) current).getPreferenceScreen();
                if (screen != null) UiEditLock.refresh(this, screen);
            }
            return true;
        }
        if (item.getItemId() == MENU_APP_USAGE_TIMELINE) {
            startActivity(new Intent(this, AppUsageActivity.class));
            return true;
        }
        if (item.getItemId() == MENU_APP_USAGE_TOGGLE) {
            boolean enabled = !AppUsageTracker.isEnabled(this);
            prefs.edit().putBoolean(AppUsageTracker.PREF_ENABLED, enabled).apply();
            AppUsageTracker.setEnabled(this, enabled);
            item.setChecked(enabled);
            if (enabled && !AppUsageTracker.hasUsageAccess(this)) {
                Toast.makeText(this, "Grant Usage Access so Smart S can import phone usage",
                        Toast.LENGTH_LONG).show();
                startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
            }
            return true;
        }
        if (item.getItemId() == R.id.battery_monitor) {
            startActivity(new Intent(this, BatteryMonitorActivity.class));
            return true;
        }
        if (item.getItemId() == R.id.indexing_settings) {
            startActivity(new Intent(this, IndexingSettingsActivity.class));
            return true;
        }
        if (item.getItemId() == R.id.smart_features) {
            openSmartFeaturesSettings();
            return true;
        }
        if (item.getItemId() == R.id.help) {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setData(Uri.parse("http://help.kisslauncher.com"));
            startActivity(intent);
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void openSmartFeaturesSettings() {
        Fragment current = getSupportFragmentManager().findFragmentByTag(ARG_SHOW_FRAGMENT);
        if (current instanceof SmartFeaturesSettingsFragment) return;
        getSupportFragmentManager().beginTransaction()
                .replace(R.id.content_container, new SmartFeaturesSettingsFragment(), ARG_SHOW_FRAGMENT)
                .addToBackStack("smart-features")
                .commit();
    }

    @Override
    public void onResume() {
        super.onResume();
        if(android.os.Build.VERSION.SDK_INT>=35)fr.neamar.kiss.freeform.SmartFloatingSidebar.setSettingsVisible(true);
        prefs.registerOnSharedPreferenceChangeListener(this);
        invalidateOptionsMenu();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (UiEditLock.PREF_KEY.equals(key) || AppUsageTracker.PREF_ENABLED.equals(key)) {
            invalidateOptionsMenu();
        }
        if (SETTINGS_REQUIRING_RESTART.contains(key) || SETTINGS_REQUIRING_RESTART_FOR_SETTINGS_ACTIVITY.contains(key)) {
            requireFullRestart = true;
            if (SETTINGS_REQUIRING_RESTART_FOR_SETTINGS_ACTIVITY.contains(key)) recreate();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if(android.os.Build.VERSION.SDK_INT>=35)fr.neamar.kiss.freeform.SmartFloatingSidebar.setSettingsVisible(false);
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        if (requireFullRestart) {
            prefs.edit().putBoolean("require-layout-update", true).apply();
            requireFullRestart = false;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        systemUiVisibilityHelper.onWindowFocusChanged(hasFocus);
    }

    @Override
    public boolean onSupportNavigateUp() {
        if (getSupportFragmentManager().popBackStackImmediate()) return true;
        return super.onSupportNavigateUp();
    }

    @Override
    public boolean onPreferenceStartScreen(@NonNull PreferenceFragmentCompat caller, @NonNull PreferenceScreen pref) {
        final Bundle args = new Bundle(pref.getExtras());
        String key = pref.getKey();
        if (!TextUtils.isEmpty(key)) {
            args.putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, key);
            SettingsFragment fragment = isSmartCategory(key)
                    ? new SmartCategorySettingsFragment()
                    : new SettingsFragment();
            fragment.setArguments(args);
            getSupportFragmentManager().beginTransaction()
                    .replace(R.id.content_container, fragment, ARG_SHOW_FRAGMENT)
                    .addToBackStack(key)
                    .commit();
        } else {
            Log.w(TAG, "No key set for preference screen!");
            caller.setPreferenceScreen(pref);
            setTitle(pref.getTitle());
        }
        return true;
    }

    private boolean isSmartCategory(String key) {
        return "history_category".equals(key)
                || "ui-holder".equals(key)
                || "theme-customisation".equals(key)
                || "ux-holder".equals(key)
                || "advanced".equals(key);
    }

    @Override
    public void onBackStackChanged() {
        CharSequence title = null;
        Fragment fragment = getSupportFragmentManager().findFragmentByTag(ARG_SHOW_FRAGMENT);
        if (fragment instanceof PreferenceFragmentCompat) {
            Preference preference = ((PreferenceFragmentCompat) fragment).getPreferenceScreen();
            if (preference != null) title = preference.getTitle();
        }
        if (title != null) setTitle(title);
        else setTitle(R.string.activity_setting);
    }

    @Override
    public boolean onPreferenceStartFragment(@NonNull PreferenceFragmentCompat caller, @NonNull Preference pref) {
        if (pref.getFragment() == null) {
            Log.w(TAG, "No fragment set for preference!");
            return false;
        }
        final Bundle args = pref.getExtras();
        String key = pref.getKey();
        args.putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, key);
        final Fragment fragment = getSupportFragmentManager().getFragmentFactory().instantiate(
                getClassLoader(), pref.getFragment());
        fragment.setArguments(args);
        fragment.setTargetFragment(caller, 0);
        getSupportFragmentManager().beginTransaction()
                .replace(R.id.content_container, fragment, ARG_SHOW_FRAGMENT)
                .addToBackStack(key)
                .commit();
        return true;
    }
}
