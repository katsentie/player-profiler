package dev.profiler.trainer;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads Flashback replays (protocol 777 / MC 26.3) for the population priors: exact sync rotations of
 * other players (mouse sensitivity), tab-list latency (ping) and names.
 *
 * <p>Format: magic d780e884, varint count of action names, int snapshot length, then actions
 * (varint action id, int length, payload). Game packets: 0x01 add_entity, 0x47 player_info_update,
 * 0x23 entity_position_sync (last 9 bytes: float yaw, float pitch, bool on ground).
 */
final class Flashback {
    static final class PlayerData {
        UUID uuid;
        String name;
        final List<float[]> sync = new ArrayList<>();   // {yaw, pitch, tick}
        final List<Integer> latency = new ArrayList<>();
        final List<String> skins = new ArrayList<>();
    }

    final Map<UUID, PlayerData> players = new HashMap<>();
    final String file;
    int packets;
    /** Ticks since the start of the recording (counted from next_tick actions). */
    int tick;

    Flashback(String file) { this.file = file; }

    String recordingUuid, recordingName;

    /** A saved replay (.zip), an unsaved recording folder (flashback/temp/recording/<id>/), or one loose chunk file. */
    static Flashback read(File src) throws Exception {
        if (src.isDirectory()) {
            Flashback fb = new Flashback(src.getName());
            File meta = new File(src, "metadata.json");
            if (meta.isFile()) {
                String js = java.nio.file.Files.readString(meta.toPath());
                fb.recordingUuid = uuidOf(js);
                fb.recordingName = nameOf(js);
                if (fb.recordingName != null && fb.recordingName.startsWith("Murder trial")) return fb;   // synthetic: caller skips
            }
            File[] cs = src.listFiles((d, n) -> n.matches("c\\d+\\.flashback"));
            if (cs == null) return fb;
            java.util.Arrays.sort(cs, (a, b) -> Integer.compare(num(a.getName()), num(b.getName())));
            Map<Integer, UUID> eids = new HashMap<>();
            for (File c : cs) fb.parseChunk(ByteBuffer.wrap(java.nio.file.Files.readAllBytes(c.toPath())), eids);
            return fb;
        }
        if (!src.getName().endsWith(".zip")) {
            Flashback fb = new Flashback(src.getName());
            fb.parseChunk(ByteBuffer.wrap(java.nio.file.Files.readAllBytes(src.toPath())), new HashMap<>());
            return fb;
        }
        File zip = src;
        Flashback fb = new Flashback(zip.getName());
        try (ZipFile z = new ZipFile(zip)) {
            ZipEntry me = z.getEntry("metadata.json");
            if (me != null) {
                String js = new String(z.getInputStream(me).readAllBytes(), StandardCharsets.UTF_8);
                fb.recordingUuid = uuidOf(js);
                fb.recordingName = nameOf(js);
            }
            List<ZipEntry> chunks = new ArrayList<>();
            z.stream().filter(e -> e.getName().matches("c\\d+\\.flashback")).forEach(chunks::add);
            chunks.sort((a, b) -> Integer.compare(num(a.getName()), num(b.getName())));
            Map<Integer, UUID> eids = new HashMap<>();
            for (ZipEntry e : chunks) {
                byte[] d = z.getInputStream(e).readAllBytes();
                fb.parseChunk(ByteBuffer.wrap(d), eids);
            }
        }
        return fb;
    }

    private static String nameOf(String json) {
        try {
            return com.google.gson.JsonParser.parseString(json).getAsJsonObject().get("name").getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String uuidOf(String json) {
        try {
            return com.google.gson.JsonParser.parseString(json).getAsJsonObject().get("uuid").getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    private static int num(String n) { return Integer.parseInt(n.substring(1, n.indexOf('.'))); }

    private void parseChunk(ByteBuffer b, Map<Integer, UUID> eids) {
        if (b.remaining() < 8 || b.getInt() != 0xd780e884) return;   // empty or not a chunk (unfinished recording)
        try {
            parseChunkBody(b, eids);
        } catch (RuntimeException e) {
            // a recording cut off mid-write: keep what was read
        }
    }

    private void parseChunkBody(ByteBuffer b, Map<Integer, UUID> eids) {
        int n = varint(b);
        String[] names = new String[n];
        for (int i = 0; i < n; i++) names[i] = string(b);
        int snapLen = b.getInt();
        int start = b.position();
        // Snapshot and actions have the same layout; the snapshot rebuilds the world at the chunk start.
        while (b.hasRemaining()) {
            int a = varint(b);
            int len = b.getInt();
            int end = b.position() + len;
            if (len < 0 || end > b.limit()) return;
            if (names[a].endsWith("next_tick")) tick++;
            if (names[a].endsWith("game_packet")) {
                try {
                    game(b.slice(b.position(), len), eids);
                } catch (RuntimeException ignored) {
                    // a packet we can't parse is skipped
                }
            }
            b.position(end);
        }
    }

    private void game(ByteBuffer p, Map<Integer, UUID> eids) {
        packets++;
        int id = varint(p);
        if (id == 0x01) {
            int eid = varint(p);
            UUID u = new UUID(p.getLong(), p.getLong());
            eids.put(eid, u);
        } else if (id == 0x23) {
            int eid = varint(p);
            UUID u = eids.get(eid);
            if (u == null) return;
            PlayerData pd = players.get(u);
            if (pd == null) return;      // not a player (players are added by player_info first)
            int L = p.limit();
            float yaw = p.getFloat(L - 9), pitch = p.getFloat(L - 5);
            pd.sync.add(new float[]{yaw, pitch, tick});
        } else if (id == 0x47) {
            playerInfo(p);
        }
    }

    private void playerInfo(ByteBuffer p) {
        int actions = p.get() & 0xff;
        int n = varint(p);
        for (int i = 0; i < n; i++) {
            UUID u = new UUID(p.getLong(), p.getLong());
            PlayerData pd = null;
            if ((actions & 1) != 0) {                       // ADD_PLAYER
                String name = string(p);
                pd = players.computeIfAbsent(u, k -> new PlayerData());
                pd.uuid = u;
                pd.name = name;
                int props = varint(p);
                for (int k = 0; k < props; k++) {
                    String pn = string(p), pv = string(p);
                    if (p.get() != 0) string(p);
                    if (pn.equals("textures")) pd.skins.add(skinHash(pv));
                }
            }
            if (pd == null) pd = players.get(u);
            if ((actions & 2) != 0) {                       // INITIALIZE_CHAT
                if (p.get() != 0) {
                    p.position(p.position() + 16 + 8);
                    int kl = varint(p); p.position(p.position() + kl);
                    int sl = varint(p); p.position(p.position() + sl);
                }
            }
            if ((actions & 4) != 0) varint(p);              // UPDATE_GAME_MODE
            if ((actions & 8) != 0) p.get();                // UPDATE_LISTED
            if ((actions & 16) != 0) {                      // UPDATE_LATENCY
                int lat = varint(p);
                if (pd != null && lat > 0 && lat < 5000) pd.latency.add(lat);
            }
            if ((actions & 32) != 0) {                      // UPDATE_DISPLAY_NAME (optional component as NBT)
                if (p.get() != 0) Nbt.skipRoot(p);
            }
            if ((actions & 64) != 0) varint(p);             // UPDATE_LIST_ORDER
            if ((actions & 128) != 0) p.get();              // UPDATE_HAT
        }
    }

    static String skinHash(String base64) {
        try {
            String json = new String(java.util.Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
            int i = json.indexOf("/texture/");
            if (i < 0) return "?";
            int j = i + 9;
            while (j < json.length() && Character.isLetterOrDigit(json.charAt(j))) j++;
            return json.substring(i + 9, j);
        } catch (Exception e) {
            return "?";
        }
    }

    static int varint(ByteBuffer b) {
        int r = 0, s = 0;
        while (true) {
            int x = b.get() & 0xff;
            r |= (x & 0x7f) << s;
            if ((x & 0x80) == 0) return r;
            s += 7;
            if (s > 35) throw new IllegalStateException("varint too long");
        }
    }

    static String string(ByteBuffer b) {
        int len = varint(b);
        byte[] a = new byte[len];
        b.get(a);
        return new String(a, StandardCharsets.UTF_8);
    }

    /** Skips network NBT (a nameless root tag). Lengths are read before moving: Java evaluates
     *  {@code b.position() + b.getShort()} left to right, which would land 2 (or 4) bytes short. */
    static final class Nbt {
        static void skipRoot(ByteBuffer b) {
            int type = b.get();
            skip(b, type);
        }

        static void skip(ByteBuffer b, int type) {
            switch (type) {
                case 0 -> { }
                case 1 -> b.get();
                case 2 -> b.getShort();
                case 3 -> b.getInt();
                case 4 -> b.getLong();
                case 5 -> b.getFloat();
                case 6 -> b.getDouble();
                case 7 -> { int n = b.getInt(); b.position(b.position() + n); }
                case 8 -> { int n = b.getShort() & 0xffff; b.position(b.position() + n); }
                case 9 -> {
                    int et = b.get(), n = b.getInt();
                    for (int i = 0; i < n; i++) skip(b, et);
                }
                case 10 -> {
                    while (true) {
                        int t = b.get();
                        if (t == 0) break;
                        int n = b.getShort() & 0xffff;
                        b.position(b.position() + n);
                        skip(b, t);
                    }
                }
                case 11 -> { int n = b.getInt(); b.position(b.position() + 4 * n); }
                case 12 -> { int n = b.getInt(); b.position(b.position() + 8 * n); }
                default -> throw new IllegalStateException("bad nbt tag " + type);
            }
        }
    }
}
