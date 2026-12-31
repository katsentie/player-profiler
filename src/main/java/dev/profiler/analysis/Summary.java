package dev.profiler.analysis;

import dev.profiler.core.ChatStyle;
import dev.profiler.core.Models;
import dev.profiler.core.Personality;
import dev.profiler.core.Sensitivity;
import dev.profiler.data.PlayerProfile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Everything derived from one profile snapshot. Built on the analysis thread, cached by profile version. */
public final class Summary {
    public final String uuid, name;
    public final int version;
    /** Latest sensitivity setting (null if none confident). */
    public final Sensitivity.Estimate sens;
    /** Every sensitivity setting seen, oldest first. */
    public final List<dev.profiler.core.SensHistory.Period> sensPeriods;
    /** Lowest ping they reach (VPNs only add): 2nd lowest session p10, or the lowest with one session. NaN if none. */
    public final double pingFloor;
    /** Habits: yes and total counts. */
    public final int[] habits;
    /** Most-seen client settings ("layers:127" style values; null if not seen 3+ times). */
    public final String layers, hand;
    /** Median clock offset from signed chat (ms), NaN with fewer than 5. */
    public final double clock;
    /** ln of the 90th percentile typing speed (chars/s), NaN with too few samples. */
    public final double typing;
    /** Languages besides English with 3+ messages; keyboard layout if typos point to one. */
    public final List<String> langs;
    public final String keyboard;
    /** Typo votes: QWERTY vs QWERTZ, QWERTZ, QWERTY vs AZERTY, AZERTY (from the stored chat lines). */
    public final int[] kbVotes;
    /** 5+ sessions and at most 2 messages. */
    public final boolean silent;
    public final double pingMed, pingSpread;        // median of session medians, IQR of session medians (NaN if none)
    public final int pingSessions;
    public final List<long[]> sessions;
    public final double presenceSeconds;
    public final double[] moveMean;
    public final int moveN;
    public final double[] chatVec;                  // centred tf-idf (null if too few messages)
    public final int msgs;
    public final Map<String, Integer> rare;
    public final List<String> skins;
    public final double[] hours = new double[24];   // share of presence time per hour of day
    public final double[] traitPct;                 // per trait, percentile or NaN
    public final String archetype;
    public final PlayerProfile snap;

    public Summary(PlayerProfile p, Models m) { this(p, m, null); }

    /** knownPeriods: cached sensitivity periods for this profile (null = fit now). */
    public Summary(PlayerProfile p, Models m, List<dev.profiler.core.SensHistory.Period> knownPeriods) {
        this.snap = p;
        this.uuid = p.uuid;
        this.name = p.currentName();
        this.version = p.version;
        List<dev.profiler.core.SensHistory.Period> per = knownPeriods;
        if (per == null) {
            try { per = dev.profiler.core.SensHistory.periods(p.sensSegments()); } catch (RuntimeException e) { per = List.of(); }
        }
        this.sensPeriods = per;
        this.sens = per.isEmpty() ? null : per.get(per.size() - 1).est();
        this.pingFloor = pingFloor(p);
        this.habits = p.habits.clone();
        this.layers = mainKey(p.client, "layers:", 3);
        this.hand = mainKey(p.client, "hand:", 3);
        List<Integer> cl = new ArrayList<>(p.clockMs);
        cl.sort(Integer::compare);
        this.clock = cl.size() < 5 ? Double.NaN : cl.get(cl.size() / 2);
        List<Float> ty = new ArrayList<>(p.typing);
        ty.removeIf(x -> !(x <= PlayerProfile.MAX_TYPING_CPS));   // faster than anyone types: a paste or two lines at once
        ty.sort(Float::compare);
        this.typing = ty.size() < m.typing.minSamples ? Double.NaN : Math.log(Math.max(0.1, ty.get((int) Math.floor(0.9 * (ty.size() - 1)))));
        List<String> ls = new ArrayList<>();
        for (var e : p.style.entrySet()) if (e.getKey().startsWith("lang:") && e.getValue() >= 3) ls.add(e.getKey().substring(5));
        ls.sort(String::compareTo);
        this.langs = ls;
        this.kbVotes = layoutVotes(p, m);
        this.keyboard = keyboard(kbVotes);
        this.silent = p.sessions.size() >= 5 && p.msgs <= 2;
        List<Integer> meds = new ArrayList<>();
        for (PlayerProfile.PingSession s : p.ping) meds.add(s.med);
        meds.sort(Integer::compare);
        this.pingSessions = meds.size();
        this.pingMed = meds.isEmpty() ? Double.NaN : meds.get(meds.size() / 2);
        this.pingSpread = meds.size() < 2 ? Double.NaN : meds.get((int) Math.ceil(0.75 * (meds.size() - 1))) - meds.get((int) (0.25 * (meds.size() - 1)));
        this.sessions = p.sessions;
        this.presenceSeconds = p.presenceSeconds;
        this.moveMean = p.moveMean();
        this.moveN = p.moveN;
        this.msgs = p.msgs;
        this.chatVec = (p.msgs >= 5 && m.chat != null && m.chat.idf != null) ? m.chat.vector(p.chatCounts()) : null;
        this.rare = new HashMap<>(p.rare);
        this.skins = p.skins;
        java.util.Calendar cal = java.util.Calendar.getInstance();
        double tot = 0;
        for (long[] s : p.sessions) {
            // spread each session over the hours it covers (in 15 min steps)
            for (long t = s[0]; t < s[1]; t += 900_000) {
                cal.setTimeInMillis(t);
                double w = Math.min(900_000, s[1] - t) / 3_600_000.0;
                hours[cal.get(java.util.Calendar.HOUR_OF_DAY)] += w;
                tot += w;
            }
        }
        if (tot > 0) for (int i = 0; i < 24; i++) hours[i] /= tot;
        // personality
        double[] in = Personality.emptyInputs();
        double hpm = p.visibleSeconds >= 120 ? p.hitsDealt / (p.visibleSeconds / 60.0) : Double.NaN;
        Personality.moveInputs(in, moveMean, moveN, hpm);
        Personality.chatInputs(in, p.msgs, p.chatCounters, p.presenceSeconds / 60.0);
        if (m.traits != null && m.traits.mu != null) {
            double[] raw = Personality.traits(in, m.traits.mu, m.traits.sd);
            traitPct = new double[raw.length];
            for (int t = 0; t < raw.length; t++) traitPct[t] = Personality.percentile(m.traits.quantiles[t], raw[t]);
            archetype = archetype(raw, m.traits);
        } else {
            traitPct = new double[Personality.TRAITS.length];
            java.util.Arrays.fill(traitPct, Double.NaN);
            archetype = null;
        }
    }

    private static String archetype(double[] raw, Models.TraitModel tm) {
        if (tm.centroids == null || tm.archetypeTraits == null) return null;
        double[] x = new double[tm.archetypeTraits.length];
        for (int j = 0; j < x.length; j++) {
            int t = java.util.Arrays.asList(tm.traits).indexOf(tm.archetypeTraits[j]);
            if (t < 0 || !Double.isFinite(raw[t])) return null;
            x[j] = raw[t];
        }
        int best = -1;
        double bd = Double.MAX_VALUE;
        for (int k = 0; k < tm.centroids.length; k++) {
            double s = 0;
            for (int j = 0; j < x.length; j++) s += Math.pow(x[j] - tm.centroids[k][j], 2);
            if (s < bd) { bd = s; best = k; }
        }
        return best < 0 ? null : tm.archetypes[best];
    }

    public boolean hasSens() { return sens != null && sens.confident(); }

    /** The most-seen value with this prefix, if seen at least min times. */
    public static String mainKey(Map<String, Integer> m, String prefix, int min) {
        String best = null;
        int bn = 0;
        for (var e : m.entrySet()) if (e.getKey().startsWith(prefix) && e.getValue() > bn) { bn = e.getValue(); best = e.getKey(); }
        return bn >= min ? best.substring(prefix.length()) : null;
    }

    static int[] layoutVotes(PlayerProfile p, Models m) {
        if (m == null || m.chat == null || m.chat.vocab == null) return new int[4];
        List<String> ws = new ArrayList<>();
        synchronized (p) { for (PlayerProfile.ChatLine c : p.lines) ws.addAll(dev.profiler.core.ChatStyle.words(c.m)); }
        return dev.profiler.core.Lingo.layoutVotes(ws, m.chat.vocab);
    }

    /** A layout when its typos clearly beat QWERTY's head to head; QWERTY when it clearly beats both. */
    static String keyboard(int[] v) {
        boolean z = v[1] >= KB_MIN && v[1] >= KB_RATIO * Math.max(1, v[0]);
        boolean a = v[3] >= KB_MIN && v[3] >= KB_RATIO * Math.max(1, v[2]);
        if (z != a) return z ? "QWERTZ" : "AZERTY";
        if (z) return null;
        if (v[0] >= KB_MIN && v[0] >= KB_RATIO * Math.max(1, v[1]) && v[2] >= KB_MIN && v[2] >= KB_RATIO * Math.max(1, v[3])) return "QWERTY";
        return null;
    }

    static final int KB_MIN = 4;
    static final double KB_RATIO = 2.5;

    /** Share of a habit (NaN under the minimum count). */
    public double habitShare(int h, int min) {
        int n = habits[2 * h + 1];
        return n < min ? Double.NaN : (double) habits[2 * h] / n;
    }

    /** Personal rare words that look like misspellings: word -> intended. */
    public Map<String, String> misspellings(Models m, int minUses) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (m.chat == null || m.chat.vocab == null) return out;
        List<Map.Entry<String, Integer>> es = new ArrayList<>(rare.entrySet());
        es.sort((a, b) -> b.getValue() - a.getValue());
        for (var e : es) {
            if (e.getValue() < minUses) break;
            String fix = ChatStyle.misspellingOf(e.getKey(), m.chat.vocab, m.chat.lowDf, 30);
            if (fix != null) out.put(e.getKey(), fix);
            if (out.size() >= 8) break;
        }
        return out;
    }

    /** Second-lowest per-session 10th-percentile ping (one odd session can't set it). Caller holds the lock. */
    public static double pingFloor(PlayerProfile p) {
        List<Integer> floors = new ArrayList<>();
        for (PlayerProfile.PingSession s : p.ping) floors.add(s.p10);
        floors.sort(Integer::compare);
        return floors.isEmpty() ? Double.NaN : floors.get(Math.min(1, floors.size() - 1));
    }
}
