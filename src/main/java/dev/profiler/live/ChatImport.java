package dev.profiler.live;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.core.ChatStyle;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * One time: reads chat from the game's older logs (logs/*.log.gz) into the players already profiled, so
 * their message history goes back further than this mod. Only names that belong to exactly one stored
 * profile are used; your own messages are skipped. Runs on the IO thread after loading.
 */
public final class ChatImport {
    private ChatImport() {}

    private static final String MARKER = "chat-import.txt";
    private static final Pattern FILE = Pattern.compile("(\\d{4})-(\\d\\d)-(\\d\\d)-(\\d+)\\.log\\.gz");
    private static final Pattern LINE = Pattern.compile("^\\[(\\d\\d):(\\d\\d):(\\d\\d)\\] \\[[^\\]]*\\]: (?:\\[System\\] )?\\[CHAT\\] (.*)$");

    public static void runOnce(ProfileStore store, Path dir, Path logs, String selfName) {
        Path marker = dir.resolve(MARKER);
        if (Files.exists(marker) || !Files.isDirectory(logs)) return;
        long cutoff = System.currentTimeMillis();
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(logs, "*.log.gz")) {
            for (Path p : ds) if (FILE.matcher(p.getFileName().toString()).matches()) files.add(p);
        } catch (Exception e) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] chat import: can't list logs: {}", e.toString());
            return;
        }
        files.sort((a, b) -> {
            Matcher x = FILE.matcher(a.getFileName().toString()), y = FILE.matcher(b.getFileName().toString());
            x.matches();
            y.matches();
            int k = (x.group(1) + x.group(2) + x.group(3)).compareTo(y.group(1) + y.group(2) + y.group(3));
            return k != 0 ? k : Integer.compare(Integer.parseInt(x.group(4)), Integer.parseInt(y.group(4)));
        });
        String self = selfName == null ? "" : selfName.toLowerCase(Locale.ROOT);
        Map<String, PlayerProfile> cache = new HashMap<>();
        Map<PlayerProfile, List<PlayerProfile.ChatLine>> found = new HashMap<>();
        Set<String> seen = new HashSet<>();
        int read = 0, matched = 0;
        for (Path f : files) {
            Matcher fm = FILE.matcher(f.getFileName().toString());
            fm.matches();
            long base = LocalDate.of(Integer.parseInt(fm.group(1)), Integer.parseInt(fm.group(2)), Integer.parseInt(fm.group(3)))
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
            long prevSec = -1, dayAdd = 0;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(f)), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.indexOf("[CHAT]") < 0) continue;
                    Matcher m = LINE.matcher(line);
                    if (!m.matches()) continue;
                    long sec = Integer.parseInt(m.group(1)) * 3600L + Integer.parseInt(m.group(2)) * 60L + Integer.parseInt(m.group(3));
                    if (prevSec >= 0 && sec + 12 * 3600 < prevSec) dayAdd += 86_400_000L;   // the session ran past midnight
                    prevSec = sec;
                    long t = base + dayAdd + sec * 1000;
                    if (t >= cutoff) continue;
                    String text = m.group(4);
                    if (text.length() > 600) continue;
                    read++;
                    String[] sm = ChatStyle.parseChat(text, n -> profileFor(store, cache, n) != null);
                    if (sm == null || sm[0].toLowerCase(Locale.ROOT).equals(self)) continue;
                    String msg = sm[1];
                    if (msg.isBlank() || msg.length() > 300) continue;
                    if (!seen.add(t + "|" + sm[0] + "|" + msg)) continue;   // the same line logged twice
                    PlayerProfile p = profileFor(store, cache, sm[0]);
                    found.computeIfAbsent(p, k -> new ArrayList<>()).add(new PlayerProfile.ChatLine(t, msg));
                    matched++;
                }
            } catch (Exception e) {
                PlayerProfilerMod.LOG.warn("[Player Profiler] chat import: skipping {}: {}", f.getFileName(), e.toString());
            }
        }
        int added = 0;
        for (var e : found.entrySet()) added += e.getKey().addLines(e.getValue());
        try {
            Files.writeString(marker, "imported " + added + " messages for " + found.size() + " players from " + files.size()
                + " logs (chat lines read " + read + ", matched " + matched + "), up to " + cutoff + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] chat import: can't write marker: {}", e.toString());
        }
        PlayerProfilerMod.LOG.info("[Player Profiler] imported {} chat messages for {} players from {} old logs", added, found.size(), files.size());
    }

    private static PlayerProfile profileFor(ProfileStore store, Map<String, PlayerProfile> cache, String name) {
        String k = name.toLowerCase(Locale.ROOT);
        if (cache.containsKey(k)) return cache.get(k);
        List<PlayerProfile> ps = store.byName(name);
        PlayerProfile p = ps.size() == 1 ? ps.get(0) : null;
        cache.put(k, p);
        return p;
    }
}
