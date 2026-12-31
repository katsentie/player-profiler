package dev.profiler.data;

import dev.profiler.core.Models;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Accounts you have confirmed are one person (groups.json). The alt scorer treats a group as one player:
 * every member is compared, and the best evidence of each kind counts.
 */
public final class Groups {
    private final List<Set<String>> groups = new ArrayList<>();
    /** Pairs you said are two different people ("a|b", a < b). */
    private final Set<String> apart = new LinkedHashSet<>();
    transient boolean dirty, apartDirty;
    /** Goes up with every change, so an open screen knows to refresh. */
    public volatile int version;

    Groups(Path file, Path apartFile) {
        try {
            if (Files.isRegularFile(apartFile)) {
                String[][] ps = Models.GSON.fromJson(Files.readString(apartFile, StandardCharsets.UTF_8), String[][].class);
                if (ps != null) for (String[] p : ps) if (p != null && p.length == 2) apart.add(key(p[0], p[1]));
            }
        } catch (Exception e) {
            dev.profiler.PlayerProfilerMod.LOG.warn("[Player Profiler] apart.json unreadable, starting empty: {}", e.toString());
        }
        try {
            if (Files.isRegularFile(file)) {
                String[][] gs = Models.GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), String[][].class);
                if (gs != null) for (String[] g : gs) if (g != null) { Set<String> s = new LinkedHashSet<>(List.of(g)); if (s.size() >= 2) groups.add(s); }
            }
        } catch (Exception e) {
            dev.profiler.PlayerProfilerMod.LOG.warn("[Player Profiler] groups.json unreadable, starting empty: {}", e.toString());
        }
    }

    /** The group holding this UUID (a copy, including the UUID), or an empty set. */
    public synchronized Set<String> of(String uuid) {
        for (Set<String> g : groups) if (g.contains(uuid)) return new LinkedHashSet<>(g);
        return Set.of();
    }

    public synchronized boolean same(String a, String b) {
        for (Set<String> g : groups) if (g.contains(a)) return g.contains(b);
        return false;
    }

    private static String key(String a, String b) { return a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a; }

    /** You said these two accounts are different people (either one, or anyone grouped with them). */
    public synchronized boolean apart(String a, String b) {
        if (apart.isEmpty()) return false;
        Set<String> ga = of(a), gb = of(b);
        if (ga.isEmpty()) ga = Set.of(a);
        if (gb.isEmpty()) gb = Set.of(b);
        for (String x : ga) for (String y : gb) if (apart.contains(key(x, y))) return true;
        return false;
    }

    /** Marks two accounts as different people (and takes them out of one group if they were in it). */
    public synchronized void separate(String a, String b) {
        if (a.equals(b)) return;
        if (same(a, b)) leave(b);
        if (apart.add(key(a, b))) apartDirty = true;
        version++;
    }

    /** Puts a and b (and everyone already grouped with either) in one group. */
    public synchronized void join(String a, String b) {
        if (a.equals(b)) return;
        if (apart.remove(key(a, b))) apartDirty = true;
        Set<String> ga = null, gb = null;
        for (Set<String> g : groups) { if (g.contains(a)) ga = g; if (g.contains(b)) gb = g; }
        if (ga != null && ga == gb) return;
        if (ga == null && gb == null) { Set<String> g = new LinkedHashSet<>(); g.add(a); g.add(b); groups.add(g); }
        else if (ga == null) gb.add(a);
        else if (gb == null) ga.add(b);
        else { ga.addAll(gb); groups.remove(gb); }
        dirty = true;
        version++;
    }

    /** Takes one account out of its group. */
    public synchronized boolean leave(String a) {
        for (Set<String> g : groups) {
            if (!g.remove(a)) continue;
            if (g.size() < 2) groups.remove(g);
            dirty = true;
            version++;
            return true;
        }
        return false;
    }

    public synchronized List<Set<String>> all() {
        List<Set<String>> o = new ArrayList<>();
        for (Set<String> g : groups) o.add(new LinkedHashSet<>(g));
        return o;
    }

    synchronized String apartJson() {
        List<String[]> o = new ArrayList<>();
        for (String k : apart) o.add(k.split("\\|"));
        apartDirty = false;
        return Models.GSON.toJson(o);
    }

    synchronized String json() {
        List<List<String>> o = new ArrayList<>();
        for (Set<String> g : groups) o.add(new ArrayList<>(g));
        dirty = false;
        return Models.GSON.toJson(o);
    }
}
