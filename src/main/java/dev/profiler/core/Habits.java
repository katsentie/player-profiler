package dev.profiler.core;

/**
 * Key-binding habits seen from outside, as yes/no counts per player (fed 20 times a second):
 * <ul>
 *   <li>sprintInstant: after standing still, sprinting on the first moving tick (toggle sprint or a held
 *       sprint key) instead of ~3 ticks later (double-tap W).</li>
 *   <li>crouchTap: a crouch of 3 ticks or less (hold-to-sneak tapping).</li>
 *   <li>crouchLong: a crouch of 2 s or more (typical of toggle sneak).</li>
 * </ul>
 * Measured on the v2 rounds: players split into double-tappers (~0% instant, median 3 ticks) and instant
 * sprinters (90-100%), and crouch habits from tappers to 11 s median bouts (toggle sneak).
 */
public final class Habits {
    public static final String[] NAMES = {"sprintInstant", "crouchTap", "crouchLong"};
    public static final String[] YES = {"sprints instantly (toggle sprint or held key)", "taps sneak", "long sneaks (toggle sneak?)"};
    public static final int N = NAMES.length, SPRINT = 0, TAP = 1, LONG = 2;

    public interface Sink { void accept(int habit, boolean yes); }

    private final Sink sink;
    private int lastT = Integer.MIN_VALUE, still, crouchRun, pending = -1;
    private double lastX, lastZ;

    public Habits(Sink sink) { this.sink = sink; }

    public void sample(int t, double x, double z, boolean ground, boolean sprint, boolean crouch) {
        if (t - lastT != 1) {
            still = 0;
            crouchRun = 0;
            pending = -1;
            lastT = t; lastX = x; lastZ = z;
            return;
        }
        double v = Math.hypot(x - lastX, z - lastZ);
        lastT = t; lastX = x; lastZ = z;
        if (crouch) crouchRun++;
        else if (crouchRun > 0) {
            sink.accept(TAP, crouchRun <= 3);
            sink.accept(LONG, crouchRun >= 40);
            crouchRun = 0;
        }
        if (v < 0.01) {
            still++;
        } else {
            if (still >= 10 && v > 0.05 && ground && pending < 0) pending = t;
            still = 0;
        }
        if (pending >= 0) {
            if (crouch || t - pending >= 15) pending = -1;
            else if (sprint) {
                sink.accept(SPRINT, t - pending <= 1);
                pending = -1;
            }
        }
    }

    /** ln Beta(a, b). */
    static double lnBeta(double a, double b) { return Linalg.lnGamma(a) + Linalg.lnGamma(b) - Linalg.lnGamma(a + b); }

    /**
     * Same person vs two people for one habit: B's counts predicted from A's (posterior of the population
     * Beta prior) against B's counts predicted from the population alone (beta-binomial).
     */
    public static double llr(int yesA, int nA, int yesB, int nB, double alpha, double beta) {
        int noA = nA - yesA, noB = nB - yesB;
        double same = lnBeta(alpha + yesA + yesB, beta + noA + noB) - lnBeta(alpha + yesA, beta + noA);
        double diff = lnBeta(alpha + yesB, beta + noB) - lnBeta(alpha, beta);
        return same - diff;
    }
}
