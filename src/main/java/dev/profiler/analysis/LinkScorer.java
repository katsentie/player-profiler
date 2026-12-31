package dev.profiler.analysis;

import dev.profiler.core.ChatStyle;
import dev.profiler.core.Habits;
import dev.profiler.core.Models;
import dev.profiler.core.SensHistory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * How likely two accounts are the same person. Each kind of evidence gives a natural-log likelihood
 * ratio (same person vs two different people); they are added as if independent, each capped so no
 * single signal runs away, then turned into a probability with a prior of 1 in {@link #PRIOR_ODDS_INV}.
 *
 * <p>Weighting follows how alts are actually run: settings that live in the game's options file
 * (sensitivity, skin layers, main hand) are shared by every account played from the same launcher, so a
 * rare match is strong; ping can only go up on an alt (VPN), so a higher ping is not evidence against;
 * people type differently or go silent on purpose, so a chat-style mismatch counts little.
 */
public final class LinkScorer {
    public static final double PRIOR_ODDS_INV = 1000;
    /** Share of stored regulars with an alt among the others: with N regulars a pair starts at 1 in N / this. */
    public static final double ALT_RATE = 0.3;
    /**
     * Prior odds against, for one pair: 1 in {@link #PRIOR_ODDS_INV} (tuned with ~300 regulars), and in
     * proportion beyond that, since every extra stored player is one more stranger to match by chance.
     * Set by the Analyzer as the store grows.
     */
    public static volatile double priorOddsInv = PRIOR_ODDS_INV;

    public static void setRegulars(int n) { priorOddsInv = Math.max(PRIOR_ODDS_INV, n / ALT_RATE); }

    /** kind: sens, time, swap, hours, ping, move, habit, chat, silent, typing, lang, kb, client, clock, skin. */
    public record Reason(String kind, String text, double llr) {}

    /** One of the main comparisons: could it be made at all, and if not, what is missing. */
    public record Check(String kind, boolean have, String missing) {}

    /** Below this many of the main comparisons, a low score means "can't tell", not "different people". */
    public static final int MIN_CHECKS = 3;
    /** Total evidence this far against (20 to 1) is an answer however little was compared. */
    static final double AGAINST_LLR = -3;

    /** checks: which of the main comparisons had data on both sides (null until {@link Analyzer} fills it in). */
    public record Link(Summary a, Summary b, double llr, List<Reason> reasons, List<Check> checks) {
        public Link(Summary a, Summary b, double llr, List<Reason> reasons) { this(a, b, llr, reasons, null); }

        /** You marked the two as one person / as different people. */
        public boolean confirmed() { return marked() && llr > 0; }
        public boolean marked() { return reasons.size() == 1 && reasons.get(0).kind().equals("same"); }

        public int checked() { return checks == null ? 0 : (int) checks.stream().filter(Check::have).count(); }

        /** A low score only because there was little to compare: neither a match nor evidence against one. */
        public boolean unknown() {
            if (checks == null || marked() || probability() >= SHOW_MIN || checked() >= MIN_CHECKS) return false;
            return llr > AGAINST_LLR && reasons.stream().noneMatch(r -> r.kind().equals("time") && r.llr() < 0);
        }

        public double probability() { return 1 / (1 + priorOddsInv * Math.exp(-llr)); }
        public int positives() { return (int) reasons.stream().filter(r -> r.llr() >= 0.7).count(); }

        /** Strongest reasons first. */
        public List<Reason> sorted() {
            List<Reason> rs = new ArrayList<>(reasons);
            rs.sort((x, y) -> Double.compare(Math.abs(y.llr()), Math.abs(x.llr())));
            return rs;
        }

        public String reasonText(int max) {
            List<Reason> rs = sorted();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(max, rs.size()); i++) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(rs.get(i).text()).append(String.format(Locale.ROOT, " (%+.1f)", rs.get(i).llr()));
            }
            return sb.toString();
        }
    }

    private final Models m;

    public LinkScorer(Models m) { this.m = m; }

    /**
     * @param self this client's own connected periods (when anyone could be observed)
     * @param pop  how common things are among stored players
     */
    public Link score(Summary a, Summary b, List<long[]> self, Population pop) {
        List<Reason> rs = new ArrayList<>();
        sens(a, b, pop, rs);
        presence(a, b, self, pop, rs);
        hours(a, b, rs);
        ping(a, b, pop, rs);
        move(a, b, rs);
        habits(a, b, rs);
        chat(a, b, pop, rs);
        silence(a, b, pop, rs);
        typing(a, b, rs);
        lang(a, b, pop, rs);
        keyboard(a, b, rs);
        client(a, b, pop, rs);
        clock(a, b, pop, rs);
        skin(a, b, pop, rs);
        dataWeight(a, b, rs);
        double llr = 0;
        for (Reason r : rs) llr += r.llr();
        return new Link(a, b, llr, rs);
    }

    /**
     * The five comparisons that can settle a pair, and whether both sides have the data for each. Several
     * accounts on a side (a confirmed group): any pair of them will do.
     */
    public List<Check> checks(List<Summary> as, List<Summary> bs, List<long[]> self) {
        boolean time = false, keys = false;
        for (Summary a : as) for (Summary b : bs) {
            if (!time && !a.sessions.isEmpty() && !b.sessions.isEmpty()) {
                Population.Overlap o = Population.overlap(a.sessions, b.sessions, self);
                time = o.overlaps() > 0 || o.expected() >= 0.3;
            }
            for (int h = 0; h < Habits.N; h++) keys |= a.habits[2 * h + 1] >= m.habits.minTrials && b.habits[2 * h + 1] >= m.habits.minTrials;
        }
        int mm = m.move == null ? 0 : m.move.minWindows, cm = m.chat == null ? 0 : m.chat.minMessages;
        List<Check> cs = new ArrayList<>();
        cs.add(check("sens", as, bs, s -> !s.sensPeriods.isEmpty(), s -> "no mouse sensitivity measured for " + s.name));
        cs.add(new Check("time", time, time ? null : "not around enough to expect them online together"));
        cs.add(check("move", as, bs, s -> m.move != null && s.moveMean != null && s.moveN >= mm, s -> s.name + " has " + s.moveN + " of " + mm + " movement samples"));
        cs.add(new Check("habit", keys, keys ? null : "too few sprints and sneaks seen on one side"));
        cs.add(check("chat", as, bs, s -> s.chatVec != null && s.msgs >= cm, s -> s.name + " has " + s.msgs + " of " + cm + " messages"));
        return cs;
    }

    private static Check check(String kind, List<Summary> as, List<Summary> bs, java.util.function.Predicate<Summary> has, java.util.function.Function<Summary, String> lacks) {
        List<String> no = new ArrayList<>();
        if (as.stream().noneMatch(has)) no.add(lacks.apply(as.get(0)));
        if (bs.stream().noneMatch(has)) no.add(lacks.apply(bs.get(0)));
        return new Check(kind, no.isEmpty(), no.isEmpty() ? null : String.join("; ", no));
    }

    /** Don't list an alt below this probability in the all-players list or alerts. */
    public static final double SHOW_MIN = 0.10;
    /** On one player's own page every candidate down to this is listed (weaker ones greyed). */
    public static final double LIST_MIN = 0.01;

    /**
     * How much of the evidence for a link to believe, from the time you have spent around the account seen
     * less: 0 under 5 minutes, 0.18 at 10, 0.63 at 30, 0.89 at 60, ~1 after 90. A few minutes of anything
     * matches someone by chance; evidence against is kept whole. Sensitivity is exempt: it has its own
     * sample-size check, and minutes of aiming measure it to the hundredth.
     */
    public static double dataWeight(double minutes) {
        return 1 - Math.exp(-Math.max(0, minutes - 5) / 25);
    }

    private static void dataWeight(Summary a, Summary b, List<Reason> rs) {
        double pos = 0;
        for (Reason r : rs) if (r.llr() > 0 && !r.kind().equals("sens")) pos += r.llr();
        if (pos <= 0) return;
        Summary less = a.presenceSeconds <= b.presenceSeconds ? a : b;
        double min = less.presenceSeconds / 60, w = dataWeight(min);
        if (w >= 0.99) return;
        rs.add(new Reason("data", String.format(Locale.ROOT, "only %s around %s: counting %.0f%% of the evidence for",
            dur((long) (less.presenceSeconds * 1000)), less.name, 100 * w), -(1 - w) * pos));
    }

    static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    // --------------------------------------------------------------------------------------------- sensitivity

    /**
     * Compares every setting each account has used. A match on a rare value is strong (shared options
     * file); the same two values on both sides (the same slider change) multiply. A mismatch counts only
     * a little, more when both were measured within two days of each other.
     */
    /**
     * How likely another player has this setting: the model's smooth estimate, or how many stored players
     * actually have it, whichever is higher. Slider positions snap to pixels and the ends (200%) collect
     * people, so some exact values are far more common than a smooth curve says.
     */
    double sensChance(double v, double tol, Population pop, Summary a, Summary b) {
        double c = m.sens.chance(v, tol);
        double[] sv = pop.sensVals;
        if (sv == null || sv.length < 200) return c;
        int own = 0;
        for (Summary s : new Summary[]{a, b}) for (SensHistory.Period p : s.sensPeriods) if (Math.abs(p.pct() - v) <= tol) { own++; break; }
        return Math.max(c, (Math.max(0, pop.sensCount(v, tol) - own) + 0.5) / sv.length);
    }

    private void sens(Summary a, Summary b, Population pop, List<Reason> rs) {
        if (a.sensPeriods.isEmpty() || b.sensPeriods.isEmpty()) return;
        List<Double> matched = new ArrayList<>();
        double llr = 0;
        for (SensHistory.Period pa : a.sensPeriods) for (SensHistory.Period pb : b.sensPeriods) {
            double tol = Math.max(Math.max(pa.est().tol(), pb.est().tol()), 0.02) + 0.01;
            if (Math.abs(pa.pct() - pb.pct()) > tol) continue;
            double v = (pa.pct() + pb.pct()) / 2;
            boolean dup = false;
            for (double x : matched) if (Math.abs(x - v) < 0.05) dup = true;
            if (dup) continue;
            matched.add(v);
            llr += Math.max(0, Math.log(0.8 / sensChance(v, tol, pop, a, b)));
        }
        int pairs = a.sensPeriods.size() * b.sensPeriods.size();
        if (!matched.isEmpty()) {
            llr = clamp(llr - Math.log(pairs) * (matched.size() == 1 ? 1 : 0), 0, 10);   // more settings, more chances to collide
            String vals = matched.size() == 1 ? String.format(Locale.ROOT, "%.2f%%", matched.get(0))
                : String.format(Locale.ROOT, "%.2f%% and %.2f%% (the same change on both)", matched.get(0), matched.get(1));
            double ch = sensChance(matched.get(0), 0.03, pop, a, b);
            rs.add(new Reason("sens", "same mouse sensitivity " + vals + (matched.size() == 1 ? String.format(Locale.ROOT, " (about 1 in %d players here)", Math.max(1, Math.round(1 / ch))) : ""), llr));
            return;
        }
        // no shared setting: how close in time were the two measured?
        long gap = Long.MAX_VALUE;
        for (SensHistory.Period pa : a.sensPeriods) for (SensHistory.Period pb : b.sensPeriods)
            gap = Math.min(gap, Math.max(0, Math.max(pa.from(), pb.from()) - Math.min(pa.to(), pb.to())));
        boolean close = gap < 2 * 86_400_000L;
        rs.add(new Reason("sens", String.format(Locale.ROOT, "different mouse sensitivity (%.2f%% vs %.2f%%%s)", a.sens.pct(), b.sens.pct(), close ? ", same days" : ""),
            close ? -1.5 : -0.7));
    }

    // --------------------------------------------------------------------------------------------- presence

    private static final long SWAP_MS = 90_000;

    /**
     * Session timing. On DiamondFire the tab list only shows your current plot, so players drop out of
     * and into it all the time: the weights here come from how often each pattern shows up between
     * stored regulars (almost all different people), with fixed fallbacks until there are enough of them.
     */
    private void presence(Summary a, Summary b, List<long[]> self, Population pop, List<Reason> rs) {
        if (a.sessions.isEmpty() || b.sessions.isEmpty()) return;
        Population.Overlap o = Population.overlap(a.sessions, b.sessions, self);
        if (o.overlaps() > 0) {
            rs.add(new Reason("time", String.format(Locale.ROOT, "online at the same time %d time%s (%s total)", o.overlaps(), o.overlaps() == 1 ? "" : "s", dur(o.overlapMs())),
                -2.5 * Math.min(o.overlaps(), 3)));
            return;
        }
        double expected = o.expected();
        if (expected >= 0.3) {
            int bin = Population.neverBin(expected);
            double q = bin >= 0 ? pop.neverShare[bin] : Double.NaN;
            // never together is all an alt can do; it counts as much as it is rare among different people
            double llr = Double.isFinite(q) ? Math.log(0.95 / q) : 0.55 * expected - 0.3;
            llr = clamp(llr, 0, 3.5);
            if (llr >= 0.1) rs.add(new Reason("time", String.format(Locale.ROOT, "never online together across %d + %d sessions (%.1f overlaps expected by chance%s)",
                o.nA(), o.nB(), expected, Double.isFinite(q) ? String.format(Locale.ROOT, ", %.0f%% of other pairs", 100 * q) : ""), llr));
        }
        int swaps = pop.genuineSwaps(a.sessions, b.sessions);
        if (swaps > 0) {
            double rate = (o.nA() + o.nB()) / o.tObs();          // session starts per ms, either account
            double p = clamp(rate * 2 * SWAP_MS, 0.002, 0.5);    // chance of a start within +-90 s of a given leave
            double llr = clamp(Math.log(0.3 / p) * swaps * 0.7, 0, 4);
            double q = pop.swapShare[Math.min(4, swaps)];
            if (Double.isFinite(q)) llr = Math.min(llr, Math.log(0.6 / q));   // never more than its rarity among other pairs
            if (llr > 0.1) rs.add(new Reason("swap", String.format(Locale.ROOT, "swapped accounts %d time%s (one left, the other joined within 90 s%s)", swaps, swaps == 1 ? "" : "s",
                Double.isFinite(q) ? String.format(Locale.ROOT, "; %.1f%% of other pairs", 100 * q) : ""), llr));
        }
    }

    private void hours(Summary a, Summary b, List<Reason> rs) {
        if (a.sessions.size() < 5 || b.sessions.size() < 5) return;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < 24; i++) { dot += a.hours[i] * b.hours[i]; na += a.hours[i] * a.hours[i]; nb += b.hours[i] * b.hours[i]; }
        if (na == 0 || nb == 0) return;
        double cos = dot / Math.sqrt(na * nb);
        double llr = clamp(1.5 * (cos - 0.6), -0.75, 0.6);
        if (Math.abs(llr) >= 0.2)
            rs.add(new Reason("hours", String.format(Locale.ROOT, "%s hours of day (similarity %.2f)", cos >= 0.6 ? "plays the same" : "plays different", cos), llr));
    }

    // --------------------------------------------------------------------------------------------- ping

    /**
     * Ping floors (the lowest ping each account reaches). Same floor: the same connection. A higher floor on
     * one side fits an alt played through a VPN, so it only counts a little against.
     */
    private void ping(Summary a, Summary b, Population pop, List<Reason> rs) {
        if (a.pingSessions < 2 || b.pingSessions < 2 || !Double.isFinite(a.pingFloor) || !Double.isFinite(b.pingFloor)) return;
        double lo = Math.min(a.pingFloor, b.pingFloor), d = Math.abs(a.pingFloor - b.pingFloor);
        double scale = 6 + 0.08 * lo;
        if (d <= 3 * scale) {
            // how many of the regulars here sit this close to that ping (most of a lobby shares a region)
            double share = pop.pingShare(lo, scale);
            double llr = Double.isFinite(share)
                ? Math.log(0.8 / share) - d / scale
                : Math.log(Math.exp(-d / scale) / (2 * scale) / m.ping.densityAt(lo));
            llr = clamp(llr, 0, 2);
            if (llr >= 0.2) rs.add(new Reason("ping", String.format(Locale.ROOT, "same lowest ping (%.0f vs %.0f ms)", a.pingFloor, b.pingFloor), llr));
        } else {
            rs.add(new Reason("ping", String.format(Locale.ROOT, "lowest ping %.0f vs %.0f ms (could be a VPN)", a.pingFloor, b.pingFloor), -0.3));
        }
    }

    private static double nz(double v) { return Double.isFinite(v) ? v : 0; }

    // --------------------------------------------------------------------------------------------- play style

    private void move(Summary a, Summary b, List<Reason> rs) {
        if (m.move == null || a.moveMean == null || b.moveMean == null) return;
        if (a.moveN < m.move.minWindows || b.moveN < m.move.minWindows) return;
        double llr = clamp(m.move.llr(a.moveMean, a.moveN, b.moveMean, b.moveN), -6, 6);
        rs.add(new Reason("move", String.format(Locale.ROOT, "play style %s (%d and %d samples of 20 s)", llr >= 0 ? "matches" : "differs", a.moveN, b.moveN), llr));
    }

    // --------------------------------------------------------------------------------------------- chat

    private void chat(Summary a, Summary b, Population pop, List<Reason> rs) {
        if (m.chat == null || a.chatVec == null || b.chatVec == null) return;
        int min = Math.min(a.msgs, b.msgs);
        if (min < m.chat.minMessages) return;
        double[] va = a.chatVec, vb = b.chatVec, c = pop.chatCenter;
        if (c != null && c.length == va.length) {   // measured from the stored players' own centre (Population.chatCenter)
            va = va.clone();
            vb = vb.clone();
            for (int i = 0; i < c.length; i++) { va[i] -= c[i]; vb[i] -= c[i]; }
        }
        double cos = ChatStyle.cosine(va, vb);
        double rare = 0;
        List<String> shared = new ArrayList<>();
        for (var e : a.rare.entrySet()) {
            Integer o = b.rare.get(e.getKey());
            if (o == null || pop.rareDf.getOrDefault(e.getKey(), 0) > Population.RARE_MAX_PLAYERS) continue;
            rare += 1 + Math.log(Math.min(e.getValue(), o));
            shared.add(e.getKey());
        }
        shared.sort((x, y) -> Integer.compare(Math.min(b.rare.get(y), a.rare.get(y)), Math.min(b.rare.get(x), a.rare.get(x))));
        // people change how they type on alts on purpose: a mismatch says little, a match (habits leaking) a lot
        double llr = clamp(m.chat.llr(cos, rare, min), -1.5, 5);
        String words = shared.isEmpty() ? "" : ", shared rare words: " + String.join(", ", shared.subList(0, Math.min(5, shared.size())));
        rs.add(new Reason("chat", String.format(Locale.ROOT, "chat style %s (similarity %.2f, %d/%d messages%s)", llr >= 0 ? "matches" : "differs", cos, a.msgs, b.msgs, words), llr));
    }

    // --------------------------------------------------------------------------------------------- habits

    private void habits(Summary a, Summary b, List<Reason> rs) {
        Models.HabitPrior hp = m.habits;
        double tot = 0;
        List<String> same = new ArrayList<>(), diff = new ArrayList<>();
        for (int h = 0; h < Habits.N; h++) {
            int nA = a.habits[2 * h + 1], nB = b.habits[2 * h + 1];
            if (nA < hp.minTrials || nB < hp.minTrials) continue;
            double l = clamp(Habits.llr(a.habits[2 * h], nA, b.habits[2 * h], nB, hp.alpha[h], hp.beta[h]), -2, 2);
            tot += l;
            String txt = String.format(Locale.ROOT, "%s %.0f%%/%.0f%%", Habits.NAMES[h], 100.0 * a.habits[2 * h] / nA, 100.0 * b.habits[2 * h] / nB);
            (l >= 0 ? same : diff).add(txt);
        }
        if (same.isEmpty() && diff.isEmpty()) return;
        tot = clamp(tot, -3, 3);
        if (Math.abs(tot) >= 0.2)
            rs.add(new Reason("habit", (tot >= 0 ? "same key habits (" : "different key habits (") + String.join(", ", tot >= 0 ? same : diff) + ")", tot));
    }

    // --------------------------------------------------------------------------------------------- chat extras

    /** Alts usually go quiet: one silent account next to a chatty one is a little more likely an alt. */
    private void silence(Summary a, Summary b, Population pop, List<Reason> rs) {
        if (a.silent == b.silent || pop.silentBase < 20) return;
        Summary talker = a.silent ? b : a;
        if (talker.msgs < 15) return;
        double share = (pop.silent + 1.0) / (pop.silentBase + 2.0);
        double llr = clamp(Math.log(0.5 / share), 0, 1.2);
        if (llr >= 0.2) rs.add(new Reason("silent", (a.silent ? a.name : b.name) + " never talks (alts often go quiet)", llr));
    }

    private void typing(Summary a, Summary b, List<Reason> rs) {
        if (!Double.isFinite(a.typing) || !Double.isFinite(b.typing)) return;
        Models.TypingModel t = m.typing;
        double d = a.typing - b.typing;
        double vs = 2 * t.sdSame * t.sdSame, vd = 2 * (t.sdSame * t.sdSame + t.sdPop * t.sdPop);
        double llr = clamp(-0.5 * d * d / vs + 0.5 * d * d / vd + 0.5 * Math.log(vd / vs), -1.5, 1.5);
        if (Math.abs(llr) >= 0.2) rs.add(new Reason("typing", String.format(Locale.ROOT, "%s typing speed (%.1f vs %.1f chars/s)", llr >= 0 ? "same" : "different",
            Math.exp(a.typing), Math.exp(b.typing)), llr));
    }

    private void lang(Summary a, Summary b, Population pop, List<Reason> rs) {
        for (String l : a.langs) {
            if (!b.langs.contains(l)) continue;
            double share = Population.share(pop.langs, l, pop.langBase, 0.02);
            double llr = clamp(Math.log(0.7 / share), 0, 2.5);
            if (llr >= 0.2) rs.add(new Reason("lang", "both write " + l, llr));
            return;
        }
    }

    private void keyboard(Summary a, Summary b, List<Reason> rs) {
        if (a.keyboard == null || b.keyboard == null || a.keyboard.equals("QWERTY") && b.keyboard.equals("QWERTY")) return;
        if (a.keyboard.equals(b.keyboard)) rs.add(new Reason("kb", "typos fit the same " + a.keyboard + " keyboard", 1.0));
        else if (!a.keyboard.contains(b.keyboard) && !b.keyboard.contains(a.keyboard)) rs.add(new Reason("kb", "typos fit different keyboards (" + a.keyboard + " vs " + b.keyboard + ")", -0.5));
    }

    // --------------------------------------------------------------------------------------------- client

    /** Skin layers and main hand come from the options file, like sensitivity. */
    private void client(Summary a, Summary b, Population pop, List<Reason> rs) {
        if (a.layers == null || b.layers == null || a.hand == null || b.hand == null) return;
        if (a.layers.equals(b.layers) && a.hand.equals(b.hand)) {
            double share = Population.share(pop.layers, a.layers, pop.clientN, 0.01) * Population.share(pop.hand, a.hand, pop.clientN, 0.05);
            double llr = clamp(Math.log(0.9 / share), 0, 3);
            if (llr >= 0.2) rs.add(new Reason("client", "same skin layers and main hand (" + describeLayers(a.layers) + ", " + a.hand + " hand)", llr));
        } else {
            rs.add(new Reason("client", "different skin layers or main hand", -0.3));
        }
    }

    /** "all layers", "no cape", "no jacket, no hat" from a mask string. */
    public static String describeLayers(String mask) {
        int v;
        try { v = Integer.parseInt(mask); } catch (NumberFormatException e) { return mask; }
        String[] parts = {"cape", "jacket", "left sleeve", "right sleeve", "left leg", "right leg", "hat"};
        List<String> off = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) if ((v & (1 << i)) == 0) off.add(parts[i]);
        if (off.isEmpty()) return "all layers";
        if (off.size() == parts.length) return "no layers";
        return "no " + String.join(", no ", off);
    }

    /** Signed chat carries the sender's clock: the same machine has the same offset. */
    private void clock(Summary a, Summary b, Population pop, List<Reason> rs) {
        if (!Double.isFinite(a.clock) || !Double.isFinite(b.clock)) return;
        double d = Math.abs(a.clock - b.clock);
        if (d <= 250) {
            double llr = clamp(Math.log(0.8 / pop.clockShare((a.clock + b.clock) / 2, 250)), 0, 4);
            if (llr >= 0.2) rs.add(new Reason("clock", String.format(Locale.ROOT, "same computer clock offset (%+.1f s)", a.clock / 1000), llr));
        } else if (d >= 2000) {
            rs.add(new Reason("clock", String.format(Locale.ROOT, "different computer clocks (%+.1f vs %+.1f s)", a.clock / 1000, b.clock / 1000), -1.0));
        }
    }

    // --------------------------------------------------------------------------------------------- skin

    private void skin(Summary a, Summary b, Population pop, List<Reason> rs) {
        for (String s : a.skins) {
            if (!b.skins.contains(s)) continue;
            int uses = pop.skins.getOrDefault(s, 2);
            double llr = uses <= 2 ? 4 : uses <= 5 ? 2 : 0;
            if (llr > 0) rs.add(new Reason("skin", "same skin" + (uses <= 2 ? " (nobody else seen with it)" : " (" + uses + " accounts use it)"), llr));
            return;
        }
    }

    public static String dur(long ms) {
        long m = ms / 60_000;
        return m < 60 ? m + " min" : String.format(Locale.ROOT, "%.1f h", m / 60.0);
    }
}
