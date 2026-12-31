package dev.profiler.core;

import java.util.Arrays;

/**
 * Exact mouse sensitivity from the server's float rotations.
 *
 * <p>Each mouse count turns the view by {@code 1.2 * (0.6 v + 0.2)^3} degrees (v = slider / 200%).
 * The server echoes a player's exact float yaw/pitch in ClientboundEntityPositionSyncPacket, so the
 * change between two sync samples is a whole number of those steps. For a candidate step d the
 * score {@code mean cos(2 pi delta / d)} is ~1 at the true step and ~0 elsewhere. Sub-harmonics
 * (d/2, d/3, ...) also score ~1, so the fundamental is the strong peak with the largest step.
 * DPI can't be seen: the same slider value at different DPI gives the same step.
 */
public final class Sensitivity {
    private Sensitivity() {}

    public static final double MIN_PCT = 0.0, MAX_PCT = 200.0;
    /** Fewer usable deltas than this and no estimate is made. */
    public static final int MIN_DELTAS = 50;
    /** Deltas bigger than this (degrees) are not stored: they need absurd precision and are often teleports. */
    public static final float MAX_ABS_DELTA = 30f;

    public static double step(double pct) {
        double f = 0.6 * (pct / 200.0) + 0.2;
        return 1.2 * f * f * f;
    }

    public static double pctOfStep(double d) {
        double f = Math.cbrt(d / 1.2);
        return (f - 0.2) / 0.6 * 200.0;
    }

    public static double wrap(double a) {
        a = (a + 180.0) % 360.0;
        if (a < 0) a += 360.0;
        return a - 180.0;
    }

    /** Usable pitch delta between two sync samples, or NaN. Near the +-90 clamp the step pattern breaks. */
    public static float pitchDelta(float prev, float cur) {
        if (Math.abs(prev) >= 89.9f || Math.abs(cur) >= 89.9f) return Float.NaN;
        float d = cur - prev;
        if (d == 0f || Math.abs(d) > MAX_ABS_DELTA) return Float.NaN;
        return d;
    }

    public static float yawDelta(float prev, float cur) {
        float d = (float) wrap((double) cur - (double) prev);
        if (d == 0f || Math.abs(d) > MAX_ABS_DELTA) return Float.NaN;
        return d;
    }

    /** Result of a fit. {@code pct} is the slider value, {@code tol} the +- range where the fit stays strong. */
    public record Estimate(double pct, double score, int n, double tol, double bestRawPct) {
        public boolean confident() { return n >= MIN_DELTAS && score >= 0.6; }
        public String label() { return String.format(java.util.Locale.ROOT, "%.2f%%", pct); }
    }

    /** Score of a step against deltas, using only deltas of at most maxRatio steps (so the grid can't skip the peak). */
    static double score(double d, double[] absSorted, double[] signed, int[] order, double maxRatio, int[] used) {
        double lim = d * maxRatio;
        int hi = upper(absSorted, lim);
        if (used != null) used[0] = hi;
        if (hi == 0) return 0;
        double s = 0, k = 2 * Math.PI / d;
        for (int i = 0; i < hi; i++) s += Math.cos(k * signed[order[i]]);
        return s / hi;
    }

    /** {abs values ascending, original indices} */
    private static double[][] sorted(double[] signed) {
        int n = signed.length;
        Integer[] boxed = new Integer[n];
        for (int i = 0; i < n; i++) boxed[i] = i;
        Arrays.sort(boxed, (a, b) -> Double.compare(Math.abs(signed[a]), Math.abs(signed[b])));
        double[] abs = new double[n], idx = new double[n];
        for (int i = 0; i < n; i++) { idx[i] = boxed[i]; abs[i] = Math.abs(signed[boxed[i]]); }
        return new double[][]{abs, idx};
    }

    private static int[] toInt(double[] a) {
        int[] o = new int[a.length];
        for (int i = 0; i < a.length; i++) o[i] = (int) a[i];
        return o;
    }

    private static int upper(double[] a, double v) {
        int lo = 0, hi = a.length;
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            if (a[m] <= v) lo = m + 1; else hi = m;
        }
        return lo;
    }

    /**
     * Fits the slider value. {@code deltas} are pitch and yaw deltas (degrees, NaN-free). Returns null when
     * there are too few deltas. Pure function, may take ~0.5 s for 2000 deltas: call it off the render thread.
     */
    public static Estimate estimate(float[] deltas, int count) {
        int n = 0;
        double[] signed = new double[count];
        for (int i = 0; i < count; i++) {
            float v = deltas[i];
            if (Float.isFinite(v) && v != 0f && Math.abs(v) <= MAX_ABS_DELTA) signed[n++] = v;
        }
        if (n < MIN_DELTAS) return null;
        signed = Arrays.copyOf(signed, n);
        double[][] all = sorted(signed);
        double[] abs = all[0];
        int[] order = toInt(all[1]);
        // The coarse scan only needs a few hundred deltas; the refinement uses all of them.
        double[] coarseSigned = signed;
        if (n > 500) {
            coarseSigned = new double[500];
            for (int i = 0; i < 500; i++) coarseSigned[i] = signed[(int) ((long) i * n / 500)];
        }
        double[][] cs = sorted(coarseSigned);
        double[] cAbs = cs[0];
        int[] cOrder = toInt(cs[1]);
        int cn = coarseSigned.length;

        // Coarse scan, uniform in ln(step), 0%..200%. Grid spacing h keeps the phase error of a delta of
        // up to 400 steps below ~0.5 rad, so no peak is skipped.
        double lo = Math.log(step(MIN_PCT)), hi = Math.log(step(MAX_PCT)), h = 2e-4;
        int g = (int) Math.ceil((hi - lo) / h) + 1;
        double[] sc = new double[g];
        int[] used = new int[1];
        int minUsedC = Math.max(30, cn / 20);
        double best = -1;
        for (int i = 0; i < g; i++) {
            double d = Math.exp(lo + i * h);
            double s = score(d, cAbs, coarseSigned, cOrder, 400, used);
            sc[i] = used[0] >= minUsedC ? s : 0;
            if (sc[i] > best) best = sc[i];
        }
        // Strong local peaks; the fundamental is the one with the largest step (sub-harmonics sit below it).
        int pick = -1;
        double bestRaw = -1;
        int bestRawI = -1;
        for (int i = 1; i < g - 1; i++) {
            if (sc[i] >= sc[i - 1] && sc[i] >= sc[i + 1]) {
                if (sc[i] > bestRaw) { bestRaw = sc[i]; bestRawI = i; }
                if (sc[i] >= Math.max(0.5, 0.85 * best)) pick = i;
            }
        }
        if (pick < 0) pick = bestRawI < 0 ? 0 : bestRawI;
        double u = lo + pick * h;
        // Refine with all deltas: progressively finer grids around the pick.
        double[] steps = {2e-5, 2e-6, 2e-7};
        double[] ratios = {4000, 40000, 1e9};
        double s = sc[pick];
        for (int r = 0; r < steps.length; r++) {
            double bu = u, bs = -2;
            for (int k = -60; k <= 60; k++) {
                double uu = u + k * steps[r];
                double ss = score(Math.exp(uu), abs, signed, order, ratios[r], null);
                if (ss > bs) { bs = ss; bu = uu; }
            }
            // Only accept the refinement if it doesn't collapse (large deltas can disagree when the fit is weak).
            if (bs >= s - 0.05 || r == 0) { u = bu; s = bs; }
        }
        double pct = pctOfStep(Math.exp(u));
        // Tolerance: the whole range (within +-1.5%) where the full-data score stays within 0.05 of the peak.
        // With few deltas there are near-equal alias peaks close by; this keeps the stated precision honest.
        double tol = 0.005;
        for (double dp = -1.5; dp <= 1.5; dp += 0.002) {
            double q = pct + dp;
            if (q < 0 || q > 200) continue;
            if (score(step(q), abs, signed, order, 1e9, null) >= s - 0.05) tol = Math.max(tol, Math.abs(dp));
        }
        double rawPct = bestRawI < 0 ? pct : pctOfStep(Math.exp(lo + bestRawI * h));
        return new Estimate(Math.max(0, Math.min(200, pct)), s, n, tol, rawPct);
    }
}
