package dev.profiler.core;

import java.util.Arrays;

/**
 * Collects one other player's per-tick state as this client sees it and turns 20 s of it into a
 * movement/input "fingerprint" (the habits that stylometry.py found to be personal).
 *
 * <p>The trainer feeds the recorded Murder Game rounds (v2 ticks.csv.gz) through this same class,
 * and the mod feeds live samples, so the features match exactly. Live samples must be rounded the
 * way the recorder wrote them (positions 3 decimals, angles 2) before they are added: see {@link #round3}.
 */
public final class MoveWindow {
    public static final int WINDOW_TICKS = 400;     // 20 s
    public static final int MIN_TICKS = 200;        // shorter windows are dropped
    public static final int MAX_GAP = 20;           // a gap of more than 1 s ends the window

    public static final String[] FEATURES = {
        "speed", "speedSd", "sprint", "crouch", "jumps", "air", "still", "frozen", "turn", "turnSd", "turn90",
        "pitchMove", "pitchSd", "pitchHigh", "headGap", "strafe", "switches", "emptyHand", "using", "useStarts",
        "swings", "nearest"
    };
    public static final int NF = FEATURES.length;

    /** Receives each finished window's features. */
    public interface Sink { void accept(double[] features, int firstTick, int lastTick); }

    private final int[] tick = new int[WINDOW_TICKS];
    private final double[] x = new double[WINDOW_TICKS], y = new double[WINDOW_TICKS], z = new double[WINDOW_TICKS];
    private final float[] yaw = new float[WINDOW_TICKS], pitch = new float[WINDOW_TICKS];
    private final float[] headYaw = new float[WINDOW_TICKS], bodyYaw = new float[WINDOW_TICKS];
    private final boolean[] ground = new boolean[WINDOW_TICKS], sprint = new boolean[WINDOW_TICKS];
    private final boolean[] crouch = new boolean[WINDOW_TICKS], using = new boolean[WINDOW_TICKS];
    private final boolean[] empty = new boolean[WINDOW_TICKS];
    private final float[] nearest = new float[WINDOW_TICKS];
    private int n, swings, switches;
    private int heldKey = Integer.MIN_VALUE;
    private boolean heldEmpty = true;
    private final Sink sink;

    public MoveWindow(Sink sink) { this.sink = sink; }

    /** Heavy-tailed features get log1p so a few wild windows don't dominate a player's mean. */
    private static final int[] LOG_FEATURES = {1, 4, 8, 9, 10, 14, 16, 19, 20, 21};

    /** The form windows are stored and modelled in (sums of these are kept per player). */
    public static double[] transform(double[] f) {
        double[] t = f.clone();
        for (int i : LOG_FEATURES) t[i] = Math.log1p(Math.max(0, t[i]));
        return t;
    }

    public static double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }
    public static float round2(float v) { return (float) (Math.round(v * 100.0) / 100.0); }

    /** Main-hand item changed (or is first known). key identifies the item kind and name, not the count. */
    public void held(int t, int key, boolean isEmpty) {
        if (heldKey != Integer.MIN_VALUE && key != heldKey && n > 0) switches++;
        heldKey = key;
        heldEmpty = isEmpty;
    }

    public void swing(int t) {
        if (n > 0) swings++;
        else pendingSwings++;
    }
    private int pendingSwings;

    /** One tick of state. nearest = distance to the closest other player (NaN if none). */
    public void sample(int t, double px, double py, double pz, float pyaw, float ppitch, float phead, float pbody,
                       boolean pground, boolean psprint, boolean pcrouch, boolean pusing, float pnearest) {
        if (n > 0 && (t - tick[n - 1] > MAX_GAP || t <= tick[n - 1])) flush();
        if (n == 0) { swings = pendingSwings; pendingSwings = 0; switches = 0; }
        int i = n++;
        tick[i] = t; x[i] = px; y[i] = py; z[i] = pz; yaw[i] = pyaw; pitch[i] = ppitch; headYaw[i] = phead; bodyYaw[i] = pbody;
        ground[i] = pground; sprint[i] = psprint; crouch[i] = pcrouch; using[i] = pusing; empty[i] = heldEmpty;
        nearest[i] = pnearest;
        if (n == WINDOW_TICKS) flush();
    }

    /** Ends the current window (emitting it if long enough). */
    public void flush() {
        if (n >= MIN_TICKS) {
            try {
                sink.accept(features(), tick[0], tick[n - 1]);
            } catch (RuntimeException ignored) {
                // A sink problem must never stop collection.
            }
        }
        n = 0;
        swings = 0;
        switches = 0;
    }

    public int size() { return n; }

    private double[] features() {
        double[] f = new double[NF];
        int pairs = 0, moving = 0, still = 0, frozen = 0, strafe = 0, jumps = 0;
        double sv = 0, sv2 = 0, sturn = 0, sturn2 = 0, pitchMoveSum = 0;
        double[] turns = new double[n];
        for (int i = 1; i < n; i++) {
            if (tick[i] - tick[i - 1] != 1) continue;
            double dx = x[i] - x[i - 1], dz = z[i] - z[i - 1];
            double v = Math.hypot(dx, dz);
            double dyaw = Math.abs(Sensitivity.wrap(yaw[i] - yaw[i - 1]));
            double dp = pitch[i] - pitch[i - 1];
            turns[pairs] = dyaw;
            pairs++;
            sv += v; sv2 += v * v;
            sturn += dyaw; sturn2 += dyaw * dyaw;
            if (v == 0) still++;
            if (dyaw == 0 && dp == 0) frozen++;
            if (v > 0.05) {
                moving++;
                pitchMoveSum += pitch[i - 1];
                double yr = Math.toRadians(yaw[i - 1]);
                double fwd = -Math.sin(yr) * dx + Math.cos(yr) * dz;
                double side = Math.cos(yr) * dx + Math.sin(yr) * dz;
                if (Math.abs(side) > Math.abs(fwd)) strafe++;
            }
            if (ground[i - 1] && !ground[i] && (y[i] - y[i - 1]) > 0.2) jumps++;
        }
        double dur = Math.max((tick[n - 1] - tick[0]) / 20.0, 1.0);
        int sprintN = 0, crouchN = 0, airN = 0, highN = 0, emptyN = 0, usingN = 0, useStarts = 0;
        double sp = 0, sp2 = 0, gap = 0;
        for (int i = 0; i < n; i++) {
            if (sprint[i]) sprintN++;
            if (crouch[i]) crouchN++;
            if (!ground[i]) airN++;
            if (Math.abs(pitch[i]) > 30) highN++;
            if (empty[i]) emptyN++;
            if (using[i]) usingN++;
            if (i > 0 && using[i] && !using[i - 1]) useStarts++;
            sp += pitch[i]; sp2 += (double) pitch[i] * pitch[i];
            gap += Math.abs(Sensitivity.wrap(headYaw[i] - bodyYaw[i]));
        }
        double meanV = pairs > 0 ? sv / pairs : 0;
        double meanT = pairs > 0 ? sturn / pairs : 0;
        f[0] = meanV;
        f[1] = pairs > 0 ? Math.sqrt(Math.max(0, sv2 / pairs - meanV * meanV)) : 0;
        f[2] = (double) sprintN / n;
        f[3] = (double) crouchN / n;
        f[4] = jumps / dur;
        f[5] = (double) airN / n;
        f[6] = pairs > 0 ? (double) still / pairs : 1;
        f[7] = pairs > 0 ? (double) frozen / pairs : 0;
        f[8] = meanT;
        f[9] = pairs > 0 ? Math.sqrt(Math.max(0, sturn2 / pairs - meanT * meanT)) : 0;
        f[10] = pairs > 0 ? percentile(Arrays.copyOf(turns, pairs), 0.9) : 0;
        double mp = sp / n;
        f[11] = moving > 0 ? pitchMoveSum / moving : mp;
        f[12] = Math.sqrt(Math.max(0, sp2 / n - mp * mp));
        f[13] = (double) highN / n;
        f[14] = gap / n;
        f[15] = moving > 0 ? (double) strafe / moving : 0;
        f[16] = switches / dur;
        f[17] = (double) emptyN / n;
        f[18] = (double) usingN / n;
        f[19] = useStarts / dur;
        f[20] = swings / dur;
        f[21] = medianNearest();
        return f;
    }

    private double medianNearest() {
        float[] a = new float[n];
        int k = 0;
        for (int i = 0; i < n; i++) a[k++] = Float.isFinite(nearest[i]) ? Math.min(nearest[i], 30f) : 30f;
        Arrays.sort(a, 0, k);
        return k == 0 ? 30 : (k % 2 == 1 ? a[k / 2] : (a[k / 2 - 1] + a[k / 2]) / 2.0);
    }

    static double percentile(double[] a, double q) {
        Arrays.sort(a);
        if (a.length == 0) return 0;
        double pos = q * (a.length - 1);
        int lo = (int) Math.floor(pos), hi = Math.min(lo + 1, a.length - 1);
        return a[lo] + (a[hi] - a[lo]) * (pos - lo);
    }
}
