package dev.profiler.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Linguistic markers of one chat message, as count keys (stored per player, compared as shares):
 * how sentences start and end, apostrophes, "u"/"ur", how they laugh, emoticons, other languages,
 * and keyboard layout from typos (a wrong letter that sits next to the right one on QWERTZ or AZERTY
 * but not on QWERTY). Style can be changed on purpose; layout typos and native language mostly can't.
 */
public final class Lingo {
    private Lingo() {}

    private static final Set<String> NO_APOS = Set.of("dont", "cant", "wont", "didnt", "isnt", "doesnt", "im", "youre", "thats", "whats", "ive", "theyre", "wasnt", "aint", "lets", "hes", "shes", "couldnt", "shouldnt", "wouldnt");
    private static final Set<String> SHORT_U = Set.of("u", "ur", "r", "ya", "urself", "pls", "plz", "ty", "thx", "rn", "ngl", "idk", "tbh", "imo", "wdym", "smh");

    private static final Map<String, Set<String>> LANG = new HashMap<>();
    private static final Map<String, Set<String>> LANG_STRONG = new HashMap<>();
    static {
        LANG.put("German", Set.of("ich", "nicht", "und", "das", "ist", "ein", "eine", "du", "wir", "mit", "auf", "aber", "auch", "noch", "schon", "bin", "hab", "habe", "nein", "warum", "wie", "jetzt", "mal", "kann", "danke", "bitte", "was", "der", "die", "den", "dem", "sind", "wer", "weil"));
        LANG_STRONG.put("German", Set.of("digga", "alter", "nicht", "ich", "warum", "danke", "bitte", "jetzt", "schon"));
        LANG.put("French", Set.of("je", "tu", "est", "pas", "les", "des", "une", "oui", "pourquoi", "avec", "mais", "moi", "toi", "vous", "nous", "merci", "bah", "trop", "comme", "quoi", "suis", "fait", "c'est", "j'ai"));
        LANG_STRONG.put("French", Set.of("mdr", "ptdr", "pourquoi", "merci", "c'est", "j'ai", "suis", "quoi", "oui"));
        LANG.put("Spanish", Set.of("que", "el", "los", "las", "por", "para", "pero", "porque", "como", "esta", "eres", "soy", "tengo", "gracias", "hola", "bueno", "nada", "muy", "yo", "es", "una", "con"));
        LANG_STRONG.put("Spanish", Set.of("jaja", "jajaja", "jajajaja", "gracias", "hola", "porque", "tengo", "eres", "pero"));
        LANG.put("Dutch", Set.of("ik", "niet", "het", "een", "wat", "jij", "maar", "ook", "nog", "waarom", "hoe", "heb", "hallo", "wel", "zijn", "gwn", "mn", "je", "dat", "van", "kan"));
        LANG_STRONG.put("Dutch", Set.of("niet", "waarom", "gwn", "jij", "heb", "ik"));
        LANG.put("Polish", Set.of("nie", "jest", "się", "sie", "co", "jak", "ale", "czy", "mnie", "mam", "tak", "dobra", "kurwa", "siema", "ja", "ty", "to"));
        LANG_STRONG.put("Polish", Set.of("kurwa", "siema", "się", "sie", "jest", "czy", "mnie", "dobra"));
        LANG.put("Portuguese", Set.of("não", "nao", "voce", "você", "que", "mas", "obrigado", "tá", "kkk", "kkkk", "vc", "eu", "tu", "isso", "muito", "tem"));
        LANG_STRONG.put("Portuguese", Set.of("não", "nao", "voce", "você", "obrigado", "kkk", "kkkk", "kkkkk", "vc", "muito"));
        LANG.put("Turkish", Set.of("ve", "bir", "bu", "ne", "ben", "sen", "değil", "degil", "evet", "hayır", "tamam", "kanka", "abi", "çok", "cok"));
        LANG_STRONG.put("Turkish", Set.of("kanka", "değil", "degil", "evet", "tamam", "abi"));
    }

    /** Count keys for one message (vocab: common words, for keyboard-layout typos; may be null). */
    public static List<String> markers(String msg, List<String> words, Map<String, Integer> vocab) {
        List<String> out = new ArrayList<>();
        String t = msg.strip();
        if (t.isEmpty()) return out;
        char c0 = t.charAt(0);
        if (Character.isLetter(c0)) out.add(Character.isLowerCase(c0) ? "start:lower" : "start:upper");
        char cl = t.charAt(t.length() - 1);
        out.add(cl == '.' || cl == '!' || cl == '?' ? "end:punct" : "end:none");
        if (t.contains("...")) out.add("ellipsis");
        if (t.contains("!!")) out.add("multi!");
        if (t.contains("??")) out.add("multi?");
        for (String e : new String[]{":)", ":(", ":D", ":P", ";)", "<3", ":/", ":3", "xD", "XD", "o7", ":v"}) if (t.contains(e)) out.add("emote:" + e);
        if (t.codePoints().anyMatch(cp -> Character.UnicodeBlock.of(cp) == Character.UnicodeBlock.CYRILLIC)) out.add("lang:Cyrillic");
        Map<String, Integer> hits = new HashMap<>();
        boolean strong = false;
        String lang = null;
        for (String raw : t.split("\\s+")) {
            String w = raw.toLowerCase(Locale.ROOT).replaceAll("^[^\\p{L}']+|[^\\p{L}']+$", "");
            if (w.isEmpty()) continue;
            if (raw.equals("i")) out.add("i:lower");
            else if (raw.equals("I")) out.add("i:upper");
            if (NO_APOS.contains(w)) out.add("apos:none");
            else if (w.contains("'") && NO_APOS.contains(w.replace("'", ""))) out.add("apos:yes");
            if (SHORT_U.contains(w)) out.add("short:" + w);
            String laugh = laugh(w);
            if (laugh != null) out.add("laugh:" + laugh);
            for (var e : LANG.entrySet()) {
                if (e.getValue().contains(w)) {
                    hits.merge(e.getKey(), 1, Integer::sum);
                    if (LANG_STRONG.get(e.getKey()).contains(w)) { strong = true; lang = e.getKey(); }
                }
            }
        }
        String best = null;
        int bh = 0;
        for (var e : hits.entrySet()) if (e.getValue() > bh) { bh = e.getValue(); best = e.getKey(); }
        if (best != null && (bh >= 3 || (bh >= 2 && strong && best.equals(lang)))) out.add("lang:" + best);
        return out;
    }

    static String laugh(String w) {
        if (w.matches("(ha){2,}h?")) return "haha";
        if (w.matches("(he){2,}h?")) return "hehe";
        if (w.matches("(ja){2,}")) return "jaja";
        if (w.matches("k{3,}")) return "kkk";
        if (w.matches("lo+l")) return "lol";
        if (w.matches("lmf?a+o+")) return w.contains("f") ? "lmfao" : "lmao";
        if (w.matches("x+d+")) return "xd";
        if (w.equals("rofl") || w.equals("kek") || w.equals("lul")) return w;
        return null;
    }

    private static final String[] QWERTY = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    private static final String[] QWERTZ = {"qwertzuiop", "asdfghjkl", "yxcvbnm"};
    private static final String[] AZERTY = {"azertyuiop", "qsdfghjklm", "wxcvbn"};

    private static boolean adjacent(String[] rows, char a, char b) {
        int[] pa = pos(rows, a), pb = pos(rows, b);
        if (pa == null || pb == null) return false;
        int dr = Math.abs(pa[0] - pb[0]), dc = pb[1] - pa[1];
        if (dr == 0) return Math.abs(dc) == 1;
        if (dr != 1) return false;
        // staggered rows: a key touches the two keys below/above it
        int lower = pa[0] < pb[0] ? 1 : -1;
        return lower == 1 ? (dc == 0 || dc == -1) : (dc == 0 || dc == 1);
    }

    private static int[] pos(String[] rows, char c) {
        for (int r = 0; r < rows.length; r++) {
            int i = rows[r].indexOf(c);
            if (i >= 0) return new int[]{r, i};
        }
        return null;
    }

    /**
     * Typo votes, QWERTY against each other layout head to head: {QWERTY vs QWERTZ, QWERTZ, QWERTY vs AZERTY,
     * AZERTY}. A word one wrong letter from a common word votes for a layout when the wrong letter sits next to
     * the right one there and not on the other. (Asking "next to it on QWERTY only, on neither of the others"
     * left QWERTY just z/x, so it almost never won and everyone came out QWERTZ or AZERTY.)
     */
    public static int[] layoutVotes(Iterable<String> words, Map<String, Integer> vocab) {
        int[] v = new int[4];
        if (vocab == null) return v;
        for (String w : words) {
            if (w.length() < 3 || w.length() > 12 || vocab.containsKey(w) || !w.matches("[a-z]+")) continue;
            boolean[] hit = new boolean[4];
            for (int i = 0; i < w.length(); i++) {
                char typed = w.charAt(i);
                for (char c = 'a'; c <= 'z'; c++) {
                    if (c == typed) continue;
                    Integer df = vocab.get(w.substring(0, i) + c + w.substring(i + 1));
                    if (df == null || df < 20) continue;
                    boolean q = adjacent(QWERTY, c, typed), z = adjacent(QWERTZ, c, typed), a = adjacent(AZERTY, c, typed);
                    if (q && !z) hit[0] = true;
                    if (z && !q) hit[1] = true;
                    if (q && !a) hit[2] = true;
                    if (a && !q) hit[3] = true;
                }
            }
            if (hit[0] != hit[1]) v[hit[0] ? 0 : 1]++;   // both ways: says nothing
            if (hit[2] != hit[3]) v[hit[2] ? 2 : 3]++;
        }
        return v;
    }
}
