package fr.neamar.kiss.searcher;

import java.util.Locale;
import java.util.regex.Pattern;

/** Type-neutral relevance tiers; recency/provider scores only break ties. */
final class SearchMatchQuality {
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private SearchMatchQuality() {}
    static String normalize(String text) {
        return text == null ? "" : SEPARATORS.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }
    /** Prepare normalized query tokens once for the entire saved-history/provider pass. */
    static Prepared prepare(String normalizedQuery) {
        return new Prepared(normalizedQuery);
    }

    static int rank(String q, String name, String candidate) {
        return prepare(q).rank(name, candidate);
    }

    static final class Prepared {
        final String query;
        final String[] tokens;

        private Prepared(String normalizedQuery) {
            query = normalizedQuery;
            tokens = normalizedQuery.split(" ");
        }

        int rank(String name, String candidate) {
            if (query.isEmpty()) return 0;
            if (name.equals(query)) return 5;
            if (containsAtWordBoundary(name, query, true)) return 4;
            boolean allNameWords = true;
            for (String token : tokens) {
                if (!containsAtWordBoundary(name, token, true)) { allNameWords = false; break; }
            }
            if (allNameWords) return 4;
            if (containsAtWordBoundary(name, query, false)) return 3;
            if (query.length() < 2) return 0;
            if (candidate.contains(query)) return 2;
            boolean any = false, all = true;
            for (String token : tokens) {
                if (token.isEmpty()) continue;
                if (candidate.contains(token)) any = true; else all = false;
            }
            return all && any ? 2 : any ? 1 : 0;
        }
    }

    // Equivalent to padding each normalized label and needle with spaces, without
    // constructing a fresh label and needle for each candidate on the typing thread.
    private static boolean containsAtWordBoundary(String value, String needle, boolean endBoundary) {
        for (int pos = value.indexOf(needle); pos >= 0; pos = value.indexOf(needle, pos + 1)) {
            int end = pos + needle.length();
            if ((pos == 0 || value.charAt(pos - 1) == ' ')
                    && (!endBoundary || end == value.length() || value.charAt(end) == ' ')) return true;
            if (pos == value.length()) break;
        }
        return false;
    }
}
