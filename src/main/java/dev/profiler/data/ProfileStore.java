package dev.profiler.data;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.core.Models;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * All profiles, one JSON file per UUID under config/player-profiler/players/. Loaded once at start
 * (off the render thread), saved when dirty by the IO thread, capped at {@link #MAX_PROFILES}
 * (the least useful, longest-unseen ones are dropped first).
 */
public final class ProfileStore {
    public static final int MAX_PROFILES = 20000;
    public static final long MAX_FILE_BYTES = 2 * 1024 * 1024;

    private final Path dir, playersDir;
    private final Map<String, PlayerProfile> profiles = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> byName = new ConcurrentHashMap<>();   // lower-case name -> uuids
    public final SelfLog self;
    /** Accounts you confirmed are one person. */
    public final Groups groups;
    /** Your own notes on accounts. */
    public final Notes notes;
    private volatile boolean loaded;

    /** When the user (this client) was connected; the window in which everyone else can be observed. */
    public static final class SelfLog {
        public List<long[]> sessions = new ArrayList<>();
        /**
         * When this client connected, left or changed plot. The whole tab list turns over at those moments, so a
         * join or leave there is nobody's own doing. Sessions can't show it: a quick rejoin is merged into one.
         */
        public List<Long> hops = new ArrayList<>();
        public static final int MAX_SESSIONS = 20000, MAX_HOPS = 20000;
        public transient boolean dirty;

        public synchronized void hop(long t) {
            if (!hops.isEmpty() && Math.abs(t - hops.get(hops.size() - 1)) < 1000) return;
            hops.add(t);
            while (hops.size() > MAX_HOPS) hops.remove(0);
            dirty = true;
        }

        public synchronized List<Long> hopsCopy() { return new ArrayList<>(hops); }

        public synchronized void add(long start, long end) {
            if (end - start < 5000) return;
            if (!sessions.isEmpty()) {
                long[] last = sessions.get(sessions.size() - 1);
                if (start - last[1] < 20_000 && start >= last[0]) { last[1] = Math.max(last[1], end); dirty = true; return; }
            }
            sessions.add(new long[]{start, end});
            while (sessions.size() > MAX_SESSIONS) sessions.remove(0);
            dirty = true;
        }

        public synchronized List<long[]> copy() {
            List<long[]> o = new ArrayList<>();
            for (long[] s : sessions) o.add(s.clone());
            return o;
        }
    }

    public ProfileStore(Path dir) {
        this.dir = dir;
        this.playersDir = dir.resolve("players");
        SelfLog s = null;
        try {
            Path f = dir.resolve("self.json");
            if (Files.isRegularFile(f)) s = Models.GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), SelfLog.class);
        } catch (Exception e) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] self.json unreadable, starting fresh: {}", e.toString());
        }
        if (s == null || s.sessions == null) s = new SelfLog();
        s.sessions.removeIf(x -> x == null || x.length != 2);
        if (s.hops == null) s.hops = new ArrayList<>();
        s.hops.removeIf(java.util.Objects::isNull);
        this.self = s;
        this.groups = new Groups(dir.resolve("groups.json"), dir.resolve("apart.json"));
        this.notes = new Notes(dir.resolve("notes.json"));
    }

    public boolean isLoaded() { return loaded; }

    /** Reads every profile file. Runs on the IO thread at start; collectors already work meanwhile. */
    public void loadAll() {
        try {
            Files.createDirectories(playersDir);
            List<Path> files = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(playersDir, "*.json")) {
                for (Path p : ds) files.add(p);
            }
            if (files.size() > MAX_PROFILES) {
                files.sort((a, b) -> Long.compare(lastModified(b), lastModified(a)));
                files = files.subList(0, MAX_PROFILES);
            }
            int ok = 0;
            for (Path p : files) {
                try {
                    if (Files.size(p) > MAX_FILE_BYTES) continue;
                    PlayerProfile pr = Models.GSON.fromJson(Files.readString(p, StandardCharsets.UTF_8), PlayerProfile.class);
                    if (pr == null || pr.uuid == null) continue;
                    pr.repair();
                    // a profile created live before loading finished wins only if the file has nothing
                    PlayerProfile live = profiles.get(pr.uuid);
                    if (live != null) merge(pr, live);
                    profiles.put(pr.uuid, pr);
                    index(pr);
                    ok++;
                } catch (Exception e) {
                    PlayerProfilerMod.LOG.warn("[Player Profiler] skipping unreadable profile {}: {}", p.getFileName(), e.toString());
                }
            }
            int junk = dropUnlisted();
            PlayerProfilerMod.LOG.info("[Player Profiler] loaded {} profiles{}", ok - junk, junk > 0 ? " (dropped " + junk + " never in the tab list)" : "");
        } catch (Exception e) {
            PlayerProfilerMod.LOG.error("[Player Profiler] could not load profiles", e);
        } finally {
            loaded = true;
        }
    }

    /**
     * Removes profiles of player entities that never appeared in the tab list and never chatted (Murder Game
     * corpses, NPCs, disguises), and every other profile's references to them. Earlier versions recorded these.
     */
    private int dropUnlisted() {
        java.util.Set<String> junk = new java.util.HashSet<>();
        for (PlayerProfile p : profiles.values()) {
            synchronized (p) {
                if (p.names.isEmpty() && p.sessions.isEmpty() && p.msgs == 0) junk.add(p.uuid);
            }
        }
        if (junk.isEmpty()) return 0;
        for (String u : junk) {
            profiles.remove(u);
            try { Files.deleteIfExists(playersDir.resolve(u + ".json")); } catch (IOException ignored) { }
        }
        for (PlayerProfile p : profiles.values()) {
            synchronized (p) {
                boolean changed = p.near.keySet().removeAll(junk) | p.hitsOn.keySet().removeAll(junk)
                    | p.hitsBy.keySet().removeAll(junk) | p.mentions.keySet().removeAll(junk);
                if (changed) p.dirty = true;
            }
        }
        return junk.size();
    }

    /** Folds what was collected before loading finished into the stored profile. */
    private static void merge(PlayerProfile into, PlayerProfile live) {
        synchronized (live) {
            for (PlayerProfile.NameRecord r : live.names) into.seenName(r.name, r.last, r.src);
            for (long[] s : live.sessions) into.addSession(s[0], s[1]);
            for (PlayerProfile.SensSeg sg : live.sensSegs) for (int i = 0; i < sg.n; i++) into.addSensDelta(sg.d[i], sg.to);
            for (int i = 0; i < into.habits.length && i < live.habits.length; i++) into.habits[i] += live.habits[i];
            for (var e : live.client.entrySet()) into.client.merge(e.getKey(), e.getValue(), Integer::sum);
            for (int c : live.clockMs) into.addClock(c);
            if (live.moveN > 0) {
                for (int i = 0; i < into.moveSum.length; i++) { into.moveSum[i] += live.moveSum[i]; into.moveSumSq[i] += live.moveSumSq[i]; }
                into.moveN += live.moveN;
            }
            into.visibleSeconds += live.visibleSeconds;
            into.lastSeen = Math.max(into.lastSeen, live.lastSeen);
            for (String s : live.skins) into.addSkin(s);
            into.addLines(live.lines);
            into.dirty = true;
        }
    }

    private static long lastModified(Path p) {
        try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0; }
    }

    private void index(PlayerProfile p) {
        List<String> ns = new ArrayList<>();
        synchronized (p) { for (PlayerProfile.NameRecord r : p.names) ns.add(r.name); }
        for (String n : ns) byName.computeIfAbsent(n.toLowerCase(Locale.ROOT), k -> ConcurrentHashMap.newKeySet()).add(p.uuid);
    }

    public PlayerProfile get(String uuid) { return profiles.get(uuid); }

    public PlayerProfile getOrCreate(UUID uuid, long now) {
        String u = uuid.toString();
        PlayerProfile p = profiles.get(u);
        if (p != null) return p;
        if (profiles.size() >= MAX_PROFILES) evict();
        return profiles.computeIfAbsent(u, k -> new PlayerProfile(k, now));
    }

    public void noteName(PlayerProfile p, String name, long t, String src) {
        p.seenName(name, t, src);
        byName.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> ConcurrentHashMap.newKeySet()).add(p.uuid);
    }

    /** UUIDs that have used this name (any time), most recently seen first. */
    public List<PlayerProfile> byName(String name) {
        Set<String> us = byName.get(name.toLowerCase(Locale.ROOT));
        List<PlayerProfile> out = new ArrayList<>();
        if (us != null) for (String u : us) { PlayerProfile p = profiles.get(u); if (p != null) out.add(p); }
        out.sort((a, b) -> Long.compare(b.lastSeen, a.lastSeen));
        return out;
    }

    public Set<String> allNamesLower() { return byName.keySet(); }

    /** Accounts whose name (any they have used) is close to a misremembered one, closest first. */
    public List<PlayerProfile> similarNames(String query, int max) {
        Map<PlayerProfile, Double> best = new java.util.HashMap<>();
        for (var e : byName.entrySet()) {
            double d = dev.profiler.core.FuzzyName.distance(query, e.getKey());
            if (Double.isNaN(d)) continue;
            for (String u : e.getValue()) {
                PlayerProfile p = profiles.get(u);
                if (p != null) best.merge(p, d, Math::min);
            }
        }
        List<PlayerProfile> out = new ArrayList<>(best.keySet());
        out.sort(java.util.Comparator.comparingDouble((PlayerProfile p) -> best.get(p)).thenComparing(p -> -p.presenceSeconds));
        return out.size() > max ? new ArrayList<>(out.subList(0, max)) : out;
    }

    public Collection<PlayerProfile> all() { return profiles.values(); }

    public int size() { return profiles.size(); }

    /** Drops the 5% least useful profiles: little evidence and not seen for the longest. */
    private void evict() {
        List<PlayerProfile> ps = new ArrayList<>(profiles.values());
        ps.sort((a, b) -> Double.compare(worth(a), worth(b)));
        for (int i = 0; i < Math.max(1, ps.size() / 20); i++) {
            PlayerProfile p = ps.get(i);
            profiles.remove(p.uuid);
            try { Files.deleteIfExists(playersDir.resolve(p.uuid + ".json")); } catch (IOException ignored) { }
        }
    }

    private static double worth(PlayerProfile p) {
        double ageDays = (System.currentTimeMillis() - p.lastSeen) / 86_400_000.0;
        return Math.log1p(p.presenceSeconds / 60.0) + Math.log1p(p.msgs) + Math.log1p(p.moveN) + Math.log1p(p.sensTotal / 50.0) - ageDays / 30.0;
    }

    /** Writes dirty profiles. Call from the IO thread only. */
    public int saveDirty() {
        int n = 0;
        try {
            Files.createDirectories(playersDir);
        } catch (IOException e) {
            return 0;
        }
        for (PlayerProfile p : profiles.values()) {
            String json;
            synchronized (p) {
                if (!p.dirty) continue;
                json = p.toJson();
                p.dirty = false;
            }
            if (json.length() > MAX_FILE_BYTES) {
                PlayerProfilerMod.LOG.warn("[Player Profiler] profile {} is unexpectedly large ({} bytes), not saved", p.uuid, json.length());
                continue;
            }
            if (writeAtomic(playersDir.resolve(p.uuid + ".json"), json)) n++;
            else synchronized (p) { p.dirty = true; }
        }
        String selfJson = null;
        synchronized (self) {
            if (self.dirty) { selfJson = Models.GSON.toJson(self); self.dirty = false; }
        }
        if (selfJson != null) writeAtomic(dir.resolve("self.json"), selfJson);
        if (groups.dirty) writeAtomic(dir.resolve("groups.json"), groups.json());
        if (groups.apartDirty) writeAtomic(dir.resolve("apart.json"), groups.apartJson());
        if (notes.dirty) writeAtomic(dir.resolve("notes.json"), notes.json());
        return n;
    }

    public static boolean writeAtomic(Path target, String content) {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception e) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] could not write {}: {}", target.getFileName(), e.toString());
            return false;
        }
    }

    public Path dir() { return dir; }

    // ------------------------------------------------------------------------------------------ inbox

    /** What one inbox pass changed. */
    public record InboxResult(List<String> changed, List<String> skipped, int groupFiles) {
        public boolean isEmpty() { return changed.isEmpty() && skipped.isEmpty() && groupFiles == 0; }
    }

    /**
     * Loads files dropped in inbox/ while the game runs (the offline tools write them there):
     * {@code <uuid>.json} is a whole profile built from the copy on disk, with {@code inboxBase} = that copy's
     * lastSeen (0 if it had none). It replaces the live profile only if nothing was recorded about the player
     * since (not online, lastSeen unchanged); otherwise it goes to inbox/skipped/ and the live data stays.
     * {@code groups*.json} is a list of UUID lists, joined into the confirmed groups; {@code apart*.json} a list
     * of UUID pairs that are different people. IO thread only.
     */
    public InboxResult applyInbox(Set<String> online) {
        Path in = dir.resolve("inbox");
        List<String> changed = new ArrayList<>(), skipped = new ArrayList<>();
        int groupFiles = 0;
        if (!loaded || !Files.isDirectory(in)) return new InboxResult(changed, skipped, 0);
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(in, "*.json")) {
            for (Path p : ds) files.add(p);
        } catch (IOException e) {
            return new InboxResult(changed, skipped, 0);
        }
        for (Path f : files) {
            String fn = f.getFileName().toString();
            try {
                if (Files.size(f) > MAX_FILE_BYTES) { skip(f); skipped.add(fn + " (too big)"); continue; }
                String txt = Files.readString(f, StandardCharsets.UTF_8);
                if (fn.startsWith("apart")) {
                    String[][] ps = Models.GSON.fromJson(txt, String[][].class);
                    if (ps != null) for (String[] p : ps) if (p != null && p.length == 2) groups.separate(p[0], p[1]);
                    groupFiles++;
                    Files.deleteIfExists(f);
                    continue;
                }
                if (fn.startsWith("groups")) {
                    String[][] gs = Models.GSON.fromJson(txt, String[][].class);
                    if (gs != null) for (String[] g : gs) if (g != null) for (int i = 1; i < g.length; i++) groups.join(g[0], g[i]);
                    groupFiles++;
                    Files.deleteIfExists(f);
                    continue;
                }
                com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(txt).getAsJsonObject();
                long base = o.has("inboxBase") ? o.get("inboxBase").getAsLong() : -1;
                o.remove("inboxBase");
                PlayerProfile pr = Models.GSON.fromJson(o, PlayerProfile.class);
                if (pr == null || pr.uuid == null) { skip(f); skipped.add(fn + " (no uuid)"); continue; }
                pr.repair();
                PlayerProfile live = profiles.get(pr.uuid);
                if (live != null) {
                    long ls;
                    int v;
                    synchronized (live) { ls = live.lastSeen; v = live.version; }
                    if (online.contains(pr.uuid) || base < 0 || ls > base + 1000) {
                        skip(f);
                        skipped.add(pr.currentName() + (online.contains(pr.uuid) ? " (online now)" : " (changed since)"));
                        continue;
                    }
                    pr.version = v + 1;
                }
                pr.dirty = true;
                profiles.put(pr.uuid, pr);
                index(pr);
                changed.add(pr.uuid);
                Files.deleteIfExists(f);
            } catch (Exception e) {
                PlayerProfilerMod.LOG.warn("[Player Profiler] inbox file {} unreadable: {}", fn, e.toString());
                skip(f);
                skipped.add(fn + " (unreadable)");
            }
        }
        return new InboxResult(changed, skipped, groupFiles);
    }

    private static void skip(Path f) {
        try {
            Path d = f.resolveSibling("skipped");
            Files.createDirectories(d);
            Files.move(f, d.resolve(f.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            try { Files.deleteIfExists(f); } catch (IOException ignored) { }
        }
    }
}
