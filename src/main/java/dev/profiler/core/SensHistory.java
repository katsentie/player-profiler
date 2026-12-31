package dev.profiler.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Sensitivity over time. Within one sitting the fit is exact to ~0.01%; across sittings players do nudge
 * the slider (measured: PlayerD 31.51% -> 33.10%, PlayerC 107.51% -> 107.98%, every delta of each
 * sitting an exact whole number of its own step). So deltas are kept in time segments, consecutive segments
 * that fit the same step are pooled, and a segment that doesn't fit starts a new period.
 */
public final class SensHistory {
    private SensHistory() {}

    /** One stretch of time with one setting. */
    public record Period(Sensitivity.Estimate est, long from, long to) {
        public double pct() { return est.pct(); }
    }

    /** A segment is the deltas of one sitting: its time range and values. */
    public record Seg(long from, long to, float[] d, int n) {}

    /** Score of a step on some deltas (mean cos; 1 = every delta a whole number of steps). */
    public static double fit(float[] d, int n, double step) {
        if (n == 0) return Double.NaN;
        double s = 0, k = 2 * Math.PI / step;
        for (int i = 0; i < n; i++) s += Math.cos(k * d[i]);
        return s / n;
    }

    /** Periods, oldest first. Only confident ones. */
    public static List<Period> periods(List<Seg> segs) {
        List<List<Seg>> groups = new ArrayList<>();
        List<Seg> cur = new ArrayList<>();
        Sensitivity.Estimate curFit = null;
        int curN = 0, fittedAt = 0;
        for (Seg s : segs) {
            if (curN >= Sensitivity.MIN_DELTAS && (curFit == null || curN >= 2 * fittedAt)) {
                curFit = estimate(cur);
                fittedAt = curN;
            }
            if (curFit != null && curFit.confident() && s.n() >= 20
                && fit(s.d(), s.n(), Sensitivity.step(curFit.pct())) < 0.6
                && selfFits(s)) {
                groups.add(cur);
                cur = new ArrayList<>();
                curFit = null;
                curN = 0;
                fittedAt = 0;
            }
            cur.add(s);
            curN += s.n();
        }
        if (!cur.isEmpty()) groups.add(cur);
        List<Period> out = new ArrayList<>();
        for (List<Seg> g : groups) {
            Sensitivity.Estimate e = estimate(g);
            if (e == null || !e.confident()) continue;
            Period p = new Period(e, g.get(0).from(), g.get(g.size() - 1).to());
            // the same value as the previous period (a short off segment in between): merge
            if (!out.isEmpty()) {
                Period q = out.get(out.size() - 1);
                double tol = Math.max(q.est().tol(), e.tol()) + 0.01;
                if (Math.abs(q.pct() - e.pct()) <= tol) {
                    Sensitivity.Estimate big = q.est().n() >= e.n() ? q.est() : e;
                    out.set(out.size() - 1, new Period(new Sensitivity.Estimate(big.pct(), big.score(), q.est().n() + e.n(), Math.min(q.est().tol(), e.tol()), big.bestRawPct()), q.from(), p.to()));
                    continue;
                }
            }
            out.add(p);
        }
        return out;
    }

    /** A segment only splits a period if it is clean on its own (not just noise from a teleport or zoom). */
    private static boolean selfFits(Seg s) {
        if (s.n() < Sensitivity.MIN_DELTAS) return true;
        Sensitivity.Estimate e = Sensitivity.estimate(s.d(), s.n());
        return e != null && e.score() >= 0.8;
    }

    private static Sensitivity.Estimate estimate(List<Seg> g) {
        int n = 0;
        for (Seg s : g) n += s.n();
        float[] all = new float[n];
        int k = 0;
        for (Seg s : g) { System.arraycopy(s.d(), 0, all, k, s.n()); k += s.n(); }
        try {
            return Sensitivity.estimate(all, n);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
