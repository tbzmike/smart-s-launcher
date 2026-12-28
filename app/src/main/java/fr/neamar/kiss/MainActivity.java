package fr.neamar.kiss;

import static android.view.HapticFeedbackConstants.LONG_PRESS;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.database.DataSetObserver;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.ContextMenu;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.View;
import android.view.ViewAnimationUtils;
import android.view.ViewGroup;
import android.util.TypedValue;
import android.widget.SeekBar;
import android.widget.TextView;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.ImageView;
import android.widget.PopupWindow;
import android.widget.RelativeLayout;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.DialogFragment;
import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import fr.neamar.kiss.adapter.RecordAdapter;
import fr.neamar.kiss.broadcast.IncomingCallHandler;
import fr.neamar.kiss.dataprovider.AppProvider;
import fr.neamar.kiss.dataprovider.simpleprovider.SearchProvider;
import fr.neamar.kiss.forwarder.ForwarderManager;
import fr.neamar.kiss.notification.NotificationAvatarSupport;
import fr.neamar.kiss.notification.NotificationListener;
import fr.neamar.kiss.pojo.SearchPojo;
import fr.neamar.kiss.result.Result;
import fr.neamar.kiss.searcher.QueryInterface;
import fr.neamar.kiss.searcher.SearchHandler;
import fr.neamar.kiss.searcher.Searcher;
import fr.neamar.kiss.searcher.SemanticHnswIndex;
import fr.neamar.kiss.ui.AnimatedListView;
import fr.neamar.kiss.update.AppUpdater;
import fr.neamar.kiss.ui.KeyboardScrollHider;
import fr.neamar.kiss.ui.HistoryDateNavigator;
import fr.neamar.kiss.ui.HomeDiscoverSwipeGesture;
import fr.neamar.kiss.ui.GoogleDiscoverLauncher;
import fr.neamar.kiss.ui.ListPopup;
import fr.neamar.kiss.ui.SearchEditText;
import fr.neamar.kiss.ui.SearchQuickActionStyle;
import fr.neamar.kiss.ui.SmartAnimationEngine;
import fr.neamar.kiss.utils.Log;
import fr.neamar.kiss.utils.PackageManagerUtils;
import fr.neamar.kiss.utils.Permission;
import fr.neamar.kiss.utils.SystemUiVisibilityHelper;
import fr.neamar.kiss.utils.TrimmingTextChangedListener;

public class MainActivity extends AppCompatActivity implements QueryInterface, KeyboardScrollHider.KeyboardHandler, View.OnTouchListener {

    public static final String START_LOAD = "fr.neamar.summon.START_LOAD";
    public static final String LOAD_OVER = "fr.neamar.summon.LOAD_OVER";
    public static final String EXTRA_NOTIFICATION_TIMELINE_ID =
            "fr.neamar.summon.extra.NOTIFICATION_TIMELINE_ID";
    public static final String EXTRA_NOTIFICATION_POSTED =
            "fr.neamar.summon.extra.NOTIFICATION_POSTED";
    public static final String REFRESH_FAVORITES = "fr.neamar.summon.REFRESH_FAVORITES";
    public static final String FLOATING_PINS_CHANGED = "fr.neamar.summon.FLOATING_PINS_CHANGED";
    public static final String FLOATING_HISTORY_CHANGED = "fr.neamar.summon.FLOATING_HISTORY_CHANGED";
    public static final String EXTRA_VISUALS_ONLY = "smart_s_visuals_only";
    public static final String EXTRA_FORCE_VISIBLE_REBIND =
            "fr.neamar.summon.extra.FORCE_VISIBLE_REBIND";

    protected static final String TAG = MainActivity.class.getSimpleName();

    /**
     * Adapter to display records
     */
    public RecordAdapter adapter;

    // One cheap gesture observer at the Activity boundary sees native List, Cards
    // and 3D Wheel alike. It never intercepts vertical scrolling or ordinary taps.
    private HomeDiscoverSwipeGesture discoverSwipeGesture;
    // A custom sideways Google-app window transition must not race with Smart S's
    // generic full-window exit animation.
    private boolean discoverSideSwipeTransition;
    private Runnable googleDiscoverLaunch = () -> {
        discoverSideSwipeTransition = true;
        if (!GoogleDiscoverLauncher.open(this)) discoverSideSwipeTransition = false;
    };

    /**
     * Store user preferences
     */
    public SharedPreferences prefs;

    /**
     * Receive events from providers
     */
    private BroadcastReceiver mReceiver;

    /**
     * View for the Search text
     */
    public SearchEditText searchEditText;
    private View searchQuickActions;
    private View searchDatabaseNowButton;
    private View searchNotificationHistoryButton;
    private int searchQuickActionSurface;
    private int contentControlAnchorId = R.id.searchEditLayout;

    /**
     * Main list view
     */
    public AnimatedListView list;
    public View listContainer;
    private HistoryDateNavigator historyDateNavigator;
    /**
     * View to display when list is empty
     */
    public View emptyListView;
    /**
     * Utility for automatically hiding the keyboard when scrolling down
     */
    public KeyboardScrollHider hider;

    /**
     * The ViewGroup that wraps the buttons at the right hand side of the searchEditText
     */
    public ViewGroup rightHandSideButtonsWrapper;
    /**
     * Menu button
     */
    public ImageView menuButton;
    /**
     * Kiss bar
     */
    public View kissBar;
    /**
     * Favorites bar. Can be either the favorites within the KISS bar,
     * or the external favorites bar (default)
     */
    public RecyclerView favoritesBar;
    /**
     * Progress bar displayed when loading
     */
    private View loaderSpinner;

    /**
     * The ViewGroup that wraps the buttons at the left hand side of the searchEditText
     */
    public ViewGroup leftHandSideButtonsWrapper;
    /**
     * Launcher button, can be clicked to display all apps
     */
    // TODO: Check what's wrong with launcherButton. It is an ImageView, but it's not visible anymore if declared as ImageView here.
    public View launcherButton;

    /**
     * Launcher button's white counterpart, which appears when launcher button is clicked
     */
    public View whiteLauncherButton;
    /**
     * "X" button to empty the search field
     */
    public ImageView clearButton;

    /**
     * SystemUiVisibility helper
     */
    private SystemUiVisibilityHelper systemUiVisibilityHelper;

    /**
     * Should keyboard be shown on focus of window?
     */
    Boolean showKeyboardOnFocus = null;

    /**
     * Is the KISS bar currently displayed?
     * (flag updated before animation is over)
     */
    private boolean isDisplayingKissBar = false;

    private PopupWindow mPopup;

    private ForwarderManager forwarderManager;
    private Permission permissionManager;
    private OnBackPressedCallback onBackPressedCallback;
    private final LauncherHomeLifecycleState homeLifecycleState =
            new LauncherHomeLifecycleState();
    private final SearchLaunchReturnState searchLaunchReturnState =
            new SearchLaunchReturnState();
    private static final int HOME_RECOVERY_MAX_ATTEMPTS = 12;
    private static final long HOME_RECOVERY_RETRY_MS = 400L;

    private boolean launcherUiResumed;
    private boolean pendingUnchangedHomeResume;
    private int appliedUiMode;
    private boolean pendingBackgroundRefresh;
    private boolean pendingBackgroundFavoriteRefresh;
    @Nullable private String pendingNotificationTargetId;
    private boolean listChangeAnimationPrepared;
    private int homeSurfaceRecoveryAttempt;
    private final Runnable homeSurfaceRecovery = this::recoverHomeSurface;

    /**
     * Called when the activity is first created.
     */
    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if(android.os.Build.VERSION.SDK_INT>=35&&Intent.ACTION_MAIN.equals(getIntent().getAction())
                &&getIntent().hasCategory(Intent.CATEGORY_HOME)){
            fr.neamar.kiss.freeform.TemporaryFloatingVisibility.restoreOnHome();
            fr.neamar.kiss.freeform.FreeformOverlayService.onHomePressed(this);
        }
        fr.neamar.kiss.utils.LauncherCrashJournal.recordEvent("Home activity created");
        appliedUiMode = getResources().getConfiguration().uiMode;

        /*
         * Initialize preferences
         */
        SharedPreferences existingPrefs = PreferenceManager.getDefaultSharedPreferences(this);
        if (existingPrefs.contains("number-of-display-elements")) {
            String legacyDisplayLimit;
            try {
                legacyDisplayLimit = existingPrefs.getString("number-of-display-elements", "20");
            } catch (ClassCastException e) {
                legacyDisplayLimit = "20";
            }
            SharedPreferences.Editor migration = existingPrefs.edit();
            boolean changed = false;
            if (!existingPrefs.contains("number-of-search-results")) {
                migration.putString("number-of-search-results", legacyDisplayLimit);
                changed = true;
            }
            if (!existingPrefs.contains("number-of-history-results")) {
                migration.putString("number-of-history-results", legacyDisplayLimit);
                changed = true;
            }
            if (changed) migration.apply();
        }
        PreferenceManager.setDefaultValues(this, R.xml.preferences, false);
        prefs = PreferenceManager.getDefaultSharedPreferences(this);

        /*
         * Initialize all forwarders
         */
        forwarderManager = new ForwarderManager(this);
        permissionManager = new Permission(this);

        /*
         * Initialize data handler and start loading providers
         */
        IntentFilter intentFilterLoad = new IntentFilter(START_LOAD);
        IntentFilter intentFilterLoadOver = new IntentFilter(LOAD_OVER);
        IntentFilter intentFilterRefresh = new IntentFilter(REFRESH_FAVORITES);
        intentFilterRefresh.addAction(FLOATING_HISTORY_CHANGED);
        intentFilterRefresh.addAction(FLOATING_PINS_CHANGED);
        mReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (FLOATING_PINS_CHANGED.equals(intent.getAction())) {
                    if (adapter != null) adapter.notifyDataSetChanged();
                    return;
                }
                if (FLOATING_HISTORY_CHANGED.equals(intent.getAction())) {
                    // A sidebar launch can succeed with no Home Activity or QueryInterface.
                    // Refresh the existing History path, not the app index or semantic engine.
                    if(!launcherUiResumed || searchEditText==null){
                        pendingBackgroundRefresh=true;
                    }else if(TextUtils.isEmpty(searchEditText.getText())&&!isViewingAllApps()){
                        prepareExplicitHistoryLaunchReorder();
                        updateSearchRecords();
                    }else{
                        // Do not clear a query which the user was typing.
                        pendingBackgroundRefresh=true;
                    }
                    return;
                }
                if (REFRESH_FAVORITES.equals(intent.getAction())) {
                    onFavoriteChange();
                    if (prefs.getBoolean("exclude-favorites-history", false)) {
                        // update search to reflect favorite change, if the "exclude favorites" option is active
                        updateSearchRecords();
                    }
                } else if (LOAD_OVER.equalsIgnoreCase(intent.getAction())) {
                    String notificationId = intent.getStringExtra(EXTRA_NOTIFICATION_TIMELINE_ID);
                    boolean notificationEvent = !TextUtils.isEmpty(notificationId);
                    boolean notificationPosted = notificationEvent
                            && intent.getBooleanExtra(EXTRA_NOTIFICATION_POSTED, false);

                    // Do not rebuild/redecorate launcher results while Android is starting an app,
                    // shortcut or notification target. Persisted provider state remains authoritative;
                    // one coalesced refresh is applied when Home owns the foreground again.
                    if (!launcherUiResumed) {
                        pendingBackgroundRefresh = true;
                        if (!notificationEvent) pendingBackgroundFavoriteRefresh = true;
                        if (notificationPosted) {
                            pendingNotificationTargetId = notificationId;
                        } else if (notificationEvent
                                && TextUtils.equals(pendingNotificationTargetId, notificationId)) {
                            pendingNotificationTargetId = null;
                        }
                        return;
                    }

                    if (notificationEvent) {
                        forwarderManager.onNotificationTimelineChanged(
                                notificationId, notificationPosted);
                        updateSearchRecords();
                        return;
                    }

                    fr.neamar.kiss.DataHandler dataHandler =
                            KissApplication.getApplication(context).getDataHandler();
                    if (!dataHandler.isAllProvidersLoaded()) {
                        // AppProvider and ShortcutsProvider often finish close together. Publishing
                        // an intermediate History for each completion caused two searches, two
                        // adapter mutations and two card rebuilds. Wait for the provider batch.
                        displayLoader(true);
                        return;
                    }

                    // Semantic vectors/HNSW are rebuilt once after a complete provider batch, on a
                    // low-priority worker. Search never pays this provider-wide indexing cost.
                    if (!intent.getBooleanExtra(EXTRA_VISUALS_ONLY, false)) {
                        SemanticHnswIndex.getInstance().scheduleRebuild(dataHandler, prefs);
                    }

                    boolean forceVisibleRebind =
                            intent.getBooleanExtra(EXTRA_FORCE_VISIBLE_REBIND, false);
                    updateSearchRecords();
                    if (forceVisibleRebind && adapter != null) {
                        adapter.notifyDataSetChanged();
                    }
                    Log.v(TAG, "All providers are done loading.");
                    displayLoader(false);
                    // Refresh favorites once after the complete provider batch, not once per loader.
                    onFavoriteChange();
                    // A provider completion can arrive after onResume's first Home request. Repair
                    // any stale empty-history or hidden-control state without requiring Force stop.
                    scheduleHomeSurfaceRecovery();
                } else if (START_LOAD.equalsIgnoreCase(intent.getAction())) {
                    // Provider starts are not data changes. Avoid rebuilding favorites while the
                    // replacement provider snapshot is still incomplete.
                    displayLoader(true);
                }
            }
        };

        this.onBackPressedCallback = new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                MainActivity.this.handleOnBackPressed();
            }
        };
        getOnBackPressedDispatcher().addCallback(onBackPressedCallback);

        ContextCompat.registerReceiver(this, mReceiver, intentFilterLoad, ContextCompat.RECEIVER_NOT_EXPORTED);
        ContextCompat.registerReceiver(this, mReceiver, intentFilterLoadOver, ContextCompat.RECEIVER_NOT_EXPORTED);
        ContextCompat.registerReceiver(this, mReceiver, intentFilterRefresh, ContextCompat.RECEIVER_NOT_EXPORTED);

        /*
         * Set the view and store all useful components
         */
        setContentView(R.layout.main);
        this.list = this.findViewById(android.R.id.list);
        this.listContainer = (View) this.list.getParent();
        this.emptyListView = this.findViewById(android.R.id.empty);
        this.kissBar = findViewById(R.id.mainKissbar);
        this.rightHandSideButtonsWrapper = findViewById(R.id.rightHandSideButtonsWrapper);
        this.menuButton = findViewById(R.id.menuButton);
        this.searchEditText = findViewById(R.id.searchEditText);
        this.loaderSpinner = findViewById(R.id.loaderBar);
        this.leftHandSideButtonsWrapper = findViewById(R.id.leftHandSideButtonsWrapper);
        this.launcherButton = findViewById(R.id.launcherButton);
        this.whiteLauncherButton = findViewById(R.id.whiteLauncherButton);
        this.clearButton = findViewById(R.id.clearButton);
        searchQuickActions = findViewById(R.id.searchQuickActions);
        searchDatabaseNowButton = findViewById(R.id.searchDatabaseNow);
        searchNotificationHistoryButton = findViewById(R.id.searchNotificationHistory);
        refreshSearchQuickActionStyle();
        searchDatabaseNowButton.setOnClickListener(v ->
                SearchHandler.getInstance().startPendingQueryNow(this));
        searchNotificationHistoryButton.setOnClickListener(v -> openNotificationHistoryForCurrentQuery());

        /*
         * Initialize components behavior
         * Note that a lot of behaviors are also initialized through the forwarderManager.onCreate() call.
         * {@code initDataHandler} must be called after {@link MainActivity#displayLoader(boolean)} and after {@link MainActivity#mReceiver} is registered.
         * If {@code dataHandler} is already existing at this point this may result in undefined behaviour.
         */
        displayLoader(true);
        KissApplication.getApplication(this).initDataHandler();

        // Add touch listener for history popup to root view
        findViewById(android.R.id.content).setOnTouchListener(this);

        // add history popup touch listener to empty view (prevents it from not working there)
        this.emptyListView.setOnTouchListener(this);

        // Create adapter for records
        this.adapter = new RecordAdapter(this, new ArrayList<>());
        this.list.setAdapter(this.adapter);
        if (this.listContainer instanceof ViewGroup) {
            this.historyDateNavigator = new HistoryDateNavigator(
                    this, this.list, this.adapter, (ViewGroup) this.listContainer);
        }

        this.list.setOnItemClickListener((parent, v, position, id) -> adapter.onClick(position, v));
        this.list.setOnItemLongClickListener((parent, v, pos, id) ->
                adapter.onListItemLongClick(pos, v));

        // Clear text content when touching the cross button
        clearButton.setOnClickListener(v -> clearSearchText());

        // Display menu
        menuButton.setOnClickListener(this::onMenuButtonClicked);

        // Display KISS menu
        launcherButton.setOnClickListener(this::onLauncherButtonClicked);
        whiteLauncherButton.setOnClickListener(this::onLauncherButtonClicked);

        // Display empty list view when having no results
        this.adapter.registerDataSetObserver(new DataSetObserver() {
            @Override
            public void onChanged() {
                super.onChanged();
                if (adapter.isEmpty()) {
                    // Display help text when no results available
                    listContainer.setVisibility(View.GONE);
                    emptyListView.setVisibility(View.VISIBLE);
                } else {
                    // Otherwise, display results
                    listContainer.setVisibility(View.VISIBLE);
                    emptyListView.setVisibility(View.GONE);
                }

                // Forwarders update/reconcile only the affected result tree. Do not recursively
                // walk the entire launcher hierarchy after every dataset publication; dynamic rows
                // are scaled once when they are created/bound.
                forwarderManager.onDataSetChanged();
                if (historyDateNavigator != null) historyDateNavigator.onDataChanged();

            }
        });

        // Listen to changes
        searchEditText.addTextChangedListener(new TrimmingTextChangedListener(true, (changedText) -> {
            if (isViewingAllApps()) {
                displayKissBar(false, false);
            }
            if (historyDateNavigator != null) historyDateNavigator.onSurfaceChanged();
            updateSearchRecords(false, changedText);
        }));

        // Fixes bug when dropping onto a textEdit widget which can cause a NPE
        // This fix should be on ALL TextEdit Widgets !!!
        // See : https://stackoverflow.com/a/23483957
        searchEditText.setOnDragListener((v, event) -> true);

        // On validate, launch first record
        searchEditText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.R.id.closeButton) {
                if (mPopup != null) {
                    mPopup.dismiss();
                    return true;
                }
                hider.fixScroll();
                return false;
            }

            if (prefs.getBoolean("always-default-web-search-on-enter", false)) {
                SearchPojo pojo = SearchProvider.getDefaultSearch(v.getText().toString(), MainActivity.this, prefs);
                if (pojo != null) {
                    Result.fromPojo(MainActivity.this, pojo).fastLaunch(MainActivity.this, null);
                }
            } else {
                adapter.onClick(adapter.getCount() - 1, v);
            }

            return true;
        });

        registerForContextMenu(menuButton);

        // When scrolling down on the list,
        // Hide the keyboard.
        this.hider = new KeyboardScrollHider(this,
                this.list,
                this.findViewById(R.id.listEdgeEffect)
        );
        this.hider.start();

        // Enable/disable phone broadcast receiver
        IncomingCallHandler.setEnabled(this, prefs.getBoolean("enable-phone-history", false));

        // Hide the "X" after the text field, instead displaying the menu button
        displayClearOnInput();

        systemUiVisibilityHelper = new SystemUiVisibilityHelper(this);

        // For devices with hardware keyboards, give focus to search field.
        if (getResources().getConfiguration().keyboard == Configuration.KEYBOARD_QWERTY || getResources().getConfiguration().keyboard == Configuration.KEYBOARD_12KEY) {
            searchEditText.requestFocus();
        }

        /*
         * Defer everything else to the forwarders
         */
        forwarderManager.onCreate();
        applyGlobalTextScale(findViewById(android.R.id.content));
    }

    /** Restrict launcher lifecycle/data broadcasts to this application package. */
    public static Intent internalBroadcast(@NonNull Context context, @NonNull String action) {
        return new Intent(action).setPackage(context.getPackageName());
    }

    @Override
    public void onCreateContextMenu(ContextMenu menu, View v, ContextMenu.ContextMenuInfo menuInfo) {
        super.onCreateContextMenu(menu, v, menuInfo);
        MenuInflater inflater = getMenuInflater();
        inflater.inflate(R.menu.menu_main, menu);
        menu.findItem(R.id.bubble_layouts).setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        menu.findItem(R.id.floating_minimize_style).setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        menu.findItem(R.id.fullscreen_minimize_style).setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        MenuItem miniatureMotion = menu.findItem(R.id.miniature_transition_animations);
        miniatureMotion.setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        if (android.os.Build.VERSION.SDK_INT >= 35)
            miniatureMotion.setChecked(fr.neamar.kiss.freeform.FullscreenBubbleService.miniatureAnimationsEnabled(this));
        MenuItem bubbles = menu.findItem(R.id.fullscreen_bubbles);
        bubbles.setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        if (android.os.Build.VERSION.SDK_INT >= 35)
            bubbles.setChecked(fr.neamar.kiss.freeform.FullscreenBubbleService.enabled(this));

        MenuItem privateSpaceItem = menu.findItem(R.id.private_space);
        if (privateSpaceItem != null) {
            UserHandle privateUser = getPrivateUser();
            if (privateUser == null) {
                privateSpaceItem.setVisible(false);
            } else if (isPrivateSpaceUnlocked(privateUser)) {
                privateSpaceItem.setTitle(R.string.lock_private_space);
            } else {
                privateSpaceItem.setTitle(R.string.unlock_private_space);
            }
        }

        forwarderManager.onCreateContextMenu(menu);
    }

    @Override
    public boolean onContextItemSelected(@NonNull MenuItem item) {
        return onOptionsItemSelected(item);
    }

    @Override
    protected void onStart() {
        super.onStart();
        forwarderManager.onStart();
    }

    /**
     * Restart if required,
     * Hide the kissbar by default
     */
    protected void onResume() {
        if (prefs.getBoolean("require-layout-update", false)) {
            super.onResume();
            Log.i(TAG, "Restarting app after setting changes");
            // Restart current activity to refresh view, since some preferences
            // may require using a new UI
            prefs.edit().putBoolean("require-layout-update", false).apply();
            this.recreate();
            return;
        }

        refreshSearchQuickActionStyle();

        // Undo any in-flight exit transform before provider, card or History work.
        // Previously the transparent root was restored only at the END of onResume,
        // producing a black frame when Home returned with Vertical Cards selected.
        View homeRoot = findViewById(android.R.id.content);
        if (homeRoot != null) {
            homeRoot.animate().cancel();
            SmartAnimationEngine.reset(homeRoot);
        }
        launcherUiResumed = true;
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            fr.neamar.kiss.freeform.FreeformOverlayService.resumeIfNeeded(this);
        }
        AppProvider.setLauncherUiVisible(true);
        fr.neamar.kiss.notification.NotificationWorkPolicy.setHomeVisible(true);
        // Resume a system-paused update only when the launcher is visibly foreground.
        AppUpdater.resumePendingDownload(this);
        fr.neamar.kiss.searcher.AppMetadataSyncScheduler.resumePending(this);
        // Settings may have changed while the launcher was paused. Synchronize input mode
        // before any later focus request can give Android IME a chance to appear.
        if (searchEditText != null) searchEditText.syncKeyboardMode();
        dismissPopup();

        if (KissApplication.getApplication(this).getDataHandler().isAllProvidersLoaded()) {
            displayLoader(false);
            if (prefs.getBoolean("semantic-search-enabled", false)
                    && prefs.getBoolean(SemanticHnswIndex.PREF_HNSW_ENABLED, true)) {
                SemanticHnswIndex.getInstance().ensureReady(
                        KissApplication.getApplication(this).getDataHandler(), prefs,
                        SemanticHnswIndex.parseDimensions(prefs));
            }
        }

        boolean resetDefaultHistoryAfterSearchLaunch =
                searchLaunchReturnState.consumeDefaultHistoryReset();
        boolean refreshDeferredBackground = pendingBackgroundRefresh;
        boolean refreshDeferredFavorites = pendingBackgroundFavoriteRefresh;
        boolean unchangedHomeResume = pendingUnchangedHomeResume
                && !resetDefaultHistoryAfterSearchLaunch && !refreshDeferredBackground
                && !refreshDeferredFavorites && adapter != null && !adapter.isEmpty()
                && TextUtils.isEmpty(searchEditText.getText())
                && SearchHandler.getInstance().getLastSearchType() == Searcher.Type.HISTORY
                && !isViewingAllApps();
        if (BuildConfig.DEBUG) Log.d(TAG, "HOME192 resume unchanged=" + unchangedHomeResume
                + " candidate=" + pendingUnchangedHomeResume + " reset=" + resetDefaultHistoryAfterSearchLaunch
                + " pendingData=" + refreshDeferredBackground + " pendingFavorites=" + refreshDeferredFavorites
                + " last=" + SearchHandler.getInstance().getLastSearchType() + " allApps=" + isViewingAllApps());
        pendingUnchangedHomeResume = false;
        String deferredNotificationTargetId = pendingNotificationTargetId;
        pendingBackgroundRefresh = false;
        pendingBackgroundFavoriteRefresh = false;
        pendingNotificationTargetId = null;
        if (!TextUtils.isEmpty(deferredNotificationTargetId)) {
            forwarderManager.onNotificationTimelineChanged(deferredNotificationTargetId, true);
        }

        // Persistent notification details are only a rendering cache. Reconcile them against
        // Android's panel without delaying the first Home frame; a changed active set requests a
        // normal refresh when the background verification completes.
        NotificationListener.reconcileActiveNotificationsAsync(this);

        // A successful launch from a query must return to the real default History tree, not a
        // visually frozen copy of the old query results. Arm the Vertical Cards renderer before
        // publishing the empty query so the QUERY -> HISTORY result set is rebuilt and bottom-pinned.
        if (resetDefaultHistoryAfterSearchLaunch) {
            forwarderManager.prepareDefaultHistoryAfterSearchLaunch();
            if (!TextUtils.isEmpty(searchEditText.getText())) {
                clearSearchText();
            }
            // A cancelled provider query can still be unwinding on the serialized search worker.
            // Do not leave its QUERY adapter visible while the authoritative History search waits
            // for that worker. Restore a safe cached/recent History snapshot immediately, refresh
            // that snapshot on the independent history-seed worker, then let the full History
            // search run on the normal serialized lane.
            SearchHandler.getInstance().restoreHomeHistory(this);
            displayClearOnInput();
            hideKeyboard();
        } else if (SearchHandler.getInstance().canKeepQuery(this, searchEditText.getText().toString())) {
            // Resume preserves stage one or the completed result; the handler resumes only
            // interrupted deep work. Never manufacture another query from lifecycle callbacks.
        } else if (unchangedHomeResume) {
            // A second HOME press on the already-visible launcher is navigation, not new data.
            // Retain the existing results/icons instead of cancelling and rescanning History.
        } else if (refreshDeferredBackground
                && SearchHandler.getInstance().getLastSearchType() != null) {
            updateSearchRecords(true, searchEditText.getText().toString());
        } else {
            updateSearchRecords(false, searchEditText.getText().toString());
        }
        if (refreshDeferredFavorites) onFavoriteChange();

        if (isViewingAllApps()) {
            displayKissBar(false);
        }

        if (!unchangedHomeResume) {
            if (adapter != null) adapter.invalidateHistoryPresentation();
            fr.neamar.kiss.ui.UniversalHistoryTimestamp.invalidatePresentation();
        }
        forwarderManager.onResume(unchangedHomeResume);
        // History time-format changes in Settings must be visible immediately on returning
        // Home, even when an unchanged Home resume intentionally skips History rescanning.
        // Reuse the existing date/time overlay and currently rendered rows; no new worker.
        if (historyDateNavigator != null) historyDateNavigator.onSurfaceChanged();
        SearchHandler.getInstance().onLauncherResumed(this);

        // Pasting shared text via intent-filter into kiss search bar
        Intent receivedIntent = getIntent();
        String receivedIntentAction = receivedIntent.getAction();
        String receivedIntentType = receivedIntent.getType();
        if (Intent.ACTION_SEND.equals(receivedIntentAction) && "text/plain".equals(receivedIntentType)) {
            hideKeyboard();
            String sharedText = receivedIntent.getStringExtra(Intent.EXTRA_TEXT);
            // making sure the shared text is not an empty string
            if (sharedText != null && !TextUtils.isEmpty(sharedText.trim())) {
                searchEditText.setText(sharedText);
            } else {
                Toast.makeText(this, R.string.shared_text_empty, Toast.LENGTH_SHORT).show();
            }
        }

        super.onResume();
        fr.neamar.kiss.update.PeriodicUpdateCheck.reconcileFromForeground(this);
        fr.neamar.kiss.update.PeriodicUpdateCheck.maybeRequestPermission(this);
        AppUpdater.maybeForegroundAutoDownload(this);
        // Restore data on HOME immediately even if Android killed the launcher process
        // and the dynamic SCREEN_ON receiver missed the transition.
        fr.neamar.kiss.power.AutoDataController.onHomeResumed(this);
        homeLifecycleState.onResumeCompleted();
        fr.neamar.kiss.utils.LauncherCrashJournal.recordEvent("Home activity resumed");
        scheduleHomeSurfaceRecovery();
        // Window animation is launcher-owned and starts only after Home has resumed.
        SmartAnimationEngine.animateWindowEnter(findViewById(android.R.id.content));
    }


    @Override
    protected void onPause() {
        pendingUnchangedHomeResume = false;
        setSearchQuickActions(false, false);
        // Do not delay external launches: animate our own decor while Android transfers focus.
        if (discoverSideSwipeTransition) {
            discoverSideSwipeTransition = false;
        } else {
            SmartAnimationEngine.animateWindowExit(findViewById(android.R.id.content));
        }
        launcherUiResumed = false;
        if (discoverSwipeGesture != null) discoverSwipeGesture.reset();
        if (searchEditText != null) searchEditText.removeCallbacks(homeSurfaceRecovery);
        homeSurfaceRecoveryAttempt = 0;
        forwarderManager.onPause();
        super.onPause();
    }

    @Override
    protected void onStop() {
        pendingUnchangedHomeResume = false;
        fr.neamar.kiss.utils.LauncherCrashJournal.recordEvent("Home activity stopped");
        AppProvider.setLauncherUiVisible(false);
        fr.neamar.kiss.notification.NotificationWorkPolicy.setHomeVisible(false);
        homeLifecycleState.onStopped();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (historyDateNavigator != null) {
            historyDateNavigator.destroy();
            historyDateNavigator = null;
        }
        super.onDestroy();
        onBackPressedCallback.remove();
        this.unregisterReceiver(this.mReceiver);
        forwarderManager.onDestroy();
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);

        // Android pauses both cases before onNewIntent(). Only a genuine trip to another
        // fullscreen activity passes through onStop(); a second Home redelivery does not.
        boolean launcherWasForeground =
                homeLifecycleState.launcherWasForegroundBeforeHomeIntent();

        // Capture search-result state before HOME clears the EditText. A completed external
        // launch may already have blanked the field while SearchHandler still owns QUERY results.
        boolean homeIntent = Intent.ACTION_MAIN.equals(intent.getAction())
                && intent.hasCategory(Intent.CATEGORY_HOME);
        pendingUnchangedHomeResume = false;
        if (homeIntent) {
            if(android.os.Build.VERSION.SDK_INT>=35){
                fr.neamar.kiss.freeform.TemporaryFloatingVisibility.restoreOnHome();
                fr.neamar.kiss.freeform.FreeformOverlayService.onHomePressed(this);
            }
            fr.neamar.kiss.utils.LauncherCrashJournal.recordEvent("Home button delivered to launcher");
            Searcher.Type lastSearchType = SearchHandler.getInstance().getLastSearchType();
            boolean searchResultsActive = !TextUtils.isEmpty(searchEditText.getText())
                    || lastSearchType == Searcher.Type.QUERY;
            pendingUnchangedHomeResume = launcherWasForeground && !searchResultsActive
                    && lastSearchType == Searcher.Type.HISTORY && !isViewingAllApps();
            if (BuildConfig.DEBUG) Log.d(TAG, "HOME192 intent foreground=" + launcherWasForeground
                    + " searchActive=" + searchResultsActive + " last=" + lastSearchType
                    + " allApps=" + isViewingAllApps());
            searchLaunchReturnState.onHomeIntent(searchResultsActive);
        } else if (BuildConfig.DEBUG) {
            Log.d(TAG, "HOME192 other intent action=" + intent.getAction()
                    + " categories=" + intent.getCategories());
        }

        //Set the intent so KISS can tell when it was launched as an assistant
        setIntent(intent);

        // singleTask routes both a Home return from another app and a second Home press here.
        // onResume() is called afterward, hiding the kissbar if any.
        // http://developer.android.com/reference/android/app/Activity.html#onNewIntent(android.content.Intent)
        // Animation can't happen in this method, since the activity is not resumed yet, so they'll happen in the onResume()
        // https://github.com/Neamar/KISS/issues/569
        if (!TextUtils.isEmpty(searchEditText.getText())) {
            Log.i(TAG, "Clearing search field");
            clearSearchText();
        }

        // Hide kissbar when coming back to kiss
        if (isViewingAllApps()) {
            displayKissBar(false);
        }

        // Close the backButton context menu
        closeContextMenu();

        // Route the exact HOME event only after clearing search/favorites state. The viewport owner
        // applies the first-return/second-press contract using launcherWasForeground.
        forwarderManager.onNewIntent(intent, launcherWasForeground);
    }

    private void scheduleHomeSurfaceRecovery() {
        if (!launcherUiResumed || searchEditText == null || isFinishing() || isDestroyed()) return;
        searchEditText.removeCallbacks(homeSurfaceRecovery);
        homeSurfaceRecoveryAttempt = 0;
        searchEditText.postOnAnimation(homeSurfaceRecovery);
    }

    /**
     * Self-heal the two Home surfaces that previously needed a Force stop or repeated HOME press:
     * the normal History result set and the bottom search controls. Recovery is bounded and
     * idempotent; SearchHandler will never restart an authoritative History worker already running.
     */
    private void recoverHomeSurface() {
        if (!launcherUiResumed || searchEditText == null || isFinishing() || isDestroyed()) return;

        fr.neamar.kiss.DataHandler dataHandler =
                KissApplication.getApplication(this).getDataHandler();
        boolean providersLoaded = dataHandler.isAllProvidersLoaded();

        if (providersLoaded) {
            displayLoader(false);
            displayClearOnInput();
        }

        boolean emptyQuery = TextUtils.isEmpty(searchEditText.getText());
        boolean adapterEmpty = adapter == null || adapter.isEmpty();
        Searcher.Type lastSearchType = SearchHandler.getInstance().getLastSearchType();

        if (HomeHistoryRecoveryPolicy.shouldRecover(
                providersLoaded,
                isViewingSearchResults(),
                isMinimalisticModeEnabled(),
                emptyQuery,
                adapterEmpty,
                lastSearchType)) {
            SearchHandler.getInstance().ensureHomeHistory(this);
        }

        homeSurfaceRecoveryAttempt++;
        boolean stillEmptyNormalHome = isViewingSearchResults()
                && !isMinimalisticModeEnabled()
                && emptyQuery
                && (adapter == null || adapter.isEmpty());

        if (homeSurfaceRecoveryAttempt < HOME_RECOVERY_MAX_ATTEMPTS
                && (!providersLoaded || stillEmptyNormalHome)) {
            searchEditText.postDelayed(homeSurfaceRecovery, HOME_RECOVERY_RETRY_MS);
        }
    }

    public void clearSearchText() {
        searchEditText.setText("");
        searchEditText.setCursorVisible(false);
    }

    private void handleOnBackPressed() {
        if (searchEditText != null && searchEditText.isBuiltInKeyboardVisible()) {
            searchEditText.hideBuiltInKeyboard();
            return;
        }
        if (mPopup != null) {
            mPopup.dismiss();
        } else if (isViewingAllApps()) {
            displayKissBar(false);
        } else if (!TextUtils.isEmpty(searchEditText.getText()) || isKissDefaultLauncher()) {
            // If no kissmenu, empty the search bar
            // (this will trigger a new event if the search bar was already empty)
            // (which means pressing back in minimalistic mode with history displayed
            // will hide history again)
            clearSearchText();
        } else {
            // close activity only when not default launcher and searchEditText is empty
            finish();
        }
    }

    @Override
    public boolean onKeyDown(int keycode, @NonNull KeyEvent e) {
        if (keycode == KeyEvent.KEYCODE_MENU) {
            // For devices with a physical menu button, we still want to display *our* contextual menu
            menuButton.showContextMenu();
            menuButton.performHapticFeedback(LONG_PRESS);
            return true;
        }
        if (!e.isSystem()) {
            searchEditText.requestFocus();
            searchEditText.dispatchKeyEvent(e);
        }
        return super.onKeyDown(keycode, e);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        if (item.getItemId() == R.id.floating_minimize_style && android.os.Build.VERSION.SDK_INT >= 35) {
            fr.neamar.kiss.freeform.FreeformMinimizeStyle.choose(this);
            return true;
        }
        if (item.getItemId() == R.id.bubble_layouts && android.os.Build.VERSION.SDK_INT >= 35) {
            fr.neamar.kiss.freeform.BubbleFolder.choose(this);
            return true;
        }
        if (item.getItemId() == R.id.miniature_transition_animations && android.os.Build.VERSION.SDK_INT >= 35) {
            boolean enabled = !fr.neamar.kiss.freeform.FullscreenBubbleService.miniatureAnimationsEnabled(this);
            fr.neamar.kiss.freeform.FullscreenBubbleService.setMiniatureAnimationsEnabled(this, enabled);
            item.setChecked(enabled);
            return true;
        }
        if (item.getItemId() == R.id.fullscreen_minimize_style && android.os.Build.VERSION.SDK_INT >= 35) {
            fr.neamar.kiss.freeform.FullscreenBubbleService.chooseStyle(this);
            return true;
        }
        if (item.getItemId() == R.id.fullscreen_bubbles && android.os.Build.VERSION.SDK_INT >= 35) {
            fr.neamar.kiss.freeform.FullscreenBubbleService.toggle(this);
            return true;
        }
        if (forwarderManager.onOptionsItemSelected(item)) {
            return true;
        }

        int itemId = item.getItemId();
        if (itemId == R.id.settings) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
            return true;
        } else if (itemId == R.id.wallpaper) {
            hideKeyboard();
            Intent intent = new Intent(Intent.ACTION_SET_WALLPAPER);
            startActivity(Intent.createChooser(intent, getString(R.string.menu_wallpaper)));
            return true;
        } else if (itemId == R.id.global_text_size) {
            showGlobalTextSizeDialog();
            return true;
        } else if (itemId == R.id.search_keyboard) {
            showSearchKeyboardDialog();
            return true;
        } else if (itemId == R.id.data_activity_viewer) {
            startActivity(new Intent(this, DataActivityViewerActivity.class));
            return true;
        } else if (itemId == R.id.update_apps_metadata) {
            boolean started = fr.neamar.kiss.searcher.AppSourceMetadataUpdater.refreshAll(
                    this,
                    KissApplication.getApplication(this).getDataHandler(),
                    prefs,
                    () -> Toast.makeText(
                            this,
                            fr.neamar.kiss.searcher.AppSourceMetadataUpdater.statusSummary(this),
                            Toast.LENGTH_LONG).show());
            Toast.makeText(this, started
                            ? "Updating descriptions for installed apps in background…"
                            : "App metadata update already running",
                    Toast.LENGTH_LONG).show();
            return true;
        } else if (itemId == R.id.load_avatars) {
            boolean started = NotificationAvatarSupport.loadHistoryAvatarsAsync(this,
                    new NotificationAvatarSupport.LoadCallback() {
                @Override public void onProgress(int scanned, int linked) {
                    if (scanned % 2000 == 0) {
                        Toast.makeText(MainActivity.this,
                                "Avatar scan: checked " + scanned + " history entries; "
                                        + linked + " pictures found", Toast.LENGTH_SHORT).show();
                    }
                }
                @Override public void onFinished(int scanned, int linked, int fresh) {
                    updateSearchRecords();
                    Toast.makeText(MainActivity.this,
                            "Avatar scan finished: checked " + scanned + " history entries. "
                                    + linked + " have photos; " + (scanned - linked)
                                    + " have no Android-accessible photo. New: " + fresh,
                            Toast.LENGTH_LONG).show();
                }
                @Override public void onFailed(int scanned, int linked) {
                    Toast.makeText(MainActivity.this,
                            "Avatar scan stopped before completion after " + scanned
                                    + " entries (" + linked + " photos). Try again.",
                            Toast.LENGTH_LONG).show();
                }
            });
            Toast.makeText(this, started
                            ? "Scanning all saved notification avatars in the background…"
                            : "Avatar scan is already running",
                    Toast.LENGTH_LONG).show();
            return true;
        } else if (itemId == R.id.preferences) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        } else if (itemId == R.id.private_space) {
            switchPrivateSpaceState();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void showSearchKeyboardDialog() {
        final boolean builtIn = searchEditText.isBuiltInKeyboardEnabled();
        final String[] choices = {"Built-in keyboard", "System keyboard"};
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Search keyboard")
                .setSingleChoiceItems(choices, builtIn ? 0 : 1, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == 0) {
                        searchEditText.useBuiltInKeyboard();
                    } else {
                        searchEditText.useSystemKeyboard(true);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static final String PREF_GLOBAL_TEXT_SIZE_PERCENT = "global-text-size-percent";
    private static final int TAG_GLOBAL_TEXT_BASELINE = 0x4b495353;
    private static final int TAG_GLOBAL_TEXT_APPLIED = 0x4b495354;

    private void showGlobalTextSizeDialog() {
        final int min = 70;
        final int max = 160;
        final int current = Math.max(min, Math.min(max, prefs.getInt(PREF_GLOBAL_TEXT_SIZE_PERCENT, 100)));
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        TextView value = new TextView(this);
        value.setText(current + "%");
        value.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        SeekBar slider = new SeekBar(this);
        slider.setMax(max - min);
        slider.setProgress(current - min);
        box.addView(value);
        box.addView(slider);
        final int[] selected = { current };
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                selected[0] = min + progress;
                value.setText(selected[0] + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Global text size")
                .setMessage("Adjust launcher text only. Icons, cards and spacing stay unchanged.")
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton("Reset", (dialog, which) -> setGlobalTextSizePercent(100))
                .setPositiveButton(android.R.string.ok, (dialog, which) -> setGlobalTextSizePercent(selected[0]))
                .show();
    }

    private void setGlobalTextSizePercent(int percent) {
        int clamped = Math.max(70, Math.min(160, percent));
        // Do not tear down and recreate the launcher when the selected value is unchanged.
        if (prefs.getInt(PREF_GLOBAL_TEXT_SIZE_PERCENT, 100) == clamped) return;
        prefs.edit().putInt(PREF_GLOBAL_TEXT_SIZE_PERCENT, clamped).apply();
        recreate();
    }

    /**
     * Scale a newly created result subtree only. This replaces the former whole-window recursive
     * traversal on every History update.
     */
    public void applyGlobalTextScaleToSubtree(View view) {
        if (view == null) return;
        int percent = Math.max(70, Math.min(160,
                prefs.getInt(PREF_GLOBAL_TEXT_SIZE_PERCENT, 100)));
        applyGlobalTextScale(view, percent / 100f);
    }

    private void applyGlobalTextScale(View view) {
        int percent = Math.max(70, Math.min(160, prefs.getInt(PREF_GLOBAL_TEXT_SIZE_PERCENT, 100)));
        applyGlobalTextScale(view, percent / 100f);
    }

    private void applyGlobalTextScale(View view, float scale) {
        if (view instanceof TextView) {
            TextView textView = (TextView) view;
            Object baseline = textView.getTag(TAG_GLOBAL_TEXT_BASELINE);
            Object applied = textView.getTag(TAG_GLOBAL_TEXT_APPLIED);
            float currentPx = textView.getTextSize();
            // Another style owner (History or XML result binding) can replace the text
            // size after the last pass. That new value becomes the baseline: never reuse
            // an obsolete baseline or compound the scale with each recycled bind.
            float basePx;
            if (baseline instanceof Float && applied instanceof Float
                    && Math.abs(currentPx - (Float) applied) <= 0.5f) {
                basePx = (Float) baseline;
            } else {
                basePx = currentPx;
                textView.setTag(TAG_GLOBAL_TEXT_BASELINE, basePx);
            }
            float targetPx = basePx * scale;
            if (Math.abs(currentPx - targetPx) > 0.5f) {
                textView.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetPx);
            }
            textView.setTag(TAG_GLOBAL_TEXT_APPLIED, targetPx);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                applyGlobalTextScale(group.getChildAt(i), scale);
            }
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        super.onCreateOptionsMenu(menu);
        MenuInflater inflater = getMenuInflater();
        inflater.inflate(R.menu.menu_main, menu);
        menu.findItem(R.id.bubble_layouts).setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        menu.findItem(R.id.floating_minimize_style).setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        menu.findItem(R.id.fullscreen_minimize_style).setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        MenuItem miniatureMotion = menu.findItem(R.id.miniature_transition_animations);
        miniatureMotion.setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        if (android.os.Build.VERSION.SDK_INT >= 35)
            miniatureMotion.setChecked(fr.neamar.kiss.freeform.FullscreenBubbleService.miniatureAnimationsEnabled(this));
        MenuItem bubbles = menu.findItem(R.id.fullscreen_bubbles);
        bubbles.setVisible(android.os.Build.VERSION.SDK_INT >= 35);
        if (android.os.Build.VERSION.SDK_INT >= 35)
            bubbles.setChecked(fr.neamar.kiss.freeform.FullscreenBubbleService.enabled(this));
        return true;
    }

    /**
     * Display menu, on short or long press.
     *
     * @param menuButton "kebab" menu (3 dots)
     */
    private void onMenuButtonClicked(View menuButton) {
        // When the kiss bar is displayed, the button can still be clicked in a few areas (due to favorite margin)
        // To fix this, we discard any click event occurring when the kissbar is displayed
        if (!isViewingSearchResults()) {
            return;
        }
        if (!forwarderManager.onMenuButtonClicked(menuButton)) {
            menuButton.showContextMenu();
            menuButton.performHapticFeedback(LONG_PRESS);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        forwarderManager.onActivityResult(requestCode, resultCode, data);
        super.onActivityResult(requestCode, resultCode, data);
    }

    private static final int ICE_BOX_PERMISSION_REQUEST = 4710;
    private Consumer<Boolean> pendingIceBoxPermission;

    /** Ask only after the user taps an Ice Box shortcut that needs defrosting. */
    public void requestIceBoxAccess(@NonNull Consumer<Boolean> completed) {
        if (pendingIceBoxPermission != null) { completed.accept(false); return; }
        pendingIceBoxPermission = completed;
        try {
            androidx.core.app.ActivityCompat.requestPermissions(this,
                    new String[]{fr.neamar.kiss.utils.IceBoxSdkBridge.PERMISSION}, ICE_BOX_PERMISSION_REQUEST);
        } catch (RuntimeException e) {
            pendingIceBoxPermission = null;
            completed.accept(false);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        permissionManager.onRequestPermissionsResult(requestCode, permissions, grantResults);
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == ICE_BOX_PERMISSION_REQUEST && pendingIceBoxPermission != null) {
            Consumer<Boolean> completed = pendingIceBoxPermission;
            pendingIceBoxPermission = null;
            completed.accept(grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        }
    }

    @Override
    public boolean onTouch(View view, MotionEvent event) {
        if (forwarderManager.onTouch(view, event)) {
            return true;
        }

        if (view.getId() == searchEditText.getId() && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            searchEditText.performClick();
        }
        return true;
    }

    /**
     * Display KISS menu
     */
    private void onLauncherButtonClicked(View launcherButton) {
        // Display or hide the kiss bar, according to current view tag (showMenu / hideMenu).
        displayKissBar(launcherButton.getTag().equals("showMenu"));
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getAction() == MotionEvent.ACTION_DOWN) {
            View v = getCurrentFocus();
            if (v instanceof SearchEditText) {
                SearchEditText edit = ((SearchEditText) v);
                Rect outR = new Rect();
                edit.getGlobalVisibleRect(outR);
                boolean isKeyboardOpen = !outR.contains((int) ev.getRawX(), (int) ev.getRawY());
                if (prefs.getBoolean("hide-keyboard", false) && isKeyboardOpen) {
                    edit.postDelayed(this::hideKeyboard, 100);
                } else {
                    edit.setCursorVisible(!isKeyboardOpen);
                }
            }
        }
        if (mPopup != null && ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            dismissPopup();
            return true;
        }
        if (discoverSwipeGesture == null) {
            discoverSwipeGesture = new HomeDiscoverSwipeGesture(
                    getResources().getDisplayMetrics().density,
                    ViewConfiguration.get(this).getScaledTouchSlop());
        }
        boolean discoverEnabledOnHome = prefs != null
                && prefs.getBoolean(HomeDiscoverSwipeGesture.PREF_KEY, false)
                && searchEditText != null && searchEditText.length() == 0
                && !isViewingAllApps()
                && mPopup == null
                && (SearchHandler.getInstance().getLastSearchType() == Searcher.Type.HISTORY
                    || SearchHandler.getInstance().getLastSearchType() == Searcher.Type.NULL);
        if (discoverSwipeGesture.observe(ev, discoverEnabledOnHome)) {
            // Cancel the child gesture before leaving Home. Never let the ListView,
            // Wheel or Card receive a stranded DOWN without an UP/CANCEL.
            MotionEvent cancel = MotionEvent.obtain(ev);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            try {
                super.dispatchTouchEvent(cancel);
            } finally {
                cancel.recycle();
            }
            googleDiscoverLaunch.run();
            return true;
        }
        return super.dispatchTouchEvent(ev);
    }

    private void displayClearOnInput() {
        Searcher.Type lastSearchType = SearchHandler.getInstance().getLastSearchType();
        if (!TextUtils.isEmpty(searchEditText.getText()) ||
                (isMinimalisticModeEnabled() && lastSearchType == Searcher.Type.HISTORY) ||
                (lastSearchType == Searcher.Type.TAGGED) ||
                (lastSearchType == Searcher.Type.UNTAGGED)) {
            clearButton.setVisibility(View.VISIBLE);
            menuButton.setVisibility(View.INVISIBLE);
        } else {
            clearButton.setVisibility(View.INVISIBLE);
            menuButton.setVisibility(View.VISIBLE);
        }
    }

    public void displayLoader(boolean display) {
        if (!display) {
            // A provider/lifecycle race can leave the launcher button VISIBLE but alpha=0 after an
            // interrupted loader transition. Repair both visibility and alpha every time loading
            // finishes; otherwise repeated HOME presses appear to "bring back" Pixel mode buttons.
            int animationDuration = getResources().getInteger(android.R.integer.config_longAnimTime);
            boolean launcherNeedsFade = launcherButton.getVisibility() != View.VISIBLE
                    || launcherButton.getAlpha() < 0.99f;

            launcherButton.animate().cancel();
            launcherButton.setVisibility(View.VISIBLE);
            if (launcherNeedsFade) {
                launcherButton.animate()
                        .alpha(1f)
                        .setDuration(animationDuration)
                        .setListener(null)
                        .start();
            } else {
                launcherButton.setAlpha(1f);
            }

            loaderSpinner.animate().cancel();
            if (loaderSpinner.getVisibility() != View.GONE || loaderSpinner.getAlpha() > 0f) {
                loaderSpinner.animate()
                        .alpha(0f)
                        .setDuration(animationDuration)
                        .setListener(new AnimatorListenerAdapter() {
                            @Override
                            public void onAnimationEnd(Animator animation) {
                                loaderSpinner.setVisibility(View.GONE);
                                loaderSpinner.animate().setListener(null);
                            }
                        })
                        .start();
            } else {
                loaderSpinner.setAlpha(0f);
                loaderSpinner.setVisibility(View.GONE);
            }
        } else {
            launcherButton.animate().cancel();
            launcherButton.setAlpha(0f);
            launcherButton.setVisibility(View.INVISIBLE);

            loaderSpinner.animate().cancel();
            loaderSpinner.animate().setListener(null);
            loaderSpinner.setAlpha(1f);
            loaderSpinner.setVisibility(View.VISIBLE);
        }
    }

    private UserHandle getPrivateUser() {
        if (android.os.Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            final LauncherApps launcher = ContextCompat.getSystemService(this, LauncherApps.class);
            assert launcher != null;

            List<UserHandle> users = launcher.getProfiles();

            for (UserHandle user : users) {
                if (PackageManagerUtils.isPrivateProfile(launcher, user)) {
                    return user;
                }
            }
        }
        return null;
    }

    private boolean isPrivateSpaceUnlocked(UserHandle privateUser) {
        if (android.os.Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            final UserManager manager = ContextCompat.getSystemService(this, UserManager.class);
            return !manager.isQuietModeEnabled(privateUser);
        }
        return false;
    }

    private void switchPrivateSpaceState() {
        if (android.os.Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            UserHandle user = getPrivateUser();
            if (user != null) {
                final UserManager manager = ContextCompat.getSystemService(this, UserManager.class);
                manager.requestQuietModeEnabled(!manager.isQuietModeEnabled(user), user);
            }
        }
    }

    private void onFavoriteChange() {
        forwarderManager.onFavoriteChange();
    }

    public void displayKissBar(boolean display) {
        this.displayKissBar(display, true);
    }

    protected void displayKissBar(boolean display, boolean clearSearchText) {
        dismissPopup();
        // get the center for the clipping circle
        ViewGroup launcherButtonWrapper = (ViewGroup) launcherButton.getParent();
        int cx = (launcherButtonWrapper.getLeft() + launcherButtonWrapper.getRight()) / 2;
        int cy = (launcherButtonWrapper.getTop() + launcherButtonWrapper.getBottom()) / 2;

        // get the final radius for the clipping circle
        int finalRadius = Math.max(kissBar.getWidth(), kissBar.getHeight());

        if (display) {
            // Display the app list
            if (!TextUtils.isEmpty(searchEditText.getText())) {
                clearSearchText();
            }
            cancelSearch();

            // Needs to be done after setting the text content to empty
            isDisplayingKissBar = true;

            updateSearchRecords(false, searchEditText.getText().toString());

            // Reveal the bar
            int animationDuration = getResources().getInteger(android.R.integer.config_shortAnimTime);

            Animator anim = ViewAnimationUtils.createCircularReveal(kissBar, cx, cy, 0, finalRadius);
            anim.setDuration(animationDuration);
            anim.start();
            kissBar.setVisibility(View.VISIBLE);

            // Display the alphabet on the scrollbar (#926)
            list.setFastScrollEnabled(true);
        } else {
            isDisplayingKissBar = false;
            // Hide the bar
            int animationDuration = getResources().getInteger(android.R.integer.config_shortAnimTime);

            try {
                Animator anim = ViewAnimationUtils.createCircularReveal(kissBar, cx, cy, finalRadius, 0);
                anim.addListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        kissBar.setVisibility(View.GONE);
                        super.onAnimationEnd(animation);
                    }
                });
                anim.setDuration(animationDuration);
                anim.start();
            } catch (IllegalStateException e) {
                // If the view hasn't been laid out yet, we can't animate it
                kissBar.setVisibility(View.GONE);
            }

            if (clearSearchText) {
                clearSearchText();
            }

            // Do not display the alphabetical scrollbar (#926)
            // They only make sense when displaying apps alphabetically, not for searching
            list.setFastScrollEnabled(false);
        }

        forwarderManager.onDisplayKissBar(display);
    }

    public void updateSearchRecords() {
        updateSearchRecords(true, searchEditText.getText().toString());
    }

    /**
     * This function gets called on query changes.
     * It will ask all the providers for data
     * This function is not called for non search-related changes! Have a look at onDataSetChanged() if that's what you're looking for :)
     *
     * @param isRefresh whether the query is refreshing the existing result, or is a completely new query
     * @param query     the query on which to search
     */
    protected void updateSearchRecords(boolean isRefresh, String query) {
        String normalizedQuery = query == null ? "" : query;

        // HARD scroll freeze: never mutate History while the user is moving it, but also never
        // lose the authoritative refresh. A single coalesced reload is replayed after idle. This is
        // especially important when the adapter is empty during resume/provider replacement.
        if (isRefresh && shouldDeferHistoryAdapterUpdate(normalizedQuery)) {
            SearchHandler.getInstance().deferHistoryUntilIdle(this, true);
            return;
        }

        if (!isRefresh) cancelSearch();
        dismissPopup();

        if (isRefresh) {
            // Refreshing (for instance app installed or uninstalled in the background, profile unlocked, ...)
            search(Searcher.Type.APPLICATION, normalizedQuery, true);
            return;
        }

        forwarderManager.updateSearchRecords(normalizedQuery);

        if (TextUtils.isEmpty(normalizedQuery)) {
            systemUiVisibilityHelper.resetScroll();
            displayClearOnInput();
        } else {
            search(Searcher.Type.QUERY, normalizedQuery, false);
        }
    }

    public boolean shouldDeferHistoryAdapterUpdate(String query) {
        boolean historyQuery = TextUtils.isEmpty(query) || "<history>".equals(query);
        return launcherUiResumed
                && historyQuery
                && SearchHandler.getInstance().getLastSearchType() == Searcher.Type.HISTORY
                && forwarderManager != null
                && forwarderManager.isHistoryScrollInProgress();
    }

    public void runWhenHistoryScrollIdle(@NonNull Runnable work) {
        if (forwarderManager == null) {
            work.run();
            return;
        }
        forwarderManager.runWhenHistoryScrollIdle(work);
    }

    public void search(@NonNull Searcher.Type type, String query, boolean isRefresh) {
        SearchHandler.getInstance().search(type, this, query, isRefresh);
        displayClearOnInput();
    }

    /** A transient action row reserves space above the dock instead of covering results or IME. */
    public void refreshSearchQuickActionStyle() {
        if (searchDatabaseNowButton == null || searchNotificationHistoryButton == null) return;
        int surface = SearchQuickActionStyle.wallpaperSurface(this);
        if (searchQuickActionSurface == surface) return;
        searchQuickActionSurface = surface;
        SearchQuickActionStyle.apply(searchDatabaseNowButton, surface);
        SearchQuickActionStyle.apply(searchNotificationHistoryButton, surface);
    }

    public void setSearchQuickActions(boolean waitingForDatabase, boolean queryActive) {
        if (searchQuickActions == null) return;
        searchDatabaseNowButton.setVisibility(waitingForDatabase && queryActive
                ? View.VISIBLE : View.GONE);
        searchNotificationHistoryButton.setVisibility(queryActive ? View.VISIBLE : View.GONE);
        searchQuickActions.setVisibility(queryActive ? View.VISIBLE : View.GONE);
        anchorMainContentAbove(queryActive ? R.id.searchQuickActions : contentControlAnchorId);
    }

    private void openNotificationHistoryForCurrentQuery() {
        String query = searchEditText == null ? "" : searchEditText.getText().toString().trim();
        if (query.isEmpty()) return;
        cancelSearch();
        hideKeyboard();
        startActivity(new Intent(this, NotificationHistoryActivity.class)
                .putExtra(NotificationHistoryActivity.EXTRA_SEARCH_QUERY, query)
                .putExtra(NotificationHistoryActivity.EXTRA_SEARCH_ALL, true));
    }

    private void cancelSearch() {
        SearchHandler.getInstance().cancelSearch();
    }

    /**
     * transcriptMode on the listView decides when to scroll back to the first item.
     * The value we have by default, TRANSCRIPT_MODE_ALWAYS_SCROLL, means that on every new search,
     * (actually, on any change to the listview's adapter items)
     * scroll is reset to the bottom, which makes sense as we want the most relevant search results
     * to be visible first (searching for "ab" after "a" should reset the scroll).
     * However, when updating an existing result set (for instance to remove a record, add a tag,
     * etc.), we don't want the scroll to be reset. When this happens, we temporarily disable
     * the scroll mode.
     * However, we need to be careful here: the PullView system we use actually relies on
     * TRANSCRIPT_MODE_ALWAYS_SCROLL being active. So we add a new message in the queue to change
     * back the transcript mode once we've rendered the change.
     * <p>
     * (why is PullView dependent on this? When you show the keyboard, no event is being dispatched
     * to our application, but if we don't reset the scroll when the keyboard appears then you
     * could be looking at an element that isn't the latest one as you start scrolling down
     * [which will hide the keyboard] and start a very ugly animation revealing items currently
     * hidden. Fairly easy to test, remove the transcript mode from the XML and the .post() here,
     * then scroll in your history, display the keyboard and scroll again on your history)
     */
    @Override
    public void temporarilyDisableTranscriptMode() {
        updateTranscriptMode(AbsListView.TRANSCRIPT_MODE_DISABLED);
        // Add a message to be processed after all current messages, to reset transcript mode to default
        list.post(() -> updateTranscriptMode(AbsListView.TRANSCRIPT_MODE_ALWAYS_SCROLL));
    }

    /**
     * Force  set transcript mode.
     * Be careful when using this, it's almost always better to use temporarilyDisableTranscriptMode()
     * unless you need to deal with the keyboard appearing for something else than a search.
     * Always make sure you call this function twice, once to disable, and once to re-enable
     *
     * @param transcriptMode new transcript mode to set on the list
     */
    @Override
    public void updateTranscriptMode(int transcriptMode) {
        list.setTranscriptMode(transcriptMode);
    }

    /**
     * Call this function when we're leaving the activity after clicking a search result
     * to clear the search list.
     * We can't use onPause(), since it may be called for a configuration change
     */
    @Override
    public void launchOccurred() {
        // We selected an item on the list,
        // now we can cleanup the filter:
        if (!TextUtils.isEmpty(searchEditText.getText())) {
            clearSearchText();
            displayClearOnInput();
            hideKeyboard();
        } else if (isViewingAllApps()) {
            displayKissBar(false);
        }
    }

    /**
     * An item already visible in History was explicitly launched. Arm the active History renderer
     * before RecordAdapter notifies the dataset change so Vertical Cards rebuilds immediately from
     * the adapter's new oldest-to-newest order instead of deferring that recency move as if it were
     * a passive background update.
     */
    public void prepareExplicitHistoryLaunchReorder() {
        if (forwarderManager != null) {
            forwarderManager.prepareExplicitHistoryLaunchReorder();
        }
    }

    /** Refresh date navigation after the existing background timestamp loader finishes. */
    public void onHistoryDateMetadataLoaded() {
        if (historyDateNavigator != null) historyDateNavigator.onDataChanged();
        if (forwarderManager != null) forwarderManager.onHistoryMetadataLoaded();
    }

    @Override
    public void externalResultLaunchStarting() {
        // Record whether this verified external transition started from a real query before the
        // delayed launch cleanup can clear the EditText while Smart S is in the background.
        searchLaunchReturnState.onExternalLaunchStarting(
                searchEditText != null && !TextUtils.isEmpty(searchEditText.getText()));
        // Capture the currently visible Vertical Cards viewport before Android begins the external
        // transition. A later history recency update must not relocate the tile the user tapped.
        forwarderManager.onExternalResultLaunchStarting();
        launcherUiResumed = false;
    }

    @Override
    public void externalResultLaunchOccurred() {
        searchLaunchReturnState.onExternalLaunchSucceeded();
        homeLifecycleState.onExternalResultLaunched();
    }

    @Override
    public void externalResultLaunchCancelled() {
        searchLaunchReturnState.onExternalLaunchCancelled();
        launcherUiResumed = true;
        forwarderManager.onExternalResultLaunchCancelled();
    }

    public void registerPopup(ListPopup popup) {
        if (mPopup == popup)
            return;
        dismissPopup();
        mPopup = popup;
        popup.setVisibilityHelper(systemUiVisibilityHelper);
        popup.setOnDismissListener(() -> MainActivity.this.mPopup = null);
        hider.fixScroll();
    }

    @Override
    public void showDialog(DialogFragment dialog) {
        final View resultLayout = findViewById(R.id.resultLayout);
        if (dialog instanceof CustomIconDialog) {
            // We assume the mResultLayout was visible
            resultLayout.setVisibility(View.GONE);
            ((CustomIconDialog) dialog).setOnDismissListener(dlg -> {
                resultLayout.setVisibility(View.VISIBLE);
                // force icon reload by searching again; is there any better way?
                updateSearchRecords();
            });
        }
        dialog.show(getSupportFragmentManager(), "dialog");
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        if (hasFocus && Build.VERSION.SDK_INT >= 35)
            fr.neamar.kiss.freeform.SmartFloatingSidebar.refreshHandle();
        super.onWindowFocusChanged(hasFocus);
        systemUiVisibilityHelper.onWindowFocusChanged(hasFocus);
        if (hasFocus && searchEditText != null) {
            searchEditText.syncKeyboardMode();
            scheduleHomeSurfaceRecovery();
        }
        if (showKeyboardOnFocus != null) {
            if (showKeyboardOnFocus) {
                showKeyboard();
            } else {
                hideKeyboard();
            }
        }
    }


    /**
     * Focus {@link #searchEditText} and show keyboard
     * <p>
     * Uses {@link WindowCompat} instead of {@link InputMethodManager} here
     * For details see <a href="https://developer.android.com/develop/ui/views/touch-and-input/keyboard-input/visibility#ShowReliably">online docu</a>.
     */
    public void showKeyboard() {
        if (!hasWindowFocus()) {
            showKeyboardOnFocus = true;
            return;
        }
        showKeyboardOnFocus = null;

        // Keyboard mode must be established before requestFocus(); otherwise Android may
        // open the system IME first and the built-in keyboard will then stack above it.
        searchEditText.syncKeyboardMode();
        if (searchEditText.requestFocus()) {
            searchEditText.setCursorVisible(true);
            if (searchEditText.isBuiltInKeyboardEnabled()) {
                searchEditText.showBuiltInKeyboard();
            } else {
                WindowCompat.getInsetsController(getWindow(), searchEditText).show(WindowInsetsCompat.Type.ime());
            }
            showHistoryWithKeyboard(true);
        }
    }

    @Override
    public void hideKeyboard() {
        showKeyboardOnFocus = null;
        searchEditText.hideBuiltInKeyboard();

        // Check if no view has focus:
        View view = this.getCurrentFocus();
        if (view != null) {
            InputMethodManager inputManager = ContextCompat.getSystemService(this, InputMethodManager.class);
            //noinspection ConstantConditions
            inputManager.hideSoftInputFromWindow(view.getWindowToken(), InputMethodManager.HIDE_NOT_ALWAYS);
        }

        dismissPopup();

        if (view == searchEditText) {
            searchEditText.setCursorVisible(false);
            searchEditText.clearFocus();
        }
    }

    @Override
    public void hideKeyboardOnScroll() {
        // The launcher-owned keyboard is part of Smart S layout, not a transient IME.
        // Scrolling search results must not collapse it. System IMEs retain the legacy
        // scroll-to-hide behavior.
        if (searchEditText != null && searchEditText.isBuiltInKeyboardVisible()) {
            return;
        }
        hideKeyboard();
    }

    @Override
    public void applyScrollSystemUi() {
        systemUiVisibilityHelper.applyScrollSystemUi();
    }

    /**
     * Check if history / search or app list is visible
     *
     * @return true of history, false on app list
     */
    public boolean isViewingSearchResults() {
        return !isDisplayingKissBar;
    }

    public boolean isViewingAllApps() {
        return isDisplayingKissBar;
    }

    public void beforeListChange() {
        // Query results can publish several times in quick succession as providers finish.
        // Animate none of those publications: show them immediately instead of spending a frame
        // capturing child positions and running move animations.
        Searcher.Type visibleType = SearchHandler.getInstance().getLastSearchType();
        boolean continuouslyChangingSurface = visibleType == Searcher.Type.QUERY
                || visibleType == Searcher.Type.HISTORY;
        // History recency/notification/provider changes can arrive close to a user fling. Do not
        // animate those dataset mutations: item property animations keep consuming render frames
        // after the dataset is already correct and make the next scroll gesture stutter.
        listChangeAnimationPrepared = list != null
                && !continuouslyChangingSurface
                && (forwarderManager == null || !forwarderManager.isHistoryScrollInProgress());
        if (listChangeAnimationPrepared) list.prepareChangeAnim();
    }

    public void afterListChange() {
        if (listChangeAnimationPrepared) list.animateChange();
        listChangeAnimationPrepared = false;

        // Search launch targets (apps and shortcuts) are intentionally ranked at the bottom.
        // Anchor every QUERY publication to that band. Do NOT consult ScrollIdleGate here:
        // notifyDataSetChanged()/keyboard relayout itself can trigger onScrollChanged(), which made
        // isScrollInProgress() briefly true and caused the old 3.30.133 anchor to be skipped.
        // The second frame pin survives the ListView/IME layout pass without adding smooth-scroll
        // animation or background work.
        if (list != null
                && adapter != null
                && adapter.getCount() > 0
                && SearchHandler.getInstance().getLastSearchType() == Searcher.Type.QUERY
                && searchEditText != null
                && !TextUtils.isEmpty(searchEditText.getText())) {
            final String anchoredQuery = searchEditText.getText().toString();
            list.post(() -> anchorQueryResultsToBottom(anchoredQuery, true));
        }
    }

    private void anchorQueryResultsToBottom(@NonNull String anchoredQuery,
                                            boolean pinAgainNextFrame) {
        if (list == null || adapter == null || adapter.getCount() <= 0
                || SearchHandler.getInstance().getLastSearchType() != Searcher.Type.QUERY
                || searchEditText == null
                || TextUtils.isEmpty(searchEditText.getText())
                || !TextUtils.equals(anchoredQuery, searchEditText.getText().toString())) {
            return;
        }

        // QUERY is the one mode where the useful app/shortcut band is deliberately last.
        list.setTranscriptMode(AbsListView.TRANSCRIPT_MODE_ALWAYS_SCROLL);
        list.setSelection(adapter.getCount() - 1);

        if (pinAgainNextFrame) {
            list.postOnAnimation(() -> anchorQueryResultsToBottom(anchoredQuery, false));
        }
    }

    public void dismissPopup() {
        if (mPopup != null) {
            mPopup.dismiss();
        }
    }

    public void showMatchingTags(String tag) {
        search(Searcher.Type.TAGGED, tag, false);
    }

    public void showUntagged() {
        search(Searcher.Type.UNTAGGED, null, false);
    }

    public void showHistory() {
        search(Searcher.Type.HISTORY, null, false);
    }

    public boolean isKissDefaultLauncher() {
        String homePackage;
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_HOME);
            PackageManager pm = getPackageManager();
            final ResolveInfo mInfo = pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY);
            homePackage = mInfo.activityInfo.packageName;
        } catch (Exception e) {
            homePackage = "unknown";
        }

        return homePackage.equals(this.getPackageName());
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        fr.neamar.kiss.utils.LauncherCrashJournal.recordEvent(
                "Home configuration changed, orientation=" + newConfig.orientation);
        if (newConfig.uiMode != appliedUiMode) {
            // A real theme change still needs a fresh resource/theme inflation.
            appliedUiMode = newConfig.uiMode;
            recreate();
            return;
        }
        // Layouts are responsive and have no landscape-only variants. Reflow the existing view
        // tree so rotation keeps its results, icons, search text and current History position.
        forwarderManager.onConfigurationChanged(newConfig);
        if (searchEditText != null) searchEditText.syncKeyboardMode();
        refreshSearchQuickActionStyle();
        View content = findViewById(android.R.id.content);
        if (content != null) content.requestLayout();
        Log.d(TAG, "Home configuration reflowed, orientation=" + newConfig.orientation);
    }

    public void setFavoritesBarVisible(boolean isVisible) {
        boolean showFavorites = isVisible
                && (favoritesBar.getAdapter() == null
                || favoritesBar.getAdapter().getItemCount() > 0);
        boolean externalFavoritesVisible = showFavorites
                && favoritesBar.getId() == R.id.externalFavoriteBar;

        // A RelativeLayout ABOVE rule targeting a GONE view does not reserve a dependable result
        // viewport. Anchor the actual root-level content host to whichever bottom control is real:
        // external favorites in normal history, or the search bar when favorites are hidden or
        // embedded inside the KISS bar. Walking to the root-level ancestor also covers Flexible
        // Workspace, which reparents resultLayout.
        contentControlAnchorId = externalFavoritesVisible
                ? R.id.externalFavoriteBar : R.id.searchEditLayout;
        anchorMainContentAbove(searchQuickActions != null
                && searchQuickActions.getVisibility() == View.VISIBLE
                ? R.id.searchQuickActions : contentControlAnchorId);
        favoritesBar.setVisibility(showFavorites ? View.VISIBLE : View.GONE);
    }

    private void anchorMainContentAbove(int anchorId) {
        View searchBar = findViewById(R.id.searchEditLayout);
        if (!(searchBar.getParent() instanceof RelativeLayout)) return;
        RelativeLayout root = (RelativeLayout) searchBar.getParent();
        anchorDirectRootChild(findViewById(R.id.resultLayout), root, anchorId);
        anchorDirectRootChild(findViewById(android.R.id.empty), root, anchorId);
    }

    private static void anchorDirectRootChild(@Nullable View content,
                                              RelativeLayout root,
                                              int anchorId) {
        if (content == null) return;
        View directChild = content;
        while (directChild.getParent() instanceof View && directChild.getParent() != root) {
            directChild = (View) directChild.getParent();
        }
        if (directChild.getParent() != root
                || !(directChild.getLayoutParams() instanceof RelativeLayout.LayoutParams)) {
            return;
        }

        RelativeLayout.LayoutParams params =
                (RelativeLayout.LayoutParams) directChild.getLayoutParams();
        if (params.getRules()[RelativeLayout.ABOVE] == anchorId) return;
        params.addRule(RelativeLayout.ABOVE, anchorId);
        directChild.setLayoutParams(params);
    }

    public void onKeyboardVisibilityChanged(boolean keyboardIsVisible) {
        systemUiVisibilityHelper.onKeyboardVisibilityChanged(keyboardIsVisible);
        showHistoryWithKeyboard(keyboardIsVisible);
    }

    private void showHistoryWithKeyboard(boolean keyboardIsVisible) {
        if (isMinimalisticModeEnabled() && prefs.getBoolean("history-onkeyboard", false) &&
                isViewingSearchResults() && TextUtils.isEmpty(searchEditText.getText())) {
            if (keyboardIsVisible) {
                if (adapter == null || adapter.isEmpty()) {
                    showHistory();
                }
            } else {
                // we never want this triggered because the keyboard scroller did it
                if (adapter != null && !adapter.isEmpty() && !hider.isScrolled()) {
                    // reset edittext (hide history)
                    clearSearchText();
                }
            }
        }
    }

    private boolean isMinimalisticModeEnabled() {
        return prefs.getBoolean("history-hide", false);
    }
}
