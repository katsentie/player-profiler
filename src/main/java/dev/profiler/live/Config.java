package dev.profiler.live;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.core.Models;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** config/player-profiler/config.json. Missing or broken file = defaults. */
public final class Config {
    /** Show a local chat line when someone who looks like a known player's alt joins. */
    public boolean joinAlerts = true;
    /** Probability needed for a join alert (also needs two independent kinds of evidence). */
    public double alertProbability = 0.5;
    /** Look up names with Mojang / playerdb.co (rate limited). Nothing else is ever sent anywhere. */
    public boolean nameApi = true;
    /** Minimum time between name API requests. */
    public long apiIntervalMs = 3000;
    /** Re-check a player's current name with the API after this many days without seeing them. */
    public int renameCheckDays = 14;
    /** Turn the whole profiler off without removing the mod. */
    public boolean enabled = true;

    public static Config load(Path dir) {
        Path f = dir.resolve("config.json");
        Config c = null;
        try {
            if (Files.isRegularFile(f)) c = Models.GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Config.class);
        } catch (Exception e) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] config.json unreadable, using defaults: {}", e.toString());
        }
        if (c == null) c = new Config();
        c.apiIntervalMs = Math.max(1500, c.apiIntervalMs);
        c.save(dir);
        return c;
    }

    public void save(Path dir) {
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("config.json"), new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(this), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }
}
