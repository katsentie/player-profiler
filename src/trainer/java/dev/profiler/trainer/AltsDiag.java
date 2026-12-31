package dev.profiler.trainer;

import dev.profiler.analysis.Analyzer;
import dev.profiler.analysis.LinkScorer;
import dev.profiler.core.Models;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Runs the mod's own alt scoring over a profile folder and prints, per regular, the best candidates.
 * Run: ./gradlew altsDiag -Pdir=<folder holding players/ and self.json>  (use a copy: this only reads)
 */
final class AltsDiag {
    public static void main(String[] args) throws Exception {
        ProfileStore store = new ProfileStore(Path.of(args[0]));
        store.loadAll();
        Analyzer an = new Analyzer(store, Models.fromResources());
        var inbox = store.applyInbox(java.util.Set.of());   // what the running game would load from inbox/
        if (!inbox.isEmpty()) System.out.println("inbox: loaded " + inbox.changed() + ", skipped " + inbox.skipped() + ", group files " + inbox.groupFiles());
        if (args.length > 1 && args[1].startsWith("fit=")) {
            // fills sens-cache.json: the mod does this by itself, one thread at a time, as it needs each player
            long t0 = System.nanoTime();
            an.fitAll(Integer.parseInt(args[1].substring(4)));
            System.out.printf(Locale.ROOT, "fitted in %.1f s%n", (System.nanoTime() - t0) / 1e9);
            an.shutdown();
            return;
        }
        if (args.length > 1 && args[1].startsWith("close=")) {
            // what the search box and "did you mean" offer for a half-remembered name
            for (String n : args[1].substring(6).split("[+]")) {
                long t0 = System.nanoTime();
                var ps = store.similarNames(n, 20);
                System.out.printf(Locale.ROOT, "%s (%.1f ms): %s%n", n, (System.nanoTime() - t0) / 1e6, ps.stream().map(PlayerProfile::currentName).toList());
            }
            an.shutdown();
            return;
        }
        if (args.length > 1 && args[1].startsWith("scan")) {
            scan(store, an, args[1].length() > 5 ? Integer.parseInt(args[1].substring(5)) : Integer.MAX_VALUE);
            an.shutdown();
            return;
        }
        if (args.length > 1 && args[1].startsWith("alts=")) {
            for (String n : args[1].substring(5).split("[+]")) { one(store, an, n); System.out.println(); }
            an.shutdown();
            return;
        }
        if (args.length > 1 && args[1].startsWith("profile=")) {
            // everything the in-game data page shows, as text
            for (PlayerProfile p : store.byName(args[1].substring(8))) {
                var s = an.summary(p);
                var doc = dev.profiler.ui.DataDoc.of(s, Models.fromResources(), store, null);
                System.out.println("=== " + p.currentName() + " (" + p.uuid + ")");
                for (var sec : doc.sections) {
                    System.out.println("\n## " + sec.title() + (sec.note() == null ? "" : "  (" + sec.note() + ")"));
                    for (var b : sec.blocks()) {
                        if (b instanceof dev.profiler.ui.DataDoc.KV kv) for (String[] r : kv.pairs()) System.out.println("  " + String.join(": ", r));
                        else if (b instanceof dev.profiler.ui.DataDoc.Table t) {
                            System.out.println("  " + String.join(" | ", t.cols()));
                            for (var r : t.rows()) System.out.println("  " + String.join(" | ", r.cells()));
                            if (t.more() != null) System.out.println("  " + t.more());
                        } else if (b instanceof dev.profiler.ui.DataDoc.Bars bs) for (var x : bs.bars()) System.out.println("  " + x.label() + ": " + x.text());
                        else if (b instanceof dev.profiler.ui.DataDoc.Spark sp) System.out.println("  spark " + java.util.Arrays.toString(sp.values()) + " " + sp.low() + ".." + sp.high());
                        else if (b instanceof dev.profiler.ui.DataDoc.Tags tg) for (String[] r : tg.tags()) System.out.println("  #" + String.join(" ", r));
                        else if (b instanceof dev.profiler.ui.DataDoc.Lines ls) for (var x : ls.lines()) System.out.println("  " + x.value() + "  " + x.text());
                    }
                }
                System.out.println("\n## last chat lines");
                synchronized (p) {
                    java.time.ZoneId z = java.time.ZoneId.systemDefault();
                    for (var c : p.lines) System.out.println("  " + java.time.Instant.ofEpochMilli(c.t).atZone(z).toLocalDateTime().toString().substring(0, 16) + "  " + c.m);
                }
            }
            an.shutdown();
            return;
        }
        if (args.length > 1 && args[1].startsWith("kb=")) {
            // typo votes per named player, then how every profile with enough chat comes out
            for (String n : args[1].substring(3).split("[+]"))
                for (PlayerProfile p : store.byName(n)) {
                    var s = an.summary(p);
                    System.out.printf(Locale.ROOT, "%-17s %5d lines  QWERTY %d vs QWERTZ %d | QWERTY %d vs AZERTY %d  -> %s%n",
                        p.currentName(), p.lines.size(), s.kbVotes[0], s.kbVotes[1], s.kbVotes[2], s.kbVotes[3], s.keyboard);
                }
            java.util.Map<String, Integer> dist = new java.util.TreeMap<>();
            for (PlayerProfile p : store.all()) if (p.lines.size() >= 200) dist.merge(String.valueOf(an.summary(p).keyboard), 1, Integer::sum);
            System.out.println("players with 200+ stored lines, by layout: " + dist);
            an.shutdown();
            return;
        }
        if (args.length > 1 && args[1].startsWith("sens=")) {
            String r = args[1].substring(5);
            int d = r.indexOf('-', 1);
            double lo = d > 0 ? Double.parseDouble(r.substring(0, d)) : Double.parseDouble(r) - 0.1, hi = d > 0 ? Double.parseDouble(r.substring(d + 1)) : Double.parseDouble(r) + 0.1;
            sens(store, an, lo, hi);
            an.shutdown();
            return;
        }
        if (args.length > 1 && args[1].contains(",")) {
            String[] ns = java.util.Arrays.stream(args[1].split(",")).filter(x -> !x.isBlank()).toArray(String[]::new);
            if (ns.length == 1) one(store, an, ns[0]); else pair(store, an, ns);
            an.shutdown();
            return;
        }
        List<PlayerProfile> regs = new ArrayList<>();
        for (PlayerProfile p : store.all()) if (p.presenceSeconds >= Analyzer.MIN_SECONDS) regs.add(p);
        regs.sort((a, b) -> Double.compare(b.presenceSeconds, a.presenceSeconds));
        int[] buckets = new int[6];   // best candidate: <1%, 1-5, 5-10, 10-30, 30-60, 60+
        int show = args.length > 1 ? Integer.parseInt(args[1]) : 25;
        for (int i = 0; i < regs.size(); i++) {
            PlayerProfile p = regs.get(i);
            List<LinkScorer.Link> ls = an.alts(p, 8);
            double best = ls.isEmpty() ? 0 : ls.get(0).probability();
            buckets[best < .01 ? 0 : best < .05 ? 1 : best < .10 ? 2 : best < .30 ? 3 : best < .60 ? 4 : 5]++;
            if (i < show || best >= 0.10) {
                StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "%-17s %5.0f min:", p.currentName(), p.presenceSeconds / 60));
                for (int k = 0; k < Math.min(5, ls.size()); k++) {
                    LinkScorer.Link l = ls.get(k);
                    dev.profiler.analysis.Summary o = l.a().uuid.equals(p.uuid) ? l.b() : l.a();
                    sb.append(String.format(Locale.ROOT, "  %s %.1f%% [%s]", o.name, 100 * l.probability(), l.reasonText(3)));
                }
                System.out.println(sb);
            }
        }
        System.out.printf("regulars %d; best candidate <1%%: %d, 1-5%%: %d, 5-10%%: %d, 10-30%%: %d, 30-60%%: %d, 60%%+: %d%n",
            regs.size(), buckets[0], buckets[1], buckets[2], buckets[3], buckets[4], buckets[5]);
        an.shutdown();
    }

    /** Every stored player with a measured setting between lo and hi: when it was measured, ping, time around. */
    static void sens(ProfileStore store, Analyzer an, double lo, double hi) {
        java.time.ZoneId z = java.time.ZoneId.systemDefault();
        int all = 0;
        List<String> out = new ArrayList<>();
        for (PlayerProfile p : store.all()) {
            if (p.sensTotal < dev.profiler.core.Sensitivity.MIN_DELTAS) continue;
            var s = an.summary(p);
            if (!s.sensPeriods.isEmpty()) all++;
            for (var q : s.sensPeriods) {
                if (q.pct() < lo || q.pct() > hi) continue;
                out.add(String.format(Locale.ROOT, "%7.3f%% (fit %.2f, %d steps, %s..%s)  %-17s names %s  ping floor %.0f ms  %.0f min around, %d msgs, last seen %s",
                    q.pct(), q.est().score(), q.est().n(), java.time.Instant.ofEpochMilli(q.from()).atZone(z).toLocalDate(), java.time.Instant.ofEpochMilli(q.to()).atZone(z).toLocalDate(),
                    p.currentName(), p.names.stream().map(r -> r.name).toList(), s.pingFloor, p.presenceSeconds / 60, p.msgs,
                    java.time.Instant.ofEpochMilli(p.lastSeen).atZone(z).toLocalDate()));
            }
        }
        out.sort(null);
        System.out.println(out.size() + " settings between " + lo + "% and " + hi + "% among " + all + " players with a measured sensitivity:");
        out.forEach(System.out::println);
    }

    /** One player by name: what is known, and the best 20 candidates with their strongest reasons. */
    static void one(ProfileStore store, Analyzer an, String name) {
        for (PlayerProfile p : store.byName(name)) {
            var s = an.summary(p);
            System.out.printf(Locale.ROOT, "%s (%s) names %s: %.0f min around, %d sessions, %d messages, ping floor %s, sensitivity %s%n",
                p.currentName(), p.uuid, p.names.stream().map(r -> r.name).toList(), p.presenceSeconds / 60, p.sessions.size(), p.msgs,
                s.pingFloor, s.sensPeriods.stream().map(x -> String.format(Locale.ROOT, "%.2f%%", x.pct())).toList());
            for (LinkScorer.Link x : an.alts(p, 20)) {
                var o = x.a().uuid.equals(p.uuid) ? x.b() : x.a();
                System.out.printf(Locale.ROOT, "  %-17s %5.1f%%  [%s]%n", o.name, 100 * x.probability(), x.reasonText(4));
            }
        }
    }

    /** The Alts tab: confirmed people, then the pairs its scan finds (max: only the players you were around most). */
    static void scan(ProfileStore store, Analyzer an, int max) throws InterruptedException {
        for (var g : store.groups.all()) System.out.println("confirmed: " + dev.profiler.ui.Similar.members(store, g).stream().map(PlayerProfile::currentName).toList());
        List<PlayerProfile> all = new ArrayList<>(store.all());
        all.removeIf(p -> !Analyzer.comparable(p));
        all.sort((a, b) -> Double.compare(b.presenceSeconds, a.presenceSeconds));
        long t0 = System.nanoTime();
        an.population();
        System.out.printf(Locale.ROOT, "calibration %.1f s%n", (System.nanoTime() - t0) / 1e9);
        t0 = System.nanoTime();
        an.scan.run(all.subList(0, Math.min(max, all.size())), false);
        for (LinkScorer.Link l : an.scan.pairs())
            System.out.printf(Locale.ROOT, "%5.1f%%  %s <-> %s  (%s) [%s]%n", 100 * l.probability(), l.a().name, l.b().name, dev.profiler.ui.Text.checksLine(l), l.reasonText(4));
        System.out.printf(Locale.ROOT, "scanned %d x %d in %.1f s, %d pairs%n", an.scan.done(), all.size(), (System.nanoTime() - t0) / 1e9, an.scan.pairs().size());
    }

    /** Two players by name: their link with every reason, and each one's best candidates. */
    static void pair(ProfileStore store, Analyzer an, String[] names) {
        PlayerProfile[] ps = new PlayerProfile[2];
        for (PlayerProfile p : store.all())
            for (int i = 0; i < 2; i++)
                for (PlayerProfile.NameRecord r : p.names) if (r.name.equalsIgnoreCase(names[i].trim())) ps[i] = p;
        for (int i = 0; i < 2; i++) {
            if (ps[i] == null) { System.out.println("not found: " + names[i]); return; }
            var s = an.summary(ps[i]);
            System.out.printf(Locale.ROOT, "%s (%s): %.0f min around, %d sessions, %d messages, %d rotation steps, sensitivity %s%n",
                ps[i].currentName(), ps[i].uuid, ps[i].presenceSeconds / 60, ps[i].sessions.size(), ps[i].msgs, ps[i].sensTotal, s.sensPeriods);
        }
        LinkScorer.Link l = an.pair(ps[0], ps[1]);
        System.out.printf(Locale.ROOT, "%n%s vs %s: %.1f%% (llr %.2f)%n", names[0], names[1], 100 * l.probability(), l.llr());
        System.out.println("  verdict: " + dev.profiler.ui.Text.verdict(l) + "; " + dev.profiler.ui.Text.checksLine(l));
        if (l.checks() != null) for (var c : l.checks()) if (!c.have()) System.out.println("  no " + c.kind() + ": " + c.missing());
        for (LinkScorer.Reason r : l.reasons()) System.out.printf(Locale.ROOT, "  %+6.2f  %-10s %s%n", r.llr(), r.kind(), r.text());
        for (PlayerProfile p : ps) {
            System.out.println("\nbest candidates for " + p.currentName() + ":");
            for (LinkScorer.Link x : an.alts(p, 6)) {
                var o = x.a().uuid.equals(p.uuid) ? x.b() : x.a();
                System.out.printf(Locale.ROOT, "  %-17s %5.1f%%  [%s]%n", o.name, 100 * x.probability(), x.reasonText(3));
            }
        }
    }
}
