package dev.profiler.live;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.profiler.PlayerProfilerMod;
import dev.profiler.core.Models;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.function.Consumer;

/**
 * Name lookups, strictly rate limited, on one daemon thread. Mojang first, playerdb.co when Mojang
 * refuses. Only UUIDs and names are sent, nothing else. HTTP 429, empty bodies, timeouts and errors
 * all mean UNKNOWN: they never count as "that name doesn't exist". Only an explicit 404 does, and
 * even then it's shown as "not found (as of date)", because a name can be free one day and taken the next.
 *
 * <p>Mojang removed name history in 2022, so an API can only give the CURRENT name of a UUID or the
 * current owner of a name. The history this mod shows is the one it builds itself from the tab list.
 */
public final class NameApi {
    public enum Status { FOUND, NOT_FOUND, UNKNOWN }

    /** Result of a lookup: for a UUID query, name is its current name; for a name query, uuid is its owner. */
    public record Result(Status status, String name, String uuid, String source, long time) {}

    private record Job(String key, Consumer<Result> done, boolean urgent) {}

    private static final long FOUND_TTL = 3 * 86_400_000L, NOT_FOUND_TTL = 86_400_000L, MAX_BACKOFF = 15 * 60_000L;

    private final Path cacheFile;
    private final Map<String, Result> cache = new ConcurrentHashMap<>();
    private final LinkedBlockingDeque<Job> queue = new LinkedBlockingDeque<>(200);
    private final HttpClient http;
    private final Config config;
    private volatile boolean running = true;
    private volatile long backoffUntil;
    private int failures;
    private boolean cacheDirty;

    public NameApi(Path dir, Config config) {
        this.config = config;
        this.cacheFile = dir.resolve("name-cache.json");
        try {
            if (Files.isRegularFile(cacheFile)) {
                JsonObject o = JsonParser.parseString(Files.readString(cacheFile, StandardCharsets.UTF_8)).getAsJsonObject();
                for (var e : o.entrySet()) {
                    Result r = Models.GSON.fromJson(e.getValue(), Result.class);
                    if (r != null && r.status() != Status.UNKNOWN) cache.put(e.getKey(), r);
                }
            }
        } catch (Exception e) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] name cache unreadable: {}", e.toString());
        }
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NORMAL).build();
        Thread t = new Thread(this::loop, "player-profiler-names");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    public int queued() { return queue.size(); }

    public long backoffSeconds() { return Math.max(0, (backoffUntil - System.currentTimeMillis()) / 1000); }

    /** Current name of a UUID. Cached results are returned right away (on the caller's thread). */
    public void currentName(UUID uuid, boolean urgent, Consumer<Result> done) { lookup("u:" + uuid, urgent, done); }

    /** Current owner of a name. */
    public void owner(String name, boolean urgent, Consumer<Result> done) { lookup("n:" + name.toLowerCase(Locale.ROOT), urgent, done); }

    private void lookup(String key, boolean urgent, Consumer<Result> done) {
        Result c = fresh(key);
        if (c != null) { done.accept(c); return; }
        if (!config.nameApi) { done.accept(new Result(Status.UNKNOWN, null, null, "disabled in config", System.currentTimeMillis())); return; }
        for (Job j : queue) if (j.key().equals(key)) return;   // already waiting
        Job j = new Job(key, done, urgent);
        boolean ok = urgent ? queue.offerFirst(j) : queue.offerLast(j);
        if (!ok) done.accept(new Result(Status.UNKNOWN, null, null, "queue full", System.currentTimeMillis()));
    }

    private Result fresh(String key) {
        Result r = cache.get(key);
        if (r == null) return null;
        long age = System.currentTimeMillis() - r.time();
        return age < (r.status() == Status.FOUND ? FOUND_TTL : NOT_FOUND_TTL) ? r : null;
    }

    private void loop() {
        long last = 0;
        while (running) {
            try {
                Job j = queue.takeFirst();
                long wait = Math.max(last + config.apiIntervalMs, backoffUntil) - System.currentTimeMillis();
                if (wait > 0) Thread.sleep(wait);
                Result r = fresh(j.key());
                if (r == null) {
                    r = fetch(j.key());
                    last = System.currentTimeMillis();
                    if (r.status() != Status.UNKNOWN) { cache.put(j.key(), r); cacheDirty = true; failures = 0; }
                }
                try { j.done().accept(r); } catch (Throwable t) { PlayerProfilerMod.LOG.warn("[Player Profiler] name callback failed", t); }
                if (cacheDirty && queue.isEmpty()) saveCache();
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                PlayerProfilerMod.LOG.warn("[Player Profiler] name lookup failed", t);
            }
        }
    }

    private Result fetch(String key) {
        boolean byUuid = key.startsWith("u:");
        String q = key.substring(2);
        // 1) Mojang
        String mojang = byUuid
            ? "https://api.minecraftservices.com/minecraft/profile/lookup/" + q.replace("-", "")
            : "https://api.mojang.com/users/profiles/minecraft/" + URLEncoder.encode(q, StandardCharsets.UTF_8);
        Http h = get(mojang);
        if (h.code == 200 && h.json != null && h.json.isJsonObject()) {
            JsonObject o = h.json.getAsJsonObject();
            String id = str(o, "id"), name = str(o, "name");
            if (id != null && name != null) return new Result(Status.FOUND, name, dashed(id), "Mojang", System.currentTimeMillis());
        }
        boolean mojangSays404 = h.code == 404 && h.body != null && !h.body.isBlank();
        // 2) playerdb.co (worked when Mojang was rate limiting)
        Http p = get("https://playerdb.co/api/player/minecraft/" + URLEncoder.encode(q, StandardCharsets.UTF_8));
        if (p.json != null && p.json.isJsonObject()) {
            JsonObject o = p.json.getAsJsonObject();
            String code = str(o, "code");
            if ("player.found".equals(code)) {
                try {
                    JsonObject pl = o.getAsJsonObject("data").getAsJsonObject("player");
                    String name = str(pl, "username"), id = str(pl, "id");
                    if (name != null && id != null) return new Result(Status.FOUND, name, dashed(id), "playerdb.co", System.currentTimeMillis());
                } catch (Exception ignored) {
                }
            }
            // playerdb says "minecraft.api_failure" when Mojang is down or limiting: that is not "not found"
            if (mojangSays404 && code != null && (code.equals("player.not_found") || code.equals("minecraft.invalid_username")))
                return new Result(Status.NOT_FOUND, byUuid ? null : q, byUuid ? q : null, "Mojang 404 + playerdb", System.currentTimeMillis());
        }
        if (mojangSays404)
            return new Result(Status.NOT_FOUND, byUuid ? null : q, byUuid ? q : null, "Mojang 404 (playerdb unsure)", System.currentTimeMillis());
        if (h.code == 429 || p.code == 429 || h.code < 0 || p.code < 0 || h.code >= 500) backoff();
        return new Result(Status.UNKNOWN, null, null, "Mojang " + h.code + ", playerdb " + p.code, System.currentTimeMillis());
    }

    private void backoff() {
        failures = Math.min(failures + 1, 10);
        long ms = Math.min(MAX_BACKOFF, 30_000L << (failures - 1));
        backoffUntil = System.currentTimeMillis() + ms;
    }

    private record Http(int code, String body, JsonElement json) {}

    private Http get(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("User-Agent", "player-profiler/0.1 (Minecraft mod)").header("Accept", "application/json").GET().build();
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
            String b = r.body();
            JsonElement j = null;
            if (b != null && !b.isBlank() && b.length() < 100_000) {
                try { j = JsonParser.parseString(b); } catch (Exception ignored) { }
            }
            return new Http(r.statusCode(), b, j);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Http(-1, null, null);
        } catch (Exception e) {
            return new Http(-1, null, null);
        }
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() || !e.isJsonPrimitive() ? null : e.getAsString();
    }

    static String dashed(String id) {
        if (id.length() == 32) return id.replaceFirst("(\\w{8})(\\w{4})(\\w{4})(\\w{4})(\\w{12})", "$1-$2-$3-$4-$5");
        return id;
    }

    private void saveCache() {
        try {
            Map<String, Result> copy = new HashMap<>(cache);
            if (copy.size() > 20000) return;
            Path tmp = cacheFile.resolveSibling("name-cache.json.tmp");
            Files.writeString(tmp, Models.GSON.toJson(copy), StandardCharsets.UTF_8);
            Files.move(tmp, cacheFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            cacheDirty = false;
        } catch (Exception e) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] could not save name cache: {}", e.toString());
        }
    }

    public void shutdown() {
        running = false;
        if (cacheDirty) saveCache();
    }
}
