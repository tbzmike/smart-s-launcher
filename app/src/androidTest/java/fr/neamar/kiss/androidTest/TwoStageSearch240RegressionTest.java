package fr.neamar.kiss.androidTest;

import android.os.SystemClock;
import androidx.preference.PreferenceManager;
import androidx.test.core.app.ActivityScenario;
import org.junit.Test;
import static org.junit.Assert.*;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import fr.neamar.kiss.MainActivity;
import fr.neamar.kiss.KissApplication;
import fr.neamar.kiss.pojo.Pojo;
import fr.neamar.kiss.pojo.SettingPojo;
import fr.neamar.kiss.searcher.SearchHandler;
import fr.neamar.kiss.searcher.Searcher;

public final class TwoStageSearch240RegressionTest {
    private static Object field(String name) {
        try {
            Field f = SearchHandler.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(SearchHandler.getInstance());
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static long generation() { return ((AtomicLong) field("searchGeneration")).get(); }
    private static long completed() { return ((AtomicLong) field("completedSearchGeneration")).get(); }
    private static List<String> ids(MainActivity a) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < a.adapter.getCount(); i++) ids.add(a.adapter.getItem(i).getPojoId());
        return ids;
    }
    @Test public void unchangedQueryIgnoresRefreshBeforeDuringAndAfterDeepSearch() throws Exception {
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            MainActivity[] activity = new MainActivity[1];
            scenario.onActivity(a -> activity[0] = a);
            long ready = SystemClock.elapsedRealtime() + 30000;
            while (!KissApplication.getApplication(activity[0]).getDataHandler().isAllProvidersLoaded()
                    && SystemClock.elapsedRealtime() < ready) Thread.sleep(100);
            assertTrue(KissApplication.getApplication(activity[0]).getDataHandler().isAllProvidersLoaded());
            long[] id = new long[1];
            List<List<String>> preview = new ArrayList<>();
            boolean semantic = PreferenceManager.getDefaultSharedPreferences(activity[0]).getBoolean("semantic-search-enabled", false);
            try {
                scenario.onActivity(a -> {
                    PreferenceManager.getDefaultSharedPreferences(a).edit().putBoolean("semantic-search-enabled", false).commit();
                    a.searchEditText.setText("apps");
                    id[0] = generation();
                    preview.add(ids(a));
                    Object pending = field("pendingQuery");
                    assertNotNull(pending);
                    for (int i = 0; i < 3; i++) a.updateSearchRecords();
                    assertEquals(id[0], generation());
                    assertSame(pending, field("pendingQuery"));
                    assertEquals(preview.get(0), ids(a));
                });
                Thread.sleep(1200);
                scenario.onActivity(a -> {
                    assertNotNull(field("pendingQuery"));
                    assertNull(field("runningSearch"));
                    assertEquals(preview.get(0), ids(a));
                    a.updateSearchRecords();
                    assertEquals(id[0], generation());
                });
                long end = SystemClock.elapsedRealtime() + 60000;
                while (completed() != id[0] && SystemClock.elapsedRealtime() < end) {
                    scenario.onActivity(a -> {
                        a.updateSearchRecords();
                        assertEquals(id[0], generation());
                        if (completed() != id[0]) assertEquals(preview.get(0), ids(a));
                    });
                    Thread.sleep(200);
                }
                assertEquals("Deep search completed once", id[0], completed());
                List<List<String>> finalRows = new ArrayList<>();
                scenario.onActivity(a -> { finalRows.add(ids(a)); assertNull(field("runningSearch")); });
                for (int i = 0; i < 3; i++) {
                    Thread.sleep(1000);
                    scenario.onActivity(a -> {
                        a.updateSearchRecords();
                        assertEquals(id[0], generation());
                        assertEquals(finalRows.get(0), ids(a));
                        assertNull(field("pendingQuery"));
                        assertNull(field("runningSearch"));
                    });
                }
            } finally {
                scenario.onActivity(a -> {
                    a.searchEditText.setText("");
                    PreferenceManager.getDefaultSharedPreferences(a).edit().putBoolean("semantic-search-enabled", semantic).commit();
                });
            }
        }
    }
    @Test public void adapterDoesNotMoveAppsPastBetterSettings() throws Exception {
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            BaselineBehaviorTest.await(scenario, a -> KissApplication.getApplication(a).getDataHandler().isAllProvidersLoaded(),
                    "Ranking regression providers loaded");
            scenario.onActivity(a -> {
                SearchHandler handler = SearchHandler.getInstance();
                handler.search(Searcher.Type.QUERY, a, "apps", false);
                try {
                    SettingPojo weak = new SettingPojo("setting://240/weak", "", -1);
                    weak.setName("Other settings");
                    SettingPojo strong = new SettingPojo("setting://240/strong", "", -1);
                    strong.setName("Setting apps");
                    List<Pojo> ordered = new ArrayList<>();
                    ordered.add(weak);
                    fr.neamar.kiss.pojo.AppPojo app = null;
                    for (fr.neamar.kiss.pojo.AppPojo candidate : KissApplication.getApplication(a).getDataHandler().getApplications()) {
                        if (!candidate.isDisabled()) { app = candidate; break; }
                    }
                    assertNotNull("An application is available", app);
                    ordered.add(app);
                    ordered.add(strong);
                    a.adapter.updateWithPojos(a, ordered, false, "apps");
                    assertEquals(strong.id, a.adapter.getItem(a.adapter.getCount()-1).getPojoId());
                    assertEquals(app.id, a.adapter.getItem(a.adapter.getCount()-2).getPojoId());
                } finally { handler.cancelSearch(); }
            });
        }
    }
}
