package dev.profiler.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * The trained models, as written by the trainer into assets/player-profiler/models/*.json.
 * Each one has safe defaults so the mod still runs (with weaker evidence) if a file is missing.
 */
public final class Models {
    public static final Gson GSON = new GsonBuilder().serializeSpecialFloatingPointValues().create();

    public MoveModel move;
    public ChatModel chat;
    public SensPrior sens;
    public PingPrior ping;
    public TraitModel traits;
    public HabitPrior habits = new HabitPrior();
    public TypingModel typing = new TypingModel();

    // ------------------------------------------------------------------ movement identity (PLDA-style)

    /**
     * Movement habits. Window features (transformed, see {@link MoveWindow#transform}) are standardised
     * and projected with an LDA projection that maximises between-player over within-player variance.
     * Two players' mean projections are compared with a two-covariance Gaussian model: same person,
     * the difference per dimension has variance s0 + s1 (1/nA + 1/nB); different people add 2 lambda.
     */
    public static final class MoveModel {
        public String[] features;
        public double[] mu, sd;
        public double[][] proj;     // d x k
        public double[] lambda;     // between-player variance per projected dimension
        public double s0, s1;       // same-person difference variance: s0 + s1 * (1/nA + 1/nB)
        public double alpha = 1;    // calibration of the log-likelihood ratio
        public int minWindows = 6;

        public double[] embed(double[] meanTransformed) {
            double[] x = new double[mu.length];
            for (int i = 0; i < x.length; i++) x[i] = (meanTransformed[i] - mu[i]) / sd[i];
            return Linalg.project(proj, x);
        }

        /** Calibrated natural-log likelihood ratio (same person vs different). */
        public double llr(double[] meanA, int nA, double[] meanB, int nB) {
            double[] a = embed(meanA), b = embed(meanB);
            double vs = s0 + s1 * (1.0 / nA + 1.0 / nB);
            double s = 0;
            for (int j = 0; j < a.length; j++) {
                double d = a[j] - b[j], d2 = d * d, vd = vs + 2 * lambda[j];
                s += -0.5 * Math.log(vs) - d2 / (2 * vs) + 0.5 * Math.log(vd) + d2 / (2 * vd);
            }
            return alpha * s;
        }
    }

    // ------------------------------------------------------------------ chat stylometry

    public static final class ChatModel {
        public float[] idf;                       // per hashed bucket
        public float[] center;                    // population mean of the normalised vectors (null = not centred)
        public Map<String, Integer> vocab = new HashMap<>();   // word -> number of players using it
        public int vocabMinDf = 5;
        public Map<String, Integer> lowDf = new HashMap<>();  // words used by 2..vocabMinDf-1 players
        public int players;
        /** logistic weights for [cosine, ln(1 + rare overlap), ln(min messages)] then bias */
        public double[] coef = {8, 1.5, 0.2, -6};
        public double priorLogit;                 // log-odds of "same" in the fitting sample (removed to get an LLR)
        public int minMessages = 15;

        public double[] vector(float[] counts) { return ChatStyle.tfidf(counts, idf, center); }

        public double llr(double cos, double rare, int minMsgs) {
            double z = coef[0] * cos + coef[1] * Math.log1p(rare) + coef[2] * Math.log(Math.max(1, minMsgs)) + coef[3];
            return z - priorLogit;
        }
    }

    // ------------------------------------------------------------------ priors from replays

    /** Population density of mouse sensitivity (percent), for weighting matches by rarity. */
    public static final class SensPrior {
        public double[] grid = {0, 200};
        public double[] density = {0.005, 0.005};  // per 1%
        public double w100 = 0.25;                  // share of players exactly on the 100% default
        public int n;

        /** Probability that a random other player falls within +-tol of pct. */
        public double chance(double pct, double tol) {
            double p = Math.abs(pct - 100) <= tol ? w100 : 0;
            p += (1 - w100) * densityAt(pct) * 2 * tol;
            return Math.max(p, 1e-4);
        }

        public double densityAt(double pct) { return interp(grid, density, pct); }
    }

    /** Population density of median tab-list ping (ms). */
    public static final class PingPrior {
        public double[] grid = {0, 1000};
        public double[] density = {0.002, 0.0005};  // per ms
        public int n;

        public double densityAt(double ms) { return Math.max(interp(grid, density, ms), 1e-6); }
    }

    /** Population Beta prior of each habit's yes-rate (Habits), fitted on the v2 rounds. */
    public static final class HabitPrior {
        public String[] names = Habits.NAMES;
        public double[] alpha = {2, 1, 1}, beta = {1, 3, 4};
        public int[] players = new int[Habits.N];
        public int minTrials = 8;
    }

    /**
     * Typing speed: ln of the 90th percentile of chars/second over quick follow-up messages.
     * Population mean/sd and the same-person sd, fitted on the chat logs (two halves per speaker).
     */
    public static final class TypingModel {
        public double mu = 1.0, sdPop = 0.45, sdSame = 0.2;
        public int minSamples = 8, players;
    }

    // ------------------------------------------------------------------ personality

    public static final class TraitModel {
        public String[] inputs;          // aggregate inputs (see Personality.inputs)
        public double[] mu, sd;
        public String[] traits;
        public double[][] quantiles;     // per trait, values at 0%, 5%, ..., 100%
        public double[][] centroids;     // archetypes in trait z-space (first archetypeTraits.length traits)
        public String[] archetypeTraits;
        public String[] archetypes;      // names
        public int[] archetypeSizes;
    }

    static double interp(double[] xs, double[] ys, double x) {
        if (xs == null || xs.length == 0) return 0;
        if (x <= xs[0]) return ys[0];
        if (x >= xs[xs.length - 1]) return ys[ys.length - 1];
        int lo = 0, hi = xs.length - 1;
        while (hi - lo > 1) {
            int m = (lo + hi) >>> 1;
            if (xs[m] <= x) lo = m; else hi = m;
        }
        double t = (x - xs[lo]) / (xs[hi] - xs[lo]);
        return ys[lo] + t * (ys[hi] - ys[lo]);
    }

    // ------------------------------------------------------------------ loading

    public static Models load(java.util.function.Function<String, InputStream> open) {
        Models m = new Models();
        m.move = read(open, "move.json", MoveModel.class);
        m.chat = read(open, "chat.json", ChatModel.class);
        m.sens = read(open, "sens.json", SensPrior.class);
        m.ping = read(open, "ping.json", PingPrior.class);
        m.traits = read(open, "traits.json", TraitModel.class);
        m.habits = read(open, "habits.json", HabitPrior.class);
        m.typing = read(open, "typing.json", TypingModel.class);
        if (m.habits == null) m.habits = new HabitPrior();
        if (m.typing == null) m.typing = new TypingModel();
        if (m.chat == null) m.chat = new ChatModel();
        if (m.sens == null) m.sens = new SensPrior();
        if (m.ping == null) m.ping = new PingPrior();
        return m;
    }

    private static <T> T read(java.util.function.Function<String, InputStream> open, String name, Class<T> c) {
        try (InputStream in = open.apply(name)) {
            if (in == null) return null;
            return GSON.fromJson(new InputStreamReader(in, StandardCharsets.UTF_8), c);
        } catch (Exception e) {
            return null;
        }
    }

    public static Models fromResources() {
        return load(name -> Models.class.getResourceAsStream("/assets/player-profiler/models/" + name));
    }
}
