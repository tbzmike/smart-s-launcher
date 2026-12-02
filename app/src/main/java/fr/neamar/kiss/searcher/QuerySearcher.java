package fr.neamar.kiss.searcher;

import android.content.SharedPreferences;
import android.os.CancellationSignal;
import android.text.TextUtils;

import androidx.preference.PreferenceManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import fr.neamar.kiss.DataHandler;
import fr.neamar.kiss.KissApplication;
import fr.neamar.kiss.MainActivity;
import fr.neamar.kiss.db.DBHelper;
import fr.neamar.kiss.db.ValuedHistoryRecord;
import fr.neamar.kiss.pojo.AppPojo;
import fr.neamar.kiss.pojo.SettingPojo;
import fr.neamar.kiss.pojo.ShortcutPojo;
import fr.neamar.kiss.pojo.Pojo;
import fr.neamar.kiss.pojo.PojoWithTags;
import fr.neamar.kiss.pojo.SearchPojo;
import fr.neamar.kiss.pojo.SearchPojoType;
import fr.neamar.kiss.utils.FrozenAppPreferences;
import fr.neamar.kiss.utils.ShortcutUtil;

/**
 * AsyncTask retrieving data from the providers and updating the view.
 *
 * Semantic mode uses a hybrid reranker instead of treating embeddings as a weak fallback. Exact
 * lexical matches remain protected, while strong semantic matches can outrank weak fuzzy matches.
 *
 * Normal lexical/fuzzy mode also keeps local indexed results on a stable relevance scale. Fuzzy
 * MatchInfo scores are intentionally pattern-dependent, so they must not be compared directly with
 * fixed relevance constants used by generic web/app-store search actions.
 */
public class QuerySearcher extends Searcher {
    private final CancellationSignal databaseCancellation = new CancellationSignal();

    public CancellationSignal getDatabaseCancellationSignal() { return databaseCancellation; }
    public void cancelDatabaseWork() { databaseCancellation.cancel(); }

    /**
     * Stronger lexical matches are displayed later, regardless of result type.
     */
    private static final int EXACT_REACHABILITY_RELEVANCE = 1_000_000;
    public static final String PREF_SEMANTIC_RERANK = "semantic-rerank-enabled";
    public static final String PREF_SEMANTIC_WEIGHT = "semantic-rerank-weight";

    private int maxResultCount = -1;
    private HashMap<String, Integer> knownIds;
    private final SharedPreferences prefs;
    private final Set<String> lexicalIds = new HashSet<>();
    private final List<Pojo> historySeed;
    private final List<Pojo> historyMatches = new ArrayList<>();
    private final Map<String, Pojo> found = new java.util.LinkedHashMap<>();
    // Provider-owned relevance fields are mutable. Capture scores at acceptance, deduplicate by
    // identity, and keep only the configured top N using a bounded ordered set.
    private static final class Ranked {
        final Pojo pojo;
        final int score;
        final String name;
        Ranked(Pojo pojo) {
            this.pojo = pojo;
            score = pojo.relevance;
            name = pojo.getName() == null ? "" : pojo.getName();
        }
    }
    private final java.util.TreeSet<Ranked> best = new java.util.TreeSet<>((a, b) -> {
        int comparison = Integer.compare(a.score, b.score);
        if (comparison == 0) comparison = String.CASE_INSENSITIVE_ORDER.compare(b.name, a.name);
        return comparison != 0 ? comparison : a.pojo.id.compareTo(b.pojo.id);
    });
    private final Map<String, Ranked> retained = new HashMap<>();

    private void acceptRanked(Pojo pojo) {
        if (pojo == null || pojo.id == null || getMaxResultCount() <= 0 || isCancelled()) return;
        Ranked candidate = new Ranked(pojo);
        Ranked previous = retained.get(pojo.id);
        if (previous != null && candidate.score <= previous.score) return;
        if (previous != null) best.remove(previous);
        best.add(candidate);
        retained.put(pojo.id, candidate);
        if (best.size() > getMaxResultCount()) {
            Ranked removed = best.pollFirst();
            if (removed != null) retained.remove(removed.pojo.id);
        }
    }

    private void acceptRanked(List<? extends Pojo> pojos) {
        for (Pojo pojo : pojos) acceptRanked(pojo);
    }
    private boolean semanticPass;
    private boolean semanticEnabled;
    private boolean semanticRerank;
    private boolean hnswEnabled;
    private boolean hnswReady;
    private float semanticThreshold;
    private float semanticWeight;
    private int semanticDimensions;
    private float[] preparedSemanticQuery;
    private List<SemanticHnswIndex.Hit> hnswHits = Collections.emptyList();
    private final Map<String, Float> semanticScoresById = new HashMap<>();
    private Map<String, String> sourceTextByPackage = Collections.emptyMap();

    public QuerySearcher(MainActivity activity, String query, boolean isRefresh,
                         List<Pojo> historySeed) {
        super(activity, query, isRefresh);
        prefs = PreferenceManager.getDefaultSharedPreferences(activity);
        this.historySeed = historySeed == null ? new ArrayList<>() : new ArrayList<>(historySeed);
    }

    @Override
    protected int getMaxResultCount() {
        if (maxResultCount == -1) {
            try {
                String legacyValue = prefs.getString("number-of-display-elements",
                        String.valueOf(DEFAULT_MAX_RESULTS));
                maxResultCount = Math.max(0, Double.valueOf(prefs.getString(
                        "number-of-search-results", legacyValue)).intValue());
            } catch (NumberFormatException | ClassCastException e) {
                maxResultCount = DEFAULT_MAX_RESULTS;
            }
        }
        return maxResultCount;
    }

    @Override
    public boolean addResults(List<? extends Pojo> pojos) {
        if (semanticPass) {
            List<Pojo> semanticMatches = new ArrayList<>();
            int checked = 0;
            for (Pojo pojo : pojos) {
                if ((checked++ & 31) == 0 && isCancelled()) return false;
                if (pojo == null || lexicalIds.contains(pojo.id)
                        || !isVisibleByFrozenSearchPolicy(pojo)) continue;
                float score = SemanticEmbeddingScorer.scorePrepared(
                        preparedSemanticQuery,
                        pojo,
                        sourceSemanticText(pojo));
                if (score < semanticThreshold) continue;

                if (semanticRerank) {
                    pojo.relevance = hybridRelevance(pojo, pojo.relevance, score, false);
                } else {
                    pojo.relevance = Math.max(pojo.relevance, 120 + Math.round(score * 280f));
                    if (pojo.isDisabled()) pojo.relevance -= 200;
                }
                promoteLaunchTarget(pojo);
                semanticMatches.add(pojo);
                found.put(pojo.id,pojo);
            }
            acceptRanked(semanticMatches);
            return !isCancelled();
        }

        for (Pojo pojo : pojos) {
            if (pojo == null || !isVisibleByFrozenSearchPolicy(pojo)) continue;
            lexicalIds.add(pojo.id);
            if (!(pojo instanceof SearchPojo)) found.put(pojo.id,pojo);

            int originalRelevance = pojo.relevance;
            if (isExactReachabilityMatch(pojo)) {
                // Exact local matches of every result type must stay below weaker matches.
                // History and semantic reranking must not pull them away from the bottom.
                pojo.relevance = EXACT_REACHABILITY_RELEVANCE;
                acceptRanked(pojo);
                continue;
            }

            Integer historyValue = knownIds == null ? null : knownIds.get(pojo.id);

            if (semanticEnabled && semanticRerank) {
                if (historyValue != null && !pojo.isDisabled()) {
                    originalRelevance += 25 * historyValue;
                }
                Float indexedSemanticScore = semanticScoresById.get(pojo.id);
                float semanticScore = indexedSemanticScore != null
                        ? indexedSemanticScore
                        : SemanticEmbeddingScorer.scorePrepared(preparedSemanticQuery, pojo);
                pojo.relevance = hybridRelevance(pojo, originalRelevance, semanticScore, true);
            } else if (pojo instanceof SearchPojo) {
                // SearchPojo relevance is deliberately authored by SearchProvider. Preserve explicit
                // commands/actions and passive external-search suggestions exactly as authored.
                // Local indexed records are normalized separately below so a raw fuzzy score can no
                // longer accidentally fall beneath a passive Search YouTube/Play Store suggestion.
                pojo.relevance = originalRelevance;
            } else {
                // MatchInfo.score explicitly has no fixed global range. Map every genuine local
                // provider match monotonically into a stable band above passive external searches.
                // This preserves ordering among local fuzzy matches while making result classes
                // comparable. Range is approximately -60..260 before history/disabled adjustments.
                pojo.relevance = normalizeLocalLexicalRelevance(originalRelevance);
                if (historyValue != null && !pojo.isDisabled()) {
                    pojo.relevance += Math.min(150, 25 * historyValue);
                }
                if (pojo.isDisabled()) pojo.relevance -= 200;
            }
            promoteLaunchTarget(pojo);
            acceptRanked(pojo);
        }
        return !isCancelled();
    }

    @Override
    protected Void doInBackground(Void... voids) {
        MainActivity activity = activityWeakReference.get();
        if (activity == null) return null;

        // First stage: search the already-rendered history rows in memory. This happens before
        // any DB query, provider scan, fuzzy scorer or embedding work.
        historyMatches.addAll(historySeed);
        if (isCancelled()) return null;

        List<ValuedHistoryRecord> lastIdsForQuery = DBHelper.getPreviousResultsForQuery(activity, query);
        knownIds = new HashMap<>();
        for (ValuedHistoryRecord id : lastIdsForQuery) knownIds.put(id.record, id.value);

        DataHandler dataHandler = KissApplication.getApplication(activity).getDataHandler();
        configureSemanticSearch(dataHandler);
        dataHandler.requestResults(query, this);
        mergeMissingHistoryMatches();
        searchAllSavedTargets(activity, dataHandler);

        if (!isCancelled()
                && SemanticRetrievalPolicy.useHnsw(
                        semanticEnabled, hnswEnabled, hnswReady)) {
            addHnswSemanticMatches();
        } else if (!isCancelled()
                && SemanticRetrievalPolicy.useLegacyFallback(
                        semanticEnabled, hnswEnabled, hnswReady)) {
            // Preserve 3.30.153 semantic coverage while a new HNSW graph is warming or when
            // HNSW is deliberately disabled. Once the graph is ready, the exhaustive pass
            // disappears from the typing path.
            semanticPass = true;
            dataHandler.requestAllRecords(this);
            semanticPass = false;
        }
        // Store genuine results even when the user never taps a result. No fake launch
        // History entries, additional background service, or typing-thread disk access.
        if (!isCancelled()) {
            int historyLimit = HistorySearcher.configuredMaxHistoryResults(prefs);
            SearchRecallCache.remember(activity, dataHandler, query,
                    new ArrayList<>(found.values()), historyLimit);
            List<Pojo> ordered = new ArrayList<>(best.size());
            for (Ranked entry : best) ordered.add(entry.pojo);
            setFinalOrderedResults(ordered);
        }
        return null;
    }

    /** Keep history-only matches in the final set without duplicating provider matches. */
    private void mergeMissingHistoryMatches() {
        if (historyMatches.isEmpty() || isCancelled()) return;
        List<Pojo> missing = new ArrayList<>();
        int count = historyMatches.size();
        for (int i = 0; i < count; i++) {
            Pojo pojo = historyMatches.get(i);
            if (pojo == null || lexicalIds.contains(pojo.id)
                    || !isVisibleByFrozenSearchPolicy(pojo)) continue;
            pojo.relevance = 180 + Math.round(80f * (i + 1) / Math.max(1, count));
            if (pojo.isDisabled()) pojo.relevance -= 200;
            promoteLaunchTarget(pojo);
            lexicalIds.add(pojo.id);
            missing.add(pojo);
        }
        acceptRanked(missing);
    }

    /** Stage two includes saved targets beyond the instant History limit. */
    private void searchAllSavedTargets(MainActivity activity, DataHandler dataHandler) {
        if (isCancelled() || getMaxResultCount() <= 0) return;
        Set<String> excluded = new HashSet<>(dataHandler.getExcludedFromHistory());
        HistorySearcher resolver = new HistorySearcher(activity, false);
        String normalized = normalize(query);
        try {
            for (String id : DBHelper.getAllSavedSearchIds(activity, databaseCancellation)) {
                if (isCancelled()) return;
                if (id == null || excluded.contains(id) || lexicalIds.contains(id)) continue;
                Pojo pojo = resolver.resolveHistoryTarget(activity, dataHandler, id);
                if (pojo == null || excluded.contains(pojo.id) || excluded.contains(pojo.getHistoryId())
                        || lexicalIds.contains(pojo.id) || !isVisibleHnswCandidate(pojo)) continue;
                int quality = SearchMatchQuality.rank(normalized, normalize(pojo.getName()), candidateText(pojo));
                if (quality == 0) continue;
                pojo.relevance = 180;
                promoteLaunchTarget(pojo);
                lexicalIds.add(pojo.id);
                found.put(pojo.id, pojo);
                acceptRanked(pojo);
            }
        } catch (android.os.OperationCanceledException cancelled) {
            if (!isCancelled()) throw cancelled;
        }
    }

    private boolean isVisibleByFrozenSearchPolicy(Pojo pojo) {
        // Keep the normal 3.30.153 lexical/history visibility contract unchanged. Provider-level
        // app/favorite exclusions are already applied by those providers before they call us.
        if (pojo == null || !pojo.isDisabled()) return true;

        MainActivity activity = activityWeakReference.get();
        if (activity == null) return false;
        if (pojo instanceof ShortcutPojo
                && ShortcutUtil.isIceBoxPublisher(
                activity, ((ShortcutPojo) pojo).packageName)) {
            return true;
        }
        return FrozenAppPreferences.keepSearchable(activity);
    }

    /**
     * HNSW bypasses provider requestResults(), so only HNSW candidates need the provider-level
     * exclusion checks here. Keeping this separate prevents semantic changes from altering normal
     * lexical/fuzzy result behavior inherited from 3.30.153.
     */
    private boolean isVisibleHnswCandidate(Pojo pojo) {
        if (!isVisibleByFrozenSearchPolicy(pojo)) return false;

        MainActivity activity = activityWeakReference.get();
        if (activity == null) return false;
        DataHandler dataHandler = KissApplication.getApplication(activity).getDataHandler();

        if (dataHandler.getExcludedFavorites().contains(pojo.getFavoriteId())) return false;
        if (pojo instanceof AppPojo) {
            AppPojo app = (AppPojo) pojo;
            if (app.isExcluded() && !prefs.getBoolean("enable-excluded-apps", false)) return false;
        }
        return true;
    }

    private void configureSemanticSearch(DataHandler dataHandler) {
        semanticEnabled = query != null
                && query.trim().length() >= 2
                && prefs.getBoolean("semantic-search-enabled", false)
                && SemanticEmbeddingScorer.MODEL_ID.equals(
                        getStringPreference("semantic-model", SemanticEmbeddingScorer.MODEL_ID));
        if (!semanticEnabled) return;

        semanticDimensions = parseIntPreference("semantic-embedding-dimensions", 128, 32, 512);
        preparedSemanticQuery = SemanticEmbeddingScorer.prepareQuery(query, semanticDimensions);
        semanticThreshold = parseFloatPreference("semantic-threshold", 0.34f, 0.05f, 0.95f);
        semanticRerank = prefs.getBoolean(PREF_SEMANTIC_RERANK, true);
        semanticWeight = parseFloatPreference(PREF_SEMANTIC_WEIGHT, 0.58f, 0.20f, 0.85f);
        hnswEnabled = prefs.getBoolean(SemanticHnswIndex.PREF_HNSW_ENABLED, true);
        hnswReady = false;

        semanticScoresById.clear();
        hnswHits = Collections.emptyList();

        if (!hnswEnabled) {
            if (prefs.getBoolean(
                    AppSourceMetadataUpdater.PREF_USE_SOURCE_DESCRIPTIONS, true)) {
                sourceTextByPackage = dataHandler.getAppSourceSemanticTextByPackage();
            }
            return;
        }

        SemanticHnswIndex index = SemanticHnswIndex.getInstance();
        index.ensureReady(dataHandler, prefs, semanticDimensions);
        if (!index.isReadyFor(semanticDimensions)) return;
        hnswReady = true;

        int candidateCount = Math.max(48, Math.min(192, getMaxResultCount() * 3));
        hnswHits = index.search(
                preparedSemanticQuery,
                candidateCount,
                SemanticHnswIndex.parseEfSearch(prefs));
        for (SemanticHnswIndex.Hit hit : hnswHits) {
            if (hit == null || hit.pojo == null || hit.pojo.id == null) continue;
            semanticScoresById.put(hit.pojo.id, hit.score);
        }
    }

    private String sourceSemanticText(Pojo pojo) {
        if (sourceTextByPackage.isEmpty() || pojo == null) return null;
        String packageName = null;
        if (pojo instanceof AppPojo) {
            packageName = ((AppPojo) pojo).packageName;
        } else if (pojo instanceof ShortcutPojo) {
            packageName = ((ShortcutPojo) pojo).packageName;
        }
        return packageName == null ? null : sourceTextByPackage.get(packageName);
    }

    private void addHnswSemanticMatches() {
        if (hnswHits.isEmpty() || isCancelled()) return;

        List<Pojo> semanticMatches = new ArrayList<>();
        int checked = 0;
        for (SemanticHnswIndex.Hit hit : hnswHits) {
            if ((checked++ & 31) == 0 && isCancelled()) return;
            if (hit == null || hit.pojo == null) continue;

            Pojo pojo = hit.pojo;
            if (lexicalIds.contains(pojo.id)
                    || hit.score < semanticThreshold
                    || !isVisibleHnswCandidate(pojo)) {
                continue;
            }

            if (semanticRerank) {
                pojo.relevance = hybridRelevance(pojo, 0, hit.score, false);
            } else {
                pojo.relevance = 120 + Math.round(hit.score * 280f);
                if (pojo.isDisabled()) pojo.relevance -= 200;
            }
            promoteLaunchTarget(pojo);
            semanticMatches.add(pojo);
                found.put(pojo.id,pojo);
        }

        acceptRanked(semanticMatches);
    }

    private int normalizeLocalLexicalRelevance(int rawRelevance) {
        // Monotonic compression: no assumptions about FuzzyScoreV1/V2 numeric range, while retaining
        // their ordering for one query. Passive configured search providers are currently -500, so
        // even the low end of this local band stays ahead of them (including the disabled penalty).
        double normalized = Math.tanh(rawRelevance / 350.0d);
        return 100 + (int) Math.round(160.0d * normalized);
    }

    private int hybridRelevance(Pojo pojo, int providerRelevance, float semanticScore,
                                boolean providerMatched) {
        float lexical = lexicalQuality(query, pojo, providerMatched);
        float provider = normalizeProviderRelevance(providerRelevance);
        float combined = (1f - semanticWeight) * lexical + semanticWeight * clamp01(semanticScore);
        combined += 0.12f * provider;

        String normalizedQuery = normalize(query);
        String normalizedName = normalize(pojo.getName());
        if (!normalizedQuery.isEmpty() && normalizedName.equals(normalizedQuery)) {
            combined += 0.38f;
        } else if (!normalizedQuery.isEmpty() && normalizedName.startsWith(normalizedQuery)) {
            combined += 0.22f;
        } else if (!normalizedQuery.isEmpty() && normalizedName.contains(normalizedQuery)) {
            combined += 0.10f;
        }

        Integer history = knownIds == null ? null : knownIds.get(pojo.id);
        if (history != null && history > 0) combined += Math.min(0.12f, history * 0.025f);

        int result = Math.round(combined * 10000f);
        if (pojo.isDisabled()) result -= 1200;
        return result;
    }

    private boolean isExactReachabilityMatch(Pojo pojo) {
        if (pojo == null || pojo instanceof SearchPojo) return false;

        String normalizedQuery = normalize(query);
        String normalizedName = normalize(pojo.getName());
        return !normalizedQuery.isEmpty() && normalizedName.equals(normalizedQuery);
    }

    private void promoteLaunchTarget(Pojo pojo) {
        if (pojo == null || pojo instanceof SearchPojo) return;
        int quality = SearchMatchQuality.rank(normalize(query), normalize(pojo.getName()), candidateText(pojo));
        if (quality == 5) {
            pojo.relevance = EXACT_REACHABILITY_RELEVANCE;
        } else if (quality > 0) {
            int localOrder = Math.max(-49_999, Math.min(49_999, pojo.relevance));
            pojo.relevance = 100_000 + quality * 180_000 + localOrder;
        }
    }

    private float lexicalQuality(String rawQuery, Pojo pojo, boolean providerMatched) {
        String q = normalize(rawQuery);
        if (q.isEmpty() || pojo == null) return 0f;

        String name = normalize(pojo.getName());
        String candidate = candidateText(pojo);
        if (name.equals(q)) return 1f;
        if (name.startsWith(q)) return 0.95f;
        if (containsTokenPrefix(name, q)) return 0.90f;
        if (name.contains(q)) return 0.86f;
        if (candidate.contains(q)) return 0.80f;

        String[] queryTokens = q.split("\\s+");
        boolean allTokens = true;
        int found = 0;
        for (String token : queryTokens) {
            if (token.isEmpty()) continue;
            if (candidate.contains(token)) found++;
            else allTokens = false;
        }
        if (allTokens && found > 0) return 0.78f;
        if (found > 0) return Math.min(0.68f, 0.36f + 0.10f * found);
        return providerMatched ? 0.42f : 0f;
    }

    private String candidateText(Pojo pojo) {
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

    private boolean containsTokenPrefix(String name, String query) {
        if (name.isEmpty() || query.isEmpty() || query.indexOf(' ') >= 0) return false;
        for (String token : name.split("\\s+")) {
            if (token.startsWith(query)) return true;
        }
        return false;
    }

    private float normalizeProviderRelevance(int relevance) {
        float positive = Math.max(0f, relevance);
        return positive <= 0f ? 0f : positive / (positive + 350f);
    }

    private String normalize(String value) {
        if (value == null) return "";
        return value.toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ")
                .trim();
    }

    private float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private String getStringPreference(String key, String fallback) {
        try {
            return prefs.getString(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    private int parseIntPreference(String key, int fallback, int min, int max) {
        try {
            int value = Integer.parseInt(prefs.getString(key, Integer.toString(fallback)));
            return Math.max(min, Math.min(max, value));
        } catch (NumberFormatException | ClassCastException e) {
            return fallback;
        }
    }

    private float parseFloatPreference(String key, float fallback, float min, float max) {
        try {
            float value = Float.parseFloat(prefs.getString(key, Float.toString(fallback)));
            return Math.max(min, Math.min(max, value));
        } catch (NumberFormatException | ClassCastException e) {
            return fallback;
        }
    }

    public static void clearMaxResultCountCache() {
        // Retained for callers compiled against the former API. Result limits now
        // belong to each QuerySearcher instance, so a new query always reads the
        // current settings automatically. No global cache remains to clear.
    }
}
