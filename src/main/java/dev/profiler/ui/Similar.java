package dev.profiler.ui;

import dev.profiler.analysis.Analyzer;
import dev.profiler.analysis.LinkScorer;
import dev.profiler.analysis.Summary;
import dev.profiler.core.SensHistory;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * "Who else has this": the players sharing one fact with a profile (ping, sensitivity, a chip, a word),
 * or tied to it (played alongside, fought). Built on the UI executor, never the render thread.
 */
public final class Similar {
    private Similar() {}

    /** One player in a list. word: open their messages filtered to it instead of their profile. */
    public record Match(String uuid, String name, String detail, String value, int color, String word) {}

    public record Result(String title, String note, List<Match> rows) {}

    private static final int WHITE = 0xFFFFFF, DIM = 0x8A8A8A;

    // ------------------------------------------------------------------------------------------ ping

    public static Result ping(Analyzer an, ProfileStore st, PlayerProfile p) {
        Summary me = an.summary(p);
        String title = "Ping like " + me.name;
        if (!Double.isFinite(me.pingFloor)) return new Result(title, "no ping measured for " + me.name + " yet", List.of());
        double scale = 6 + 0.08 * me.pingFloor;
        List<Match> out = new ArrayList<>();
        List<double[]> order = new ArrayList<>();
        int measured = 0;
        for (PlayerProfile q : st.all()) {
            if (q == p) continue;
            double f;
            int n;
            synchronized (q) { f = Summary.pingFloor(q); n = q.ping.size(); }
            if (!Double.isFinite(f)) continue;
            measured++;
            double d = Math.abs(f - me.pingFloor);
            if (d > 3 * scale) continue;
            out.add(new Match(q.uuid, q.currentName(), n + (n == 1 ? " session" : " sessions") + " · " + together(q),
                String.format(Locale.ROOT, "%.0f ms", f), d <= scale ? WHITE : DIM, null));
            order.add(new double[]{d, out.size() - 1, d <= scale ? 0 : 1, -q.presenceSeconds});
        }
        // inside the measuring error the gap means nothing: most-seen players first there, then the rest by gap
        order.sort(Comparator.<double[]>comparingDouble(x -> x[2]).thenComparingDouble(x -> x[2] == 0 ? x[3] : x[0]));
        List<Match> sorted = new ArrayList<>();
        int close = 0;
        for (double[] o : order) { sorted.add(out.get((int) o[1])); if (o[0] <= scale) close++; }
        String note = String.format(Locale.ROOT, "lowest ping %.0f ms · %d of %d measured players within ±%.0f ms (white), the rest within ±%.0f",
            me.pingFloor, close, measured, scale, 3 * scale);
        return new Result(title, note, sorted);
    }

    // ------------------------------------------------------------------------------------------ sensitivity

    public static Result sens(Analyzer an, ProfileStore st, PlayerProfile p) {
        Summary me = an.summary(p);
        String title = "Sensitivity like " + me.name;
        if (me.sensPeriods.isEmpty()) return new Result(title, "no sensitivity measured for " + me.name + " yet", List.of());
        List<Match> out = new ArrayList<>();
        int measured = 0;
        for (PlayerProfile q : st.all()) {
            if (q == p || q.sensTotal < dev.profiler.core.Sensitivity.MIN_DELTAS) continue;
            Summary o = an.summary(q);
            if (o.sensPeriods.isEmpty()) continue;
            measured++;
            SensHistory.Period best = null;
            double bestD = Double.MAX_VALUE;
            for (SensHistory.Period a : me.sensPeriods) for (SensHistory.Period b : o.sensPeriods) {
                double tol = Math.max(Math.max(a.est().tol(), b.est().tol()), 0.02) + 0.01, d = Math.abs(a.pct() - b.pct());
                if (d <= tol && d < bestD) { bestD = d; best = b; }
            }
            if (best == null) continue;
            out.add(new Match(q.uuid, q.currentName(), best.est().n() + " turns · " + Report.dayOnly(best.from()) + " · " + together(q),
                String.format(Locale.ROOT, "%.2f%%", best.pct()), WHITE, null));
        }
        out.sort(Comparator.comparing(Match::value));
        List<String> vals = new ArrayList<>();
        for (SensHistory.Period a : me.sensPeriods) vals.add(String.format(Locale.ROOT, "%.2f%%", a.pct()));
        String note = String.join(", ", vals) + " · " + out.size() + " of " + measured + " measured players match";
        return new Result(title, note, out);
    }

    // ------------------------------------------------------------------------------------------ chips

    /** Players showing the same chip (same group and text). Word chips list who uses the word. */
    public static Result chip(Analyzer an, ProfileStore st, PlayerProfile p, Facts.Chip c) {
        if (c.group().equals(Facts.WORDS)) {
            int k = c.text().indexOf(" > ");
            return word(st, k > 0 ? c.text().substring(0, k) : c.text());
        }
        List<Match> out = new ArrayList<>();
        int checked = 0;
        for (PlayerProfile q : st.all()) {
            if (q == p || q.presenceSeconds < 60 && q.msgs < 3) continue;
            Facts f = Facts.of(an.summary(q), an.models(), null);
            checked++;
            for (Facts.Chip x : f.chips) {
                if (!x.group().equals(c.group()) || !x.text().equals(c.text())) continue;
                out.add(new Match(q.uuid, q.currentName(), x.tip().isEmpty() ? "" : x.tip().get(0), together(q), WHITE, null));
                break;
            }
        }
        out.sort(Comparator.comparingDouble((Match m) -> -presence(st, m.uuid())));
        return new Result("\"" + c.text() + "\"", out.size() + " of " + checked + " players with enough data show it too", out);
    }

    /** Everyone who has used a word in chat, most uses first. */
    public static Result word(ProfileStore st, String word) {
        Pattern w = Pattern.compile("(?<![\\p{L}\\p{N}_])" + Pattern.quote(word) + "(?![\\p{L}\\p{N}_])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        List<Match> out = new ArrayList<>();
        Map<String, Integer> count = new HashMap<>();
        for (PlayerProfile q : st.all()) {
            int n = 0;
            synchronized (q) {
                for (PlayerProfile.ChatLine l : q.lines) if (w.matcher(l.m).find()) n++;
                n = Math.max(n, q.rare.getOrDefault(word.toLowerCase(Locale.ROOT), 0));
            }
            if (n == 0) continue;
            count.put(q.uuid, n);
            out.add(new Match(q.uuid, q.currentName(), together(q), n + "x", WHITE, word));
        }
        out.sort(Comparator.comparingInt((Match m) -> -count.get(m.uuid())));
        return new Result("Who says \"" + word + "\"", out.size() + (out.size() == 1 ? " player" : " players") + " · click one to read those messages", out);
    }

    // ------------------------------------------------------------------------------------------ people

    /** Who was in the tab list at the same time as them, most time together first. */
    public static Result together(ProfileStore st, PlayerProfile p) {
        List<long[]> mine;
        synchronized (p) { mine = new ArrayList<>(p.sessions); }
        List<Match> out = new ArrayList<>();
        Map<String, Long> ms = new HashMap<>();
        for (PlayerProfile q : st.all()) {
            if (q == p) continue;
            long sum = 0;
            int n = 0;
            synchronized (q) {
                for (long[] x : mine) for (long[] y : q.sessions) {
                    long o = Math.min(x[1], y[1]) - Math.max(x[0], y[0]);
                    if (o >= 30_000) { sum += o; n++; }
                }
            }
            if (n == 0) continue;
            ms.put(q.uuid, sum);
            out.add(new Match(q.uuid, q.currentName(), n + (n == 1 ? " session" : " sessions") + " together · " + together(q),
                LinkScorer.dur(sum), WHITE, null));
        }
        out.sort(Comparator.comparingLong((Match m) -> -ms.get(m.uuid())));
        if (out.size() > 150) out = new ArrayList<>(out.subList(0, 150));
        return new Result("Played alongside " + p.currentName(), "online in the same plot at the same time (you were there too)", out);
    }

    /** Everyone they hit or were hit by. */
    public static Result fights(ProfileStore st, PlayerProfile p) {
        Map<String, int[]> m = new HashMap<>();
        synchronized (p) {
            for (var e : p.hitsOn.entrySet()) m.computeIfAbsent(e.getKey(), k -> new int[2])[0] += e.getValue();
            for (var e : p.hitsBy.entrySet()) m.computeIfAbsent(e.getKey(), k -> new int[2])[1] += e.getValue();
        }
        List<Match> out = new ArrayList<>();
        for (var e : m.entrySet()) {
            if (e.getKey().length() < 8) continue;
            int[] v = e.getValue();
            out.add(new Match(e.getKey(), Report.nameOf(st, e.getKey()), "hit them " + v[0] + " · hit by them " + v[1],
                v[0] + " / " + v[1], WHITE, null));
        }
        out.sort(Comparator.comparingInt((Match x) -> {
            int[] v = m.get(x.uuid());
            return -(v[0] + v[1]);
        }));
        return new Result("Fights of " + p.currentName(), "hits dealt / taken, only hits you could see", out);
    }

    /** The accounts you confirmed are one person, most time together first. */
    public static Result group(ProfileStore st, java.util.Collection<String> uuids) {
        List<Match> out = new ArrayList<>();
        for (PlayerProfile q : members(st, uuids)) out.add(new Match(q.uuid, q.currentName(), q.msgs + " messages", together(q), WHITE, null));
        return new Result("One person", "you confirmed these are the same player · /profiler notsame <name> takes one out", out);
    }

    /** The stored profiles of a group, most time together first. */
    public static List<PlayerProfile> members(ProfileStore st, java.util.Collection<String> uuids) {
        List<PlayerProfile> ps = new ArrayList<>();
        for (String u : uuids) { PlayerProfile q = st.get(u); if (q != null) ps.add(q); }
        ps.sort(Comparator.comparingDouble((PlayerProfile q) -> -q.presenceSeconds));
        return ps;
    }

    // ------------------------------------------------------------------------------------------ helpers

    private static String together(PlayerProfile q) {
        return LinkScorer.dur((long) (q.presenceSeconds * 1000)) + " seen · " + Report.agoShort(q.lastSeen);
    }

    private static double presence(ProfileStore st, String uuid) {
        PlayerProfile q = st.get(uuid);
        return q == null ? 0 : q.presenceSeconds;
    }

    /** Messages of one player, newest day first, oldest first within a day; filtered when word is set. */
    public static List<PlayerProfile.ChatLine> lines(PlayerProfile p, String filter) {
        List<PlayerProfile.ChatLine> ls;
        synchronized (p) { ls = new ArrayList<>(p.lines); }
        if (filter != null && !filter.isBlank()) {
            String f = filter.toLowerCase(Locale.ROOT);
            ls.removeIf(l -> !l.m.toLowerCase(Locale.ROOT).contains(f));
        }
        return ls;
    }
}
