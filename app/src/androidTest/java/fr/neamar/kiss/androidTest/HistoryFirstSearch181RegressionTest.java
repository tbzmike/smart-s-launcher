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
            scenario.onActivity(owner -> owner.searchEditText.setText(prefix));
            Thread.sleep(1500);
            assertEquals("A new query must not be persisted before the delay",0,
                    fr.neamar.kiss.db.DBHelper.getRecentSearchRecall(a,1).size());
            deadline=android.os.SystemClock.elapsedRealtime()+30000;
            boolean found=false;
            while(!found && android.os.SystemClock.elapsedRealtime()<deadline) {
                for(fr.neamar.kiss.db.DBHelper.SearchRecallRow row:fr.neamar.kiss.db.DBHelper.getRecentSearchRecall(a,10000))
                    if(prefix.equals(row.query) && id.equals(row.record)) found=true;
                if(!found) Thread.sleep(100);
            }
            org.junit.Assert.assertTrue("Full scan persisted the untapped app",found);
            fr.neamar.kiss.searcher.SearchRecallCache.invalidate();
            fr.neamar.kiss.searcher.SearchRecallCache.warm(a,data,10003);
            android.content.SharedPreferences prefs=androidx.preference.PreferenceManager.getDefaultSharedPreferences(a);
            int configured=(int)Double.parseDouble(prefs.getString("number-of-history-results",prefs.getString("number-of-display-elements","50")));
            boolean inRecallWindow=false;
            for(fr.neamar.kiss.db.DBHelper.SearchRecallRow row:fr.neamar.kiss.db.DBHelper.getRecallWindow(a,configured))
                if (id.equals(row.record)) inRecallWindow=true;
            final boolean inWindow=inRecallWindow;
            scenario.onActivity(owner -> {
                owner.searchEditText.setText(name);
                boolean visible=false;
                for(int i=0;i<owner.adapter.getCount();i++) if(id.equals(owner.adapter.getItem(i).getPojoId())) visible=true;
                try {
                    Field saved=SearchHandler.class.getDeclaredField("savedIds");
                    saved.setAccessible(true);
                    java.util.Set<?> savedIds=(java.util.Set<?>)saved.get(SearchHandler.getInstance());
                    java.lang.reflect.Method m=fr.neamar.kiss.searcher.SearchRecallCache.class.getDeclaredMethod("current");
                    m.setAccessible(true); Object snapshot=m.invoke(null);
                    Field recent=snapshot.getClass().getDeclaredField("recent");recent.setAccessible(true);
                    java.util.List<?> entries=(java.util.List<?>)recent.get(snapshot);
                    boolean targetInSnapshot=false;
                    for(Object entry:entries){Field targetId=entry.getClass().getDeclaredField("id");targetId.setAccessible(true);if(id.equals(targetId.get(entry)))targetInSnapshot=true;}
                    String diagnostic="RECALL_245_DIAGNOSTIC target="+id+" name="+name+" prefix="+prefix+" configured="+configured
                            +" inSqlWindow="+inWindow+" inSnapshot="+targetInSnapshot+" snapshotCount="+entries.size()
                            +" inPreparedWindow="+savedIds.contains(id)+" preparedCount="+savedIds.size()
                            +" adapterCount="+owner.adapter.getCount()+" visible="+visible;
                    android.util.Log.i("Recall245", diagnostic);
                    org.junit.Assert.assertTrue(diagnostic, visible);
                } catch (ReflectiveOperationException ex) {throw new AssertionError(ex);}
                org.junit.Assert.assertTrue("Rehydrated name matches before the second full scan",visible);
                SearchHandler.getInstance().cancelSearch();
            });
            fr.neamar.kiss.db.DBHelper.clearHistory(a);
        }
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
