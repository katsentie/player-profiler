package dev.profiler.analysis;

import dev.profiler.data.PlayerProfile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * How common things are among the players stored on this computer: skins, skin-layer and main-hand
 * settings, clock offsets, other languages, silent accounts. Used for rarity where no training data exists.
 */
public final class Population {
    public final Map<String, Integer> skins = new HashMap<>(), layers = new HashMap<>(), hand = new HashMap<>(), langs = new HashMap<>();
    public int clientN, langBase, silentBase, silent;
    public double[] clocks = new double[0];

    // ---- learned from the stored players themselves (nearly every pair of accounts is two different people)

    /** Every stored session start and end, sorted, and this client's own connects, disconnects and plot changes. */
    long[] starts = new long[0], ends = new long[0], selfEdges = new long[0];
    /** Bins of expected overlaps, and the share of pairs in each that were never online together (NaN: too few). */
    public static final double[] NEVER_BINS = {0.3, 1, 2, 3, 5, 8, 1e9};
    public double[] neverShare = filled(NEVER_BINS.length - 1);
    public int[] neverPairs = new int[NEVER_BINS.length - 1];
    /** Share of never-together pairs with at least k genuine swaps (index k = 1..4), NaN with too few pairs. */
    public double[] swapShare = filled(5);
    public int swapPairs;
    /** Ping floors of regulars, sorted. */
    public double[] pingFloors = new double[0];
    /**
     * Mean chat vector of the stored players with 50+ messages (null below {@link #CHAT_CENTER_MIN} of
     * them). The trained centre is Murder Game chat only; measured against it, any two players from a
     * different crowd look alike (random pairs: median similarity 0.10, 90th percentile 0.50, against
     * 0.04 / 0.17 in training). Measured from this centre the spread is back to the trained one.
     */
    public double[] chatCenter;
    /** Every measured sensitivity setting of the stored players, sorted (how many share a value). */
    public double[] sensVals;
    /** Chat evidence between random pairs of regulars, sorted, per band of the smaller message count. */
    public double[][] chatNull;
    public static final int[] CHAT_BANDS = {25, 50, 100, 250};

    public static int chatBand(int minMsgs) {
        int b = 0;
        while (b < CHAT_BANDS.length && minMsgs >= CHAT_BANDS[b]) b++;
        return b;
    }

    /** Stored settings within tol of v. */
    public int sensCount(double v, double tol) {
        double[] s = sensVals;
        if (s == null) return 0;
        int lo = java.util.Arrays.binarySearch(s, v - tol), hi = java.util.Arrays.binarySearch(s, v + tol);
        if (lo < 0) lo = -lo - 1;
        if (hi < 0) hi = -hi - 1; else hi++;
        return Math.max(0, hi - lo);
    }
    public static final int CHAT_CENTER_MIN = 100, RARE_MAX_PLAYERS = 4;
    /** How many stored players (10+ messages) have each personal rare word: a word many here use isn't personal. */
    public final Map<String, Integer> rareDf = new HashMap<>();

    private static double[] filled(int n) { double[] d = new double[n]; Arrays.fill(d, Double.NaN); return d; }

    static final long CROWD_MS = 3_000, SELF_MS = 5_000;
    static final int CROWD = 3;

    /** No stored players yet: fixed fallbacks everywhere. Declared after the constants it needs. */
    public static final Population EMPTY = new Population();

    /**
     * A join or leave that happened to several players in the same 3 s, or as this client connected or
     * left, says nothing about the player: it is you changing plot or the game resetting a round. In a small
     * plot it takes only two, when they are at least half of everyone there.
     */
    public boolean massStart(long t) { return mass(crowd(starts, t), present(t + CROWD_MS + 500)) || near(selfEdges, t, SELF_MS); }
    public boolean massEnd(long t) { return mass(crowd(ends, t), present(t - CROWD_MS - 500)) || near(selfEdges, t, SELF_MS); }

    /** moved: how many joined or left together; there: everyone in the tab list just after the join / before the leave. */
    private static boolean mass(int moved, int there) { return moved >= CROWD || moved >= 2 && 2 * moved >= there; }

    private int present(long t) { return lower(starts, t) - lower(ends, t); }

    private static int crowd(long[] a, long t) {
        if (a.length == 0) return 0;
        return lower(a, t + CROWD_MS + 1) - lower(a, t - CROWD_MS);
    }

    private static boolean near(long[] a, long t, long ms) {
        int i = lower(a, t - ms);
        return i < a.length && a[i] <= t + ms;
    }

    private static int lower(long[] a, long key) {
        int lo = 0, hi = a.length;
        while (lo < hi) { int m = (lo + hi) >>> 1; if (a[m] < key) lo = m + 1; else hi = m; }
        return lo;
    }

    /** How two accounts' sessions line up, against this client's own connected time. */
    public record Overlap(int overlaps, long overlapMs, double expected, double tObs, int nA, int nB) {}

    public static Overlap overlap(List<long[]> a, List<long[]> b, List<long[]> self) {
        int overlaps = 0;
        long overlapMs = 0;
        for (long[] x : a) for (long[] y : b) {
            long o = Math.min(x[1], y[1]) - Math.max(x[0], y[0]);
            if (o >= 30_000) { overlaps++; overlapMs += o; }
        }
        long lo = Math.min(a.get(0)[0], b.get(0)[0]);
        long hi = Math.max(a.get(a.size() - 1)[1], b.get(b.size() - 1)[1]);
        double tObs = 0;
        for (long[] s : self) tObs += Math.max(0, Math.min(s[1], hi) - Math.max(s[0], lo));
        tObs = Math.max(tObs, 1);
        double durA = 0, durB = 0;
        for (long[] s : a) durA += s[1] - s[0];
        for (long[] s : b) durB += s[1] - s[0];
        double expected = a.size() * Math.min(1, durB / tObs) + b.size() * Math.min(1, durA / tObs);
        return new Overlap(overlaps, overlapMs, expected, tObs, a.size(), b.size());
    }

    /** Swaps (one leaves, the other joins within 90 s) where both edges were the player's own doing. */
    public int genuineSwaps(List<long[]> a, List<long[]> b) {
        int n = 0;
        for (long[] x : a) for (long[] y : b) {
            if (Math.abs(y[0] - x[1]) <= 90_000 && !massEnd(x[1]) && !massStart(y[0])) n++;
            if (Math.abs(x[0] - y[1]) <= 90_000 && !massEnd(y[1]) && !massStart(x[0])) n++;
        }
        return n;
    }

    public static int neverBin(double expected) {
        for (int i = 0; i < NEVER_BINS.length - 1; i++) if (expected >= NEVER_BINS[i] && expected < NEVER_BINS[i + 1]) return i;
        return -1;
    }

    /** Share of regulars' ping floors within +-w of x (smoothed), NaN with too few. */
    public double pingShare(double x, double w) {
        if (pingFloors.length < 50) return Double.NaN;
        int k = lowerD(pingFloors, x + w + 1e-9) - lowerD(pingFloors, x - w);
        return (k + 1.0) / (pingFloors.length + 2.0);
    }

    private static int lowerD(double[] a, double key) {
        int lo = 0, hi = a.length;
        while (lo < hi) { int m = (lo + hi) >>> 1; if (a[m] < key) lo = m + 1; else hi = m; }
        return lo;
    }

    public static Population of(Collection<PlayerProfile> all) { return of(all, List.of(), 0); }

    /**
     * @param self       this client's connected periods
     * @param minSeconds presence that makes a regular (the accounts alts are looked for among)
     */
    public static Population of(Collection<PlayerProfile> all, List<long[]> self, double minSeconds) { return of(all, self, List.of(), minSeconds); }

    /** @param hops when this client connected, left or changed plot */
    public static Population of(Collection<PlayerProfile> all, List<long[]> self, List<Long> hops, double minSeconds) {
        Population p = new Population();
        List<Double> cl = new ArrayList<>();
        List<Long> st = new ArrayList<>(), en = new ArrayList<>();
        List<List<long[]>> regs = new ArrayList<>();
        List<Double> floors = new ArrayList<>();
        for (PlayerProfile pr : all) {
            synchronized (pr) {
                for (long[] s : pr.sessions) { st.add(s[0]); en.add(s[1]); }
                if (minSeconds > 0 && pr.presenceSeconds >= minSeconds && !pr.sessions.isEmpty()) {
                    regs.add(new ArrayList<>(pr.sessions));
                    double f = Summary.pingFloor(pr);
                    if (pr.ping.size() >= 2 && Double.isFinite(f)) floors.add(f);
                }
                for (String s : pr.skins) p.skins.merge(s, 1, Integer::sum);
                String l = Summary.mainKey(pr.client, "layers:", 3), h = Summary.mainKey(pr.client, "hand:", 3);
                if (l != null && h != null) {
                    p.clientN++;
                    p.layers.merge(l, 1, Integer::sum);
                    p.hand.merge(h, 1, Integer::sum);
                }
                if (pr.msgs >= 10) {
                    p.langBase++;
                    for (var e : pr.style.entrySet()) if (e.getKey().startsWith("lang:") && e.getValue() >= 3) p.langs.merge(e.getKey().substring(5), 1, Integer::sum);
                }
                if (pr.sessions.size() >= 5) {
                    p.silentBase++;
                    if (pr.msgs <= 2) p.silent++;
                }
                if (pr.clockMs.size() >= 5) {
                    List<Integer> c = new ArrayList<>(pr.clockMs);
                    c.sort(Integer::compare);
                    cl.add((double) c.get(c.size() / 2));
                }
            }
        }
        p.clocks = cl.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        p.starts = st.stream().mapToLong(Long::longValue).sorted().toArray();
        p.ends = en.stream().mapToLong(Long::longValue).sorted().toArray();
        List<Long> se = new ArrayList<>(hops);
        for (long[] s : self) { se.add(s[0]); se.add(s[1]); }
        p.selfEdges = se.stream().mapToLong(Long::longValue).sorted().toArray();
        p.pingFloors = floors.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        if (!self.isEmpty()) p.calibrate(regs, self);
        return p;
    }

    /** Chat centre and rare-word counts of the stored players (see {@link #chatCenter}). */
    public void chat(Collection<PlayerProfile> all, dev.profiler.core.Models.ChatModel m) {
        if (m == null || m.idf == null) return;
        double[] sum = null;
        int n = 0;
        for (PlayerProfile pr : all) {
            float[] counts;
            synchronized (pr) {
                if (pr.msgs < 10) continue;
                for (String w : pr.rare.keySet()) rareDf.merge(w, 1, Integer::sum);
                if (pr.msgs < 50) continue;
                counts = pr.chatCounts();
            }
            double[] v = m.vector(counts);
            if (sum == null) sum = new double[v.length];
            for (int i = 0; i < v.length; i++) sum[i] += v[i];
            n++;
        }
        if (n >= CHAT_CENTER_MIN) {
            for (int i = 0; i < sum.length; i++) sum[i] /= n;
            chatCenter = sum;
        }
    }

    /** Null rates of the timing signals over pairs of regulars (sampled when there are many). */
    private void calibrate(List<List<long[]>> regs, List<long[]> self) {
        int r = regs.size();
        long pairsAll = (long) r * (r - 1) / 2;
        int[] never = new int[neverPairs.length];
        int[] swapAtLeast = new int[5];
        java.util.Random rnd = new java.util.Random(1);
        long budget = Math.min(pairsAll, 40_000);
        for (long n = 0; n < budget; n++) {
            int i, j;
            if (pairsAll <= 40_000) {
                // walk every pair in order
                long k = n;
                i = 0;
                while (k >= r - 1 - i) { k -= r - 1 - i; i++; }
                j = (int) (i + 1 + k);
            } else {
                i = rnd.nextInt(r);
                j = rnd.nextInt(r - 1);
                if (j >= i) j++;
            }
            Overlap o = overlap(regs.get(i), regs.get(j), self);
            int b = neverBin(o.expected());
            if (b >= 0) { neverPairs[b]++; if (o.overlaps() == 0) never[b]++; }
            if (o.overlaps() == 0) {
                swapPairs++;
                int sw = Math.min(4, genuineSwaps(regs.get(i), regs.get(j)));
                for (int k = 1; k <= sw; k++) swapAtLeast[k]++;
            }
        }
        for (int b = 0; b < never.length; b++)
            if (neverPairs[b] >= 150) neverShare[b] = (never[b] + 1.0) / (neverPairs[b] + 2.0);
        if (swapPairs >= 2000) for (int k = 1; k <= 4; k++) swapShare[k] = (swapAtLeast[k] + 1.0) / (swapPairs + 2.0);
    }

    /** Smoothed share of profiles with this value: (k + 1) / (n + 2), at least floor. */
    public static double share(Map<String, Integer> m, String v, int n, double floor) {
        return Math.max(floor, (m.getOrDefault(v, 0) + 1.0) / (n + 2.0));
    }

    /** Share of clock offsets within +-ms of x. */
    public double clockShare(double x, double ms) {
        if (clocks.length == 0) return 0.5;
        int k = 0;
        for (double c : clocks) if (Math.abs(c - x) <= ms) k++;
        return Math.max(0.01, (k + 1.0) / (clocks.length + 2.0));
    }
}
