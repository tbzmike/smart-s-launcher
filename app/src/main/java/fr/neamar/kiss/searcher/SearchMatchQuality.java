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
    static int rank(String q, String name, String candidate) {
        if (q.isEmpty()) return 0;
        if (name.equals(q)) return 5;
        String words = " " + name + " ";
        if (words.contains(" " + q + " ")) return 4;
        boolean allNameWords = true;
        for (String token : q.split(" ")) {
            if (!words.contains(" " + token + " ")) { allNameWords = false; break; }
        }
        if (allNameWords) return 4;
        if (name.startsWith(q) || words.contains(" " + q)) return 3;
        if (q.length() < 2) return 0;
        if (candidate.contains(q)) return 2;
        boolean any = false, all = true;
        for (String token : q.split(" ")) {
            if (token.isEmpty()) continue;
            if (candidate.contains(token)) any = true; else all = false;
        }
        return all && any ? 2 : any ? 1 : 0;
    }
}
