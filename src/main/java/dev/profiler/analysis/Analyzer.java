package dev.profiler.analysis;

import dev.profiler.core.Models;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs all model work on one low-priority daemon thread: summaries (cached per profile version),
 * alt searches and join checks. Queue is bounded; when it's full new jobs are dropped, never blocked on.
 */
public final class Analyzer {
    private final ProfileStore store;
    private final Models models;
    private final LinkScorer scorer;
    private final Map<String, Summary> cache = new ConcurrentHashMap<>();
    /** Sensitivity fits are the slow part: refit only when the deltas grew by 10% (or 50). */
    private final SensCache sensCache;
    private volatile Population pop = Population.EMPTY;
    private volatile long popAt;
    private final ThreadPoolExecutor exec;

    public Analyzer(ProfileStore store, Models models) {
        this.store = store;
        this.models = models;
        this.scorer = new LinkScorer(models);
        this.sensCache = new SensCache(store.dir().resolve("sens-cache.json"));
        this.exec = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64), r -> {
            Thread t = new Thread(r, "player-profiler-analysis");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        }, new ThreadPoolExecutor.DiscardPolicy());
    }

    /** Jobs someone is waiting on (a screen, a command): their own thread, so they never queue behind scans. */
    private final ThreadPoolExecutor ui = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(16), r -> {
        Thread t = new Thread(r, "player-profiler-ui");
        t.setDaemon(true);
        return t;
    }, new ThreadPoolExecutor.DiscardOldestPolicy());

    /** Minimum time around an account before it is compared at all (and listed in the GUI). */
    public static final double MIN_SECONDS = 300;

    /**
     * Enough of an account to compare: five minutes around it, or a measured mouse sensitivity
     * (a few minutes of aiming pins that down, and it carries its own sample-size check).
     */
    public static boolean comparable(PlayerProfile p) {
        return p.presenceSeconds >= MIN_SECONDS || p.sensTotal >= dev.profiler.core.Sensitivity.MIN_DELTAS;
    }

    public Models models() { return models; }

    public void submitUi(Runnable job) {
        ui.execute(() -> {
            try {
                job.run();
            } catch (Throwable t) {
                dev.profiler.PlayerProfilerMod.LOG.warn("[Player Profiler] job failed", t);
            }
        });
    }

    /** Runs a job on the analysis thread; exceptions are logged, never thrown. */
    public void submit(Runnable job) {
        exec.execute(() -> {
            try {
                job.run();
            } catch (Throwable t) {
                dev.profiler.PlayerProfilerMod.LOG.warn("[Player Profiler] analysis job failed", t);
            }
        });
    }

    /** Summary of a profile, rebuilt only if the profile changed. Analysis thread only. */
    public Summary summary(PlayerProfile p) {
        Summary s = cache.get(p.uuid);
        if (s != null && s.version == p.version) return s;
        PlayerProfile snap = p.snapshot();
        List<dev.profiler.core.SensHistory.Period> known = snap.sensTotal < dev.profiler.core.Sensitivity.MIN_DELTAS ? List.of() : sensCache.get(snap);
        s = new Summary(snap, models, known);
        if (known == null) sensCache.put(snap, s.sensPeriods);
        cache.put(p.uuid, s);
        if (cache.size() > ProfileStore.MAX_PROFILES + 100) cache.clear();
        return s;
    }

    /** How common things are among stored players (rebuilt at most once a minute). */
    public Population population() {
        if (System.currentTimeMillis() - popAt > 60_000) {
            Population np = Population.of(store.all(), store.self.copy(), store.self.hopsCopy(), MIN_SECONDS);
            np.chat(store.all(), models.chat);
            np.sensVals = sensVals;
            np.chatNull = chatNull;
            pop = np;
            popAt = System.currentTimeMillis();
            refreshNull(np);
        }
        return pop;
    }

    // ------------------------------------------------------------------------------------------ calibration

    /**
     * Total evidence between random pairs of regulars (nearly all of them two different people), sorted.
     * A pair can't be more believable than how rarely different people score that high here: with
     * thousands of stored players, a score that one random pair in a hundred reaches is no proof.
     */
    private volatile double[] nullLlr = new double[0];
    private volatile double[] sensVals;
    private volatile double[][] chatNull;
    private volatile long nullAt;
    private volatile int nullRegs;
    static final int NULL_PAIRS = 20000, NULL_MIN_REGS = 60;

    private void refreshNull(Population pop) {
        List<PlayerProfile> regs = new ArrayList<>();
        for (PlayerProfile p : store.all()) if (p.presenceSeconds >= MIN_SECONDS && useful(p)) regs.add(p);
        long now = System.currentTimeMillis();
        boolean stale = now - nullAt > 10 * 60_000 && Math.abs(regs.size() - nullRegs) > Math.max(5, nullRegs / 20);
        if (nullAt != 0 && !stale) return;
        nullAt = now;
        nullRegs = regs.size();
        LinkScorer.setRegulars(regs.size());
        // every measured setting, so a shared value counts only as much as it is rare here
        List<Double> sv = new ArrayList<>();
        for (PlayerProfile p : store.all())
            if (p.sensTotal >= dev.profiler.core.Sensitivity.MIN_DELTAS && comparable(p))
                for (dev.profiler.core.SensHistory.Period q : summary(p).sensPeriods) sv.add(q.pct());
        double[] svs = new double[sv.size()];
        for (int k = 0; k < svs.length; k++) svs[k] = sv.get(k);
        java.util.Arrays.sort(svs);
        sensVals = svs;
        pop.sensVals = svs;
        if (regs.size() < NULL_MIN_REGS) { nullLlr = new double[0]; return; }
        List<long[]> self = store.self.copy();
        java.util.Random r = new java.util.Random(regs.size());
        long all = (long) regs.size() * (regs.size() - 1) / 2;
        int n = (int) Math.min(NULL_PAIRS, all);
        LinkScorer.Link[] ls = new LinkScorer.Link[n];
        List<List<Double>> bands = new ArrayList<>();
        for (int b = 0; b <= Population.CHAT_BANDS.length; b++) bands.add(new ArrayList<>());
        for (int k = 0; k < n; k++) {
            int i = r.nextInt(regs.size()), j = r.nextInt(regs.size() - 1);
            if (j >= i) j++;
            ls[k] = scorer.score(summary(regs.get(i)), summary(regs.get(j)), self, pop);
            for (LinkScorer.Reason x : ls[k].reasons())
                if (x.kind().equals("chat")) bands.get(Population.chatBand(Math.min(ls[k].a().msgs, ls[k].b().msgs))).add(x.llr());
        }
        double[][] cn = new double[bands.size()][];
        for (int b = 0; b < cn.length; b++) {
            cn[b] = new double[bands.get(b).size()];
            for (int k = 0; k < cn[b].length; k++) cn[b][k] = bands.get(b).get(k);
            java.util.Arrays.sort(cn[b]);
        }
        chatNull = cn;
        pop.chatNull = cn;
        double[] v = new double[n];
        for (int k = 0; k < n; k++) v[k] = capSocial(capChat(ls[k], cn)).llr();
        java.util.Arrays.sort(v);
        nullLlr = v;
    }

    static final int CHAT_NULL_MIN = 300;

    /** Evidence friends share as much as alts do: how they chat, plot hops, never-together, play hours. */
    static final java.util.Set<String> SOCIAL = java.util.Set.of("chat", "swap", "time", "hours");
    /**
     * At most this much from all of it together. Checked against your answers (2026-12-08): 16 of the 17 pairs
     * you said are different people matched on chat style and 15 on swaps, and none of the confirmed alts
     * rested on those; they matched on sensitivity, skin, ping. At 5 a social-only pair stays near 1%.
     */
    static final double SOCIAL_MAX = 5.0;

    static LinkScorer.Link capSocial(LinkScorer.Link l) {
        double pos = 0;
        for (LinkScorer.Reason r : l.reasons()) if (r.llr() > 0 && SOCIAL.contains(r.kind())) pos += r.llr();
        if (pos <= SOCIAL_MAX) return l;
        List<LinkScorer.Reason> rs = new ArrayList<>(l.reasons());
        rs.add(new LinkScorer.Reason("social", String.format(java.util.Locale.ROOT,
            "friends share chat style, plot hops and play times too: together they count %.0f at most", SOCIAL_MAX), SOCIAL_MAX - pos));
        return new LinkScorer.Link(l.a(), l.b(), l.llr() + SOCIAL_MAX - pos, rs);
    }

    /**
     * Chat evidence can't be stronger than how rarely random pairs with as few messages reach it: twenty
     * lines each make strangers look alike far more often than the style model expects.
     */
    private static LinkScorer.Link capChat(LinkScorer.Link l, double[][] cn) {
        if (cn == null) return l;
        List<LinkScorer.Reason> rs = null;
        for (int i = 0; i < l.reasons().size(); i++) {
            LinkScorer.Reason x = l.reasons().get(i);
            if (!x.kind().equals("chat") || x.llr() <= 0) continue;
            double[] nb = cn[Population.chatBand(Math.min(l.a().msgs, l.b().msgs))];
            if (nb.length < CHAT_NULL_MIN) continue;
            int at = java.util.Arrays.binarySearch(nb, x.llr() - 1e-9);
            if (at < 0) at = -at - 1;
            double q = (nb.length - at + 1.0) / (nb.length + 2.0);
            double cap = Math.max(0, Math.log(0.5 / q));
            if (x.llr() <= cap) continue;
            if (rs == null) rs = new ArrayList<>(l.reasons());
            rs.set(i, new LinkScorer.Reason("chat", x.text().substring(0, x.text().length() - 1)
                + String.format(java.util.Locale.ROOT, "; %.0f%% of random pairs with this few messages match this well)", 100 * q), cap));
        }
        if (rs == null) return l;
        double llr = 0;
        for (LinkScorer.Reason x : rs) llr += x.llr();
        return new LinkScorer.Link(l.a(), l.b(), llr, rs);
    }

    /** Caps a link at what random pairs of stored players allow (adds the reason when it bites). */
    private LinkScorer.Link calibrated(LinkScorer.Link l) {
        l = capSocial(capChat(l, chatNull));
        double[] nl = nullLlr;
        if (nl.length < 1000 || l.llr() <= 0) return l;
        int i = java.util.Arrays.binarySearch(nl, l.llr());
        if (i < 0) i = -i - 1;
        int above = nl.length - i;
        double cap = Math.log((nl.length + 1.0) / (above + 1.0));
        if (l.llr() <= cap) return l;
        List<LinkScorer.Reason> rs = new ArrayList<>(l.reasons());
        rs.add(new LinkScorer.Reason("null", String.format(java.util.Locale.ROOT,
            "%d of %d random pairs of players here score this high", above, nl.length), cap - l.llr()));
        return new LinkScorer.Link(l.a(), l.b(), cap, rs);
    }

    /** Drops what is cached about a profile that was replaced (inbox). */
    public void forget(String uuid) { cache.remove(uuid); sensCache.remove(uuid); }

    /** Writes the sensitivity fits made since the last call. IO thread. */
    public void saveCache() { sensCache.save(); }

    /** Fits every stored sensitivity that isn't cached yet, on the given number of threads (offline tools). */
    public void fitAll(int threads) throws InterruptedException {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        for (PlayerProfile p : store.all()) if (p.sensTotal >= dev.profiler.core.Sensitivity.MIN_DELTAS) pool.submit(() -> summary(p));
        pool.shutdown();
        pool.awaitTermination(1, TimeUnit.HOURS);
        saveCache();
    }

    /** Rebuild the population numbers on the next use. */
    public void invalidate() { popAt = 0; }

    // ------------------------------------------------------------------------------------------ confirmed groups

    static final double SAME_LLR = 40;

    private static LinkScorer.Link confirmed(Summary a, Summary b) {
        return new LinkScorer.Link(a, b, SAME_LLR, List.of(new LinkScorer.Reason("same", "you marked these as the same person", SAME_LLR)));
    }

    /** Summaries of everyone confirmed to be the same person as this one (itself first). */
    private List<Summary> members(Summary first) {
        List<Summary> out = new ArrayList<>();
        out.add(first);
        for (String u : store.groups.of(first.uuid)) {
            if (u.equals(first.uuid)) continue;
            PlayerProfile q = store.get(u);
            if (q != null) out.add(summary(q));
        }
        return out;
    }

    /**
     * Two people, each possibly several confirmed accounts: every account pair is scored and the best
     * evidence of each kind counts (one person's sensitivity can show on one account and their chat on
     * another), except time online together, where the worst counts. Evidence from another account in the
     * group says which pair it came from.
     */
    private LinkScorer.Link groupScore(List<Summary> as, List<Summary> bs, List<long[]> self, Population pop) {
        if (as.size() == 1 && bs.size() == 1) return scorer.score(as.get(0), bs.get(0), self, pop);
        Map<String, LinkScorer.Reason> best = new HashMap<>();
        for (Summary x : as) for (Summary y : bs) {
            String via = x == as.get(0) && y == bs.get(0) ? "" : " (via " + (x != as.get(0) && y != bs.get(0) ? x.name + " / " + y.name : x != as.get(0) ? x.name : y.name) + ")";
            for (LinkScorer.Reason r : scorer.score(x, y, self, pop).reasons()) {
                LinkScorer.Reason cur = best.get(r.kind());
                // being online together with any of the accounts counts against; everything else takes the best
                boolean worst = r.kind().equals("time");
                if (cur != null && (worst ? cur.llr() <= r.llr() : cur.llr() >= r.llr())) continue;
                best.put(r.kind(), new LinkScorer.Reason(r.kind(), r.text() + via, r.llr()));
            }
        }
        List<LinkScorer.Reason> rs = new ArrayList<>(best.values());
        double llr = 0;
        for (LinkScorer.Reason r : rs) llr += r.llr();
        return new LinkScorer.Link(as.get(0), bs.get(0), llr, rs);
    }

    /** Last summary built for this UUID, if any (any thread; may be stale). */
    public Summary cached(String uuid) { return cache.get(uuid); }

    /** Fewer than {@link LinkScorer#MIN_CHECKS} main comparisons could be made even with a perfectly known account. */
    public boolean thin(PlayerProfile p) {
        List<Summary> me = members(summary(p));
        return scorer.checks(me, me, store.self.copy()).stream().filter(LinkScorer.Check::have).count() < LinkScorer.MIN_CHECKS;
    }

    /** Is there enough on this profile to compare it with anything? */
    static boolean useful(PlayerProfile p) {
        return p.sessions.size() >= 1 || p.msgs >= 5 || p.moveN >= 3 || p.sensTotal >= 50 || !p.skins.isEmpty() || !p.client.isEmpty();
    }

    /** Best alt candidates for a profile, strongest first. Analysis thread only. */
    public List<LinkScorer.Link> alts(PlayerProfile target, int max) {
        Summary a = summary(target);
        List<LinkScorer.Link> out = new ArrayList<>();
        java.util.Set<String> mine = store.groups.of(target.uuid);
        for (String u : mine) {
            PlayerProfile q = store.get(u);
            if (q != null && !u.equals(target.uuid)) out.add(confirmed(a, summary(q)));
        }
        out.addAll(alts(target, max, u -> false));
        out.sort((x, y) -> Double.compare(y.llr(), x.llr()));
        return out.size() > max ? new ArrayList<>(out.subList(0, max)) : out;
    }

    /** The same without the confirmed ones, and without comparing the accounts skip says yes to. */
    List<LinkScorer.Link> alts(PlayerProfile target, int max, java.util.function.Predicate<String> skip) {
        Summary a = summary(target);
        java.util.Set<String> mine = store.groups.of(target.uuid);
        List<LinkScorer.Link> out = new ArrayList<>();
        if (!comparable(target) && mine.isEmpty()) return out;
        List<Summary> as = members(a);
        List<long[]> self = store.self.copy();
        Population pop = population();
        for (PlayerProfile p : store.all()) {
            if (p == target || mine.contains(p.uuid) || p.uuid.equals(target.uuid) || !comparable(p) || !useful(p) || skip.test(p.uuid)) continue;
            if (store.groups.apart(target.uuid, p.uuid)) continue;
            LinkScorer.Link l = calibrated(groupScore(as, members(summary(p)), self, pop));
            if (!l.reasons().isEmpty()) out.add(l);
        }
        out.sort((x, y) -> Double.compare(y.llr(), x.llr()));
        if (out.size() > max) out = new ArrayList<>(out.subList(0, max));
        out.replaceAll(l -> withChecks(l, as, members(l.b()), self));
        return out;
    }

    private LinkScorer.Link withChecks(LinkScorer.Link l, List<Summary> as, List<Summary> bs, List<long[]> self) {
        return new LinkScorer.Link(l.a(), l.b(), l.llr(), l.reasons(), scorer.checks(as, bs, self));
    }

    public LinkScorer.Link pair(PlayerProfile a, PlayerProfile b) {
        Population pop = population();
        if (store.groups.same(a.uuid, b.uuid)) return confirmed(summary(a), summary(b));
        if (store.groups.apart(a.uuid, b.uuid))
            return new LinkScorer.Link(summary(a), summary(b), -SAME_LLR, List.of(new LinkScorer.Reason("same", "you marked these as different people", -SAME_LLR)));
        List<Summary> as = members(summary(a)), bs = members(summary(b));
        List<long[]> self = store.self.copy();
        return withChecks(calibrated(groupScore(as, bs, self, pop)), as, bs, self);
    }

    /** Join check: reports a likely alt through the consumer (on the analysis thread). */
    public void checkJoin(PlayerProfile p, double minProbability, Consumer<LinkScorer.Link> alert) {
        submit(() -> {
            List<LinkScorer.Link> ls = alts(p, 3 + store.groups.of(p.uuid).size());
            ls.removeIf(LinkScorer.Link::confirmed);     // you know those; they would hide a new one
            if (ls.isEmpty()) return;
            LinkScorer.Link best = ls.get(0);
            // two independent kinds of evidence, so one coincidence can't raise an alert alone
            if (best.probability() >= minProbability && best.positives() >= 2) alert.accept(best);
        });
    }

    /** The scan behind the Alts tab. */
    public final AltScan scan = new AltScan(this);

    public void shutdown() { scan.stop(); exec.shutdownNow(); ui.shutdownNow(); }
}
