package dev.profiler.analysis;

import dev.profiler.core.Models;
import dev.profiler.core.SensHistory;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Finished sensitivity fits (sens-cache.json). Fitting everyone takes minutes with a few million stored
 * mouse steps, and every alt score needs them all, so without this the alt lists stay empty for minutes after
 * each launch. Only a cache: deleting the file just means fitting again.
 */
final class SensCache {
    /** Raise when the fit in core/Sensitivity or core/SensHistory changes. */
    static final int VERSION = 1;

    /** total, from: the profile's step count and first sitting when fitted, to tell a replaced profile. */
    record Fit(int total, long from, List<SensHistory.Period> periods) {}
    private record Saved(int version, Map<String, Fit> fits) {}

    private final Map<String, Fit> fits = new ConcurrentHashMap<>();
    private final Path file;
    private volatile boolean dirty;

    SensCache(Path file) {
        this.file = file;
        try {
            if (!Files.isRegularFile(file)) return;
            Saved s = Models.GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Saved.class);
            if (s == null || s.version != VERSION || s.fits == null) return;
            s.fits.forEach((u, f) -> { if (f != null && f.periods != null && f.periods.stream().allMatch(p -> p != null && p.est() != null)) fits.put(u, f); });
        } catch (Exception e) {
            dev.profiler.PlayerProfilerMod.LOG.warn("[Player Profiler] sens-cache.json unreadable, fitting again: {}", e.toString());
        }
    }

    private static long from(PlayerProfile p) { return p.sensSegs.isEmpty() ? 0 : p.sensSegs.get(0).from; }

    /** The stored periods, or null when the steps grew by 10% (or 50) since, or the profile was replaced. */
    List<SensHistory.Period> get(PlayerProfile snap) {
        Fit f = fits.get(snap.uuid);
        if (f == null || f.from != from(snap) || snap.sensTotal < f.total) return null;
        return snap.sensTotal - f.total >= Math.max(50, f.total / 10) ? null : f.periods;
    }

    void put(PlayerProfile snap, List<SensHistory.Period> periods) {
        fits.put(snap.uuid, new Fit(snap.sensTotal, from(snap), List.copyOf(periods)));
        dirty = true;
    }

    void remove(String uuid) { if (fits.remove(uuid) != null) dirty = true; }

    /** Writes the file if anything was fitted since. IO thread. */
    void save() {
        if (!dirty) return;
        dirty = false;
        if (!ProfileStore.writeAtomic(file, Models.GSON.toJson(new Saved(VERSION, new java.util.TreeMap<>(fits))))) dirty = true;
    }
}
