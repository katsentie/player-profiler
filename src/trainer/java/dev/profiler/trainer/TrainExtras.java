package dev.profiler.trainer;

import dev.profiler.core.Habits;
import dev.profiler.core.Linalg;
import dev.profiler.core.Models;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static dev.profiler.trainer.Train.rep;

/** Key-binding habit priors (v2 rounds) and the typing-speed model (chat logs), with held-out checks. */
final class TrainExtras {
    private TrainExtras() {}

    /** Per player, per round: habit counts. */
    static Map<String, TreeMap<String, int[]>> habitRounds(V2Corpus c) {
        Map<String, TreeMap<String, int[]>> m = new HashMap<>();
        for (V2Corpus.PlayerRound p : c.playerRounds.values())
            m.computeIfAbsent(p.name, k -> new TreeMap<>()).put(p.round, p.habits);
        return m;
    }

    static int[] sum(Iterable<int[]> xs) {
        int[] s = new int[Habits.N * 2];
        for (int[] x : xs) for (int i = 0; i < s.length; i++) s[i] += x[i];
        return s;
    }

    static Models.HabitPrior trainHabits(V2Corpus c) {
        rep("## Key-binding habits (toggle sprint / sneak)");
        rep("");
        Models.HabitPrior hp = new Models.HabitPrior();
        Map<String, TreeMap<String, int[]>> rounds = habitRounds(c);
        for (int h = 0; h < Habits.N; h++) {
            List<double[]> ps = new ArrayList<>();   // {rate, n}
            for (var e : rounds.entrySet()) {
                if (Train.group(e.getKey()) == 2) continue;
                int[] s = sum(e.getValue().values());
                if (s[2 * h + 1] >= hp.minTrials) ps.add(new double[]{(double) s[2 * h] / s[2 * h + 1], s[2 * h + 1]});
            }
            double mu = 0, noise = 0;
            for (double[] p : ps) mu += p[0];
            mu /= Math.max(1, ps.size());
            double var = 0;
            for (double[] p : ps) { var += (p[0] - mu) * (p[0] - mu); noise += mu * (1 - mu) / p[1]; }
            var /= Math.max(1, ps.size() - 1);
            noise /= Math.max(1, ps.size());
            double vt = Math.max(1e-4, var - noise);
            double conc = Math.max(0.2, mu * (1 - mu) / vt - 1);
            hp.alpha[h] = Math.max(0.05, mu * conc);
            hp.beta[h] = Math.max(0.05, (1 - mu) * conc);
            hp.players[h] = ps.size();
            rep("- %s: %d fit players, mean %.2f, Beta(%.2f, %.2f)", Habits.NAMES[h], ps.size(), mu, hp.alpha[h], hp.beta[h]);
        }
        // held out: each test player's rounds split in two
        List<int[][]> halves = new ArrayList<>();
        for (var e : rounds.entrySet()) {
            if (Train.group(e.getKey()) != 2 || e.getValue().size() < 2) continue;
            List<int[]> rs = new ArrayList<>(e.getValue().values());
            int[] a = sum(rs.subList(0, rs.size() / 2)), b = sum(rs.subList(rs.size() / 2, rs.size()));
            halves.add(new int[][]{a, b});
        }
        List<Double> pos = new ArrayList<>(), neg = new ArrayList<>();
        for (int i = 0; i < halves.size(); i++) for (int j = 0; j < halves.size(); j++) {
            double l = 0;
            int used = 0;
            for (int h = 0; h < Habits.N; h++) {
                int[] A = halves.get(i)[0], B = halves.get(j)[1];
                if (A[2 * h + 1] < hp.minTrials || B[2 * h + 1] < hp.minTrials) continue;
                l += Math.max(-2, Math.min(2, Habits.llr(A[2 * h], A[2 * h + 1], B[2 * h], B[2 * h + 1], hp.alpha[h], hp.beta[h])));
                used++;
            }
            if (used == 0) continue;
            (i == j ? pos : neg).add(Math.max(-3, Math.min(3, l)));
        }
        if (!pos.isEmpty())
            rep("- held out (test players, first vs second half of their rounds): %d players, AUC same-vs-different **%.3f**, median LLR same %+.2f, different %+.2f",
                pos.size(), Linalg.auc(Train.arr(pos), Train.arr(neg)), EndToEnd.median(pos), EndToEnd.median(neg));
        rep("");
        return hp;
    }

    /** Typing samples (chars/s of a message sent 0.8..20 s after the previous one), exactly as PlayerProfile.addChat. */
    static List<Double> rates(List<LogChat.Msg> ms) {
        List<Double> out = new ArrayList<>();
        for (int i = 1; i < ms.size(); i++) {
            double gap = (ms.get(i).ts() - ms.get(i - 1).ts()) / 1000.0;
            String t = ms.get(i).text();
            if (gap >= 0.8 && gap <= 20 && t.length() >= 6) out.add(t.length() / gap);
        }
        return out;
    }

    static double lnP90(List<Double> r) {
        List<Double> s = new ArrayList<>(r);
        s.sort(Double::compare);
        return Math.log(Math.max(0.1, s.get((int) Math.floor(0.9 * (s.size() - 1)))));
    }

    static Models.TypingModel trainTyping(LogChat chat) {
        rep("## Typing speed");
        rep("");
        Models.TypingModel tm = new Models.TypingModel();
        int min = tm.minSamples;
        List<Double> all = new ArrayList<>(), diffs = new ArrayList<>();
        List<double[]> test = new ArrayList<>();
        for (var e : chat.byName.entrySet()) {
            List<Double> r = rates(e.getValue());
            if (r.size() < 2 * min) continue;
            int h = r.size() / 2;
            double a = lnP90(r.subList(0, h)), b = lnP90(r.subList(h, r.size()));
            if (Train.group(e.getKey()) == 2) { test.add(new double[]{a, b}); continue; }
            all.add(lnP90(r));
            diffs.add(a - b);
        }
        if (all.size() < 10) {
            rep("Too few speakers with %d+ quick follow-up messages; using defaults.", 2 * min);
            rep("");
            return tm;
        }
        double mu = all.stream().mapToDouble(Double::doubleValue).average().orElse(1);
        double var = all.stream().mapToDouble(x -> (x - mu) * (x - mu)).sum() / (all.size() - 1);
        double dv = diffs.stream().mapToDouble(x -> x * x).sum() / diffs.size();
        tm.mu = mu;
        tm.sdSame = Math.sqrt(dv / 2);
        tm.sdPop = Math.sqrt(Math.max(0.01, var - tm.sdSame * tm.sdSame));
        tm.players = all.size();
        rep("- %d fit speakers: median speed %.1f chars/s; spread between people %.2f, within one person %.2f (ln units)",
            all.size(), Math.exp(mu), tm.sdPop, tm.sdSame);
        List<Double> pos = new ArrayList<>(), neg = new ArrayList<>();
        double vs = 2 * tm.sdSame * tm.sdSame, vd = 2 * (tm.sdSame * tm.sdSame + tm.sdPop * tm.sdPop);
        for (int i = 0; i < test.size(); i++) for (int j = 0; j < test.size(); j++) {
            double d = test.get(i)[0] - test.get(j)[1];
            double l = -0.5 * d * d / vs + 0.5 * d * d / vd + 0.5 * Math.log(vd / vs);
            (i == j ? pos : neg).add(l);
        }
        if (!pos.isEmpty())
            rep("- held out: %d test speakers (first vs second half), AUC **%.3f**", pos.size(), Linalg.auc(Train.arr(pos), Train.arr(neg)));
        rep("");
        return tm;
    }
}
