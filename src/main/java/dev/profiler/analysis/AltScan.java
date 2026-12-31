package dev.profiler.analysis;

import dev.profiler.data.PlayerProfile;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The likely pairs among all stored players. Runs on its own lowest-priority thread, resting as long as it
 * works, so a scan of thousands of players is never felt in game; what it has found can be read at any time.
 */
public final class AltScan {
    private final Analyzer an;
    private final Map<String, LinkScorer.Link> found = new ConcurrentHashMap<>();
    private volatile int done, total;
    private volatile boolean running, stop, coveredAll;

    public AltScan(Analyzer an) { this.an = an; }

    public boolean running() { return running; }
    /** Everyone was compared with everyone since the game started. */
    public boolean coveredAll() { return coveredAll; }
    public int done() { return done; }
    public int total() { return total; }
    public void stop() { stop = true; }

    /** Pairs at {@link LinkScorer#SHOW_MIN} or more, most likely first; confirmed ones are left out. */
    public List<LinkScorer.Link> pairs() {
        List<LinkScorer.Link> out = new ArrayList<>(found.values());
        out.sort((x, y) -> Double.compare(y.llr(), x.llr()));
        return out;
    }

    /** Compares each target with every stored player, in this order. Does nothing while a scan runs. */
    public synchronized void start(List<PlayerProfile> targets, boolean everyone, Runnable onDone) {
        if (running) return;
        running = true;
        done = 0;
        total = targets.size();
        Thread t = new Thread(() -> {
            try {
                run(targets, true);
                if (everyone && !stop) coveredAll = true;
            } catch (Throwable e) {
                dev.profiler.PlayerProfilerMod.LOG.warn("[Player Profiler] alt scan failed", e);
            } finally {
                running = false;
                onDone.run();
            }
        }, "player-profiler-scan");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** rest: sleep after each player for as long as it took. */
    public void run(Collection<PlayerProfile> targets, boolean rest) throws InterruptedException {
        Set<String> did = new HashSet<>();
        for (PlayerProfile t : targets) {
            if (stop) return;
            long t0 = System.nanoTime();
            // a player already done was compared with this one then
            List<LinkScorer.Link> ls = an.alts(t, 5, did::contains);
            found.values().removeIf(l -> l.a().uuid.equals(t.uuid) && !did.contains(l.b().uuid) || l.b().uuid.equals(t.uuid) && !did.contains(l.a().uuid));
            for (LinkScorer.Link l : ls) {
                if (l.probability() < LinkScorer.SHOW_MIN) break;
                found.put(key(l.a().uuid, l.b().uuid), l);
            }
            did.add(t.uuid);
            done++;
            if (rest) Thread.sleep(Math.min(2000, (System.nanoTime() - t0) / 1_000_000));
        }
    }

    private static String key(String a, String b) { return a.compareTo(b) < 0 ? a + b : b + a; }
}
