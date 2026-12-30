package fr.neamar.kiss.androidTest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import androidx.test.core.app.ActivityScenario;
import org.junit.Test;
import java.lang.reflect.Field;

import fr.neamar.kiss.MainActivity;
import fr.neamar.kiss.searcher.SearchHandler;

/** Ensure a rapidly changing query never executes a full provider scan prematurely. */
public final class HistoryFirstSearch181RegressionTest {
    @Test public void untappedProviderHitIsSavedAndItsFullNameWorksBeforeAnotherDeepSearch() throws Exception {
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            MainActivity[] holder = new MainActivity[1];
            scenario.onActivity(a -> holder[0] = a);
            MainActivity a = holder[0];
            android.content.SharedPreferences prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(a);
            String oldLimit = prefs.getString("number-of-history-results", null);
            boolean oldFreeze = prefs.getBoolean("freeze-history", false);
            try {
                // Warm 10,003 rows only after explicitly configuring that same input limit.
                // Otherwise the legacy test was inconsistent with the real v240+ saved-window contract.
                prefs.edit().putString("number-of-history-results","10003").putBoolean("freeze-history", false).commit();
                fr.neamar.kiss.DataHandler data = fr.neamar.kiss.KissApplication.getApplication(a).getDataHandler();
                long deadline = android.os.SystemClock.elapsedRealtime() + 30000;
                while (!data.isAllProvidersLoaded() && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100);
                org.junit.Assert.assertTrue("Providers loaded",data.isAllProvidersLoaded());
                fr.neamar.kiss.pojo.AppPojo target = null;
                for (fr.neamar.kiss.pojo.AppPojo app : data.getApplications()) {
                    if (!app.isDisabled() && !app.isExcluded() && app.getName().matches("[A-Za-z]{4,}")) { target=app; break; }
                }
                assertNotNull("Installed, searchable application",target);
                String name=target.getName(), id=target.id, prefix=name.substring(0,2).toLowerCase(java.util.Locale.ROOT);
                fr.neamar.kiss.db.DBHelper.clearHistory(a);
                final long[] queryGeneration = new long[1];
                scenario.onActivity(owner -> {
                    owner.searchEditText.setText(prefix);
                    queryGeneration[0] = generation("searchGeneration");
                });
                Thread.sleep(1500);
                assertEquals("A new query must not be persisted before the delay",0,
                        fr.neamar.kiss.db.DBHelper.getRecentSearchRecall(a,1).size());
                deadline=android.os.SystemClock.elapsedRealtime()+30000;
                boolean found=false;
                while(android.os.SystemClock.elapsedRealtime()<deadline) {
                    for(fr.neamar.kiss.db.DBHelper.SearchRecallRow row:fr.neamar.kiss.db.DBHelper.getRecentSearchRecall(a,10000))
                        if(prefix.equals(row.query) && id.equals(row.record)) found=true;
                    if(found && generation("completedSearchGeneration")==queryGeneration[0]) break;
                    Thread.sleep(100);
                }
                org.junit.Assert.assertTrue("Full scan persisted the untapped app",found);
                assertEquals("Deep search actually completed before checking warmed results", queryGeneration[0], generation("completedSearchGeneration"));
                scenario.onActivity(owner -> {
                    owner.searchEditText.setText(name);
                    assertVisibleImmediately(owner, id);
                    owner.searchEditText.setText("another245test");
                    SearchHandler.getInstance().cancelSearch();
                });
                // Simulate rehydrating the persisted recall cache after its previous owner is gone.
                fr.neamar.kiss.searcher.SearchRecallCache.invalidate();
                // Provider refresh can invalidate the synthetic cache immediately after an explicit
                // warm. Wait for the real persisted target to resolve off the UI thread before
                // issuing the next keystroke; do not wait for the next provider search.
                awaitRecallWarm(a, data, id, 10003);
                scenario.onActivity(owner -> {
                    owner.searchEditText.setText(name);
                    assertVisibleImmediately(owner, id);
                    prefs.edit().putString("number-of-history-results","0").commit();
                    owner.searchEditText.setText("another245test");
                    owner.searchEditText.setText(name);
                    assertEquals("A zero input window must hide even a previously recalled exact match",0,owner.adapter.getCount());
                    SearchHandler.getInstance().cancelSearch();
                });
            } finally {
                scenario.onActivity(owner -> {
                    SearchHandler.getInstance().cancelSearch();
                    owner.searchEditText.setText("");
                    android.content.SharedPreferences.Editor edit=prefs.edit().putBoolean("freeze-history",oldFreeze);
                    if(oldLimit==null) edit.remove("number-of-history-results");
                    else edit.putString("number-of-history-results",oldLimit);
                    edit.commit();
                });
                fr.neamar.kiss.db.DBHelper.clearHistory(a);
            }
        }
    }

    private static void awaitRecallWarm(MainActivity a, fr.neamar.kiss.DataHandler data, String id, int limit) throws Exception {
        long until = android.os.SystemClock.elapsedRealtime() + 30000;
        Class<?> cache = fr.neamar.kiss.searcher.SearchRecallCache.class;
        java.lang.reflect.Method current = cache.getDeclaredMethod("current");
        current.setAccessible(true);
        int readyCount=0;
        while (android.os.SystemClock.elapsedRealtime() < until) {
            if (!data.isAllProvidersLoaded()) { Thread.sleep(100); continue; }
            fr.neamar.kiss.searcher.SearchRecallCache.warm(a,data,limit);
            Object snap=current.invoke(null);
            Field ready=snap.getClass().getDeclaredField("ready"); ready.setAccessible(true);
            Field loaded=snap.getClass().getDeclaredField("loadedLimit"); loaded.setAccessible(true);
            Field rows=snap.getClass().getDeclaredField("recent"); rows.setAccessible(true);
            if (ready.getBoolean(snap) && loaded.getInt(snap)>=limit) {
                for(Object row:(java.util.List<?>)rows.get(snap)) {
                    Field rowId=row.getClass().getDeclaredField("id"); rowId.setAccessible(true);
                    if(id.equals(rowId.get(row))) { readyCount++; break; }
                }
                if (readyCount>=2) return;
            } else readyCount=0;
            Thread.sleep(100);
        }
        throw new AssertionError("Persisted target did not resolve in the real warmed recall window: "+id);
    }

    private static long generation(String field) {
        try {
            Field f=SearchHandler.class.getDeclaredField(field);
            f.setAccessible(true);
            return ((java.util.concurrent.atomic.AtomicLong)f.get(SearchHandler.getInstance())).get();
        } catch (ReflectiveOperationException ex) {throw new AssertionError(ex);}
    }

    private static void assertVisibleImmediately(MainActivity owner,String id) {
        boolean visible=false;
        for(int i=0;i<owner.adapter.getCount();i++) if(id.equals(owner.adapter.getItem(i).getPojoId())) visible=true;
        org.junit.Assert.assertTrue("Rehydrated name matches before the second full scan",visible);
        try {
            Field running=SearchHandler.class.getDeclaredField("runningSearch");running.setAccessible(true);
            Field pending=SearchHandler.class.getDeclaredField("pendingQuery");pending.setAccessible(true);
            assertNull("No provider scan yet",running.get(SearchHandler.getInstance()));
            assertNotNull("Delayed provider scan scheduled",pending.get(SearchHandler.getInstance()));
        } catch (ReflectiveOperationException ex) {throw new AssertionError(ex);}
    }

    @Test public void typingOnlySchedulesAFullSearchAfterIdle() throws Exception {
        final Field pending = SearchHandler.class.getDeclaredField("pendingQuery");
        final Field running = SearchHandler.class.getDeclaredField("runningSearch");
        pending.setAccessible(true);
        running.setAccessible(true);
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                SearchHandler search = SearchHandler.getInstance();
                activity.searchEditText.setText("firsthistoryonly181");
                try {
                    assertNotNull("Heavy search must be queued, not immediately started", pending.get(search));
                    assertNull("Provider search must not be started while typing", running.get(search));
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
            });
            Thread.sleep(250);
            scenario.onActivity(activity -> {
                SearchHandler search = SearchHandler.getInstance();
                activity.searchEditText.setText("secondhistoryonly181");
                try {
                    assertNotNull("New query replaces timer", pending.get(search));
                    assertNull("A previous generation cannot start early", running.get(search));
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
            });
            Thread.sleep(1_200);
            scenario.onActivity(activity -> {
                SearchHandler search = SearchHandler.getInstance();
                try {
                    assertNotNull("Full search must still be delayed until five seconds idle",
                            pending.get(search));
                    assertNull("No full search during the five-second wait", running.get(search));
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
                search.cancelSearch();
                try {
                    assertNull("Cancellation removes pending deep search", pending.get(search));
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
            });
        }
    }
}
