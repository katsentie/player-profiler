package dev.profiler.trainer;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads a Flashback replay of any 1.21.x / 26.x version for the history import: who was in the tab list
 * and when, their ping, skins, and exact sync rotations (sensitivity). Packet ids differ between versions,
 * so they are found from the packets' shapes: player_info_update parses cleanly with valid names,
 * player_info_remove is a list of known player UUIDs, entity_position_sync is (entity id + 57 bytes) about
 * a player entity. add_entity is 0x01 in every version read here.
 */
final class ReplayReader {
    static final class P {
        UUID uuid;
        String name;
        final List<int[]> ev = new ArrayList<>();             // {tick, 1 listed / 0 unlisted}
        final List<long[]> sessions = new ArrayList<>();      // {fromTick, toTick}, built at the end
        final List<int[]> latency = new ArrayList<>();        // {tick, ms}
        final List<float[]> sync = new ArrayList<>();         // {yaw, pitch, tick}
        final Set<String> skins = new HashSet<>();
    }

    final Map<UUID, P> players = new HashMap<>();
    final String file;
    String recordingUuid, recordingName, version;
    int protocol, tick, durationTicks;
    long t0;                                                   // epoch ms of tick 0
    int infoId = -1, syncId = -1, removeId = -1;
    boolean synthetic;

    private final Map<Integer, UUID> eids = new HashMap<>();
    // detection state
    String firstBad, why;
    private int entryAt, entryIx, prevAt;
    private final Map<Integer, int[]> infoTry = new HashMap<>();     // id -> {ok, bad}
    private final Map<Integer, List<Object[]>> infoHeld = new HashMap<>();   // id -> [{tick, payload}] until decided
    private final Map<Integer, int[]> syncTry = new HashMap<>();     // id -> {player hits, shape misses}
    private final Map<Integer, List<Object[]>> removeCand = new HashMap<>();   // id -> [{tick, uuids}]
    private final Set<Integer> removeBad = new HashSet<>();

    private ReplayReader(String file) { this.file = file; }

    private static final Pattern NAME_TIME = Pattern.compile("(\\d{4}-\\d\\d-\\d\\d)T(\\d\\d)[:_-](\\d\\d)[:_-](\\d\\d)");

    /** Reads only metadata (cheap): for skipping synthetic and duplicate recordings. */
    static String[] meta(File src) {
        try {
            String js = metaJson(src);
            if (js == null) return new String[]{null, null};
            var o = com.google.gson.JsonParser.parseString(js).getAsJsonObject();
            return new String[]{o.has("uuid") ? o.get("uuid").getAsString() : null, o.has("name") ? o.get("name").getAsString() : null};
        } catch (Exception e) {
            return new String[]{null, null};
        }
    }

    private static String metaJson(File src) throws Exception {
        if (src.isDirectory()) {
            File m = new File(src, "metadata.json");
            return m.isFile() ? java.nio.file.Files.readString(m.toPath()) : null;
        }
        try (ZipFile z = new ZipFile(src)) {
            ZipEntry e = z.getEntry("metadata.json");
            return e == null ? null : new String(z.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static ReplayReader read(File src) throws Exception {
        ReplayReader r = new ReplayReader(src.getPath());
        String js = metaJson(src);
        long c0Time = 0;
        int c0Dur = 0;
        if (js != null) {
            var o = com.google.gson.JsonParser.parseString(js).getAsJsonObject();
            r.recordingUuid = o.has("uuid") ? o.get("uuid").getAsString() : null;
            r.recordingName = o.has("name") ? o.get("name").getAsString() : null;
            r.version = o.has("version_string") ? o.get("version_string").getAsString() : null;
            r.protocol = o.has("protocol_version") ? o.get("protocol_version").getAsInt() : 0;
            r.durationTicks = o.has("total_ticks") ? o.get("total_ticks").getAsInt() : 0;
            if (o.has("chunks") && o.getAsJsonObject("chunks").has("c0.flashback"))
                c0Dur = o.getAsJsonObject("chunks").getAsJsonObject("c0.flashback").get("duration").getAsInt();
        }
        r.synthetic = r.recordingName != null && r.recordingName.startsWith("Murder trial");
        if (r.synthetic) return r;
        if (src.isDirectory()) {
            File[] cs = src.listFiles((d, n) -> n.matches("c\\d+\\.flashback"));
            if (cs == null) return r;
            java.util.Arrays.sort(cs, (a, b) -> Integer.compare(num(a.getName()), num(b.getName())));
            for (File c : cs) {
                if (c.getName().equals("c0.flashback")) c0Time = c.lastModified();
                r.chunk(ByteBuffer.wrap(java.nio.file.Files.readAllBytes(c.toPath())));
            }
        } else {
            try (ZipFile z = new ZipFile(src)) {
                List<ZipEntry> chunks = new ArrayList<>();
                z.stream().filter(e -> e.getName().matches("c\\d+\\.flashback")).forEach(chunks::add);
                chunks.sort((a, b) -> Integer.compare(num(a.getName()), num(b.getName())));
                for (ZipEntry e : chunks) {
                    if (e.getName().equals("c0.flashback")) c0Time = e.getTime();
                    r.chunk(ByteBuffer.wrap(z.getInputStream(e).readAllBytes()));
                }
            }
        }
        r.finish();
        // start time: the recording's own name when it is a timestamp, else when the first chunk was written
        Matcher m = r.recordingName == null ? null : NAME_TIME.matcher(r.recordingName);
        if (m != null && m.find()) {
            r.t0 = LocalDateTime.parse(m.group(1) + "T" + m.group(2) + ":" + m.group(3) + ":" + m.group(4))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } else if (c0Time > 0) {
            r.t0 = c0Time - c0Dur * 50L;
        }
        return r;
    }

    private static int num(String n) { return Integer.parseInt(n.substring(1, n.indexOf('.'))); }

    private void chunk(ByteBuffer b) {
        if (b.remaining() < 8 || b.getInt() != 0xd780e884) return;
        try {
            int n = Flashback.varint(b);
            String[] names = new String[n];
            for (int i = 0; i < n; i++) names[i] = Flashback.string(b);
            b.getInt();   // snapshot length: snapshot and actions share one layout
            while (b.hasRemaining()) {
                int a = Flashback.varint(b);
                int len = b.getInt();
                int end = b.position() + len;
                if (len < 0 || end > b.limit()) return;
                if (a < names.length && names[a].endsWith("next_tick")) tick++;
                else if (a < names.length && names[a].endsWith("game_packet")) {
                    try {
                        game(b.slice(b.position(), len));
                    } catch (RuntimeException ignored) {
                    }
                }
                b.position(end);
            }
        } catch (RuntimeException e) {
            // a recording cut off mid-write: keep what was read
        }
    }

    private void game(ByteBuffer p) {
        int id = Flashback.varint(p);
        int body = p.position();
        if (id == 0x01) {
            int eid = Flashback.varint(p);
            eids.put(eid, new UUID(p.getLong(), p.getLong()));
            return;
        }
        // player_info_update
        if (infoId < 0 || id == infoId) {
            if (infoId < 0) {
                int[] s = infoTry.computeIfAbsent(id, k -> new int[2]);
                if (s[0] + s[1] < 60) {
                    why = null;
                    boolean ok = tryInfo(p.duplicate().position(body), false);
                    if (ok) {
                        s[0]++;
                        ByteBuffer copy = ByteBuffer.allocate(p.limit() - body);
                        copy.put(p.duplicate().position(body)).flip();
                        infoHeld.computeIfAbsent(id, k -> new ArrayList<>()).add(new Object[]{tick, copy});
                    } else {
                        s[1]++;
                        if (firstBad == null && id >= 0x3a && id <= 0x48) {
                            ByteBuffer d = p.duplicate().position(body);
                            StringBuilder hx = new StringBuilder(String.format("0x%x len=%d:", id, d.remaining()));
                            for (int i = 0; i < Math.min(48, d.remaining()); i++) hx.append(String.format(" %02x", d.get()));
                            firstBad = hx.toString() + " | why: " + why;
                        }
                    }
                    if (s[0] >= 3 && s[0] >= 8 * s[1]) {
                        infoId = id;
                        // apply the ones held back while deciding, at the ticks they came
                        int now = tick;
                        for (Object[] h : infoHeld.get(id)) { tick = (Integer) h[0]; tryInfo((ByteBuffer) h[1], true); }
                        tick = now;
                        infoHeld.clear();
                        return;
                    }
                }
            }
            if (id == infoId) {
                tryInfo(p.duplicate().position(body), true);
                return;
            }
        }
        // player_info_remove: varint n, n uuids, nothing else
        int len = p.limit() - body;
        if (!removeBad.contains(id) && len >= 17) {
            ByteBuffer q = p.duplicate().position(body);
            int n = Flashback.varint(q);
            if (n >= 1 && n <= 500 && q.remaining() == 16 * n) {
                List<UUID> us = new ArrayList<>(n);
                for (int i = 0; i < n; i++) us.add(new UUID(q.getLong(), q.getLong()));
                removeCand.computeIfAbsent(id, k -> new ArrayList<>()).add(new Object[]{tick, us});
            } else {
                removeBad.add(id);
                removeCand.remove(id);
            }
        }
        // entity_position_sync: varint eid, then a fixed block ending in float yaw, float pitch, bool on ground
        // (57 bytes up to 1.21.11). Found as the id whose payloads always have one length and are about players.
        if (syncId < 0 || id == syncId) {
            ByteBuffer q = p.duplicate().position(body);
            int eid = Flashback.varint(q);
            int rest = q.remaining();
            UUID u = eids.get(eid);
            P pd = u == null ? null : players.get(u);
            if (syncId < 0) {
                int[] s = syncTry.computeIfAbsent(id, k -> new int[]{0, 0, rest});
                // 57 bytes up to 1.21.11; 26.x packs the velocity, so the length varies. The tail is always
                // float yaw, float pitch, bool on ground.
                boolean shape = rest >= 34 && rest <= 80;
                if (shape) {
                    int L = p.limit();
                    byte g = p.get(L - 1);
                    float pitch = p.getFloat(L - 5), yaw = p.getFloat(L - 9);
                    shape = (g == 0 || g == 1) && Float.isFinite(yaw) && pitch >= -90.01f && pitch <= 90.01f;
                }
                if (!shape) s[1]++;
                else if (pd != null) s[0]++;
                if (s[0] >= 200 && s[1] <= s[0] / 50) syncId = id;
            }
            if (id == syncId && pd != null) {
                int L = p.limit();
                pd.sync.add(new float[]{p.getFloat(L - 9), p.getFloat(L - 5), tick});
            }
        }
    }

    private static boolean validName(String s) {
        if (s.length() < 1 || s.length() > 16) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_')) return false;
        }
        return true;
    }

    /** Parses player_info_update; applies it when apply is set. Returns whether the payload fit exactly. */
    private boolean tryInfo(ByteBuffer p, boolean apply) {
        try {
            int actions = p.get() & 0xff;
            int n = Flashback.varint(p);
            if (n < 1 || n > 1000) return false;
            for (int i = 0; i < n; i++) {
                prevAt = entryAt; entryAt = p.position(); entryIx = i;
                UUID u = new UUID(p.getLong(), p.getLong());
                P pd = apply ? players.get(u) : null;
                if ((actions & 1) != 0) {
                    String name = Flashback.string(p);
                    if (name.isEmpty() || name.length() > 16) return false;   // fake tab entries may use any characters
                    int props = Flashback.varint(p);
                    if (props < 0 || props > 16) return false;
                    List<String> skins = new ArrayList<>();
                    for (int k = 0; k < props; k++) {
                        String pn = Flashback.string(p), pv = Flashback.string(p);
                        if (p.get() != 0) Flashback.string(p);
                        if (pn.equals("textures")) skins.add(Flashback.skinHash(pv));
                    }
                    if (apply) {
                        if (pd == null) { pd = new P(); pd.uuid = u; players.put(u, pd); }
                        pd.name = name;
                        for (String s : skins) if (!"?".equals(s)) pd.skins.add(s);
                    }
                }
                if ((actions & 2) != 0 && p.get() != 0) {
                    p.position(p.position() + 16 + 8);
                    int kl = Flashback.varint(p); p.position(p.position() + kl);
                    int sl = Flashback.varint(p); p.position(p.position() + sl);
                }
                if ((actions & 4) != 0) Flashback.varint(p);
                if ((actions & 8) != 0) {
                    boolean listed = p.get() != 0;
                    if (pd != null) pd.ev.add(new int[]{tick, listed ? 1 : 0});
                }
                if ((actions & 16) != 0) {
                    int lat = Flashback.varint(p);
                    if (pd != null && lat > 0 && lat < 5000) pd.latency.add(new int[]{tick, lat});
                }
                if ((actions & 32) != 0 && p.get() != 0) Flashback.Nbt.skipRoot(p);
                if ((actions & 64) != 0) Flashback.varint(p);
                if ((actions & 128) != 0) p.get();
            }
            if (p.hasRemaining() && why == null) why = "left over " + p.remaining() + " of " + p.limit() + " actions=" + Integer.toBinaryString(actions);
            return !p.hasRemaining();
        } catch (RuntimeException e) {
            if (why == null) {
                StringBuilder hx = new StringBuilder();
                for (int i = prevAt; i < Math.min(p.limit(), entryAt + 4); i++) hx.append(String.format("%02x", p.get(i)));
                why = e + " at " + p.position() + " of " + p.limit() + " entry " + entryIx + " from " + entryAt + ": " + hx;
            }
            return false;
        }
    }

    /**
     * Removes are known only after the whole file (their id is matched against players), so sessions are
     * built at the end from every player's listed / unlisted / removed events in tick order.
     */
    private void finish() {
        if (infoId < 0) {   // a short recording: fewer than three tab-list packets, all of one clean id
            for (var e : infoTry.entrySet()) if (e.getValue()[0] >= 1 && e.getValue()[1] == 0 && infoHeld.containsKey(e.getKey())) {
                infoId = e.getKey();
                for (Object[] h : infoHeld.get(infoId)) { int now = tick; tick = (Integer) h[0]; tryInfo((ByteBuffer) h[1], true); tick = now; }
                break;
            }
        }
        int best = -1, bestHits = 0;
        for (var e : removeCand.entrySet()) {
            int hits = 0, all = 0;
            for (Object[] x : e.getValue()) {
                @SuppressWarnings("unchecked") List<UUID> us = (List<UUID>) x[1];
                for (UUID u : us) { all++; if (players.containsKey(u)) hits++; }
            }
            if (hits > bestHits && hits >= 0.8 * all) { bestHits = hits; best = e.getKey(); }
        }
        removeId = best;
        if (best >= 0) for (Object[] x : removeCand.get(best)) {
            @SuppressWarnings("unchecked") List<UUID> us = (List<UUID>) x[1];
            for (UUID u : us) {
                P pd = players.get(u);
                if (pd != null) pd.ev.add(new int[]{(Integer) x[0], 0});
            }
        }
        removeCand.clear();
        for (P pd : players.values()) {
            pd.ev.sort((a, b) -> Integer.compare(a[0], b[0]));   // stable: same-tick events keep their order
            long open = -1;
            for (int[] e : pd.ev) {
                if (e[1] == 1 && open < 0) open = e[0];
                else if (e[1] == 0 && open >= 0) {
                    if (e[0] > open) pd.sessions.add(new long[]{open, e[0]});
                    open = -1;
                }
            }
            if (open >= 0 && tick > open) pd.sessions.add(new long[]{open, tick});
            pd.ev.clear();
        }
    }

    /** Quick look at one or more replays: ./gradlew replayProbe -Pfiles=a.zip;b.zip */
    public static void main(String[] args) throws Exception {
        for (String a : args) for (String f : a.split(";")) {
            if (f.isBlank()) continue;
            long t = System.currentTimeMillis();
            ReplayReader r = read(new File(f.trim()));
            int sess = 0, sync = 0, lat = 0, named = 0;
            for (P p : r.players.values()) { sess += p.sessions.size(); sync += p.sync.size(); lat += p.latency.size(); if (p.uuid.version() == 4 && !p.sessions.isEmpty()) named++; }
            System.out.printf("%s proto=%d ticks=%d t0=%s info=0x%x sync=0x%x remove=0x%x players=%d listed=%d sessions=%d sync=%d latency=%d (%d ms)%n",
                new File(f).getName(), r.protocol, r.tick, java.time.Instant.ofEpochMilli(r.t0), r.infoId, r.syncId, r.removeId,
                r.players.size(), named, sess, sync, lat, System.currentTimeMillis() - t);
            if (System.getenv("PROBE_DEBUG") != null) {
                r.infoTry.forEach((k, v) -> { if (v[0] > 0 || k > 0x30 && k < 0x50) System.out.printf("   info 0x%x ok=%d bad=%d%n", k, v[0], v[1]); });
                r.syncTry.forEach((k, v) -> { if (v[0] > 0 || k >= 0x1e && k <= 0x24) System.out.printf("   sync 0x%x hits=%d miss=%d len=%d%n", k, v[0], v[1], v[2]); });
                System.out.println("   eids " + r.eids.size() + " first bad info: " + r.firstBad);
            }
            r.players.values().stream().filter(p -> p.uuid.version() == 4).sorted((x, y) -> Integer.compare(y.sync.size(), x.sync.size())).limit(6)
                .forEach(p -> System.out.printf("   %-16s sessions=%s sync=%d lat=%d%n", p.name,
                    p.sessions.stream().map(s -> s[0] + "-" + s[1]).limit(4).toList(), p.sync.size(), p.latency.size()));
        }
    }
}
