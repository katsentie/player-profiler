package dev.profiler.trainer;

import dev.profiler.analysis.Analyzer;
import dev.profiler.analysis.Summary;
import dev.profiler.core.ChatStyle;
import dev.profiler.core.Models;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Chat evidence between random pairs of a store (nearly all different people): is it calibrated? */
final class ChatDiag {
    public static void main(String[] args) throws Exception {
        ProfileStore store = new ProfileStore(Path.of(args[0]));
        store.loadAll();
        Models m = Models.fromResources();
        Analyzer an = new Analyzer(store, m);
        List<Summary> ss = new ArrayList<>();
        for (PlayerProfile p : store.all()) if (p.msgs >= 50) ss.add(an.summary(p));
        System.out.println("players with 50+ messages: " + ss.size());
        // population centre of the stored players' vectors
        double[] mean = new double[ss.get(0).chatVec.length];
        for (Summary s : ss) for (int i = 0; i < mean.length; i++) mean[i] += s.chatVec[i] / ss.size();
        Random r = new Random(1);
        int n = 20000;
        double[] cos = new double[n], cos2 = new double[n], rare = new double[n], llr = new double[n];
        for (int k = 0; k < n; k++) {
            Summary a = ss.get(r.nextInt(ss.size())), b = ss.get(r.nextInt(ss.size()));
            if (a == b) { k--; continue; }
            cos[k] = ChatStyle.cosine(a.chatVec, b.chatVec);
            double[] x = a.chatVec.clone(), y = b.chatVec.clone();
            for (int i = 0; i < x.length; i++) { x[i] -= mean[i]; y[i] -= mean[i]; }
            cos2[k] = ChatStyle.cosine(x, y);
            double rs = 0;
            for (var e : a.rare.entrySet()) { Integer o = b.rare.get(e.getKey()); if (o != null) rs += 1 + Math.log(Math.min(e.getValue(), o)); }
            rare[k] = rs;
            llr[k] = m.chat.llr(cos[k], rs, Math.min(a.msgs, b.msgs));
        }
        q("centred cosine (model centre)", cos);
        q("cosine re-centred on this store", cos2);
        q("shared rare-word score", rare);
        q("chat LLR", llr);
        int big = 0;
        for (double v : llr) if (v >= 3) big++;
        System.out.printf("random pairs with chat LLR >= 3: %.1f%%%n", 100.0 * big / n);
        an.shutdown();
    }

    static void q(String what, double[] v) {
        double[] s = v.clone();
        Arrays.sort(s);
        System.out.printf("%-34s p10 %.2f  p50 %.2f  p90 %.2f  p99 %.2f%n", what, s[s.length / 10], s[s.length / 2], s[s.length * 9 / 10], s[s.length * 99 / 100]);
    }
}
