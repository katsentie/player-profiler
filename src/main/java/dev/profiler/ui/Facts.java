package dev.profiler.ui;

import dev.profiler.analysis.LinkScorer;
import dev.profiler.analysis.Summary;
import dev.profiler.core.Habits;
import dev.profiler.core.Models;
import dev.profiler.core.SensHistory;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A profile boiled down to short facts: stat tiles (one number each), chips (one trait each) and faces.
 * Every fact carries its detail as hover lines. Shared by the player screen and the chat report.
 * Built on the analysis thread.
 */
public final class Facts {
    public record Tile(String label, String value, int color, String sub, List<String> tip) {}
    public record Chip(String group, String text, int color, List<String> tip) {}
    public record Face(String uuid, String name, int n, String unit) {}

    public static final String SETUP = "setup", WRITING = "writing", WORDS = "words";
    static final int WHITE = 0xFFFFFF, MUTED = 0x6A6A6A;

    public final List<Tile> tiles = new ArrayList<>();
    public final List<Chip> chips = new ArrayList<>();
    public final List<Face> near = new ArrayList<>(), fights = new ArrayList<>();
    public final List<String> aka = new ArrayList<>();
    public final double[] hours, traits;
    public final String archetype;

    private Facts(Summary s) {
        hours = s.hours;
        traits = s.traitPct;
        archetype = s.archetype;
    }

    public static Facts of(Summary s, Models m, ProfileStore st) {
        Facts f = new Facts(s);
        PlayerProfile p = s.snap;
        for (PlayerProfile.NameRecord r : p.names) if (!r.name.equals(s.name)) f.aka.add(r.name);
        f.sens(s, m);
        f.ping(s);
        f.tiles.add(new Tile("PLAYED", LinkScorer.dur((long) (p.presenceSeconds * 1000)), WHITE, p.sessions.size() + "x",
            List.of(p.sessions.size() + " sessions", "first seen " + Report.day(p.firstSeen), "last seen " + Report.ago(p.lastSeen))));
        f.chat(s, m);
        f.clock(s);
        f.tiles.add(new Tile("HITS", p.hitsDealt + " / " + p.hitsTaken, WHITE, null,
            List.of("hits dealt / hits taken", "(only hits you could see)")));
        f.habits(s);
        f.client(s);
        f.writing(s);
        f.words(s, m);
        if (st != null) {
            faces(f.near, p.near, st, 6, "s near");
            java.util.Map<String, Integer> fights = new java.util.HashMap<>(p.hitsOn);
            for (var e : p.hitsBy.entrySet()) fights.merge(e.getKey(), e.getValue(), Integer::sum);
            faces(f.fights, fights, st, 6, " hits");
        }
        return f;
    }

    // ---------------------------------------------------------------------------------------- tiles

    private void sens(Summary s, Models m) {
        List<SensHistory.Period> per = s.sensPeriods;
        if (!s.hasSens()) {
            tiles.add(new Tile("SENS", "-", MUTED, s.snap.sensTotal + "/50",
                List.of("mouse sensitivity", "needs 50 clean turns, has " + s.snap.sensTotal)));
            return;
        }
        List<String> tip = new ArrayList<>();
        tip.add("mouse sensitivity (exact slider value)");
        double chance = m.sens.chance(s.sens.pct(), Math.max(s.sens.tol(), 0.02) + 0.01);
        tip.add(String.format(Locale.ROOT, "about 1 in %d players use it", Math.round(1 / chance)));
        if (per.size() > 1) {
            tip.add("");
            tip.add("settings over time:");
            for (SensHistory.Period q : per)
                tip.add(String.format(Locale.ROOT, "  %.2f%%  %s - %s  (%d turns)", q.pct(), Report.dayOnly(q.from()), Report.dayOnly(q.to()), q.est().n()));
        } else {
            tip.add(String.format(Locale.ROOT, "fit %.2f on %d turns, ±%.2f", s.sens.score(), s.sens.n(), s.sens.tol()));
        }
        String sub = per.size() > 1 ? String.format(Locale.ROOT, "was %.2f", per.get(per.size() - 2).pct())
            : "1 in " + Math.round(1 / chance);
        tiles.add(new Tile("SENS", String.format(Locale.ROOT, "%.2f%%", s.sens.pct()), WHITE, sub, tip));
    }

    private void ping(Summary s) {
        if (s.pingSessions == 0) {
            tiles.add(new Tile("PING", "-", MUTED, null, List.of("ping: not measured yet")));
            return;
        }
        List<String> tip = new ArrayList<>(List.of(
            String.format(Locale.ROOT, "lowest ping they reach: %.0f ms", s.pingFloor),
            String.format(Locale.ROOT, "usual: %.0f ms over %d sessions", s.pingMed, s.pingSessions),
            "a VPN can only add ping, so the floor is what links accounts"));
        boolean jumpy = Double.isFinite(s.pingSpread) && s.pingSpread > 60;
        if (jumpy) tip.add(String.format(Locale.ROOT, "jumps a lot (spread %.0f ms): VPN or several devices?", s.pingSpread));
        tiles.add(new Tile("PING", String.format(Locale.ROOT, "%.0fms", s.pingFloor), jumpy ? Text.WARN : WHITE,
            String.format(Locale.ROOT, "~%.0f", s.pingMed), tip));
    }

    private void chat(Summary s, Models m) {
        PlayerProfile p = s.snap;
        List<String> tip = new ArrayList<>();
        tip.add(p.msgs + " messages" + (p.msgs > 0 ? String.format(Locale.ROOT, ", %.0f chars on average", (double) p.chatChars / p.msgs) : ""));
        String sub = null;
        if (Double.isFinite(s.typing)) {
            double cps = Math.exp(s.typing);
            sub = String.format(Locale.ROOT, "%.1f/s", cps);
            tip.add(String.format(Locale.ROOT, "types %.1f chars/s at their quickest (median player %.1f)", cps, Math.exp(m.typing.mu)));
        }
        if (s.silent) tip.add("plays a lot, says nothing (alts often go quiet)");
        tiles.add(new Tile("CHAT", String.valueOf(p.msgs), s.silent ? Text.WARN : WHITE, sub, tip));
    }

    private void clock(Summary s) {
        if (!Double.isFinite(s.clock)) {
            tiles.add(new Tile("CLOCK", "-", MUTED, null, List.of("their PC clock vs yours, from signed chat", "needs 5 signed messages")));
            return;
        }
        tiles.add(new Tile("CLOCK", String.format(Locale.ROOT, "%+.2fs", s.clock / 1000), WHITE, null,
            List.of("their PC clock vs yours, from signed chat", "two accounts on one PC show the same offset", s.snap.clockMs.size() + " samples")));
    }

    // ---------------------------------------------------------------------------------------- chips

    private void habits(Summary s) {
        int[] h = s.habits;
        double sp = s.habitShare(Habits.SPRINT, 8);
        if (Double.isFinite(sp)) {
            String t = sp >= 0.8 ? "toggle sprint" : sp <= 0.2 ? "double-tap sprint" : "mixed sprint";
            chips.add(new Chip(SETUP, t, sp >= 0.8 || sp <= 0.2 ? Text.ACCENT : WHITE, List.of(
                String.format(Locale.ROOT, "sprinting on the first step: %d of %d starts", h[0], h[1]),
                "instant = toggle sprint or a held sprint key")));
        }
        double tap = s.habitShare(Habits.TAP, 8), lng = s.habitShare(Habits.LONG, 8);
        if (Double.isFinite(lng) && lng >= 0.3)
            chips.add(new Chip(SETUP, "toggle sneak", Text.ACCENT, List.of(String.format(Locale.ROOT, "%d of %d sneaks last 2 s or more", h[4], h[5]))));
        else if (Double.isFinite(tap) && tap >= 0.5)
            chips.add(new Chip(SETUP, "sneak tapper", Text.ACCENT, List.of(String.format(Locale.ROOT, "%d of %d sneaks are 3 ticks or less", h[2], h[3]))));
        else if (Double.isFinite(tap))
            chips.add(new Chip(SETUP, "holds sneak", WHITE, List.of(String.format(Locale.ROOT, "%d taps, %d long, of %d sneaks", h[2], h[4], h[3]))));
    }

    private void client(Summary s) {
        if (s.hand != null)
            chips.add(new Chip(SETUP, s.hand.toLowerCase(Locale.ROOT) + " hand", "left".equalsIgnoreCase(s.hand) ? Text.ACCENT : WHITE,
                List.of("main hand setting")));
        if (s.layers != null) {
            String d = LinkScorer.describeLayers(s.layers);
            chips.add(new Chip(SETUP, d.equals("all layers") ? "all layers" : d.replace(", no ", "/").replace("left ", "L ").replace("right ", "R "),
                d.equals("all layers") ? WHITE : Text.ACCENT, List.of("skin layers: " + d)));
        }
        if (s.keyboard != null)
            chips.add(new Chip(SETUP, s.keyboard, s.keyboard.equals("QWERTY") ? WHITE : Text.ACCENT,
                List.of("keyboard layout, from typos that hit a neighbouring key",
                    "typos: QWERTY " + s.kbVotes[0] + " vs QWERTZ " + s.kbVotes[1] + ", QWERTY " + s.kbVotes[2] + " vs AZERTY " + s.kbVotes[3])));
    }

    private void writing(Summary s) {
        Map<String, Integer> st = s.snap.style;
        for (String l : s.langs) chips.add(new Chip(WRITING, l, Text.ACCENT, List.of("writes " + l + " (" + st.getOrDefault("lang:" + l, 0) + " messages)")));
        pair(st, "start:lower", "start:upper", "lowercase", "Capitalised", "messages start with a capital", 5);
        int punct = st.getOrDefault("end:punct", 0), none = st.getOrDefault("end:none", 0);
        if (punct + none >= 5 && punct >= 0.4 * (punct + none))
            chips.add(new Chip(WRITING, "ends with .!?", WHITE, List.of(punct + " of " + (punct + none) + " messages end with punctuation")));
        pair(st, "i:lower", "i:upper", "lowercase i", null, "\"I\" written as \"I\"", 3);
        pair(st, "apos:none", "apos:yes", "dont", "don't", "apostrophes in dont / im / cant", 3);
        top(st, "laugh:", 1, 2, WHITE, "laughs like this");
        top(st, "short:", 3, 2, WHITE, "short form");
        top(st, "emote:", 2, 2, WHITE, "emoticon");
        for (String[] k : new String[][]{{"ellipsis", "..."}, {"multi!", "!!"}, {"multi?", "??"}}) {
            int v = st.getOrDefault(k[0], 0);
            if (v >= 3) chips.add(new Chip(WRITING, k[1], WHITE, List.of(v + " messages")));
        }
        if (s.silent) chips.add(new Chip(WRITING, "silent", Text.WARN, List.of(s.snap.sessions.size() + " sessions, " + s.msgs + " messages")));
    }

    /** A two-way habit shown only when one side is 80%+ (with at least min messages). */
    private void pair(Map<String, Integer> st, String a, String b, String aText, String bText, String what, int min) {
        int x = st.getOrDefault(a, 0), y = st.getOrDefault(b, 0), n = x + y;
        if (n < min) return;
        String tip = what + ": " + y + " of " + n;
        if (x >= 0.8 * n) chips.add(new Chip(WRITING, aText, WHITE, List.of(tip)));
        else if (bText != null && y >= 0.8 * n) chips.add(new Chip(WRITING, bText, WHITE, List.of(tip)));
    }

    private void top(Map<String, Integer> st, String prefix, int max, int min, int color, String what) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>();
        for (var e : st.entrySet()) if (e.getKey().startsWith(prefix) && e.getValue() >= min) es.add(e);
        es.sort((a, b) -> b.getValue() - a.getValue());
        for (int i = 0; i < Math.min(max, es.size()); i++)
            chips.add(new Chip(WRITING, es.get(i).getKey().substring(prefix.length()), color, List.of(what + ", " + es.get(i).getValue() + "x")));
    }

    private void words(Summary s, Models m) {
        Map<String, String> miss = s.misspellings(m, 2);
        for (var e : miss.entrySet())
            chips.add(new Chip(WORDS, e.getKey() + " > " + e.getValue(), Text.WARN, List.of("misspells \"" + e.getValue() + "\" as \"" + e.getKey() + "\", " + s.rare.get(e.getKey()) + "x")));
        List<Map.Entry<String, Integer>> rare = new ArrayList<>(s.rare.entrySet());
        rare.sort((a, b) -> b.getValue() - a.getValue());
        int n = 0;
        for (var e : rare) {
            if (e.getValue() < 2 || n >= 8) break;
            if (miss.containsKey(e.getKey())) continue;
            chips.add(new Chip(WORDS, e.getKey(), WHITE, List.of("unusual word they use, " + e.getValue() + "x")));
            n++;
        }
    }

    private static void faces(List<Face> out, Map<String, Integer> m, ProfileStore st, int max, String unit) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(m.entrySet());
        es.sort((a, b) -> b.getValue() - a.getValue());
        for (var e : es) {
            if (out.size() >= max) break;
            if (e.getKey().length() < 8) continue;
            out.add(new Face(e.getKey(), Report.nameOf(st, e.getKey()), e.getValue(), unit));
        }
    }

    public List<Chip> group(String g) {
        List<Chip> out = new ArrayList<>();
        for (Chip c : chips) if (c.group().equals(g)) out.add(c);
        return out;
    }
}
