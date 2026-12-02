package fr.neamar.kiss.result;

import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherApps;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.UserManager;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import fr.neamar.kiss.AppUsageActivity;
import fr.neamar.kiss.IconsHandler;
import fr.neamar.kiss.KissApplication;
import fr.neamar.kiss.R;
import fr.neamar.kiss.UIColors;
import fr.neamar.kiss.adapter.RecordAdapter;
import fr.neamar.kiss.icons.IconPack;
import fr.neamar.kiss.notification.NotificationListener;
import fr.neamar.kiss.pojo.AppPojo;
import fr.neamar.kiss.ui.ListPopup;
import fr.neamar.kiss.ui.TileLaunchCounter;
import fr.neamar.kiss.utils.AppIconMemoryCache;
import fr.neamar.kiss.utils.AppLaunchUtils;
import fr.neamar.kiss.utils.FrozenAppPreferences;
import fr.neamar.kiss.utils.Log;
import fr.neamar.kiss.utils.PackageManagerUtils;
import fr.neamar.kiss.utils.fuzzy.FuzzyScore;

public class AppResult extends ResultWithTags<AppPojo> {
    private static final String TAG = AppResult.class.getSimpleName();
    private static final ColorFilter FROZEN_ICON_FILTER;

    static {
        ColorMatrix matrix = new ColorMatrix();
        matrix.setSaturation(0f);
        FROZEN_ICON_FILTER = new ColorMatrixColorFilter(matrix);
    }

    private static final String FLOATING_PIN = " 📌";

    private volatile Drawable icon = null;
    private boolean launchSucceeded = true;
    private boolean launchPending;
    private boolean freeformPending;
    // Shared across recycled Result instances and the sidebar, scoped to an exact activity/profile.
    private static final java.util.Set<String> FREEFORM_PENDING = new java.util.HashSet<>();

    AppResult(@NonNull AppPojo pojo) { super(pojo); }

    @NonNull
    @Override
    public View display(final Context context, View view, @NonNull ViewGroup parent, FuzzyScore fuzzyScore) {
        if (view == null) view = inflateFromId(context, R.layout.item_app, parent);

        TextView appName = view.findViewById(R.id.item_app_name);
        displayHighlighted(pojo.normalizedName, pojo.getName(), fuzzyScore, appName, context);
        appName.setTag(R.id.floating_launch_pin_binding, pojo.getHistoryId());
        if (fr.neamar.kiss.freeform.SmartLaunchMemory.shouldFloat(context,pojo.getHistoryId()))
            appName.append(FLOATING_PIN);

        TextView tagsView = view.findViewById(R.id.item_app_tag);
        displayTags(context, fuzzyScore, tagsView);

        ImageView appIcon = view.findViewById(R.id.item_app_icon);
        if (!isHideIcons(context)) {
            restoreWarmIcon(context);
            this.setAsyncDrawable(appIcon);
            applyFrozenIconFilter(appIcon);
        } else {
            appIcon.setImageDrawable(null);
            appIcon.clearColorFilter();
        }

        if (isNativeListScrolling(parent)) {
            // Notification lookups are not required to keep the row scrollable. Do not ask the
            // notification listener, read expanded text, create click listeners, or mutate the
            // notification sub-tree during a fling. Reset recycled notification chrome to a cheap
            // neutral state so an app can never inherit another app's message/dot.
            View notificationRow = view.findViewById(R.id.item_notification_row);
            if (notificationRow != null) notificationRow.setVisibility(View.GONE);
            ImageView notificationDot = view.findViewById(R.id.item_notification_dot);
            if (notificationDot != null) notificationDot.setVisibility(View.GONE);
            return view;
        }

        displayNotificationDot(context, view, false);
        displayNotificationMessage(context, view);
        return view;
    }

    @Override
    public void inflateFavorite(@NonNull Context context, @NonNull View favoriteView) {
        restoreWarmIcon(context);
        super.inflateFavorite(context, favoriteView);
        ImageView favoriteIcon = favoriteView.findViewById(R.id.favorite);
        applyFrozenIconFilter(favoriteIcon);
        displayNotificationDot(context, favoriteView, true);
    }

    /**
     * Frozen state is a property of the visible icon only. The cached Drawable remains full-color
     * so card/tile accent extraction and glass/3D backgrounds continue using the app's real colors.
     */
    private void applyFrozenIconFilter(@Nullable ImageView imageView) {
        if (imageView == null) return;
        boolean greyFrozen = FrozenAppPreferences.grey(imageView.getContext());
        if (pojo.isDisabled() && greyFrozen) imageView.setColorFilter(FROZEN_ICON_FILTER);
        else imageView.clearColorFilter();
    }

    private void displayNotificationDot(Context context, View view, boolean isFavorite) {
        String packageKey = getPackageKey();
        ImageView notificationView = view.findViewById(R.id.item_notification_dot);
        if (notificationView == null) return;
        notificationView.setVisibility(
                NotificationListener.hasActiveNotificationGroup(context, packageKey)
                        ? View.VISIBLE : View.GONE);
        notificationView.setTag(packageKey);
        notificationView.setColorFilter(UIColors.getNotificationDotColor(context, isFavorite));
    }

    private void displayNotificationMessage(Context context, View view) {
        View row = view.findViewById(R.id.item_notification_row);
        TextView text = view.findViewById(R.id.item_notification_text);
        TextView appName = view.findViewById(R.id.item_app_name);
        View markRead = view.findViewById(R.id.item_notification_read);
        if (row == null || text == null || markRead == null) return;

        String packageKey = getPackageKey();
        String message = NotificationListener.getLatestMessage(context, packageKey);
        if (message == null || message.trim().isEmpty()) {
            row.setVisibility(View.GONE);
            row.setOnClickListener(null);
            text.setOnClickListener(null);
            if (appName != null) appName.setOnClickListener(null);
            markRead.setOnClickListener(null);
            return;
        }

        text.setText(message);
        row.setVisibility(View.VISIBLE);
        View.OnClickListener exactNotificationClick = v -> {
            java.util.List<NotificationListener.NotificationSnapshot> active =
                    NotificationListener.getGroupNotifications(context, packageKey);
            if (!active.isEmpty()) {
                NotificationListener.NotificationSnapshot latest = active.get(0);
                TileLaunchCounter.recordNotification(context, latest.id, latest.postTime);
            }
            if (!NotificationListener.openLatestNotification(context, packageKey)
                    && !AppLaunchUtils.launchPackage(context, pojo.packageName)) {
                Toast.makeText(context,
                        "No exact notification destination is available and the app could not be opened.",
                        Toast.LENGTH_SHORT).show();
            }
        };
        row.setOnClickListener(exactNotificationClick);
        text.setOnClickListener(exactNotificationClick);
        if (appName != null) appName.setOnClickListener(exactNotificationClick);

        markRead.setOnClickListener(v -> {
            if (NotificationListener.markGroupRead(context, packageKey)) {
                row.setVisibility(View.GONE);
                ImageView dot = view.findViewById(R.id.item_notification_dot);
                if (dot != null) dot.setVisibility(View.GONE);
            } else {
                Toast.makeText(context, "Unable to mark notification as read", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private String getPackageKey() { return pojo.getPackageKey(); }

    private boolean refreshLiveDisabledState(Context context) {
        if (!FrozenAppPreferences.detect(context)) {
            pojo.setDisabled(false);
            return false;
        }
        // Live verification is reserved for user actions; rendering trusts provider state.
        boolean enabled = AppLaunchUtils.isActivityEnabledNow(context, getClassName());
        pojo.setDisabled(!enabled);
        return !enabled;
    }

    @Override
    protected void buildPopupMenu(Context context, ArrayAdapter<ListPopup.Item> adapter) {
        refreshLiveDisabledState(context);
        super.buildPopupMenu(context, adapter);
        if (Build.VERSION.SDK_INT >= 24 && pojo.userHandle.isCurrentUser()) {
            adapter.add(new ListPopup.Item(context, R.string.menu_app_freeform));
            if (fr.neamar.kiss.freeform.SmartLaunchMemory.pinned(context,pojo.getHistoryId()))
                adapter.add(new ListPopup.Item(context, R.string.menu_clear_launch_method));
            adapter.add(new ListPopup.Item(context, R.string.menu_clear_all_floating_pins));
        }
        adapter.add(new ListPopup.Item(context, R.string.menu_app_usage_history));
        adapter.add(new ListPopup.Item(context, R.string.menu_exclude));
        adapter.add(new ListPopup.Item(context, R.string.menu_app_rename));
        if (!pojo.isDisabled()) adapter.add(new ListPopup.Item(context, R.string.menu_app_details));
        adapter.add(new ListPopup.Item(context, R.string.menu_app_store));

        boolean uninstallDisabled = pojo.isDisabled();
        if (!uninstallDisabled) {
            ApplicationInfo ai = PackageManagerUtils.getApplicationInfo(context, pojo.packageName, pojo.userHandle);
            uninstallDisabled = ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        }
        if (!uninstallDisabled) {
            UserManager userManager = ContextCompat.getSystemService(context, UserManager.class);
            if (userManager != null) {
                Bundle restrictions = userManager.getUserRestrictions(pojo.userHandle.getRealHandle());
                uninstallDisabled = restrictions.getBoolean(UserManager.DISALLOW_APPS_CONTROL, false)
                        || restrictions.getBoolean(UserManager.DISALLOW_UNINSTALL_APPS, false);
            }
        }
        if (!uninstallDisabled) adapter.add(new ListPopup.Item(context, R.string.menu_app_uninstall));
        if (KissApplication.getApplication(context).getRootHandler().isRootActivated()
                && KissApplication.getApplication(context).getRootHandler().isRootAvailable()) {
            adapter.add(new ListPopup.Item(context, R.string.menu_app_hibernate));
        }
    }

    @Override
    protected boolean popupMenuClickHandler(final Context context, final RecordAdapter parent, int stringId, View parentView) {
        if (stringId == R.string.menu_app_freeform) {
            launchFreeform(context, parentView);
            return true;
        }
        if (stringId == R.string.menu_clear_launch_method) {
            clearLaunchMethod(context,parentView);
            parent.notifyDataSetChanged();
            return true;
        }
        if (stringId == R.string.menu_clear_all_floating_pins) {
            fr.neamar.kiss.freeform.SmartLaunchMemory.clearAll(context);
            parent.notifyDataSetChanged();
            return true;
        }
        if (stringId == R.string.menu_app_usage_history) {
            AppUsageActivity.openForPackage(context, pojo.packageName, pojo.getName());
            return true;
        }
        if (stringId == R.string.menu_app_details) { launchAppDetails(context); return true; }
        if (stringId == R.string.menu_app_store) { launchAppStore(context); return true; }
        if (stringId == R.string.menu_app_uninstall) { launchUninstall(context); return true; }
        if (stringId == R.string.menu_app_hibernate) { hibernate(context); return true; }
        if (stringId == R.string.menu_exclude) {
            final int EXCLUDE_HISTORY_ID = 0;
            final int EXCLUDE_KISS_ID = 1;
            PopupMenu popupExcludeMenu = new PopupMenu(context, parentView);
            popupExcludeMenu.getMenu().add(EXCLUDE_HISTORY_ID, Menu.NONE, Menu.NONE, R.string.menu_exclude_history);
            popupExcludeMenu.getMenu().add(EXCLUDE_KISS_ID, Menu.NONE, Menu.NONE, R.string.menu_exclude_kiss);
            popupExcludeMenu.setOnMenuItemClickListener(item -> {
                if (item.getGroupId() == EXCLUDE_HISTORY_ID) { excludeFromHistory(context, pojo); return true; }
                if (item.getGroupId() == EXCLUDE_KISS_ID) { excludeFromKiss(context, pojo, parent); return true; }
                return true;
            });
            popupExcludeMenu.show();
            return true;
        }
        if (stringId == R.string.menu_app_rename) { launchRenameDialog(context, parent, pojo); return true; }
        return super.popupMenuClickHandler(context, parent, stringId, parentView);
    }

    /** Read-only app actions remain available with the launcher editing lock enabled. */
    @Override public boolean showLockedFreeform(Context context, @Nullable View anchor) {
        if (Build.VERSION.SDK_INT < 24 || !pojo.userHandle.isCurrentUser()) return false;
        boolean pinned=fr.neamar.kiss.freeform.SmartLaunchMemory.pinned(context,pojo.getHistoryId());
        Runnable clear=pinned?()->clearLaunchMethod(context,anchor):null;
        if (fr.neamar.kiss.ui.RichNotificationHistoryDialog.showLatest(
                context, pojo.packageName, () -> launchFreeform(context, anchor),clear)) return true;
        new AlertDialog.Builder(context)
                .setTitle(pojo.getName())
                .setItems(pinned?new CharSequence[]{context.getString(R.string.menu_app_freeform),
                        context.getString(R.string.menu_clear_launch_method)}
                        :new CharSequence[]{context.getString(R.string.menu_app_freeform)},
                        (dialog, which) -> {if(which==0)launchFreeform(context, anchor);else clearLaunchMethod(context,anchor);})
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        return true;
    }

    private void clearLaunchMethod(Context context,@Nullable View view){
        fr.neamar.kiss.freeform.SmartLaunchMemory.clear(context,pojo.getHistoryId());
        if (view != null) {
            TextView title = view.findViewById(R.id.item_app_name);
            if (title != null && pojo.getHistoryId().equals(title.getTag(R.id.floating_launch_pin_binding))
                    && title.getText().toString().endsWith(FLOATING_PIN)) {
                title.setText(title.getText().subSequence(0, title.length() - FLOATING_PIN.length()));
            }
        }
        fr.neamar.kiss.freeform.SmartLaunchMemory.notifyPinsChanged(context);
    }

    boolean launchRemembered(Context context,View view,@Nullable fr.neamar.kiss.searcher.QueryInterface owner){
        synchronized(FREEFORM_PENDING){if(FREEFORM_PENDING.contains(pojo.getHistoryId()))return true;}
        if(!fr.neamar.kiss.freeform.SmartLaunchMemory.shouldFloat(context,pojo.getHistoryId()))return false;
        launchFreeform(context,view,false,owner);
        return true;
    }

    /** Sidebar uses the same history and launch-memory path as an explicit floating launch. */
    public void launchFromSidebar(Context context){
        if(Build.VERSION.SDK_INT<35 || !android.provider.Settings.canDrawOverlays(context)){
            Toast.makeText(context,R.string.freeform_permission_retry,Toast.LENGTH_LONG).show();return;
        }
        launchFreeformInternal(context,null,true,true,null,true);
    }

    void launchFreeform(Context context, @Nullable View view) {
        launchFreeform(context,view,true,null);
    }

    private void launchFreeform(Context context,@Nullable View view,boolean remember,
            @Nullable fr.neamar.kiss.searcher.QueryInterface owner) {
        if (freeformPending) return;
        if (Build.VERSION.SDK_INT >= 35
                && !android.provider.Settings.canDrawOverlays(context)
                && KissApplication.getApplication(context).getRootHandler().isRootActivated()) {
            fr.neamar.kiss.freeform.FreeformOverlayService.askPermission(context,
                    () -> launchFreeformInternal(context, view, false,remember,owner,false));
            return;
        }
        launchFreeformInternal(context, view, Build.VERSION.SDK_INT >= 35,remember,owner,false);
    }

    private void launchFreeformInternal(Context context, @Nullable View view, boolean managed,boolean remember,
            @Nullable fr.neamar.kiss.searcher.QueryInterface owner,boolean sidebar) {
        if (freeformPending) return;
        if (Build.VERSION.SDK_INT < 24 || !pojo.userHandle.isCurrentUser()) return;
        if (!KissApplication.getApplication(context).getRootHandler().isRootActivated()) {
            Toast.makeText(context, R.string.freeform_root_required, Toast.LENGTH_LONG).show();
            return;
        }
        boolean explicitSidebar=sidebar||fr.neamar.kiss.freeform.SmartLaunchMemory.sidebarPinned(context,pojo.getHistoryId());
        boolean frozen = !AppLaunchUtils.isActivityEnabledNow(context, getClassName());
        if (frozen && !explicitSidebar && !FrozenAppPreferences.autoEnable(context)) {
            Toast.makeText(context, R.string.freeform_frozen, Toast.LENGTH_LONG).show();
            return;
        }
        synchronized(FREEFORM_PENDING){if(!FREEFORM_PENDING.add(pojo.getHistoryId()))return;}
        freeformPending = true;
        // Acquire the managed service while the explicit launch surface is still visible,
        // before a frozen app's asynchronous enable or the sidebar's automatic dismissal.
        boolean prepared=managed&&Build.VERSION.SDK_INT>=35;
        if(prepared&&!fr.neamar.kiss.freeform.FreeformOverlayService.prepare(context)){
            finishFreeformRequest();
            Toast.makeText(context,R.string.freeform_control_failed,Toast.LENGTH_LONG).show();
            return;
        }
        // Close only the launcher's own search keyboard, never an external application's IME.
        if(context instanceof fr.neamar.kiss.MainActivity)
            ((fr.neamar.kiss.MainActivity)context).hideKeyboard();
        if (frozen) {
            AppLaunchUtils.ensurePackageEnabledAsync(context, pojo.packageName, getClassName(),
                    !sidebar, explicitSidebar, enabled -> {
                        if (!enabled) {
                            if(prepared)fr.neamar.kiss.freeform.FreeformOverlayService.cancelPreparedOpen();
                            finishFreeformRequest();
                            android.util.Log.w("SmartSidebarLaunch","Enable failed for "+pojo.packageName);
                            Toast.makeText(context, R.string.freeform_failed, Toast.LENGTH_LONG).show();
                            return;
                        }
                        startFreeformOnWorker(context, view, true, managed,remember,owner,sidebar);
                    });
        } else {
            startFreeformOnWorker(context, view, false, managed,remember,owner,sidebar);
        }
    }

    private void finishFreeformRequest(){
        freeformPending=false;
        synchronized(FREEFORM_PENDING){FREEFORM_PENDING.remove(pojo.getHistoryId());}
    }

    private void startFreeformOnWorker(Context context, @Nullable View view, boolean wasFrozen, boolean managed,
            boolean remember,@Nullable fr.neamar.kiss.searcher.QueryInterface owner,boolean sidebar) {
        // Managed preparation was already acquired at the original user tap.
        Context appContext = context.getApplicationContext();
        ComponentName component = getClassName();
        int userId = android.os.Process.myUid() / 100000;
        new Thread(() -> {
            int outcome = 0;
            ComponentName target = component;
            if (sidebar && !AppLaunchUtils.isActivityEnabledNow(appContext, target)) {
                // A previously frozen package may have changed its launcher activity.
                // Resolve a genuine enabled launcher component, never a fullscreen fallback.
                Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(pojo.packageName);
                for (android.content.pm.ResolveInfo candidate : appContext.getPackageManager().queryIntentActivities(launcher, 0)) {
                    if (candidate.activityInfo == null || !candidate.activityInfo.exported) continue;
                    ComponentName resolved = new ComponentName(candidate.activityInfo.packageName, candidate.activityInfo.name);
                    if (AppLaunchUtils.isActivityEnabledNow(appContext, resolved)) {
                        target = resolved;
                        break;
                    }
                }
            }
            if (sidebar && !AppLaunchUtils.isActivityEnabledNow(appContext, target)) {
                if (managed && Build.VERSION.SDK_INT >= 35)
                    fr.neamar.kiss.freeform.FreeformOverlayService.cancelPreparedOpen();
            } else if (Build.VERSION.SDK_INT >= 35) {
                outcome = managed
                        ? fr.neamar.kiss.freeform.FreeformOverlayService.openManaged(appContext, target)
                        : fr.neamar.kiss.freeform.FreeformOverlayService.openBasic(appContext, target);
            } else if (KissApplication.getApplication(appContext).getRootHandler()
                    .launchFreeform(component.getPackageName(), component.getClassName(), userId)) {
                outcome = 2; // Explicit basic launch: request accepted, controls not verified.
            }
            final int result = outcome;
            boolean accepted = result > 0 && (!sidebar || result == 1);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                finishFreeformRequest();
                if (wasFrozen) {
                    pojo.setDisabled(false);
                    clearVisibleDisabledFilter(view);
                    clearIcon();
                    AppLaunchUtils.refreshLauncherAfterEnable(context, pojo.packageName);
                }
                if (accepted) {
                    markLaunchSucceeded(wasFrozen, view);
                    rememberSuccessfulHistoryTarget(context);
                    boolean historyAllowed=!PreferenceManager.getDefaultSharedPreferences(context)
                            .getBoolean("freeze-history",false)
                            && !KissApplication.getApplication(context).getDataHandler().getExcludedFromHistory().contains(pojo.getHistoryId());
                    if(remember && result==1 && (historyAllowed || sidebar)){
                        if(sidebar)fr.neamar.kiss.freeform.SmartLaunchMemory.rememberSidebar(context,pojo.getHistoryId());
                        else fr.neamar.kiss.freeform.SmartLaunchMemory.remember(context,pojo.getHistoryId());
                        if(view!=null && fr.neamar.kiss.freeform.SmartLaunchMemory.shouldFloat(context,pojo.getHistoryId())){
                            TextView title=view.findViewById(R.id.item_app_name);
                            if(title!=null && title.getText().toString().equals(pojo.getName()))title.append(FLOATING_PIN);
                        }
                    }
                    recordLaunch(context, owner);
                    if(historyAllowed)context.sendBroadcast(new Intent(fr.neamar.kiss.MainActivity.FLOATING_HISTORY_CHANGED)
                            .setPackage(context.getPackageName()));
                    Toast.makeText(context, result == 1 ? R.string.freeform_ready
                            : R.string.freeform_requested, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(context, result == 2 ? R.string.freeform_requested
                            : result == -2 ? R.string.freeform_ambiguous
                            : R.string.freeform_failed, Toast.LENGTH_LONG).show();
                }
            });
        }, "smart-freeform-launch").start();
    }

    private void excludeFromHistory(Context context, AppPojo app) {
        KissApplication.getApplication(context).getDataHandler().addToExcludedFromHistory(app);
        removeFromHistory(context);
        Toast.makeText(context, R.string.excluded_app_history_added, Toast.LENGTH_LONG).show();
    }

    private void excludeFromKiss(Context context, AppPojo app, final RecordAdapter parent) {
        parent.removeResult(AppResult.this);
        KissApplication.getApplication(context).getDataHandler().addToExcluded(app);
        Toast.makeText(context, R.string.excluded_app_list_added, Toast.LENGTH_LONG).show();
    }

    private void launchRenameDialog(final Context context, RecordAdapter parent, final AppPojo app) {
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(context.getResources().getString(R.string.app_rename_title));
        builder.setView(R.layout.rename_dialog);
        builder.setPositiveButton(R.string.custom_name_rename, (dialog, which) -> {
            EditText input = ((AlertDialog) dialog).findViewById(R.id.rename);
            dialog.dismiss();
            String newName = input.getText().toString().trim();
            app.setName(newName);
            KissApplication.getApplication(context).getDataHandler().renameApp(app.getComponentName(), newName);
            Toast.makeText(context, context.getResources().getString(R.string.app_rename_confirmation, app.getName()), Toast.LENGTH_SHORT).show();
            setTranscriptModeAlwaysScroll(parent);
        });
        builder.setNegativeButton(R.string.custom_name_set_default, (dialog, which) -> {
            dialog.dismiss();
            KissApplication.getApplication(context).getDataHandler().removeRenameApp(getComponentName());
            String name = PackageManagerUtils.getLabel(context, new ComponentName(app.packageName, app.activityName), app.userHandle);
            if (name != null) {
                app.setName(name);
                Toast.makeText(context, context.getResources().getString(R.string.app_rename_confirmation, app.getName()), Toast.LENGTH_SHORT).show();
            }
            setTranscriptModeAlwaysScroll(parent);
        });
        builder.setNeutralButton(android.R.string.cancel, (dialog, which) -> { dialog.cancel(); setTranscriptModeAlwaysScroll(parent); });
        setTranscriptModeDisabled(parent);
        AlertDialog dialog = builder.create();
        dialog.show();
        ((TextView) dialog.findViewById(R.id.rename)).setText(app.getName());
    }

    private void launchAppDetails(Context context) {
        LauncherApps launcher = ContextCompat.getSystemService(context, LauncherApps.class);
        if (launcher != null) launcher.startAppDetailsActivity(getClassName(), pojo.userHandle.getRealHandle(), null, null);
    }

    private void launchAppStore(Context context) {
        try { context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pojo.packageName))); }
        catch (ActivityNotFoundException e) { context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + pojo.packageName))); }
    }

    private void hibernate(Context context) {
        String msg = context.getResources().getString(R.string.toast_hibernate_completed);
        if (!KissApplication.getApplication(context).getRootHandler().hibernateApp(pojo.packageName)) msg = context.getResources().getString(R.string.toast_hibernate_error);
        else KissApplication.getApplication(context).getDataHandler().reloadApps();
        Toast.makeText(context, String.format(msg, pojo.getName()), Toast.LENGTH_SHORT).show();
    }

    private void launchUninstall(Context context) {
        Intent intent = new Intent(Intent.ACTION_DELETE, Uri.fromParts("package", pojo.packageName, null));
        intent.putExtra(Intent.EXTRA_USER, pojo.userHandle.getRealHandle());
        context.startActivity(intent);
    }

    private void restoreWarmIcon(Context context) {
        if (icon != null) return;
        icon = AppIconMemoryCache.get(context, pojo.getComponentName());
    }

    @Override boolean isDrawableCached() { return icon != null; }

    @Override
    void setDrawableCache(Drawable drawable) {
        icon = drawable;
        if (drawable == null) AppIconMemoryCache.invalidate(pojo.getComponentName());
    }

    @Override
    public Drawable getDrawable(Context context) {
        if (icon == null) {
            synchronized (this) {
                if (icon == null) {
                    icon = AppIconMemoryCache.get(context, pojo.getComponentName());
                }
                if (icon == null) {
                    IconsHandler iconsHandler = KissApplication.getApplication(context).getIconsHandler();
                    icon = iconsHandler.getDrawableIconForPackage(getClassName(), pojo.userHandle);
                    if (icon == null) {
                        // A freezer can hide the launcher Activity while the package is still installed.
                        // Fall back to package-level icon resolution (including icon-pack package aliases)
                        // so History keeps the same visible app icon instead of rendering it blank.
                        icon = iconsHandler.getDrawableIconForPackageName(
                                pojo.packageName, pojo.userHandle);
                    }
                    AppIconMemoryCache.put(context, pojo.getComponentName(), icon);
                }
            }
        }
        // Never desaturate the cached drawable itself. Tile/card accent extraction must continue
        // seeing the real app colors; only the ImageView is greyed by applyFrozenIconFilter().
        return icon;
    }

    private void clearVisibleDisabledFilter(@Nullable View parentView) {
        if (parentView == null) return;
        View candidate = parentView.findViewById(R.id.item_app_icon);
        if (candidate == null) candidate = parentView.findViewById(R.id.favorite);
        if (candidate instanceof ImageView) {
            ImageView imageView = (ImageView) candidate;
            imageView.clearColorFilter();
            imageView.invalidate();
        }
    }

    @Override
    public void doLaunch(Context context, View v) {
        if (launchPending || freeformPending) return;
        launchSucceeded = false;
        boolean wasFrozen = refreshLiveDisabledState(context);
        if (!wasFrozen) {
            startEnabledApplication(context, v, false, false);
            return;
        }
        if (!FrozenAppPreferences.autoEnable(context)) {
            Toast.makeText(context, "App is frozen. Enable Auto-enable frozen apps when opened.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!pojo.userHandle.isCurrentUser()) {
            Toast.makeText(context, "The frozen app must be enabled from its Android profile.",
                    Toast.LENGTH_LONG).show();
            return;
        }

        if (fr.neamar.kiss.utils.IceBoxLaunchBridge.open(context, pojo.packageName,
                android.os.Process.myUserHandle().hashCode(), getViewBounds(v))) {
            // Ice Box accepted the selected app, but enabling may still be in progress.
            // Leave its live disabled state to the normal foreground package refresh.
            launchSucceeded = true;
            rememberSuccessfulHistoryTarget(context);
            return;
        }

        // Never run su or a privileged package operation from Android's UI thread.
        launchPending = true;
        AppLaunchUtils.ensurePackageEnabledAsync(
                context, pojo.packageName, getClassName(), enabled -> {
            launchPending = false;
            if (!enabled) {
                pojo.setDisabled(true);
                applyFrozenIconFilter(findVisibleIcon(v));
                Toast.makeText(context, "Unable to enable " + pojo.getName()
                                + ". Check Smart S root permissions.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            pojo.setDisabled(false);
            clearVisibleDisabledFilter(v);
            clearIcon();
            startEnabledApplication(context, v, true, true);
        });
    }

    private void startEnabledApplication(Context context, @Nullable View v,
                                         boolean wasFrozen, boolean asynchronous) {
        try {
            LauncherApps launcher = ContextCompat.getSystemService(context, LauncherApps.class);
            if (launcher == null) throw new ActivityNotFoundException();
            Rect sourceBounds = null;
            Bundle opts = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && v != null
                    && v.getWindowToken() != null) {
                View potentialIcon = v.findViewById(R.id.item_app_icon);
                if (potentialIcon == null) potentialIcon = v.findViewById(R.id.favorite);
                if (potentialIcon != null) {
                    sourceBounds = getViewBounds(potentialIcon);
                    opts = ActivityOptions.makeClipRevealAnimation(potentialIcon, 0, 0,
                            potentialIcon.getMeasuredWidth(),
                            potentialIcon.getMeasuredHeight()).toBundle();
                }
            }
            launcher.startMainActivity(getClassName(), pojo.userHandle.getRealHandle(), sourceBounds, opts);
            markLaunchSucceeded(wasFrozen, v);
            rememberSuccessfulHistoryTarget(context);
            if (asynchronous) recordLaunch(context, null);
            if (wasFrozen) AppLaunchUtils.refreshLauncherAfterEnable(context, pojo.packageName);
        } catch (ActivityNotFoundException | NullPointerException | SecurityException
                 | IllegalStateException e) {
            Log.w(TAG, "Unable to launch exact component " + getClassName(), e);

            // A just-unfrozen Activity may have a new or temporarily unpublished
            // launcher component. Resolve the canonical package launch Intent instead
            // of removing the clicked app's tags, favorites or saved History.
            if (pojo.userHandle.isCurrentUser()
                    && AppLaunchUtils.isPackageEnabledNow(context, pojo.packageName)
                    && AppLaunchUtils.launchEnabledPackage(context, pojo.packageName)) {
                markLaunchSucceeded(true, v);
                rememberSuccessfulHistoryTarget(context);
                if (asynchronous) recordLaunch(context, null);
                return;
            }

            if (!AppLaunchUtils.isPackageEnabledNow(context, pojo.packageName)) {
                pojo.setDisabled(true);
                applyFrozenIconFilter(findVisibleIcon(v));
                clearIcon();
            }
            if (wasFrozen) {
                AppLaunchUtils.refreshLauncherAfterEnable(context, pojo.packageName);
            }
            Toast.makeText(context, "Unable to open " + pojo.getName()
                    + " after checking its frozen state.", Toast.LENGTH_LONG).show();
        }
    }

    private void markLaunchSucceeded(boolean wasFrozen, @Nullable View parentView) {
        launchSucceeded = true;
        pojo.setDisabled(false);
        if (wasFrozen) {
            clearVisibleDisabledFilter(parentView);
            clearIcon();
        }
    }

    /**
     * HistorySearcher already knows how to recover a recently selected item when a provider is
     * rebuilding, but that bridge must be populated by the successful launch itself. Mirror the
     * same freeze/exclusion gates used by DataHandler.addToHistory so this never bypasses an
     * explicit history privacy setting.
     */
    private void rememberSuccessfulHistoryTarget(@NonNull Context context) {
        String historyId = pojo.getHistoryId();
        if (historyId == null
                || PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean("freeze-history", false)
                || KissApplication.getApplication(context).getDataHandler()
                .getExcludedFromHistory().contains(historyId)) {
            return;
        }
        fr.neamar.kiss.utils.RecentLaunchTracker.remember(pojo);
    }

    @Nullable
    private ImageView findVisibleIcon(@Nullable View parentView) {
        if (parentView == null) return null;
        View candidate = parentView.findViewById(R.id.item_app_icon);
        if (candidate == null) candidate = parentView.findViewById(R.id.favorite);
        return candidate instanceof ImageView ? (ImageView) candidate : null;
    }

    @Override
    protected boolean canAddToHistory() { return launchSucceeded; }

    @Nullable
    @Override
    protected Rect getViewBounds(@Nullable View view) {
        if (view == null) return null;
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return new Rect(location[0], location[1], location[0] + view.getWidth(), location[1] + view.getHeight());
    }

    public String getComponentName() { return pojo.getComponentName(); }
    public ComponentName getClassName() { return pojo.getComponent(); }
    @Override protected boolean isAllowedAsFavorite() { return true; }
    @Override protected boolean canRemoveFromHistory(Context context) { return true; }
    @Override protected boolean canHaveCustomIcon(Context context, IconPack iconPack) { return true; }
}
