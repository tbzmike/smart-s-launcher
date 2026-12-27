package fr.neamar.kiss.androidTest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertNull;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;

import androidx.preference.Preference;
import androidx.preference.PreferenceScreen;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import java.util.concurrent.atomic.AtomicReference;

import fr.neamar.kiss.SettingsActivity;
import fr.neamar.kiss.SettingsFragment;
import fr.neamar.kiss.ui.SettingsSearchIndex;

/** Exercise the real Settings navigation and explicit browser intents without opening a network page. */
public final class MoreAppsByTebzaIntegrationTest {
    @Test public void settingsPageShowsExactlyThreeAppsAndOpensTheirOfficialReleases() {
        try (ActivityScenario<SettingsActivity> scenario = ActivityScenario.launch(SettingsActivity.class)) {
            scenario.onActivity(activity -> {
                activity.getSupportFragmentManager().executePendingTransactions();
                SettingsFragment root = (SettingsFragment) activity.getSupportFragmentManager()
                        .findFragmentByTag(SettingsActivity.ARG_SHOW_FRAGMENT);
                assertNotNull(root);
                PreferenceScreen page = root.findPreference("more-apps-by-tebza");
                assertNotNull(page);
                assertEquals("More apps by Tebza", page.getTitle().toString());
                assertTrue(SettingsSearchIndex.search(activity, "more apps by tebza").stream()
                        .anyMatch(entry -> "more-apps-by-tebza".equals(entry.key) && entry.opensScreen));
                page.performClick();
                activity.getSupportFragmentManager().executePendingTransactions();
                SettingsFragment nested = (SettingsFragment) activity.getSupportFragmentManager()
                        .findFragmentByTag(SettingsActivity.ARG_SHOW_FRAGMENT);
                assertNotNull(nested);
                assertEquals("more-apps-by-tebza", nested.getPreferenceScreen().getKey());
                assertEquals(3, nested.getPreferenceScreen().getPreferenceCount());
                assertNull(nested.findPreference("more-apps-linkdrop"));
                String[] keys = {"more-apps-edgeswitch", "more-apps-tebza-ir", "more-apps-tebza-toolbox"};
                String[] titles = {"EdgeSwitch", "Tebza IR", "Tebza Toolbox"};
                String[] urls = {"https://github.com/tbzmike/edgeswitch/releases/latest",
                        "https://github.com/tbzmike/PulseIR/releases/latest",
                        "https://github.com/tbzmike/TebzaToolbox/releases/latest"};
                Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
                AtomicReference<Intent> captured = new AtomicReference<>();
                Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
                    @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
                            captured.set(new Intent(intent));
                            return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
                        }
                        return null;
                    }
                };
                instrumentation.addMonitor(monitor);
                try {
                    for (int i = 0; i < keys.length; i++) {
                        Preference link = nested.findPreference(keys[i]);
                        assertNotNull(link);
                        assertEquals(titles[i], link.getTitle().toString());
                        assertTrue(link.isEnabled());
                        assertTrue(link.getSummary().length() > 0);
                        captured.set(null);
                        link.performClick();
                        Intent requested = captured.get();
                        assertNotNull("An explicit browser intent is required", requested);
                        assertEquals(urls[i], requested.getDataString());
                        assertTrue(requested.hasCategory(Intent.CATEGORY_BROWSABLE));
                    }
                } finally {
                    instrumentation.removeMonitor(monitor);
                }
                assertTrue(activity.onSupportNavigateUp());
                activity.getSupportFragmentManager().executePendingTransactions();
                SettingsFragment returned = (SettingsFragment) activity.getSupportFragmentManager()
                        .findFragmentByTag(SettingsActivity.ARG_SHOW_FRAGMENT);
                assertNotNull(returned.findPreference("more-apps-by-tebza"));
            });
        }
    }
}
