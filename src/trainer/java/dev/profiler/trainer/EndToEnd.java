package dev.profiler.trainer;

import dev.profiler.analysis.LinkScorer;
import dev.profiler.analysis.Summary;
import dev.profiler.core.ChatStyle;
import dev.profiler.core.Linalg;
import dev.profiler.core.Models;
import dev.profiler.data.PlayerProfile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.profiler.trainer.Train.rep;

/**
 * Runs the mod's own code path (PlayerProfile -> Summary -> LinkScorer) on held-out corpus data:
 * each test player is split into two pseudo-accounts, and every pair of pseudo-accounts is scored.
 */
final class EndToEnd {
    private EndToEnd() {}

    /** Seconds spent around someone while they chat: gaps between their messages, each capped at 5 min. */
    static double chatSeconds(List<LogChat.Msg> ms) {
        double t = 0;
        for (int i = 1; i < ms.size(); i++) t += Math.min(300, Math.max(0, (ms.get(i).ts() - ms.get(i - 1).ts()) / 1000.0));
        return t;
    }

    static void run(Models m, V2Corpus corpus, LogChat chat, List<Flashback> fbs, Set<String> names) {
        rep("## End-to-end check (the mod's own scoring code on held-out players)");
        rep("");
        Set<String> lower = new HashSet<>();
        for (String n : names) lower.add(n.toLowerCase(Locale.ROOT));
        LinkScorer scorer = new LinkScorer(m);
        Map<String, Train.PlayerWins> wins = Train.groupWins(corpus);

        // --- play style + chat, split in time
        List<PlayerProfile[]> pairs = new ArrayList<>();
        for (var e : wins.entrySet()) {
            String n = e.getKey();
            if (Train.group(n) != 2) continue;
            Train.PlayerWins w = e.getValue();
            List<LogChat.Msg> ms = chat.byName.getOrDefault(n, List.of());
            if (w.rounds().size() < 4 && ms.size() < 40) continue;
            PlayerProfile a = new PlayerProfile(UUID.randomUUID().toString(), 0), b = new PlayerProfile(UUID.randomUUID().toString(), 0);
            a.seenName(n + "#A", 0, "seen");
            b.seenName(n + "#B", 0, "seen");
            int R = w.rounds().size();
            for (int i = 0; i < R; i++) for (double[] f : w.rounds().get(i)) (i < R / 2 ? a : b).addWindow(f);
            // key habits, same halves of the rounds
            var hr = TrainExtras.habitRounds(corpus).get(n);
            if (hr != null) {
                List<int[]> rs = new ArrayList<>(hr.values());
                int[] ha = TrainExtras.sum(rs.subList(0, rs.size() / 2)), hb = TrainExtras.sum(rs.subList(rs.size() / 2, rs.size()));
                for (int k = 0; k < ha.length; k++) { a.habits[k] += ha[k]; b.habits[k] += hb[k]; }
            }
            int h = ms.size() / 2;
            feedChat(a, ms.subList(0, h), m, lower);
            feedChat(b, ms.subList(h, ms.size()), m, lower);
            // time around them, as the mod would have it: 20 s per play window plus time spent chatting
            a.presenceSeconds = 20.0 * a.moveN + chatSeconds(ms.subList(0, h));
            b.presenceSeconds = 20.0 * b.moveN + chatSeconds(ms.subList(h, ms.size()));
            pairs.add(new PlayerProfile[]{a, b});
        }
        List<Summary[]> sums = new ArrayList<>();
        for (PlayerProfile[] p : pairs) sums.add(new Summary[]{new Summary(p[0], m), new Summary(p[1], m)});
        List<Double> pos = new ArrayList<>(), neg = new ArrayList<>();
        int top1 = 0, alertsSame = 0, alertsDiff = 0, diffPairs = 0;
        for (int i = 0; i < sums.size(); i++) {
            double own = scorer.score(sums.get(i)[0], sums.get(i)[1], List.of(), dev.profiler.analysis.Population.EMPTY).llr();
            pos.add(own);
            if (1 / (1 + LinkScorer.PRIOR_ODDS_INV * Math.exp(-own)) >= 0.5) alertsSame++;
            int better = 0;
            for (int j = 0; j < sums.size(); j++) {
                if (j == i) continue;
                LinkScorer.Link l = scorer.score(sums.get(i)[0], sums.get(j)[1], List.of(), dev.profiler.analysis.Population.EMPTY);
                neg.add(l.llr());
                diffPairs++;
                if (l.probability() >= 0.5) alertsDiff++;
                if (l.llr() > own) better++;
            }
            if (better == 0) top1++;
        }
        if (!sums.isEmpty()) {
            rep("Test players split into two pseudo-accounts (first/second half of their rounds and messages): %d. "
                + "Combined play style + chat:", sums.size());
            rep("");
            rep("- AUC same-vs-different: **%.3f**; own other half ranked first: **%d of %d**", Linalg.auc(Train.arr(pos), Train.arr(neg)), top1, sums.size());
            rep("- pairs at 50%%+ (the alert level): same person %d of %d, different people %d of %d (prior 1 in %.0f)",
                alertsSame, sums.size(), alertsDiff, diffPairs, LinkScorer.PRIOR_ODDS_INV);
            rep("- median LLR: same %+.1f, different %+.1f", median(pos), median(neg));
            rep("");
        }

        // --- sensitivity + ping across separate recordings
        Map<UUID, List<Flashback.PlayerData>> byUuid = new HashMap<>();
        for (Flashback fb : fbs) for (Flashback.PlayerData p : fb.players.values()) if (p.sync.size() >= 20 || p.latency.size() >= 3) byUuid.computeIfAbsent(p.uuid, k -> new ArrayList<>()).add(p);
        List<Summary[]> sp = new ArrayList<>();
        for (var e : byUuid.entrySet()) {
            List<Flashback.PlayerData> l = e.getValue();
            if (l.size() < 2) continue;
            PlayerProfile a = new PlayerProfile(UUID.randomUUID().toString(), 0), b = new PlayerProfile(UUID.randomUUID().toString(), 0);
            String n = l.get(0).name;
            a.seenName(n + "#A", 0, "seen");
            b.seenName(n + "#B", 0, "seen");
            for (int i = 0; i < l.size(); i++) feedReplay(i < l.size() / 2 ? a : b, l.get(i), i * 86_400_000L);
            Summary sa = new Summary(a, m), sb = new Summary(b, m);
            if (sa.hasSens() && sb.hasSens()) sp.add(new Summary[]{sa, sb});
        }
        if (!sp.isEmpty()) {
            int same = 0, falseMatch = 0, diffN = 0;
            for (int i = 0; i < sp.size(); i++) {
                if (sensReason(scorer.score(sp.get(i)[0], sp.get(i)[1], List.of(), dev.profiler.analysis.Population.EMPTY)) > 0) same++;
                for (int j = 0; j < sp.size(); j++) {
                    if (i == j) continue;
                    diffN++;
                    if (sensReason(scorer.score(sp.get(i)[0], sp.get(j)[1], List.of(), dev.profiler.analysis.Population.EMPTY)) > 0) falseMatch++;
                }
            }
            rep("Sensitivity across separate recordings (players with a confident fit in two disjoint sets of recordings): %d players. "
                + "\"Same mouse sensitivity\" fired for the same player %d of %d times, and for two different players %d of %d times "
                + "(most of those are players on the 100%% default, which only scores weakly).", sp.size(), same, sp.size(), falseMatch, diffN);
            rep("");
        }

        // --- the case that started this: PlayerA vs PlayerB
        Map<String, PlayerProfile> named = new HashMap<>();
        for (Flashback fb : fbs) for (Flashback.PlayerData p : fb.players.values()) {
            if (p.name == null || !(p.name.equals("PlayerA") || p.name.equals("PlayerB") || p.name.equals("PlayerC"))) continue;
            PlayerProfile pr = named.computeIfAbsent(p.name, k -> { PlayerProfile x = new PlayerProfile(p.uuid.toString(), 0); x.seenName(k, 0, "seen"); return x; });
            feedReplay(pr, p, fbs.indexOf(fb) * 86_400_000L);
        }
        for (var e : named.entrySet()) {
            List<LogChat.Msg> ms = chat.byName.get(e.getKey());
            if (ms != null) feedChat(e.getValue(), ms, m, lower);
            Train.PlayerWins w = wins.get(e.getKey());
            if (w != null) for (List<double[]> r : w.rounds()) for (double[] f : r) e.getValue().addWindow(f);
        }
        for (var e : named.entrySet()) {
            List<LogChat.Msg> ms = chat.byName.get(e.getKey());
            e.getValue().presenceSeconds = Math.max(e.getValue().presenceSeconds, 20.0 * e.getValue().moveN + (ms == null ? 0 : chatSeconds(ms)));
        }
        if (named.containsKey("PlayerA") && named.containsKey("PlayerB")) {
            rep("Known case, scored with only the replay/log/round data available to the trainer (no online-time history):");
            rep("");
            for (String other : new String[]{"PlayerB", "PlayerC"}) {
                if (!named.containsKey(other)) continue;
                LinkScorer.Link l = scorer.score(new Summary(named.get("PlayerA"), m), new Summary(named.get(other), m), List.of(), dev.profiler.analysis.Population.EMPTY);
                rep("- PlayerA vs %s: %.1f%% (LLR %+.1f): %s", other, 100 * l.probability(), l.llr(), l.reasonText(6));
            }
            rep("");
        }
    }

    static int sensReason(LinkScorer.Link l) {
        for (LinkScorer.Reason r : l.reasons()) if (r.text().startsWith("same mouse")) return 1;
        return 0;
    }

    /** t0: when this recording happened (each recording is its own sitting). */
    static void feedReplay(PlayerProfile p, Flashback.PlayerData d, long t0) {
        for (int i = 1; i < d.sync.size(); i++) {
            long t = t0 + (long) d.sync.get(i)[2] * 50;
            float dp = dev.profiler.core.Sensitivity.pitchDelta(d.sync.get(i - 1)[1], d.sync.get(i)[1]);
            float dy = dev.profiler.core.Sensitivity.yawDelta(d.sync.get(i - 1)[0], d.sync.get(i)[0]);
            if (Float.isFinite(dp)) p.addSensDelta(dp, t);
            if (Float.isFinite(dy)) p.addSensDelta(dy, t);
        }
        if (d.latency.size() >= 2) p.addPing(0, d.latency);
        for (String s : d.skins) p.addSkin(s);
    }

    static void feedChat(PlayerProfile p, List<LogChat.Msg> ms, Models m, Set<String> lowerNames) {
        long prev = -1;
        for (LogChat.Msg msg : ms) {
            double gap = prev < 0 ? -1 : (msg.ts() - prev) / 1000.0;
            prev = msg.ts();
            List<String> rare = new ArrayList<>();
            for (String w : ChatStyle.words(msg.text())) if (ChatStyle.isCandidateRare(w, m.chat.vocab, lowerNames)) rare.add(w);
            p.addChat(msg.text(), gap, rare, dev.profiler.core.Lingo.markers(msg.text(), ChatStyle.words(msg.text()), m.chat.vocab));
        }
    }

    static double median(List<Double> l) {
        double[] a = Train.arr(l);
        java.util.Arrays.sort(a);
        return a.length == 0 ? Double.NaN : a[a.length / 2];
    }
}
