package dev.profiler.trainer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.profiler.core.ChatStyle;
import dev.profiler.core.Lingo;
import dev.profiler.core.Models;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * One-off: fills the live profile store with everything older than the mod: the Murder Game round
 * recordings, real Flashback replays (any 1.21.x / 26.x version; the synthetic "Murder trial" ones are
 * skipped), and every game log (chat, players joining and leaving the plot you were on, your own
 * connected time). Only time before the mod's first live session is imported, so nothing is counted
 * twice. Backs the store up first and refuses to run twice (history-import.txt).
 *
 * <p>Run with the game closed: ./gradlew importHistory  (see build.gradle.kts for the inputs)
 */
final class HistoryImport {
    static final ZoneId ZONE = ZoneId.systemDefault();

    // ------------------------------------------------------------------------------------------ identity

    /** Who used which name when: name (lower case) -> uuid -> {first, last} seen. */
    static final class Ident {
        final Map<String, Map<String, long[]>> names = new HashMap<>();

        void add(String name, String uuid, long t) {
            if (name == null || uuid == null || name.isEmpty()) return;
            long[] w = names.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> new HashMap<>()).computeIfAbsent(uuid, k -> new long[]{t, t});
            w[0] = Math.min(w[0], t);
            w[1] = Math.max(w[1], t);
        }

        boolean known(String name) { return names.containsKey(name.toLowerCase(Locale.ROOT)); }

        /** The account that used this name closest to time t. */
        String resolve(String name, long t) {
            Map<String, long[]> m = names.get(name.toLowerCase(Locale.ROOT));
            if (m == null) return null;
            if (m.size() == 1) return m.keySet().iterator().next();
            String best = null;
            long bestD = Long.MAX_VALUE;
            for (var e : m.entrySet()) {
                long d = t < e.getValue()[0] ? e.getValue()[0] - t : t > e.getValue()[1] ? t - e.getValue()[1] : 0;
                if (d < bestD) { bestD = d; best = e.getKey(); }
            }
            return best;
        }
    }

    record Line(long t, String name, String msg) {}
    record NameAt(long t, String name) {}

    final ProfileStore store;
    final Models models;
    final Ident ident = new Ident();
    final long liveSince;
    /** The user's own account names over time ("Setting user" in each log) and the UUIDs behind them. */
    final List<NameAt> selfTimeline = new ArrayList<>();
    final Set<String> selfNames = new HashSet<>(), selfUuids = new HashSet<>();

    // collected, applied at the end
    final Map<String, List<long[]>> sessions = new HashMap<>();
    final Map<String, List<long[]>> sensDeltas = new HashMap<>();   // uuid -> {t, float bits}
    final List<long[]> selfSessions = new ArrayList<>();
    final List<Line> logChat = new ArrayList<>();
    final Map<String, List<PlayerProfile.ChatLine>> chat = new HashMap<>();
    final List<Object[]> joinLeave = new ArrayList<>();               // {t, name, joined?, ctxStart, ctxEnd}
    final Map<String, Integer> stats = new TreeMap<>();

    HistoryImport(ProfileStore store, Models models) { this(store, models, 0); }

    /** {@code cutoff} > 0: when the mod went live, from an earlier import (its sessions now reach back years). */
    HistoryImport(ProfileStore store, Models models, long cutoff) {
        this.store = store;
        this.models = models;
        long since = Long.MAX_VALUE;
        synchronized (store.self) { for (long[] s : store.self.sessions) since = Math.min(since, s[0]); }
        for (PlayerProfile p : store.all()) for (long[] s : p.sessions) since = Math.min(since, s[0]);
        this.liveSince = cutoff > 0 ? cutoff : since == Long.MAX_VALUE ? System.currentTimeMillis() : since;
        for (PlayerProfile p : store.all()) for (PlayerProfile.NameRecord r : p.names) { ident.add(r.name, p.uuid, r.first); ident.add(r.name, p.uuid, r.last); }
    }

    void count(String k, int n) { stats.merge(k, n, Integer::sum); }

    String selfNameAt(long t) {
        String best = null;
        for (NameAt n : selfTimeline) if (n.t <= t) best = n.name;
        return best;
    }

    /** Import your own accounts too, each as its own player (nothing ties them together). */
    boolean keepSelf;

    boolean skip(String name, String uuid) { return !keepSelf && isSelf(name, uuid); }

    boolean isSelf(String name, String uuid) {
        return uuid != null && selfUuids.contains(uuid) || name != null && selfNames.contains(name.toLowerCase(Locale.ROOT));
    }

    void addSession(String uuid, long a, long b) {
        b = Math.min(b, liveSince);
        if (b - a < 5000 || uuid == null) return;
        sessions.computeIfAbsent(uuid, k -> new ArrayList<>()).add(new long[]{a, b});
    }

    void addChat(String uuid, long t, String msg) {
        if (uuid == null || msg == null || msg.isBlank() || msg.length() > 300) return;
        chat.computeIfAbsent(uuid, k -> new ArrayList<>()).add(new PlayerProfile.ChatLine(t, msg));
    }

    /** When set, only these UUIDs are written (everyone else is read for context and thrown away). */
    Set<String> only;

    PlayerProfile prof(String uuid, long t) {
        if (only != null && !only.contains(uuid)) return new PlayerProfile(uuid, t);
        PlayerProfile p = store.getOrCreate(UUID.fromString(uuid), t);
        synchronized (p) {
            if (t < p.firstSeen) { p.firstSeen = t; p.dirty = true; }
        }
        return p;
    }

    // ------------------------------------------------------------------------------------------ logs

    static final Pattern FILE = Pattern.compile("(\\d{4})-(\\d\\d)-(\\d\\d)-(\\d+)\\.log\\.gz");
    static final Pattern LOG = Pattern.compile("^\\[(\\d\\d):(\\d\\d):(\\d\\d)\\] \\[([^\\]]*)\\]: (.*)$");
    static final Pattern USER = Pattern.compile("^Setting user: ([A-Za-z0-9_]{1,16})$");
    static final Pattern CONNECT = Pattern.compile("^Connecting to ([^,]+), \\d+$");
    static final Pattern JL = Pattern.compile("^(?:[+-] )?(?:\\[[^\\]]{1,40}\\] ?)?([A-Za-z0-9_]{3,16}) (joined|left)(?: the game)?[.!]?$");

    /** Reads every log once: self timeline, chat (speaker still a name), joins and leaves, contexts. */
    void readLogs(List<File> dirs) throws Exception {
        List<File> files = new ArrayList<>();
        for (File d : dirs) {
            File[] fs = d.listFiles((x, n) -> FILE.matcher(n).matches());
            if (fs != null) java.util.Collections.addAll(files, fs);
        }
        files.sort(Comparator.comparing(f -> key(f.getName())));
        Set<String> digests = new HashSet<>();
        Set<String> seenLines = new HashSet<>();
        for (File f : files) {
            byte[] raw = Files.readAllBytes(f.toPath());
            if (!digests.add(java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(raw)))) { count("logs: duplicate files skipped", 1); continue; }
            count("logs: files read", 1);
            Matcher fm = FILE.matcher(f.getName());
            fm.matches();
            long base = LocalDate.of(Integer.parseInt(fm.group(1)), Integer.parseInt(fm.group(2)), Integer.parseInt(fm.group(3))).atStartOfDay(ZONE).toInstant().toEpochMilli();
            long prevSec = -1, dayAdd = 0, last = 0, connStart = 0, ctxStart = 0;
            String user = null;
            List<Object[]> open = new ArrayList<>();   // join/leave of this context: {t, name, joined}
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new GZIPInputStream(new java.io.ByteArrayInputStream(raw)), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    Matcher m = LOG.matcher(line);
                    if (!m.matches()) continue;
                    long sec = Integer.parseInt(m.group(1)) * 3600L + Integer.parseInt(m.group(2)) * 60L + Integer.parseInt(m.group(3));
                    if (prevSec >= 0 && sec + 12 * 3600 < prevSec) dayAdd += 86_400_000L;
                    prevSec = sec;
                    long t = base + dayAdd + sec * 1000;
                    last = t;
                    String body = m.group(5);
                    Matcher um = USER.matcher(body);
                    if (um.matches()) {
                        user = um.group(1);
                        selfTimeline.add(new NameAt(t, user));
                        selfNames.add(user.toLowerCase(Locale.ROOT));
                        continue;
                    }
                    Matcher cm = CONNECT.matcher(body);
                    if (cm.matches() && !body.contains("Essential")) {
                        endContext(open, ctxStart, t);
                        connStart = t;
                        ctxStart = t;
                        continue;
                    }
                    if (body.startsWith("Client disconnected") || body.equals("Stopping!")) {
                        endContext(open, ctxStart, t);
                        connStart = 0;
                        ctxStart = 0;
                        continue;
                    }
                    int ci = body.indexOf("[CHAT] ");
                    if (ci < 0) continue;
                    String text = body.substring(ci + 7);
                    if (connStart > 0 && (text.startsWith("» Joined game: ") || text.startsWith("» Sending you to "))) {
                        endContext(open, ctxStart, t);   // a plot change resets the tab list: a new context
                        ctxStart = t;
                        continue;
                    }
                    if (text.length() > 600) continue;
                    if (!seenLines.add(t / 1000 + "|" + text)) continue;      // the same line in a copied profile's log
                    Matcher jm = JL.matcher(text);
                    if (jm.matches()) {
                        if (ctxStart > 0 && (user == null || !jm.group(1).equalsIgnoreCase(user))) open.add(new Object[]{t, jm.group(1), jm.group(2).equals("joined")});
                        continue;
                    }
                    if (text.indexOf(':') < 0 && text.indexOf('»') < 0 && text.indexOf('>') < 0) continue;
                    logChat.add(new Line(t, user, text));   // parsed once every source has taught us names
                }
            } catch (Exception e) {
                count("logs: unreadable (partly read)", 1);
            }
            endContext(open, ctxStart, last);
        }
        selfTimeline.sort(Comparator.comparingLong(NameAt::t));
    }

    private static String key(String n) {
        Matcher m = FILE.matcher(n);
        m.matches();
        return m.group(1) + m.group(2) + m.group(3) + String.format("%04d", Integer.parseInt(m.group(4)));
    }

    private void selfSpan(long a, long b) { if (b - a >= 5000 && a < liveSince) selfSessions.add(new long[]{a, Math.min(b, liveSince)}); }

    /** Joins and leaves seen in one context (one plot visit), turned into sessions once names resolve. */
    private void endContext(List<Object[]> events, long ctxStart, long ctxEnd) {
        if (ctxStart > 0) {
            selfSpan(ctxStart, ctxEnd);
            contexts.add(new long[]{ctxStart, ctxEnd, joinLeave.size(), joinLeave.size() + events.size()});
            for (Object[] e : events) joinLeave.add(new Object[]{e[0], e[1], e[2]});
        }
        events.clear();
    }

    /** {start, end, first event index, end event index} per plot visit. */
    final List<long[]> contexts = new ArrayList<>();

    void applyLogs() {
        // chat
        int ok = 0, unknown = 0;
        Set<String> unknownNames = new HashSet<>();
        for (Line l : logChat) {
            String[] sm = ChatStyle.parseChat(l.msg, ident::known);
            if (sm == null) {
                String[] any = ChatStyle.parseChat(l.msg, n -> true);
                if (any != null) { unknown++; unknownNames.add(any[0].toLowerCase(Locale.ROOT)); }
                continue;
            }
            if (!keepSelf && l.name != null && sm[0].equalsIgnoreCase(l.name)) continue;   // your own line
            String u = ident.resolve(sm[0], l.t);
            if (u == null || skip(sm[0], u)) continue;
            addChat(u, l.t, sm[1]);
            ok++;
        }
        count("logs: chat lines matched to an account", ok);
        count("logs: chat-like lines with no known speaker", unknown);
        count("logs: distinct speaker-like words not known", unknownNames.size());
        logChat.clear();
        // joins and leaves -> sessions, per plot visit: joined..left, joined..visit end, visit start..left
        int n = 0;
        for (long[] c : contexts) {
            Map<String, Long> openAt = new HashMap<>();
            for (int i = (int) c[2]; i < (int) c[3]; i++) {
                Object[] e = joinLeave.get(i);
                long t = (Long) e[0];
                String name = (String) e[1];
                if ((Boolean) e[2]) { openAt.putIfAbsent(name.toLowerCase(Locale.ROOT), t); continue; }
                Long from = openAt.remove(name.toLowerCase(Locale.ROOT));
                String u = ident.resolve(name, t);
                if (u != null && !skip(name, u)) { addSession(u, from != null ? from : c[0], t); n++; }
            }
            for (var e : openAt.entrySet()) {
                String u = ident.resolve(e.getKey(), e.getValue());
                if (u != null && !skip(e.getKey(), u)) { addSession(u, e.getValue(), c[1]); n++; }
            }
        }
        count("logs: sessions from joins/leaves", n);
    }

    // ------------------------------------------------------------------------------------------ replays

    void readReplays(List<File> files) {
        Set<String> done = new HashSet<>();
        for (File f : files) {
            String[] meta = ReplayReader.meta(f);
            if (meta[1] != null && meta[1].startsWith("Murder trial")) { count("replays: synthetic skipped", 1); continue; }
            if (meta[0] != null && !done.add(meta[0])) { count("replays: duplicate copies skipped", 1); continue; }
            ReplayReader r;
            try {
                r = ReplayReader.read(f);
            } catch (Exception e) {
                System.err.println("replay unreadable: " + f + ": " + e);
                count("replays: unreadable", 1);
                continue;
            }
            if (r.t0 <= 0) { count("replays: no start time", 1); continue; }
            count("replays: read", 1);
            String self = selfNameAt(r.t0);
            // some servers send rotations rounded to 1/256 of a turn: no sensitivity in those (they read as 177%)
            int all = 0, grid = 0;
            for (ReplayReader.P p : r.players.values()) for (float[] x : p.sync) {
                all++;
                double k = x[1] * 256.0 / 360.0;
                if (Math.abs(k - Math.rint(k)) < 1e-3) grid++;
            }
            boolean coarse = all > 0 && grid > 0.5 * all;
            if (coarse) count("replays: rotations rounded to 1/256 turn (no sensitivity)", 1);
            int people = 0;
            for (ReplayReader.P p : r.players.values()) {
                if (p.uuid.version() != 4 || p.name == null || p.sessions.isEmpty()) continue;
                String u = p.uuid.toString();
                long first = r.t0 + p.sessions.get(0)[0] * 50, last = r.t0 + p.sessions.get(p.sessions.size() - 1)[1] * 50;
                ident.add(p.name, u, first);
                ident.add(p.name, u, last);
                if (p.name.equalsIgnoreCase(self) || isSelf(p.name, null)) { selfUuids.add(u); if (!keepSelf) continue; }
                if (first >= liveSince) continue;
                people++;
                PlayerProfile prof = prof(u, first);
                store.noteName(prof, p.name, first, "seen");
                store.noteName(prof, p.name, Math.min(last, liveSince), "seen");
                for (String s : p.skins) prof.addSkin(s);
                for (long[] s : p.sessions) {
                    long a = r.t0 + s[0] * 50, b = r.t0 + s[1] * 50;
                    addSession(u, a, b);
                    List<Integer> lat = new ArrayList<>();
                    for (int[] x : p.latency) if (x[0] >= s[0] && x[0] <= s[1]) lat.add(x[1]);
                    if (lat.size() >= 2 && a < liveSince) prof.addPing(a, lat);
                }
                List<long[]> sd = sensDeltas.computeIfAbsent(u, k -> new ArrayList<>());
                for (int i = 1; i < (coarse ? 0 : p.sync.size()); i++) {
                    float[] x = p.sync.get(i - 1), y = p.sync.get(i);
                    if (y[2] - x[2] > 600) continue;                   // 30 s, as live
                    long t = r.t0 + (long) y[2] * 50;
                    if (t >= liveSince) continue;
                    float dp = dev.profiler.core.Sensitivity.pitchDelta(x[1], y[1]);
                    float dy = dev.profiler.core.Sensitivity.yawDelta(x[0], y[0]);
                    if (Float.isFinite(dp)) sd.add(new long[]{t, Float.floatToIntBits(dp)});
                    if (Float.isFinite(dy)) sd.add(new long[]{t, Float.floatToIntBits(dy)});
                }
            }
            count("replays: player appearances", people);
            System.out.printf("  replay %-42s %s %3d players, sync id %s%s%n", f.getName(), java.time.Instant.ofEpochMilli(r.t0).atZone(ZONE).toLocalDate(),
                people, r.syncId < 0 ? "-" : String.format("0x%x", r.syncId), coarse ? " (rounded rotations)" : "");
        }
    }

    // ------------------------------------------------------------------------------------------ rounds

    /** Murder Game rounds recorded live: who played (tab-list time), chat, hits; movement via V2Corpus. */
    void readRounds(File v2) throws Exception {
        File[] folders = v2.listFiles(File::isDirectory);
        if (folders == null) return;
        if (folders == null) return;
        java.util.Arrays.sort(folders);
        Map<String, List<long[]>> roundSpans = new HashMap<>();
        for (File f : folders) {
            File meta = new File(f, "meta.json"), evf = new File(f, "events.jsonl.gz");
            if (!meta.isFile() || !evf.isFile()) continue;
            JsonObject m = JsonParser.parseString(Files.readString(meta.toPath(), StandardCharsets.UTF_8)).getAsJsonObject();
            if (!"live".equals(str(m, "source")) || str(m, "startedAt") == null) continue;
            long t0 = LocalDateTime.parse(str(m, "startedAt")).atZone(ZONE).toInstant().toEpochMilli();
            int dur = m.has("durationTicks") && !m.get("durationTicks").isJsonNull() ? m.get("durationTicks").getAsInt() : 0;
            long tEnd = t0 + dur * 50L;
            String self = str(m, "self");
            if (self != null) selfNames.add(self.toLowerCase(Locale.ROOT));
            Map<String, String> uuidOf = new HashMap<>();
            Map<String, Long> from = new HashMap<>(), to = new HashMap<>();
            List<Object[]> chatEv = new ArrayList<>(), hits = new ArrayList<>();
            try (BufferedReader r = V2Corpus.gz(evf)) {
                String line;
                while ((line = r.readLine()) != null) {
                    boolean pi = line.contains("\"e\":\"player_info\""), lob = line.contains("\"e\":\"lobby\""), lv = line.contains("\"e\":\"player_leave\""),
                        dm = line.contains("\"e\":\"damage\""), ch = line.contains("\"e\":\"chat\"") && line.contains("⏵ ");
                    if (!(pi || lob || lv || dm || ch)) continue;
                    JsonObject e = JsonParser.parseString(line).getAsJsonObject();
                    long t = t0 + e.get("t").getAsInt() * 50L;
                    if (pi) {
                        String n = str(e, "name"), u = str(e, "uuid");
                        if (n != null && u != null && UUID.fromString(u).version() == 4) {
                            uuidOf.put(n, u);
                            ident.add(n, u, t0);
                            if (n.equalsIgnoreCase(self)) selfUuids.add(u);
                            JsonElement listed = e.get("listed");
                            if (listed == null || listed.isJsonNull() || listed.getAsBoolean()) from.merge(n, Math.max(t, t0), Math::min);
                        }
                    } else if (lob) {
                        for (JsonElement p : e.getAsJsonArray("players")) {
                            String n = str(p.getAsJsonObject(), "name");
                            if (n != null) from.merge(n, t0, Math::min);
                        }
                    } else if (lv) {
                        for (JsonElement u : e.getAsJsonArray("uuids")) {
                            for (var x : uuidOf.entrySet()) if (x.getValue().equals(u.getAsString())) to.merge(x.getKey(), t, Math::min);
                        }
                    } else if (dm) {
                        String c = str(e, "cause"), v = str(e, "victim");
                        if (c != null && v != null && !c.startsWith("#") && !v.startsWith("#") && !c.equals(v)) hits.add(new Object[]{t, c, v});
                    } else {
                        String text = str(e, "text");
                        if (text == null) continue;
                        String rest = text.substring(text.indexOf("⏵ ") + 2);
                        int colon = rest.indexOf(": ");
                        if (colon >= 3 && colon <= 16 && rest.substring(0, colon).matches("[A-Za-z0-9_]+"))
                            chatEv.add(new Object[]{t, rest.substring(0, colon), rest.substring(colon + 2)});
                    }
                }
            }
            if (t0 >= liveSince) { count("rounds: after the mod started (skipped)", 1); continue; }
            count("rounds: read", 1);
            for (var e : from.entrySet()) {
                String n = e.getKey();
                String u = uuidOf.getOrDefault(n, ident.resolve(n, t0));
                if (u == null || skip(n, u)) continue;
                roundSpans.computeIfAbsent(u, k -> new ArrayList<>()).add(new long[]{e.getValue(), to.getOrDefault(n, tEnd)});
                PlayerProfile p = prof(u, t0);
                store.noteName(p, n, t0, "seen");
            }
            for (Object[] c : chatEv) {
                String n = (String) c[1];
                String u = uuidOf.getOrDefault(n, ident.resolve(n, t0));
                if (u != null && !skip(n, u)) addChat(u, (Long) c[0], (String) c[2]);
            }
            for (Object[] h : hits) {
                String a = uuidOf.getOrDefault((String) h[1], ident.resolve((String) h[1], t0)), v = uuidOf.getOrDefault((String) h[2], ident.resolve((String) h[2], t0));
                if (a == null || v == null) continue;
                if (!skip((String) h[1], a)) prof(a, t0).hitDealt(v);
                if (!skip((String) h[2], v)) prof(v, t0).hitTaken(a);
                count("rounds: hits", 1);
            }
        }
        // a player stays in the tab list between back-to-back rounds: join spans under 150 s apart
        for (var e : roundSpans.entrySet()) {
            List<long[]> l = e.getValue();
            l.sort(Comparator.comparingLong(x -> x[0]));
            long a = l.get(0)[0], b = l.get(0)[1];
            for (int i = 1; i < l.size(); i++) {
                if (l.get(i)[0] - b <= 150_000) b = Math.max(b, l.get(i)[1]);
                else { addSession(e.getKey(), a, b); a = l.get(i)[0]; b = l.get(i)[1]; }
            }
            addSession(e.getKey(), a, b);
        }
    }

    /** Movement windows, key habits and time visible: the same features the mod computes live. */
    void readMovement(File v2) throws Exception {
        V2Corpus c = V2Corpus.read(v2);
        Map<String, Long> roundT = new HashMap<>();
        int win = 0;
        for (V2Corpus.Win w : c.windows) {
            long t = roundT.computeIfAbsent(w.round(), HistoryImport::roundTime);
            if (t <= 0 || t >= liveSince) continue;
            String u = ident.resolve(w.name(), t);
            if (u == null || skip(w.name(), u)) continue;
            prof(u, t).addWindow(w.f());
            win++;
        }
        int pr = 0;
        for (V2Corpus.PlayerRound p : c.playerRounds.values()) {
            long t = roundT.computeIfAbsent(p.round, HistoryImport::roundTime);
            if (t <= 0 || t >= liveSince) continue;
            String u = ident.resolve(p.name, t);
            if (u == null || skip(p.name, u)) continue;
            PlayerProfile prof = prof(u, t);
            synchronized (prof) {
                for (int i = 0; i < prof.habits.length && i < p.habits.length; i++) prof.habits[i] += p.habits[i];
                prof.dirty = true;
            }
            prof.addVisible(p.visibleTicks / 20.0);
            pr++;
        }
        count("rounds: movement windows", win);
        count("rounds: player-rounds with habits", pr);
    }

    static long roundTime(String rid) {
        try {
            return LocalDateTime.parse(rid.substring(0, 19).replaceFirst("T(\\d\\d)-(\\d\\d)-(\\d\\d)", "T$1:$2:$3")).atZone(ZONE).toInstant().toEpochMilli();
        } catch (Exception e) {
            return -1;
        }
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    // ------------------------------------------------------------------------------------------ apply

    void finish() {
        // keepSelf: your connected time is each account's own presence (the name you were logged in as)
        if (keepSelf) {
            int n = 0;
            for (long[] s : selfSessions) {
                String name = selfNameAt(s[0]);
                String u = name == null ? null : ident.resolve(name, s[0]);
                if (u == null) continue;
                PlayerProfile p = prof(u, s[0]);
                store.noteName(p, name, s[0], "log");
                store.noteName(p, name, Math.min(s[1], liveSince), "log");
                addSession(u, s[0], s[1]);
                n++;
            }
            count("self: account sessions added", n);
        }
        // chat: every line goes in the message list; lines from before the mod also feed the chat style
        Set<String> names = new HashSet<>(ident.names.keySet());
        var vocab = models.chat == null ? null : models.chat.vocab;
        int lines = 0, styled = 0;
        for (var e : chat.entrySet()) {
            List<PlayerProfile.ChatLine> ls = e.getValue();
            ls.sort(Comparator.comparingLong(c -> c.t));
            List<PlayerProfile.ChatLine> uniq = new ArrayList<>();
            for (PlayerProfile.ChatLine c : ls) {
                boolean dup = false;
                for (int i = uniq.size() - 1; i >= 0 && c.t - uniq.get(i).t <= 3000; i--) if (uniq.get(i).m.equals(c.m)) { dup = true; break; }
                if (!dup) uniq.add(c);
            }
            PlayerProfile p = prof(e.getKey(), uniq.get(0).t);
            lines += p.addLines(uniq);
            long prev = -1;
            for (PlayerProfile.ChatLine c : uniq) {
                if (c.t >= liveSince) break;
                double gap = prev < 0 ? -1 : (c.t - prev) / 1000.0;
                prev = c.t;
                List<String> ws = ChatStyle.words(c.m), rare = new ArrayList<>();
                if (vocab != null) for (String w : ws) if (!names.contains(w) && ChatStyle.isCandidateRare(w, vocab, names)) rare.add(w);
                p.addChat(c.m, gap, rare, Lingo.markers(c.m, ws, vocab));
                styled++;
            }
            synchronized (p) { if (uniq.get(uniq.size() - 1).t > p.lastSeen) { p.lastSeen = uniq.get(uniq.size() - 1).t; p.dirty = true; } }
        }
        count("chat: new messages kept", lines);
        count("chat: messages added to chat style", styled);
        // sessions: merged with what the mod recorded (overlaps and gaps under 20 s join up)
        int sess = 0;
        for (var e : sessions.entrySet()) {
            PlayerProfile p = prof(e.getKey(), e.getValue().get(0)[0]);
            synchronized (p) {
                List<long[]> all = new ArrayList<>(p.sessions);
                all.addAll(e.getValue());
                all.sort(Comparator.comparingLong(x -> x[0]));
                List<long[]> out = new ArrayList<>();
                for (long[] s : all) {
                    long[] l = out.isEmpty() ? null : out.get(out.size() - 1);
                    if (l != null && s[0] - l[1] < 20_000) l[1] = Math.max(l[1], s[1]);
                    else out.add(s.clone());
                }
                while (out.size() > PlayerProfile.MAX_SESSIONS) out.remove(0);
                double sec = 0;
                for (long[] s : out) sec += (s[1] - s[0]) / 1000.0;
                sess += out.size() - p.sessions.size();
                p.sessions = out;
                p.presenceSeconds = sec;
                if (!out.isEmpty()) {
                    p.firstSeen = Math.min(p.firstSeen, out.get(0)[0]);
                    p.lastSeen = Math.max(p.lastSeen, out.get(out.size() - 1)[1]);
                }
                p.ping.sort(Comparator.comparingLong(x -> x.t));
                p.dirty = true;
            }
        }
        count("sessions: added (after merging)", sess);
        // sensitivity: older sittings slot in before the live ones
        int deltas = 0;
        for (var e : sensDeltas.entrySet()) {
            List<long[]> d = e.getValue();
            if (d.size() < 20) continue;
            d.sort(Comparator.comparingLong(x -> x[0]));
            PlayerProfile p = prof(e.getKey(), d.get(0)[0]);
            synchronized (p) {
                List<PlayerProfile.SensSeg> made = new ArrayList<>();
                PlayerProfile.SensSeg s = null;
                for (long[] x : d) {
                    if (s == null || x[0] - s.to > PlayerProfile.SEG_GAP_MS || s.n >= PlayerProfile.MAX_SEG_DELTAS) {
                        s = new PlayerProfile.SensSeg();
                        s.from = x[0];
                        s.d = new float[PlayerProfile.MAX_SEG_DELTAS];
                        made.add(s);
                    }
                    s.d[s.n++] = Float.intBitsToFloat((int) x[1]);
                    s.to = x[0];
                }
                for (PlayerProfile.SensSeg m : made) m.d = java.util.Arrays.copyOf(m.d, m.n);
                List<PlayerProfile.SensSeg> all = new ArrayList<>(made);
                all.addAll(p.sensSegs);
                all.sort(Comparator.comparingLong(x -> x.from));
                while (all.size() > PlayerProfile.MAX_SEGS) all.remove(0);
                p.sensSegs = all;
                p.sensTotal += d.size();
                p.dirty = true;
            }
            deltas += d.size();
        }
        count("sensitivity: rotation steps added", deltas);
        // your own connected time (what the alt scorer measures "expected overlaps" against)
        if (!keepSelf) synchronized (store.self) {
            List<long[]> all = new ArrayList<>(store.self.sessions);
            all.addAll(selfSessions);
            all.sort(Comparator.comparingLong(x -> x[0]));
            List<long[]> out = new ArrayList<>();
            for (long[] s : all) {
                long[] l = out.isEmpty() ? null : out.get(out.size() - 1);
                if (l != null && s[0] < l[1]) l[1] = Math.max(l[1], s[1]);   // overlapping only: keep plot changes as edges
                else out.add(s.clone());
            }
            while (out.size() > 5000) out.remove(0);
            store.self.sessions = out;
            store.self.dirty = true;
        }
        if (!keepSelf) count("self: connected spans", selfSessions.size());
    }

    // ------------------------------------------------------------------------------------------ main

    /**
     * args: storeDir, v2Dir, replay files/dirs (;-separated), log dirs (;-separated), [force], [your names,],
     * [only uuids,], [aliases name=uuid,], [inbox]. With "inbox" nothing in the store is written: changed
     * profiles go to inbox/ and the running game loads them within seconds.
     */
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        File v2 = new File(args[1]);
        List<File> replays = new ArrayList<>(), logDirs = new ArrayList<>();
        for (String x : args[2].split(";")) if (!x.isBlank()) collectReplays(new File(x.trim()), replays);
        for (String x : args[3].split(";")) if (!x.isBlank() && new File(x.trim()).isDirectory()) logDirs.add(new File(x.trim()));
        boolean force = args.length > 4 && args[4].equals("force");
        boolean inbox = args.length > 8 && args[8].equals("inbox");
        boolean keepSelf = args.length > 9 && args[9].equals("keepself");
        Path marker = dir.resolve("history-import.txt");
        if (Files.exists(marker) && !force) {
            System.out.println("Already imported (" + marker + "). Restore the backup and delete the marker to run again.");
            return;
        }
        Path backup = inbox ? null : dir.resolveSibling(dir.getFileName() + "-backup-" + LocalDateTime.now().toString().replace(':', '-').substring(0, 19));
        if (backup != null) { copyTree(dir, backup); System.out.println("backup: " + backup); }

        ProfileStore store = new ProfileStore(dir);
        store.loadAll();
        long cutoff = 0;
        if (Files.exists(marker)) {
            var m = java.util.regex.Pattern.compile("\\(data before ([^\\[)]+)").matcher(Files.readString(marker, StandardCharsets.UTF_8));
            if (m.find()) cutoff = java.time.OffsetDateTime.parse(m.group(1)).toInstant().toEpochMilli();
        }
        Map<String, Long> base = new HashMap<>();
        for (PlayerProfile p : store.all()) base.put(p.uuid, p.lastSeen);
        // your accounts were never recorded live before, so their history is read right up to now
        HistoryImport h = new HistoryImport(store, Models.fromResources(), keepSelf ? System.currentTimeMillis() : cutoff);
        h.keepSelf = keepSelf;
        if (args.length > 6 && !args[6].isBlank()) { h.only = new HashSet<>(); for (String x : args[6].split(",")) if (!x.isBlank()) h.only.add(x.trim()); }
        // names an account used that nothing stored ties to it (an old name found on a name-history site)
        Map<String, String> aliases = new HashMap<>();
        if (args.length > 7) for (String x : args[7].split(",")) {
            int e = x.indexOf('=');
            if (e > 0) { aliases.put(x.substring(0, e).trim(), x.substring(e + 1).trim()); h.ident.add(x.substring(0, e).trim(), x.substring(e + 1).trim(), 0); }
        }
        // your account names, for a run without logs (logs are where they are normally learned)
        if (args.length > 5) for (String x : args[5].split(",")) if (!x.isBlank()) h.selfNames.add(x.trim().toLowerCase(Locale.ROOT));
        System.out.println("profiles " + store.size() + ", live data since " + java.time.Instant.ofEpochMilli(h.liveSince).atZone(ZONE));
        long t = System.currentTimeMillis();
        System.out.println("logs: " + logDirs.size() + " folders");
        h.readLogs(logDirs);
        System.out.println("replays: " + replays.size() + " files");
        h.readReplays(replays);
        System.out.println("rounds: " + v2);
        h.readRounds(v2);
        h.readMovement(v2);
        h.applyLogs();
        h.finish();
        for (var e : aliases.entrySet()) {
            long a = Long.MAX_VALUE, b = 0;
            for (Object[] j : h.joinLeave) if (((String) j[1]).equalsIgnoreCase(e.getKey())) { a = Math.min(a, (Long) j[0]); b = Math.max(b, (Long) j[0]); }
            if (a == Long.MAX_VALUE) { System.out.println("alias " + e.getKey() + ": never in the logs"); continue; }
            PlayerProfile p = h.prof(e.getValue(), a);
            store.noteName(p, e.getKey(), a, "log");
            store.noteName(p, e.getKey(), b, "log");
            synchronized (p) { p.dirty = true; }
            System.out.println("alias " + e.getKey() + " -> " + e.getValue() + ": " + java.time.Instant.ofEpochMilli(a).atZone(ZONE).toLocalDate() + " .. " + java.time.Instant.ofEpochMilli(b).atZone(ZONE).toLocalDate());
        }
        int saved = inbox ? toInbox(store, dir, base, h.only) : store.saveDirty();
        h.count("profiles saved", saved);
        h.count("profiles now", store.size());
        System.out.println("your accounts (skipped): " + h.selfNames + " " + h.selfUuids);
        StringBuilder sb = new StringBuilder("history import " + LocalDateTime.now() + " (data before " + java.time.Instant.ofEpochMilli(h.liveSince).atZone(ZONE) + ")\n");
        h.stats.forEach((k, v) -> sb.append(String.format("  %-55s %d%n", k, v)));
        sb.append(inbox ? "  sent to the running game's inbox\n" : "  backup: " + backup + "\n");
        Files.writeString(marker, sb.toString(), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        System.out.print(sb);
        System.out.println("took " + (System.currentTimeMillis() - t) / 1000 + " s");
    }

    /** Writes changed profiles to inbox/ with the lastSeen they were built from, for the running game. */
    static int toInbox(ProfileStore store, Path dir, Map<String, Long> base, Set<String> only) throws Exception {
        Path in = dir.resolve("inbox");
        Files.createDirectories(in);
        int n = 0;
        for (PlayerProfile p : store.all()) {
            if (!p.dirty || only != null && !only.contains(p.uuid)) continue;
            com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(p.toJson()).getAsJsonObject();
            o.addProperty("inboxBase", base.getOrDefault(p.uuid, 0L));
            Path tmp = in.resolve(p.uuid + ".json.tmp");
            Files.writeString(tmp, o.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, in.resolve(p.uuid + ".json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            n++;
        }
        return n;
    }

    static void collectReplays(File f, List<File> out) {
        if (f.isFile() && f.getName().endsWith(".zip")) { out.add(f); return; }
        if (!f.isDirectory()) return;
        if (new File(f, "metadata.json").isFile()) { out.add(f); return; }   // an unsaved recording folder
        File[] fs = f.listFiles();
        if (fs == null) return;
        java.util.Arrays.sort(fs);
        for (File x : fs) collectReplays(x, out);
    }

    static void copyTree(Path from, Path to) throws Exception {
        try (var s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path q = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(q);
                else Files.copy(p, q);
            }
        }
    }
}
