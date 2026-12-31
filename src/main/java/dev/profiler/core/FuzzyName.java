package dev.profiler.core;

import java.util.Locale;

/** How close a half-remembered name is to a real one: typos, swapped letters, extra digits and prefixes are forgiven. */
public final class FuzzyName {
    private FuzzyName() {}

    /** Lower case, digits that stand for letters turned back, other digits and underscores dropped. */
    static String plain(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toLowerCase(Locale.ROOT).toCharArray()) {
            c = switch (c) { case '0' -> 'o'; case '1' -> 'i'; case '3' -> 'e'; case '4' -> 'a'; case '5' -> 's'; case '7' -> 't'; default -> c; };
            if (Character.isLetter(c)) b.append(c);
        }
        return b.toString();
    }

    /** Edits a query of this length may be off by. */
    static int allowed(int len) { return len < 4 ? 0 : len < 6 ? 1 : len < 10 ? 2 : 3; }

    /**
     * Lower is closer; NaN when it isn't close. The query may match any part of the name (a missing prefix or
     * suffix costs little, so "layernam" finds "PlayerName"); letters the name has beyond the match break ties.
     */
    public static double distance(String query, String name) {
        String q = plain(query), n = plain(name);
        if (q.length() < 4 || n.length() < 3) return Double.NaN;
        int edits = Math.min(part(q, n), whole(q, n));
        if (edits > allowed(q.length())) return Double.NaN;
        return edits + 0.05 * Math.abs(n.length() - q.length());
    }

    private static int whole(String q, String n) { return dp(q, n, false); }
    private static int part(String q, String n) { return dp(q, n, true); }

    /** Edit distance with swapped neighbours as one edit; anywhere: the match may start and end inside n. */
    private static int dp(String q, String n, boolean anywhere) {
        int[] two = null, prev = new int[n.length() + 1];
        for (int j = 0; j <= n.length(); j++) prev[j] = anywhere ? 0 : j;
        for (int i = 1; i <= q.length(); i++) {
            int[] cur = new int[n.length() + 1];
            cur[0] = i;
            for (int j = 1; j <= n.length(); j++) {
                int c = Math.min(Math.min(prev[j], cur[j - 1]) + 1, prev[j - 1] + (q.charAt(i - 1) == n.charAt(j - 1) ? 0 : 1));
                if (two != null && j > 1 && q.charAt(i - 1) == n.charAt(j - 2) && q.charAt(i - 2) == n.charAt(j - 1)) c = Math.min(c, two[j - 2] + 1);
                cur[j] = c;
            }
            two = prev;
            prev = cur;
        }
        if (!anywhere) return prev[n.length()];
        int best = Integer.MAX_VALUE;
        for (int v : prev) best = Math.min(best, v);
        return best;
    }
}
