package dev.profiler.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chat stylometry: turns one chat message into hashed style features (character n-grams with the
 * original case, lower-cased words, and flags for length, capitals, punctuation, emoji, laughs,
 * apostrophe habits, repeated letters and typing gaps). Shared by the trainer and the mod.
 */
public final class ChatStyle {
    private ChatStyle() {}

    public static final int DIM = 2048;

    private static final Pattern WORD = Pattern.compile("[a-z0-9']+");
    private static final Set<String> LAUGH = Set.of("lol", "lmao", "lmfao", "haha", "hahaha", "xd", "xdd", "kek", "lel", "rofl", "lmaoo", "lool");
    private static final Set<String> NOAPOS = Set.of("dont", "cant", "wont", "im", "didnt", "isnt", "doesnt", "thats", "youre", "ive", "ill", "id", "wasnt", "arent", "whats", "lets", "hes", "shes", "theyre");
    private static final Set<String> APOS = Set.of("don't", "can't", "won't", "i'm", "didn't", "isn't", "doesn't", "that's", "you're", "i've", "i'll", "i'd", "wasn't", "aren't", "what's", "let's", "he's", "she's", "they're");
    private static final Set<String> SHORT = Set.of("u", "ur", "r", "y", "pls", "plz", "ppl", "bc", "cuz", "idk", "rn", "tho", "ngl", "imo", "btw", "w", "l", "mb", "ty", "thx", "np", "k", "kk", "ok", "okay", "omg", "wtf", "bruh", "bro");
    public static final Set<String> POSITIVE = Set.of("gg", "ggs", "gj", "wp", "nice", "ty", "thx", "thanks", "thank", "pls", "please", "sorry", "mb", "lol", "haha", "love", "cool", "good", "great", "np", "welcome", "hi", "hello", "hey", "yo", "glhf", "gl");
    public static final Set<String> NEGATIVE = Set.of("trash", "noob", "bad", "stupid", "idiot", "dumb", "shut", "stfu", "kys", "ez", "loser", "cringe", "garbage", "hate", "annoying", "cheater", "hacker", "hacking", "hacks", "report", "toxic", "retard", "retarded", "fuck", "fucking", "shit", "bitch", "ass", "dick", "damn", "wtf", "l", "ratio", "cry", "cope", "mad");

    /** Lower-case word tokens. */
    public static List<String> words(String msg) {
        List<String> out = new ArrayList<>();
        Matcher m = WORD.matcher(msg.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String w = m.group();
            while (w.startsWith("'")) w = w.substring(1);
            while (w.endsWith("'")) w = w.substring(0, w.length() - 1);
            if (!w.isEmpty()) out.add(w);
        }
        return out;
    }

    public static int bucket(String feature) {
        int h = feature.hashCode() * 0x9E3779B1;
        h ^= h >>> 15;
        return Math.floorMod(h, DIM);
    }

    /** Style flags of one message (also used by the personality traits). gapSeconds &lt; 0 if unknown. */
    public static List<String> flags(String msg, double gapSeconds) {
        List<String> f = new ArrayList<>();
        int len = msg.length();
        f.add(len <= 3 ? "f:len0" : len <= 10 ? "f:len1" : len <= 25 ? "f:len2" : len <= 60 ? "f:len3" : "f:len4");
        int letters = 0, upper = 0;
        boolean nonAscii = false, digit = false, rep = false;
        char prev = 0;
        int run = 0;
        for (int i = 0; i < len; i++) {
            char c = msg.charAt(i);
            if (Character.isLetter(c)) { letters++; if (Character.isUpperCase(c)) upper++; }
            if (Character.isDigit(c)) digit = true;
            if (c > 0x2000) nonAscii = true;
            if (Character.isLetter(c) && Character.toLowerCase(c) == Character.toLowerCase(prev)) { run++; if (run >= 2) rep = true; }
            else run = 0;
            prev = c;
        }
        char first = 0;
        for (int i = 0; i < len; i++) if (Character.isLetter(msg.charAt(i))) { first = msg.charAt(i); break; }
        if (first != 0 && Character.isUpperCase(first)) f.add("f:capstart");
        if (letters > 0 && upper == 0) f.add("f:lowerall");
        if (letters >= 3 && upper == letters) f.add("f:allcaps");
        String t = msg.strip();
        if (!t.isEmpty()) {
            char last = t.charAt(t.length() - 1);
            if (last == '.') f.add("f:enddot");
            if (last == '?') f.add("f:endq");
            if (last == '!') f.add("f:endexcl");
            if (last == ',') f.add("f:endcomma");
        }
        if (msg.contains("?") && !msg.endsWith("?")) f.add("f:midq");
        if (msg.contains("!!") || msg.contains("??") || msg.contains("?!")) f.add("f:multipunct");
        if (msg.contains("...")) f.add("f:ellipsis");
        if (msg.contains(":)") || msg.contains(":(") || msg.contains(":D") || msg.contains(":P") || msg.contains(";)") || msg.contains(":/") || msg.contains("):") || msg.contains("<3")) f.add("f:emoticon");
        if (nonAscii) f.add("f:unicode");
        if (digit) f.add("f:digit");
        if (rep) f.add("f:repeat");
        for (String w : words(msg)) {
            if (LAUGH.contains(w)) f.add("f:laugh");
            if (NOAPOS.contains(w)) f.add("f:noapos");
            if (APOS.contains(w)) f.add("f:apos");
            if (SHORT.contains(w)) f.add("f:short:" + w);
        }
        if (gapSeconds >= 0) f.add(gapSeconds < 2 ? "f:gap0" : gapSeconds < 5 ? "f:gap1" : gapSeconds < 15 ? "f:gap2" : gapSeconds < 60 ? "f:gap3" : "f:gap4");
        return f;
    }

    /**
     * Adds one message's features to a per-player count vector. Character 2..4-grams keep case and
     * punctuation (they carry most of the style); word unigrams are lower-cased; flags weigh 2.
     */
    public static void addMessage(float[] counts, String msg, double gapSeconds) {
        String s = " " + msg.strip() + " ";
        int n = s.length();
        for (int k = 2; k <= 4; k++)
            for (int i = 0; i + k <= n; i++) counts[bucket("c" + k + ":" + s.substring(i, i + k))] += 1f;
        for (String w : words(msg)) counts[bucket("w:" + w)] += 1f;
        for (String fl : flags(msg, gapSeconds)) counts[bucket(fl)] += 2f;
    }

    /**
     * TF-IDF weighted, sublinear (log) counts, L2 normalised; then, if a population centre is given, the centre
     * is subtracted and the result normalised again, so only how a player differs from everyone else counts.
     */
    public static double[] tfidf(float[] counts, float[] idf, float[] center) {
        double[] v = tfidf(counts, idf);
        if (center == null) return v;
        double ss = 0;
        for (int i = 0; i < DIM; i++) { v[i] -= center[i]; ss += v[i] * v[i]; }
        if (ss > 0) {
            double inv = 1 / Math.sqrt(ss);
            for (int i = 0; i < DIM; i++) v[i] *= inv;
        }
        return v;
    }

    public static double[] tfidf(float[] counts, float[] idf) {
        double[] v = new double[DIM];
        double ss = 0;
        for (int i = 0; i < DIM; i++) {
            if (counts[i] <= 0) continue;
            double x = (1 + Math.log(counts[i])) * (idf == null ? 1 : idf[i]);
            v[i] = x;
            ss += x * x;
        }
        if (ss > 0) {
            double inv = 1 / Math.sqrt(ss);
            for (int i = 0; i < DIM; i++) v[i] *= inv;
        }
        return v;
    }

    public static double cosine(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }

    /**
     * A rare token is a word few players use (not in the shared vocabulary). Recurring rare tokens are
     * the strongest single chat tell: personal misspellings ("woner", "igues", "oyu") and pet words.
     */
    public static boolean isCandidateRare(String w, Map<String, Integer> vocab, Set<String> names) {
        if (w.length() < 3 || w.length() > 20) return false;
        if (vocab.containsKey(w)) return false;
        if (names != null && names.contains(w)) return false;
        boolean letter = false;
        for (int i = 0; i < w.length(); i++) if (Character.isLetter(w.charAt(i))) { letter = true; break; }
        return letter;
    }

    /** Damerau-Levenshtein (optimal string alignment) distance, capped. */
    public static int editDistance(String a, String b, int cap) {
        int n = a.length(), m = b.length();
        if (Math.abs(n - m) > cap) return cap + 1;
        int[][] d = new int[n + 1][m + 1];
        for (int i = 0; i <= n; i++) d[i][0] = i;
        for (int j = 0; j <= m; j++) d[0][j] = j;
        for (int i = 1; i <= n; i++) {
            int rowMin = Integer.MAX_VALUE;
            for (int j = 1; j <= m; j++) {
                int c = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                int v = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + c);
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1))
                    v = Math.min(v, d[i - 2][j - 2] + 1);
                d[i][j] = v;
                rowMin = Math.min(rowMin, v);
            }
            if (rowMin > cap) return cap + 1;
        }
        return d[n][m];
    }

    private static volatile Set<String> dictionary;

    /** English words from Minecraft's own en_us.json (on the classpath in game and in the trainer). */
    public static Set<String> dictionary() {
        Set<String> d = dictionary;
        if (d != null) return d;
        Set<String> out = new java.util.HashSet<>();
        try (java.io.InputStream in = ChatStyle.class.getResourceAsStream("/assets/minecraft/lang/en_us.json")) {
            if (in != null) {
                String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                Matcher m = Pattern.compile("[A-Za-z]{2,}").matcher(text);
                while (m.find()) out.add(m.group().toLowerCase(Locale.ROOT));
            }
        } catch (Exception ignored) {
        }
        dictionary = out;
        return out;
    }

    /**
     * If w looks like a misspelling of a common word, returns that word (else null). Common = used by
     * at least minDf players. Ties go to the more common word.
     */
    public static String misspellingOf(String w, Map<String, Integer> vocab, int minDf) {
        return misspellingOf(w, vocab, null, minDf);
    }

    /** As above; words that 3+ players use (lowDf) are shared vocabulary, not one person's misspelling. */
    public static String misspellingOf(String w, Map<String, Integer> vocab, Map<String, Integer> lowDf, int minDf) {
        if (w.length() < 3 || vocab.containsKey(w) || dictionary().contains(w)) return null;
        if (lowDf != null && lowDf.getOrDefault(w, 0) >= 3) return null;
        for (int i = 0; i < w.length(); i++) if (!Character.isLetter(w.charAt(i))) return null;
        String best = null;
        int bestD = 3, bestDf = 0;
        int cap = w.length() <= 5 ? 1 : 2;
        for (Map.Entry<String, Integer> e : vocab.entrySet()) {
            int df = e.getValue();
            if (df < minDf) continue;
            String v = e.getKey();
            if (v.length() < 3 || Math.abs(v.length() - w.length()) > cap) continue;
            int d = editDistance(w, v, cap);
            if (d <= cap && (d < bestD || (d == bestD && df > bestDf))) { best = v; bestD = d; bestDf = df; }
        }
        return best;
    }

    /** Parses "name: message" style chat lines when name is a known player. Returns {name, message} or null. */
    public static String[] parseChat(String line, java.util.function.Predicate<String> isName) {
        Matcher m = SPEAKER.matcher(line);
        int from = 0;
        while (m.find(from)) {
            String name = m.group(1);
            if (isName.test(name)) {
                String msg = line.substring(m.end()).strip();
                return msg.isEmpty() ? null : new String[]{name, msg};
            }
            from = m.start(1) + 1;
            if (from >= line.length()) break;
        }
        return null;
    }

    private static final Pattern SPEAKER = Pattern.compile("(?<![A-Za-z0-9_])([A-Za-z0-9_]{3,16})(?::| »| >) ");
}
