package dev.profiler.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Personality traits from a player's aggregate habits. There are no labels, so traits are simple,
 * readable combinations of standardised inputs, placed on the population of the training corpus
 * (percentiles), plus k-means "archetypes" found in that population.
 */
public final class Personality {
    private Personality() {}

    /** Aggregate inputs. Movement ones are means of transformed window features. */
    public static final String[] INPUTS = {
        "speed", "sprint", "jumps", "air", "crouch", "still", "frozen", "turn", "turnSd", "turn90", "nearest", "swings",
        "emptyHand", "hitsPerMin", "chatPerMin", "capsRate", "exclRate", "posRate", "negRate", "laughRate"
    };

    /** trait name, then inputs with a sign: "+x" or "-x". */
    public static final String[][] TRAITS = {
        {"aggression", "+swings", "+hitsPerMin"},
        {"energy", "+speed", "+sprint", "+jumps", "+air"},
        {"caution", "+crouch", "+still", "+frozen"},
        {"closeness", "-nearest"},
        {"twitchiness", "+turn", "+turn90", "+turnSd"},
        {"chattiness", "+chatPerMin"},
        {"loudness", "+capsRate", "+exclRate"},
        {"friendliness", "+posRate", "+laughRate"},
        {"toxicity", "+negRate"},
    };
    /** Traits used for archetypes (only play style, so players who never chat still get one). */
    public static final String[] ARCHETYPE_TRAITS = {"aggression", "energy", "caution", "closeness", "twitchiness"};

    public static final String[][] WORDS = {
        {"aggression", "aggressive", "peaceful"},
        {"energy", "hyperactive", "laid-back"},
        {"caution", "careful", "reckless"},
        {"closeness", "sticks close to others", "keeps their distance"},
        {"twitchiness", "twitchy aim", "smooth aim"},
        {"chattiness", "talkative", "quiet"},
        {"loudness", "loud (caps/!)", "calm typer"},
        {"friendliness", "friendly", "dry"},
        {"toxicity", "toxic", "clean-mouthed"},
    };

    public static int input(String name) {
        for (int i = 0; i < INPUTS.length; i++) if (INPUTS[i].equals(name)) return i;
        return -1;
    }

    /** Raw trait values (mean of signed z-scores) or NaN where inputs are missing. */
    public static double[] traits(double[] inputs, double[] mu, double[] sd) {
        double[] out = new double[TRAITS.length];
        for (int t = 0; t < TRAITS.length; t++) {
            double s = 0;
            int k = 0;
            for (int j = 1; j < TRAITS[t].length; j++) {
                String spec = TRAITS[t][j];
                int i = input(spec.substring(1));
                if (i < 0 || !Double.isFinite(inputs[i])) continue;
                double z = (inputs[i] - mu[i]) / (sd[i] > 0 ? sd[i] : 1);
                s += spec.charAt(0) == '-' ? -z : z;
                k++;
            }
            out[t] = k == 0 ? Double.NaN : s / k;
        }
        return out;
    }

    /** Percentile (0..100) of v within quantiles q[0..20] (0%, 5%, ..., 100%). */
    public static double percentile(double[] q, double v) {
        if (q == null || q.length < 2 || !Double.isFinite(v)) return Double.NaN;
        if (v <= q[0]) return 0;
        if (v >= q[q.length - 1]) return 100;
        for (int i = 1; i < q.length; i++) {
            if (v <= q[i]) {
                double span = q[i] - q[i - 1];
                double t = span > 0 ? (v - q[i - 1]) / span : 0.5;
                return (i - 1 + t) * 100.0 / (q.length - 1);
            }
        }
        return 100;
    }

    /** Chat counters a profile keeps for the chat traits. */
    public static final String[] CHAT_COUNTERS = {"caps", "excl", "pos", "neg", "laugh"};

    public static int[] chatCounts(String msg) {
        int[] c = new int[CHAT_COUNTERS.length];
        int letters = 0, upper = 0;
        for (int i = 0; i < msg.length(); i++) {
            char ch = msg.charAt(i);
            if (Character.isLetter(ch)) { letters++; if (Character.isUpperCase(ch)) upper++; }
        }
        if (letters >= 3 && upper == letters) c[0] = 1;
        if (msg.indexOf('!') >= 0) c[1] = 1;
        for (String w : ChatStyle.words(msg)) {
            if (ChatStyle.POSITIVE.contains(w)) c[2]++;
            if (ChatStyle.NEGATIVE.contains(w)) c[3]++;
            if (w.equals("lol") || w.equals("lmao") || w.equals("haha") || w.equals("xd") || w.equals("lmfao")) c[4]++;
        }
        return c;
    }

    /** Fills the chat inputs from counters. */
    public static void chatInputs(double[] inputs, int msgs, long[] counters, double presenceMinutes) {
        if (msgs >= 10) {
            inputs[input("capsRate")] = (double) counters[0] / msgs;
            inputs[input("exclRate")] = (double) counters[1] / msgs;
            inputs[input("posRate")] = (double) counters[2] / msgs;
            inputs[input("negRate")] = (double) counters[3] / msgs;
            inputs[input("laughRate")] = (double) counters[4] / msgs;
        }
        if (presenceMinutes >= 10) inputs[input("chatPerMin")] = msgs / presenceMinutes;
    }

    /** Fills the movement inputs from the mean of transformed window features. */
    public static void moveInputs(double[] inputs, double[] moveMean, int windows, double hitsPerMin) {
        if (windows >= 3 && moveMean != null) {
            for (int i = 0; i < MoveWindow.NF; i++) {
                int k = input(MoveWindow.FEATURES[i]);
                if (k >= 0) inputs[k] = moveMean[i];
            }
        }
        if (Double.isFinite(hitsPerMin)) inputs[input("hitsPerMin")] = hitsPerMin;
    }

    public static double[] emptyInputs() {
        double[] d = new double[INPUTS.length];
        java.util.Arrays.fill(d, Double.NaN);
        return d;
    }

    /** One-line summary like "aggressive (92nd pct), hyperactive (81st), quiet (12th)". */
    public static String describe(double[] pct, int max) {
        List<double[]> order = new ArrayList<>();
        for (int t = 0; t < pct.length; t++) if (Double.isFinite(pct[t])) order.add(new double[]{t, Math.abs(pct[t] - 50)});
        order.sort((a, b) -> Double.compare(b[1], a[1]));
        StringBuilder sb = new StringBuilder();
        int k = 0;
        for (double[] o : order) {
            if (k >= max || o[1] < 25) break;
            int t = (int) o[0];
            String w = pct[t] >= 50 ? WORDS[t][1] : WORDS[t][2];
            if (sb.length() > 0) sb.append(", ");
            sb.append(w).append(String.format(Locale.ROOT, " (%s pct)", ordinal((int) Math.round(pct[t]))));
            k++;
        }
        return sb.length() == 0 ? "average across the board" : sb.toString();
    }

    public static String ordinal(int n) {
        int m = n % 100;
        String suf = (m >= 11 && m <= 13) ? "th" : switch (n % 10) { case 1 -> "st"; case 2 -> "nd"; case 3 -> "rd"; default -> "th"; };
        return n + suf;
    }
}
