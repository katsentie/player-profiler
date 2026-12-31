package dev.profiler.trainer;

import dev.profiler.core.ChatStyle;

import java.io.BufferedReader;
import java.io.File;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Player chat from the game logs (logs/*.log.gz, "[CHAT]" lines), by speaker name, oldest first. */
final class LogChat {
    record Msg(long ts, String text) {}

    final Map<String, List<Msg>> byName = new HashMap<>();
    int lines, files;

    private static final Pattern LINE = Pattern.compile("^\\[(\\d\\d):(\\d\\d):(\\d\\d)\\] \\[[^\\]]*\\]: (?:\\[System\\] )?\\[CHAT\\] (.*)$");
    private static final Pattern MURDER = Pattern.compile("⏵ ([A-Za-z0-9_]{3,16}): ");
    private static final Pattern PLOT = Pattern.compile("» (?:\\[[^\\]]{1,8}\\])?([A-Za-z0-9_]{3,16}): ");

    static LogChat read(File dir, Set<String> extraNames) throws Exception {
        LogChat c = new LogChat();
        File[] fs = dir.listFiles((d, n) -> n.matches("\\d{4}-\\d\\d-\\d\\d-\\d+\\.log\\.gz"));
        if (fs == null) return c;
        java.util.Arrays.sort(fs, (a, b) -> {
            String[] x = a.getName().split("-"), y = b.getName().split("-");
            int k = (x[0] + x[1] + x[2]).compareTo(y[0] + y[1] + y[2]);
            return k != 0 ? k : Integer.compare(Integer.parseInt(x[3].split("\\.")[0]), Integer.parseInt(y[3].split("\\.")[0]));
        });
        // Pass 1: names. Murder chat and plot chat forms are unambiguous; global chat needs a known name.
        List<String[]> raw = new ArrayList<>();   // [epochMs, text]
        Set<String> names = new HashSet<>(extraNames);
        for (File f : fs) {
            String[] p = f.getName().split("-");
            LocalDate day = LocalDate.of(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
            long base = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
            long prevSec = -1, dayAdd = 0;
            try (BufferedReader r = V2Corpus.gz(f)) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.indexOf("[CHAT]") < 0) continue;
                    Matcher m = LINE.matcher(line);
                    if (!m.matches()) continue;
                    long sec = Integer.parseInt(m.group(1)) * 3600L + Integer.parseInt(m.group(2)) * 60L + Integer.parseInt(m.group(3));
                    if (prevSec >= 0 && sec + 12 * 3600 < prevSec) dayAdd += 86_400_000L;
                    prevSec = sec;
                    String text = m.group(4);
                    raw.add(new String[]{String.valueOf(base + dayAdd + sec * 1000), text});
                    Matcher a = MURDER.matcher(text);
                    if (a.find()) names.add(a.group(1));
                    Matcher b = PLOT.matcher(text);
                    if (b.find()) names.add(b.group(1));
                    c.lines++;
                }
            }
            c.files++;
        }
        Set<String> seen = new HashSet<>();
        for (String[] x : raw) {
            String[] sm = ChatStyle.parseChat(x[1], names::contains);
            if (sm == null) continue;
            // the same line logged twice (two clients, or a re-sent message) counts once
            if (!seen.add(x[0] + "|" + sm[0] + "|" + sm[1])) continue;
            c.byName.computeIfAbsent(sm[0], k -> new ArrayList<>()).add(new Msg(Long.parseLong(x[0]), sm[1]));
        }
        return c;
    }
}
