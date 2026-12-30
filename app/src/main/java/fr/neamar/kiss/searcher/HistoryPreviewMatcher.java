package fr.neamar.kiss.searcher;

import android.content.SharedPreferences;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import fr.neamar.kiss.KissApplication;
import fr.neamar.kiss.MainActivity;
import fr.neamar.kiss.pojo.AppPojo;
import fr.neamar.kiss.pojo.Pojo;
import fr.neamar.kiss.pojo.PojoWithTags;
import fr.neamar.kiss.pojo.ShortcutPojo;
import fr.neamar.kiss.utils.FrozenAppPreferences;
import fr.neamar.kiss.utils.ShortcutUtil;

/** Lightweight matcher for the history-first search stage. */
final class HistoryPreviewMatcher {
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");

    private HistoryPreviewMatcher() {
    }

    /** Prepared once when saved History changes, rather than normalizing 803 labels per key. */
    static final class Snapshot {
        final List<Entry> entries;

        Snapshot(List<Entry> entries) {
            this.entries = Collections.unmodifiableList(entries);
        }
    }

    private static final class Entry {
        final Pojo pojo;
        final String name;
        final String candidate;
        final String sourceName;
        final String sourceTags;

        Entry(Pojo pojo) {
            this.pojo = pojo;
            this.sourceName = pojo.getName();
            this.sourceTags = pojo instanceof PojoWithTags ? ((PojoWithTags) pojo).getTags() : null;
            this.name = normalize(pojo.getName());
            this.candidate = candidateText(pojo);
        }
    }

    static Snapshot prepare(List<Pojo> historySeed) {
        List<Entry> entries = new ArrayList<>(historySeed.size());
        for (Pojo pojo : historySeed) {
            if (pojo != null) entries.add(new Entry(pojo));
        }
        return new Snapshot(entries);
    }

    static List<Pojo> match(MainActivity activity, SharedPreferences prefs, String query,
                            Snapshot history, int historyLimit) {
        List<Pojo> matches = new ArrayList<>();
        List<List<Pojo>> ranked = new ArrayList<>(6);
        for (int i = 0; i < 6; i++) ranked.add(new ArrayList<>());
        String normalizedQuery = normalize(query);
        if (activity == null || prefs == null || normalizedQuery.isEmpty()
                || history == null || historyLimit <= 0 || history.entries.isEmpty()) {
            return matches;
        }

        fr.neamar.kiss.DataHandler dataHandler = KissApplication.getApplication(activity).getDataHandler();
        Set<String> excludedFavoriteIds = dataHandler.getExcludedFavorites();
        Set<String> excludedHistoryIds = dataHandler.getExcludedFromHistory();
        boolean keepFrozenSearchable = FrozenAppPreferences.keepSearchable(activity);
        boolean enableExcludedApps = prefs.getBoolean("enable-excluded-apps", false);

        SearchMatchQuality.Prepared prepared = SearchMatchQuality.prepare(normalizedQuery);
        // Apply the current History limit BEFORE matching. Older rows must not leak into the
        // instant stage when the user reduces 803 to 403; the Search-results limit is separate.
        int from = Math.max(0, history.entries.size() - historyLimit);
        for (int i = from; i < history.entries.size(); i++) {
            Entry entry = history.entries.get(i);
            Pojo pojo = entry.pojo;
            if (pojo == null || excludedFavoriteIds.contains(pojo.getFavoriteId())
                    || excludedHistoryIds.contains(pojo.id)
                    || excludedHistoryIds.contains(pojo.getHistoryId())) continue;
            if (pojo instanceof AppPojo) {
                AppPojo app = (AppPojo) pojo;
                if (app.isExcluded() && !enableExcludedApps) continue;
                if (app.isDisabled() && !keepFrozenSearchable) continue;
            } else if (pojo instanceof ShortcutPojo) {
                ShortcutPojo shortcut = (ShortcutPojo) pojo;
                if (shortcut.isDisabled()
                        && !ShortcutUtil.isIceBoxPublisher(activity, shortcut.packageName)
                        && !keepFrozenSearchable) continue;
            }

            String tags = pojo instanceof PojoWithTags ? ((PojoWithTags) pojo).getTags() : null;
            if (!Objects.equals(entry.sourceName, pojo.getName())
                    || !Objects.equals(entry.sourceTags, tags)) {
                // Renames/tag edits can mutate a provider-owned Pojo without replacing Home rows.
                // Re-prepare only that changed row; the normal keystroke path remains allocation-light.
                entry = new Entry(pojo);
            }
            String name = entry.name;
            String candidate = entry.candidate;
            int quality = prepared.rank(name, candidate);
            if (quality > 0) ranked.get(quality).add(pojo);
        }
        // Stable ordering by lexical match quality; newest wins ties within each tier.
        // A complete saved name must not pull in unrelated rows matching only some
        // query tokens. Keep partial-token discovery for queries without an exact name.
        // Stronger phrase/all-token matches remain eligible in either case.
        if (!ranked.get(5).isEmpty()) ranked.get(1).clear();
        for (List<Pojo> tier : ranked) matches.addAll(tier);
        return matches;
    }

    static List<Pojo> rankMerged(String query, java.util.Collection<Pojo> items) {
        List<List<Pojo>> ranked = new ArrayList<>(6);
        for (int i = 0; i < 6; i++) ranked.add(new ArrayList<>());
        SearchMatchQuality.Prepared prepared = SearchMatchQuality.prepare(normalize(query));
        for (Pojo pojo : items) {
            int quality = prepared.rank(normalize(pojo.getName()), candidateText(pojo));
            ranked.get(quality).add(pojo);
        }
        List<Pojo> result = new ArrayList<>(items.size());
        if (!ranked.get(5).isEmpty()) ranked.get(1).clear();
        for (List<Pojo> tier : ranked) result.addAll(tier);
        return result;
    }

    private static String candidateText(Pojo pojo) {
        StringBuilder text = new StringBuilder();
        if (!TextUtils.isEmpty(pojo.getName())) text.append(pojo.getName()).append(' ');
        if (pojo instanceof PojoWithTags) {
            String tags = ((PojoWithTags) pojo).getTags();
            if (!TextUtils.isEmpty(tags)) text.append(tags).append(' ');
        }
        if (pojo instanceof AppPojo) {
            String packageName = ((AppPojo) pojo).packageName;
            if (!TextUtils.isEmpty(packageName)) text.append(packageName);
        }
        return normalize(text.toString());
    }

    private static boolean containsTokenPrefix(String name, String query) {
        if (name.isEmpty() || query.isEmpty() || query.indexOf(' ') >= 0) return false;
        int start = 0;
        while (start < name.length()) {
            if (name.startsWith(query, start)) return true;
            int next = name.indexOf(' ', start);
            if (next < 0) break;
            start = next + 1;
        }
        return false;
    }

    private static String normalize(String value) {
        if (value == null) return "";
        return SEPARATORS.matcher(value.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }
}
