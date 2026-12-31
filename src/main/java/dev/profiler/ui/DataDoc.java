package dev.profiler.ui;

import dev.profiler.analysis.LinkScorer;
import dev.profiler.analysis.Population;
import dev.profiler.analysis.Summary;
import dev.profiler.core.Habits;
import dev.profiler.core.Models;
import dev.profiler.core.MoveWindow;
import dev.profiler.core.Personality;
import dev.profiler.core.SensHistory;
import dev.profiler.core.Sensitivity;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Everything stored about one account, as sections of tables, bars, sparklines and key/value grids
 * (the "All data" tab). Pure data, built on the analysis thread.
 */
public final class DataDoc {
    public sealed interface Block permits KV, Table, Bars, Spark, Tags, Lines {}

    /** Key / value pairs, laid out in two columns. */
    public record KV(List<String[]> pairs) implements Block {}

    /** A table; column 0 is left-aligned, the rest right-aligned. A row may carry a player (head + click). */
    public record Table(String[] cols, float[] widths, List<Row> rows, String more) implements Block {}
    public record Row(String uuid, String[] cells, List<String> tip) {}

    /** Labelled bars, 0..1 (or -1..1 around a centre line when diverging). */
    public record Bars(List<Bar> bars, boolean diverging) implements Block {}
    public record Bar(String label, double value, String text, List<String> tip) {}

    /** Small bar chart over time (oldest left). */
    public record Spark(double[] values, String[] tips, String low, String high) implements Block {}

    /** Text tags with counts. */
    public record Tags(List<String[]> tags) implements Block {}

    /** Weighted lines: a coloured number, a small bar around zero, and text (evidence for / against). */
    public record Lines(List<Line> lines) implements Block {}
    public record Line(String value, int color, double bar, String text, List<String> tip) {}

    public record Section(String title, String note, List<Block> blocks) {}

    public final List<Section> sections = new ArrayList<>();

    private static final SimpleDateFormat DATE = new SimpleDateFormat("d MMM", Locale.ROOT), DATE_Y = new SimpleDateFormat("d MMM yy", Locale.ROOT),
        YEAR = new SimpleDateFormat("yyyy", Locale.ROOT), TIME = new SimpleDateFormat("HH:mm", Locale.ROOT);

    /** "27 Nov" this year, "27 Nov 24" before. */
    static synchronized String date(long t) {
        if (t <= 0) return "-";
        Date d = new Date(t);
        return YEAR.format(d).equals(YEAR.format(new Date())) ? DATE.format(d) : DATE_Y.format(d);
    }

    static String stamp(long t) { return t <= 0 ? "-" : date(t) + " " + time(t); }
    static synchronized String time(long t) { return t <= 0 ? "-" : TIME.format(new Date(t)); }
    static String dur(double seconds) { return LinkScorer.dur((long) (seconds * 1000)); }
    static String f(String fmt, Object... a) { return String.format(Locale.ROOT, fmt, a); }

    /** Why two accounts look like one person: every reason with its weight, then both side by side. */
    public static DataDoc compare(LinkScorer.Link l, Models m) {
        DataDoc d = new DataDoc();
        List<Line> lines = new ArrayList<>();
        for (LinkScorer.Reason r : l.sorted()) {
            int col = r.llr() >= 0 ? Text.GOOD : Text.BAD;
            lines.add(new Line(f("%+.1f", r.llr()), col, Math.max(-1, Math.min(1, r.llr() / 6)), r.text(),
                List.of(Text.kindName(r.kind()) + f(": %+.2f", r.llr()), r.text())));
        }
        d.add("EVIDENCE", f("total %+.1f, prior 1 in %.0f", l.llr(), LinkScorer.priorOddsInv),
            lines.isEmpty() ? new KV(List.<String[]>of(new String[]{"nothing to compare yet", ""})) : new Lines(lines));
        if (l.checks() != null && !l.marked() && l.checked() < l.checks().size()) {
            List<String[]> gaps = new ArrayList<>();
            for (LinkScorer.Check c : l.checks()) if (!c.have()) gaps.add(new String[]{Text.kindName(c.kind()), c.missing()});
            List<Line> gl = new ArrayList<>();
            for (String[] g : gaps) gl.add(new Line("-", Text.DIM, 0, g[0] + ": " + g[1], List.of("could not be compared", g[1])));
            d.add("NOT COMPARED", l.checked() + " of " + l.checks().size() + " main comparisons had data on both sides", new Lines(gl));
        }
        Summary a = l.a(), b = l.b();
        List<Row> rows = new ArrayList<>();
        row(rows, "sensitivity", sensHist(a), sensHist(b));
        row(rows, "ping floor", Double.isFinite(a.pingFloor) ? f("%.0f ms", a.pingFloor) : "-", Double.isFinite(b.pingFloor) ? f("%.0f ms", b.pingFloor) : "-");
        row(rows, "time together", dur(a.presenceSeconds), dur(b.presenceSeconds));
        row(rows, "sessions", String.valueOf(a.sessions.size()), String.valueOf(b.sessions.size()));
        row(rows, "last seen", Report.agoShort(a.snap.lastSeen), Report.agoShort(b.snap.lastSeen));
        row(rows, "messages", String.valueOf(a.msgs), String.valueOf(b.msgs));
        row(rows, "typing", Double.isFinite(a.typing) ? f("%.1f/s", Math.exp(a.typing)) : "-", Double.isFinite(b.typing) ? f("%.1f/s", Math.exp(b.typing)) : "-");
        row(rows, "clock", Double.isFinite(a.clock) ? f("%+.2fs", a.clock / 1000) : "-", Double.isFinite(b.clock) ? f("%+.2fs", b.clock / 1000) : "-");
        row(rows, "instant sprint", share(a, Habits.SPRINT), share(b, Habits.SPRINT));
        row(rows, "sneak taps", share(a, Habits.TAP), share(b, Habits.TAP));
        row(rows, "long sneaks", share(a, Habits.LONG), share(b, Habits.LONG));
        row(rows, "main hand", a.hand == null ? "-" : a.hand, b.hand == null ? "-" : b.hand);
        row(rows, "skin layers", a.layers == null ? "-" : LinkScorer.describeLayers(a.layers), b.layers == null ? "-" : LinkScorer.describeLayers(b.layers));
        row(rows, "keyboard", a.keyboard == null ? "-" : a.keyboard, b.keyboard == null ? "-" : b.keyboard);
        row(rows, "languages", a.langs.isEmpty() ? "-" : String.join(", ", a.langs), b.langs.isEmpty() ? "-" : String.join(", ", b.langs));
        row(rows, "play style", a.archetype == null ? "-" : a.archetype, b.archetype == null ? "-" : b.archetype);
        d.add("SIDE BY SIDE", null, new Table(new String[]{"", a.name, b.name}, new float[]{0.34f, 0.33f, 0.33f}, rows, null));
        return d;
    }

    private static void row(List<Row> rows, String k, String a, String b) {
        if ("-".equals(a) && "-".equals(b)) return;
        rows.add(new Row(null, new String[]{k, a, b}, List.of(k, "left: " + a, "right: " + b)));
    }

    private static String sensHist(Summary s) {
        if (s.sensPeriods.isEmpty()) return "-";
        List<String> v = new ArrayList<>();
        for (SensHistory.Period p : s.sensPeriods) v.add(f("%.2f", p.pct()));
        return String.join(" > ", v) + "%";
    }

    private static String share(Summary s, int h) {
        int n = s.habits[2 * h + 1];
        return n < 8 ? "-" : f("%.0f%%", 100.0 * s.habits[2 * h] / n);
    }

    public static DataDoc of(Summary s, Models m, ProfileStore st, Population pop) {
        DataDoc d = new DataDoc();
        PlayerProfile p = s.snap;
        d.account(s, p);
        d.sessions(p);
        d.sens(s, p);
        d.ping(s, p);
        d.play(s, p, m);
        d.keys(s, p);
        d.chat(s, p, m);
        d.words(s, m);
        d.people(p, st);
        d.skins(p, pop);
        return d;
    }

    private void add(String title, String note, Block... bs) {
        List<Block> l = new ArrayList<>();
        for (Block b : bs) if (b != null) l.add(b);
        if (!l.isEmpty()) sections.add(new Section(title, note, l));
    }

    // ---------------------------------------------------------------------------------------- sections

    private void account(Summary s, PlayerProfile p) {
        List<String[]> kv = new ArrayList<>();
        kv.add(new String[]{"first seen", stamp(p.firstSeen)});
        kv.add(new String[]{"last seen", stamp(p.lastSeen)});
        kv.add(new String[]{"time together", dur(p.presenceSeconds)});
        kv.add(new String[]{"in view", dur(p.visibleSeconds)});
        kv.add(new String[]{"sessions", String.valueOf(p.sessions.size())});
        kv.add(new String[]{"name checked", p.apiChecked > 0 ? stamp(p.apiChecked) : "never"});
        List<Row> rows = new ArrayList<>();
        for (int i = p.names.size() - 1; i >= 0; i--) {
            PlayerProfile.NameRecord r = p.names.get(i);
            rows.add(new Row(null, new String[]{r.name, date(r.first), date(r.last), "api".equals(r.src) ? "API" : "tab list"}, null));
        }
        add("ACCOUNT", null, new KV(kv), new Table(new String[]{"NAME", "FIRST", "LAST", "FROM"}, new float[]{0.4f, 0.2f, 0.2f, 0.2f}, rows, null));
    }

    private void sessions(PlayerProfile p) {
        if (p.sessions.isEmpty()) return;
        int n = p.sessions.size(), from = Math.max(0, n - 60);
        double[] v = new double[n - from];
        String[] tips = new String[v.length];
        for (int i = from; i < n; i++) {
            long[] q = p.sessions.get(i);
            v[i - from] = (q[1] - q[0]) / 60_000.0;
            tips[i - from] = date(q[0]) + " " + time(q[0]) + "-" + time(q[1]) + "  " + dur((q[1] - q[0]) / 1000.0);
        }
        List<Row> rows = new ArrayList<>();
        for (int i = n - 1; i >= Math.max(0, n - 25); i--) {
            long[] q = p.sessions.get(i);
            rows.add(new Row(null, new String[]{date(q[0]), time(q[0]), time(q[1]), dur((q[1] - q[0]) / 1000.0)}, null));
        }
        double mean = 0;
        for (long[] q : p.sessions) mean += (q[1] - q[0]) / 1000.0;
        mean /= n;
        add("SESSIONS", n + " together, avg " + dur(mean),
            new Spark(v, tips, date(p.sessions.get(from)[0]), date(p.sessions.get(n - 1)[0])),
            new Table(new String[]{"DAY", "FROM", "TO", "LENGTH"}, new float[]{0.34f, 0.22f, 0.22f, 0.22f}, rows,
                n > 25 ? "latest 25 of " + n : null));
    }

    private void sens(Summary s, PlayerProfile p) {
        List<String[]> kv = new ArrayList<>();
        kv.add(new String[]{"turns measured", String.valueOf(p.sensTotal)});
        int stored = 0;
        for (PlayerProfile.SensSeg g : p.sensSegs) stored += g.n;
        kv.add(new String[]{"turns kept", stored + " in " + p.sensSegs.size() + " sittings"});
        List<Row> per = new ArrayList<>();
        for (int i = s.sensPeriods.size() - 1; i >= 0; i--) {
            SensHistory.Period q = s.sensPeriods.get(i);
            per.add(new Row(null, new String[]{f("%.2f%%", q.pct()), date(q.from()), date(q.to()), String.valueOf(q.est().n()), f("%.2f", q.est().score())},
                List.of(f("%.2f%% ±%.2f", q.pct(), q.est().tol()), "fit 1.00 = every turn a whole number of steps")));
        }
        Table periods = per.isEmpty() ? null : new Table(new String[]{"SETTING", "FROM", "TO", "TURNS", "FIT"},
            new float[]{0.24f, 0.2f, 0.2f, 0.18f, 0.18f}, per, null);
        // how each sitting fits the latest setting: a drop marks a change
        List<Row> sit = new ArrayList<>();
        if (s.sens != null) {
            double step = Sensitivity.step(s.sens.pct());
            List<PlayerProfile.SensSeg> segs = p.sensSegs;
            for (int i = segs.size() - 1; i >= Math.max(0, segs.size() - 12); i--) {
                PlayerProfile.SensSeg g = segs.get(i);
                double fit = SensHistory.fit(g.d, g.n, step);
                sit.add(new Row(null, new String[]{date(g.from) + " " + time(g.from), String.valueOf(g.n), Double.isFinite(fit) ? f("%.2f", fit) : "-"}, null));
            }
        }
        Table sittings = sit.isEmpty() ? null : new Table(new String[]{"SITTING", "TURNS", f("FIT %.2f%%", s.sens.pct())},
            new float[]{0.5f, 0.2f, 0.3f}, sit, p.sensSegs.size() > 12 ? "latest 12 of " + p.sensSegs.size() : null);
        add("SENSITIVITY", s.hasSens() ? f("%.2f%%", s.sens.pct()) : "not confident yet", new KV(kv), periods, sittings);
    }

    private void ping(Summary s, PlayerProfile p) {
        if (p.ping.isEmpty()) return;
        int n = p.ping.size(), from = Math.max(0, n - 60);
        double[] v = new double[n - from];
        String[] tips = new String[v.length];
        for (int i = from; i < n; i++) {
            PlayerProfile.PingSession q = p.ping.get(i);
            v[i - from] = q.med;
            tips[i - from] = date(q.t) + "  " + q.med + " ms (" + q.p10 + "-" + q.p90 + ")";
        }
        List<String[]> kv = new ArrayList<>();
        kv.add(new String[]{"floor", f("%.0f ms", s.pingFloor)});
        kv.add(new String[]{"usual", f("%.0f ms", s.pingMed)});
        kv.add(new String[]{"spread", Double.isFinite(s.pingSpread) ? f("%.0f ms", s.pingSpread) : "-"});
        kv.add(new String[]{"sessions", String.valueOf(n)});
        List<Row> rows = new ArrayList<>();
        for (int i = n - 1; i >= Math.max(0, n - 15); i--) {
            PlayerProfile.PingSession q = p.ping.get(i);
            rows.add(new Row(null, new String[]{date(q.t) + " " + time(q.t), String.valueOf(q.p10), String.valueOf(q.med), String.valueOf(q.p90), String.valueOf(q.n)}, null));
        }
        add("PING", "ms", new KV(kv), new Spark(v, tips, date(p.ping.get(from).t), date(p.ping.get(n - 1).t)),
            new Table(new String[]{"SESSION", "LOW", "MED", "HIGH", "N"}, new float[]{0.36f, 0.16f, 0.16f, 0.16f, 0.16f}, rows,
                n > 15 ? "latest 15 of " + n : null));
    }

    private static final Map<String, String> FEATURE = new HashMap<>();
    static {
        String[][] f = {{"speed", "speed"}, {"speedSd", "speed changes"}, {"sprint", "sprinting"}, {"crouch", "crouching"},
            {"jumps", "jumps"}, {"air", "in the air"}, {"still", "standing still"}, {"frozen", "view frozen"}, {"turn", "turn speed"},
            {"turnSd", "turn spread"}, {"turn90", "fast turns"}, {"pitchMove", "pitch moving"}, {"pitchSd", "pitch spread"},
            {"pitchHigh", "looks up"}, {"headGap", "head vs body"}, {"strafe", "strafing"}, {"switches", "item switches"},
            {"emptyHand", "empty hand"}, {"using", "using items"}, {"useStarts", "item uses"}, {"swings", "swings"}, {"nearest", "distance to others"}};
        for (String[] e : f) FEATURE.put(e[0], e[1]);
    }

    private void play(Summary s, PlayerProfile p, Models m) {
        List<Bar> traits = new ArrayList<>();
        for (int t = 0; t < Personality.TRAITS.length && s.traitPct != null; t++) {
            double v = s.traitPct[t];
            if (!Double.isFinite(v)) continue;
            traits.add(new Bar(Personality.TRAITS[t][0], v / 100, f("%.0f", v),
                List.of(Personality.TRAITS[t][0] + ": " + Personality.ordinal((int) Math.round(v)) + " percentile",
                    v >= 50 ? Personality.WORDS[t][1] : Personality.WORDS[t][2])));
        }
        List<Bar> feats = new ArrayList<>();
        if (p.moveN > 0 && m.move != null && m.move.mu != null) {
            for (int i = 0; i < MoveWindow.NF; i++) {
                double z = (s.moveMean[i] - m.move.mu[i]) / Math.max(1e-9, m.move.sd[i]);
                String name = FEATURE.getOrDefault(MoveWindow.FEATURES[i], MoveWindow.FEATURES[i]);
                feats.add(new Bar(name, Math.max(-1, Math.min(1, z / 2.5)), f("%+.1f", z),
                    List.of(name + f(": %+.1f sd from Murder Game players", z), "average of " + p.moveN + " windows of 20 s")));
            }
        }
        if (traits.isEmpty() && feats.isEmpty()) return;
        add("PLAY STYLE", (s.archetype != null ? s.archetype + ", " : "") + p.moveN + " x 20 s",
            traits.isEmpty() ? null : new Bars(traits, false), feats.isEmpty() ? null : new Bars(feats, true));
    }

    private void keys(Summary s, PlayerProfile p) {
        String[] what = {"instant sprint", "sneak taps", "long sneaks"};
        String[] detail = {"sprinting on the first step after standing still", "sneaks of 3 ticks or less", "sneaks of 2 s or more"};
        List<Bar> bars = new ArrayList<>();
        for (int h = 0; h < Habits.N; h++) {
            int yes = p.habits[2 * h], n = p.habits[2 * h + 1];
            if (n == 0) continue;
            bars.add(new Bar(what[h], (double) yes / n, yes + "/" + n, List.of(detail[h] + ": " + yes + " of " + n, Habits.YES[h])));
        }
        List<String[]> kv = new ArrayList<>();
        List<Map.Entry<String, Integer>> cl = new ArrayList<>(p.client.entrySet());
        cl.sort((a, b) -> b.getValue() - a.getValue());
        for (var e : cl) {
            String k = e.getKey();
            String v = k.startsWith("layers:") ? LinkScorer.describeLayers(k.substring(7)) : k.startsWith("hand:") ? k.substring(5) + " hand" : k;
            kv.add(new String[]{v, e.getValue() + "x"});
        }
        add("KEYS & SETTINGS", null, bars.isEmpty() ? null : new Bars(bars, false), kv.isEmpty() ? null : new KV(kv));
    }

    private static final Map<String, String> MARK = Map.ofEntries(
        Map.entry("start:lower", "starts lowercase"), Map.entry("start:upper", "starts with a capital"),
        Map.entry("end:punct", "ends with . ! ?"), Map.entry("end:none", "no end punctuation"), Map.entry("ellipsis", "uses ..."),
        Map.entry("multi!", "uses !!"), Map.entry("multi?", "uses ??"), Map.entry("i:lower", "writes i"), Map.entry("i:upper", "writes I"),
        Map.entry("apos:none", "dont / im"), Map.entry("apos:yes", "don't / i'm"));

    static String marker(String k) {
        if (MARK.containsKey(k)) return MARK.get(k);
        int c = k.indexOf(':');
        if (c < 0) return k;
        String a = k.substring(0, c), b = k.substring(c + 1);
        return switch (a) {
            case "laugh" -> "laughs \"" + b + "\"";
            case "short" -> "\"" + b + "\"";
            case "emote" -> b;
            case "lang" -> b;
            default -> k;
        };
    }

    private void chat(Summary s, PlayerProfile p, Models m) {
        if (p.msgs == 0 && p.style.isEmpty()) return;
        List<String[]> kv = new ArrayList<>();
        kv.add(new String[]{"messages", String.valueOf(p.msgs)});
        kv.add(new String[]{"avg length", p.msgs > 0 ? f("%.0f chars", (double) p.chatChars / p.msgs) : "-"});
        List<Float> ty = new ArrayList<>(p.typing);
        ty.sort(Float::compare);
        kv.add(new String[]{"typing (quick)", Double.isFinite(s.typing) ? f("%.1f chars/s", Math.exp(s.typing)) : "-"});
        kv.add(new String[]{"typing (usual)", ty.isEmpty() ? "-" : f("%.1f chars/s, %d", ty.get(ty.size() / 2), ty.size())});
        List<Integer> cl = new ArrayList<>(p.clockMs);
        cl.sort(Integer::compare);
        kv.add(new String[]{"clock offset", cl.isEmpty() ? "-" : f("%+d ms, %d", cl.get(cl.size() / 2), cl.size())});
        kv.add(new String[]{"per hour", p.presenceSeconds > 600 ? f("%.1f msgs", p.msgs / (p.presenceSeconds / 3600)) : "-"});
        String[] cn = {"all caps", "with !", "friendly", "toxic", "laughing"};
        for (int i = 0; i < cn.length && i < p.chatCounters.length; i++) kv.add(new String[]{cn[i], String.valueOf(p.chatCounters[i])});
        List<String[]> tags = new ArrayList<>();
        List<Map.Entry<String, Integer>> es = new ArrayList<>(p.style.entrySet());
        es.removeIf(e -> e.getKey().startsWith("kb:"));   // old one-sided typo votes; the layout is counted from the lines now
        es.sort((a, b) -> b.getValue() - a.getValue());
        for (var e : es) tags.add(new String[]{marker(e.getKey()), String.valueOf(e.getValue())});
        add("CHAT", s.silent ? "silent" : null, new KV(kv), tags.isEmpty() ? null : new Tags(tags));
    }

    private void words(Summary s, Models m) {
        if (s.rare.isEmpty()) return;
        Map<String, String> miss = s.misspellings(m, 1);
        List<Map.Entry<String, Integer>> es = new ArrayList<>(s.rare.entrySet());
        es.sort((a, b) -> b.getValue() - a.getValue());
        List<Row> rows = new ArrayList<>();
        for (var e : es) {
            if (rows.size() >= 40) break;
            String fix = miss.get(e.getKey());
            rows.add(new Row(null, new String[]{e.getKey(), fix == null ? "" : fix, String.valueOf(e.getValue())}, null));
        }
        add("RARE WORDS", "words few players use", new Table(new String[]{"WORD", "MEANT", "USES"}, new float[]{0.45f, 0.35f, 0.2f}, rows,
            es.size() > 40 ? "top 40 of " + es.size() : null));
    }

    private void people(PlayerProfile p, ProfileStore st) {
        Set<String> all = new HashSet<>();
        all.addAll(p.near.keySet());
        all.addAll(p.hitsOn.keySet());
        all.addAll(p.hitsBy.keySet());
        all.addAll(p.mentions.keySet());
        if (all.isEmpty()) return;
        List<String> us = new ArrayList<>(all);
        us.sort((a, b) -> Integer.compare(weight(p, b), weight(p, a)));
        List<Row> rows = new ArrayList<>();
        for (String u : us) {
            if (rows.size() >= 30) break;
            rows.add(new Row(u.length() >= 32 ? u : null, new String[]{st == null ? u : Report.nameOf(st, u),
                num(p.near, u, "s"), num(p.hitsOn, u, ""), num(p.hitsBy, u, ""), num(p.mentions, u, "")}, null));
        }
        add("PEOPLE", "near = seconds within 4 blocks", new Table(new String[]{"PLAYER", "NEAR", "HITS", "HIT BY", "NAMED"},
            new float[]{0.4f, 0.15f, 0.15f, 0.15f, 0.15f}, rows, us.size() > 30 ? "top 30 of " + us.size() : null));
    }

    private static int weight(PlayerProfile p, String u) {
        return p.near.getOrDefault(u, 0) + 20 * (p.hitsOn.getOrDefault(u, 0) + p.hitsBy.getOrDefault(u, 0)) + 30 * p.mentions.getOrDefault(u, 0);
    }

    private static String num(Map<String, Integer> m, String u, String unit) {
        Integer v = m.get(u);
        return v == null || v == 0 ? "" : v + unit;
    }

    private void skins(PlayerProfile p, Population pop) {
        if (p.skins.isEmpty()) return;
        List<Row> rows = new ArrayList<>();
        for (String h : p.skins) {
            int n = pop == null ? 0 : pop.skins.getOrDefault(h, 0);
            rows.add(new Row(null, new String[]{h.length() > 16 ? h.substring(0, 16) + "..." : h, n <= 1 ? "only them" : n + " accounts"}, List.of(h)));
        }
        add("SKINS", null, new Table(new String[]{"TEXTURE", "USED BY"}, new float[]{0.65f, 0.35f}, rows, null));
    }
}
