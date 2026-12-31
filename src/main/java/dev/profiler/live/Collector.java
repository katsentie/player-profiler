package dev.profiler.live;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import dev.profiler.PlayerProfilerMod;
import dev.profiler.core.ChatStyle;
import dev.profiler.core.MoveWindow;
import dev.profiler.core.Sensitivity;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Live collection, on the client thread at the end of every tick. Cheap per tick; anything slow
 * (fits, alt searches, disk, network) happens on other threads. Every step is guarded so one bad
 * entity or packet can't stop the rest.
 */
public final class Collector {
    private static final Pattern VALID_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final long CHECKPOINT_MS = 60_000;

    private final ProfileStore store;
    private final Consumer<PlayerProfile> onJoin;

    private static final class Presence {
        long start;
        int lastLatency = -1;
        long lastPingAt;
        final List<Integer> pings = new ArrayList<>();
        String name;
    }

    private final Map<UUID, Presence> present = new HashMap<>();
    private final Map<String, UUID> tabNames = new HashMap<>();          // exact name -> uuid
    private final Map<String, UUID> tabNamesLower = new HashMap<>();
    private final Map<UUID, MoveWindow> windows = new HashMap<>();
    private final Map<UUID, Integer> lastSampled = new HashMap<>();
    private final Map<UUID, Integer> visibleTicks = new HashMap<>();
    private final Map<UUID, Integer> heldKeys = new HashMap<>();
    private final Map<UUID, float[]> lastSync = new HashMap<>();          // {yaw, pitch, time as float seconds offset}
    private final Map<UUID, Long> lastSyncAt = new HashMap<>();
    private final Map<UUID, Long> lastMsgAt = new HashMap<>();
    private final Map<UUID, dev.profiler.core.Habits> habitTrackers = new HashMap<>();
    private UUID selfId;
    private long selfStart, lastCheckpoint;
    private int tick;
    private boolean connected;
    public long ticksWithError;

    public Collector(ProfileStore store, Consumer<PlayerProfile> onJoin) {
        this.store = store;
        this.onJoin = onJoin;
    }

    public int presentCount() { return present.size(); }

    /** UUIDs in the tab list right now (client thread). */
    public java.util.Set<UUID> onlineUuids() { return new java.util.HashSet<>(present.keySet()); }

    public Map<String, UUID> tabNames() { return tabNames; }

    public UUID tabUuid(String name) {
        UUID u = tabNames.get(name);
        return u != null ? u : tabNamesLower.get(name.toLowerCase(Locale.ROOT));
    }

    // ------------------------------------------------------------------------------------------ tick

    public void tick(Minecraft mc) {
        ClientPacketListener conn = mc.getConnection();
        if (conn == null || mc.level == null || mc.player == null) {
            if (connected) disconnect();
            PacketTap.clear();
            return;
        }
        long now = System.currentTimeMillis();
        if (!connected) {
            connected = true;
            selfStart = now;
            lastCheckpoint = now;
            selfId = mc.player.getUUID();
        }
        if (mc.level != lastLevel) {      // a new world means a new plot or server: everyone joins at once
            lastLevel = mc.level;
            store.self.hop(now);
        }
        tick++;
        step("packets", () -> drainPackets(mc, now));
        if (tick % 20 == 0) step("tab list", () -> pollTab(conn, now));
        step("movement", () -> sampleMovement(mc));
        if (tick % 20 == 0) step("proximity", () -> proximity(mc));
        if (now - lastCheckpoint >= CHECKPOINT_MS) step("checkpoint", () -> checkpoint(now));
        step("own rotation", () -> ownRotation(mc));
    }

    private Object lastLevel;
    private float[] ownLast;

    /**
     * Your own sensitivity. The server sends no rotation packets about you, so this reads your rotation
     * each tick: the same mouse steps everyone else's client sees in theirs.
     */
    private void ownRotation(Minecraft mc) {
        Player p = mc.player;
        if (!listed(p)) { ownLast = null; return; }
        float[] last = ownLast;
        ownLast = new float[]{p.getYRot(), p.getXRot()};
        if (last == null) return;
        PlayerProfile prof = store.getOrCreate(p.getUUID(), System.currentTimeMillis());
        float dp = Sensitivity.pitchDelta(last[1], ownLast[1]);
        float dy = Sensitivity.yawDelta(last[0], ownLast[0]);
        long t = System.currentTimeMillis();
        if (Float.isFinite(dp) && dp != 0) prof.addSensDelta(dp, t);
        if (Float.isFinite(dy) && dy != 0) prof.addSensDelta(dy, t);
    }

    private void step(String what, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            ticksWithError++;
            if (ticksWithError < 20 || ticksWithError % 1000 == 0)
                PlayerProfilerMod.LOG.warn("[Player Profiler] {} step failed ({} so far)", what, ticksWithError, t);
        }
    }

    /** Closes everything when the client leaves the server (or the game closes). */
    public void disconnect() {
        long now = System.currentTimeMillis();
        try {
            for (var e : present.entrySet()) close(e.getKey(), e.getValue(), now);
            present.clear();
            for (MoveWindow w : windows.values()) w.flush();
            windows.clear();
            flushVisible();
            if (selfStart > 0) store.self.add(selfStart, now);
            store.self.hop(now);
        } catch (Throwable t) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] disconnect bookkeeping failed", t);
        }
        tabNames.clear();
        tabNamesLower.clear();
        lastSampled.clear();
        heldKeys.clear();
        habitTrackers.clear();
        lastSync.clear();
        lastSyncAt.clear();
        connected = false;
        lastLevel = null;
        selfStart = 0;
    }

    /** Saves open sessions every minute (so a crash loses at most a minute); merged on reload. */
    private void checkpoint(long now) {
        lastCheckpoint = now;
        for (var e : present.entrySet()) {
            Presence p = e.getValue();
            PlayerProfile prof = store.getOrCreate(e.getKey(), now);
            prof.addSession(p.start, now);
            p.start = now;
        }
        if (selfStart > 0) { store.self.add(selfStart, now); selfStart = now; }
        flushVisible();
    }

    private void flushVisible() {
        for (var e : visibleTicks.entrySet()) store.getOrCreate(e.getKey(), System.currentTimeMillis()).addVisible(e.getValue() / 20.0);
        visibleTicks.clear();
    }

    // ------------------------------------------------------------------------------------------ tab list

    private void pollTab(ClientPacketListener conn, long now) {
        Set<UUID> seen = new HashSet<>();
        tabNames.clear();
        tabNamesLower.clear();
        for (PlayerInfo info : conn.getOnlinePlayers()) {
            GameProfile gp = info.getProfile();
            if (gp == null) continue;
            UUID u = gp.id();
            String name = gp.name();
            if (u == null || name == null || u.version() != 4 || !VALID_NAME.matcher(name).matches()) continue;
            tabNames.put(name, u);
            tabNamesLower.put(name.toLowerCase(Locale.ROOT), u);
            seen.add(u);
            Presence p = present.get(u);
            PlayerProfile prof = store.getOrCreate(u, now);
            if (p == null) {
                p = new Presence();
                p.start = now;
                p.name = name;
                present.put(u, p);
                store.noteName(prof, name, now, "seen");
                prof.addSkin(skinHash(gp));
                try { onJoin.accept(prof); } catch (Throwable t) { PlayerProfilerMod.LOG.warn("[Player Profiler] join hook failed", t); }
            } else if (!name.equals(p.name)) {
                p.name = name;
                store.noteName(prof, name, now, "seen");
            } else if (tick % 1200 == 0) {
                store.noteName(prof, name, now, "seen");     // keeps "last seen with this name" current
            }
            int lat = info.getLatency();
            if (lat > 0 && lat < 10_000 && (lat != p.lastLatency || now - p.lastPingAt > 30_000) && p.pings.size() < 2000) {
                p.pings.add(lat);
                p.lastLatency = lat;
                p.lastPingAt = now;
            }
        }
        for (Iterator<Map.Entry<UUID, Presence>> it = present.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (!seen.contains(e.getKey())) {
                close(e.getKey(), e.getValue(), now);
                it.remove();
            }
        }
    }

    private void close(UUID u, Presence p, long now) {
        PlayerProfile prof = store.getOrCreate(u, now);
        prof.addSession(p.start, now);
        prof.addPing(now, p.pings);
        synchronized (prof) { prof.lastSeen = Math.max(prof.lastSeen, now); }
    }

    static String skinHash(GameProfile gp) {
        try {
            for (Property prop : gp.properties().get("textures")) {
                String json = new String(java.util.Base64.getDecoder().decode(prop.value()), StandardCharsets.UTF_8);
                int i = json.indexOf("/texture/");
                if (i < 0) return null;
                int j = i + 9;
                while (j < json.length() && Character.isLetterOrDigit(json.charAt(j))) j++;
                return json.substring(i + 9, j);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * A player entity worth recording: listed in the tab. Murder Game corpses, NPCs and disguises are player
     * entities that never appear there, and recording them made hundreds of nameless profiles.
     */
    private boolean listed(Player p) {
        return p.getUUID().version() == 4 && present.containsKey(p.getUUID());
    }

    // ------------------------------------------------------------------------------------------ movement

    private void sampleMovement(Minecraft mc) {
        List<AbstractClientPlayer> players = new ArrayList<>(mc.level.players());
        int n = players.size();
        double[][] pos = new double[n][3];
        for (int i = 0; i < n; i++) { Player p = players.get(i); pos[i][0] = p.getX(); pos[i][1] = p.getY(); pos[i][2] = p.getZ(); }
        for (int i = 0; i < n; i++) {
            AbstractClientPlayer p = players.get(i);
            if (p.isSpectator() || !listed(p)) continue;
            UUID u = p.getUUID();
            double best = Double.POSITIVE_INFINITY;
            for (int j = 0; j < n; j++) {
                if (j == i) continue;
                double dx = pos[i][0] - pos[j][0], dy = pos[i][1] - pos[j][1], dz = pos[i][2] - pos[j][2];
                best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
            }
            MoveWindow w = windows.computeIfAbsent(u, k -> new MoveWindow((f, a, b) ->
                store.getOrCreate(k, System.currentTimeMillis()).addWindow(MoveWindow.transform(f))));
            ItemStack s = p.getMainHandItem();
            int key = s.isEmpty() ? 0 : (BuiltInRegistries.ITEM.getKey(s.getItem()) + "|" + s.getHoverName().getString()).hashCode();
            Integer prev = heldKeys.put(u, key);
            if (prev == null || prev != key) w.held(tick, key, s.isEmpty());
            // rounded exactly as the training recorder wrote them
            w.sample(tick, MoveWindow.round3(p.getX()), MoveWindow.round3(p.getY()), MoveWindow.round3(p.getZ()),
                MoveWindow.round2(p.getYRot()), MoveWindow.round2(p.getXRot()), MoveWindow.round2(p.getYHeadRot()), MoveWindow.round2(p.yBodyRot),
                p.onGround(), p.isSprinting(), p.isCrouching(), p.isUsingItem(), Double.isFinite(best) ? (float) best : Float.NaN);
            dev.profiler.core.Habits hb = habitTrackers.computeIfAbsent(u, k -> new dev.profiler.core.Habits((h, yes) ->
                store.getOrCreate(k, System.currentTimeMillis()).addHabit(h, yes)));
            hb.sample(tick, p.getX(), p.getZ(), p.onGround(), p.isSprinting(), p.isCrouching());
            if ((tick + i) % 100 == 0) clientSettings(p, u);
            lastSampled.put(u, tick);
            visibleTicks.merge(u, 1, Integer::sum);
        }
        // players out of sight for 2 s: end their window
        if (tick % 40 == 0) {
            for (Iterator<Map.Entry<UUID, MoveWindow>> it = windows.entrySet().iterator(); it.hasNext(); ) {
                var e = it.next();
                Integer last = lastSampled.get(e.getKey());
                if (last == null || tick - last > 40) {
                    e.getValue().flush();
                    it.remove();
                    lastSampled.remove(e.getKey());
                    heldKeys.remove(e.getKey());
                }
            }
        }
    }

    private void proximity(Minecraft mc) {
        List<AbstractClientPlayer> ps = new ArrayList<>(mc.level.players());
        long now = System.currentTimeMillis();
        for (int i = 0; i < ps.size(); i++) {
            Player a = ps.get(i);
            if (a.isSpectator() || !listed(a)) continue;
            for (int j = i + 1; j < ps.size(); j++) {
                Player b = ps.get(j);
                if (b.isSpectator() || !listed(b)) continue;
                if (a.distanceToSqr(b) > 16) continue;
                store.getOrCreate(a.getUUID(), now).bump(store.getOrCreate(a.getUUID(), now).near, b.getUUID().toString(), 1);
                store.getOrCreate(b.getUUID(), now).bump(store.getOrCreate(b.getUUID(), now).near, a.getUUID().toString(), 1);
            }
        }
    }

    // ------------------------------------------------------------------------------------------ packets

    private void drainPackets(Minecraft mc, long now) {
        for (int i = 0; i < 5000; i++) {
            Object ev = PacketTap.poll();
            if (ev == null) return;
            try {
                if (ev instanceof PacketTap.Sync s) sync(mc, s);
                else if (ev instanceof PacketTap.Swing s) {
                    Entity e = mc.level.getEntity(s.eid());
                    if (e instanceof Player p && p != mc.player) {
                        MoveWindow w = windows.get(p.getUUID());
                        if (w != null) w.swing(tick);
                    }
                } else if (ev instanceof PacketTap.Damage d) damage(mc, d, now);
                else if (ev instanceof PacketTap.SystemChat c) systemChat(c, now);
                else if (ev instanceof PacketTap.PlayerChat c) {
                    if (c.sender() != null && c.sender().version() == 4) {
                        chat(c.sender(), c.text(), c.t());
                        long off = c.sent() - c.t();
                        if (!c.sender().equals(selfId) && c.sent() > 0 && Math.abs(off) < 86_400_000L) store.getOrCreate(c.sender(), c.t()).addClock((int) off);
                    }
                }
            } catch (Throwable t) {
                ticksWithError++;
                if (ticksWithError < 20) PlayerProfilerMod.LOG.warn("[Player Profiler] packet event failed", t);
            }
        }
    }

    private void sync(Minecraft mc, PacketTap.Sync s) {
        Entity e = mc.level.getEntity(s.eid());
        if (!(e instanceof Player p) || p == mc.player || !listed(p)) return;
        UUID u = p.getUUID();
        float[] last = lastSync.put(u, new float[]{s.yaw(), s.pitch()});
        Long lastAt = lastSyncAt.put(u, s.t());
        if (last == null || lastAt == null || s.t() - lastAt > 30_000) return;
        PlayerProfile prof = store.getOrCreate(u, s.t());
        float dp = Sensitivity.pitchDelta(last[1], s.pitch());
        float dy = Sensitivity.yawDelta(last[0], s.yaw());
        if (Float.isFinite(dp)) prof.addSensDelta(dp, s.t());
        if (Float.isFinite(dy)) prof.addSensDelta(dy, s.t());
    }

    private void damage(Minecraft mc, PacketTap.Damage d, long now) {
        Entity victim = mc.level.getEntity(d.victim()), cause = mc.level.getEntity(d.cause());
        if (!(victim instanceof Player v) || !(cause instanceof Player a) || v == a) return;
        if (!listed(a) || !listed(v)) return;
        store.getOrCreate(a.getUUID(), now).hitDealt(v.getUUID().toString());
        store.getOrCreate(v.getUUID(), now).hitTaken(a.getUUID().toString());
    }

    private void systemChat(PacketTap.SystemChat c, long now) {
        String text = c.text().getString();
        if (text.isEmpty() || text.length() > 600) return;
        String[] sm = ChatStyle.parseChat(text, n -> tabUuid(n) != null || store.byName(n).size() == 1);
        if (sm == null) return;
        UUID u = tabUuid(sm[0]);
        if (u == null) {
            List<PlayerProfile> ps = store.byName(sm[0]);
            if (ps.size() != 1) return;
            u = UUID.fromString(ps.get(0).uuid);
        }
        chat(u, sm[1], c.t());
    }

    private void chat(UUID u, String msg, long t) {
        if (msg.isBlank() || msg.length() > 300) return;
        PlayerProfile prof = store.getOrCreate(u, t);
        Long prev = lastMsgAt.put(u, t);
        double gap = prev == null ? -1 : (t - prev) / 1000.0;
        if (lastMsgAt.size() > 5000) lastMsgAt.clear();
        var models = PlayerProfilerMod.models();
        Set<String> names = store.allNamesLower();
        List<String> rare = new ArrayList<>();
        for (String w : ChatStyle.words(msg)) {
            UUID other = tabNamesLower.get(w);
            if (other != null) {
                if (!other.equals(u)) prof.bump(prof.mentions, other.toString(), 1);
                continue;
            }
            if (models.chat != null && ChatStyle.isCandidateRare(w, models.chat.vocab, names)) rare.add(w);
        }
        List<String> markers = dev.profiler.core.Lingo.markers(msg, ChatStyle.words(msg), models.chat == null ? null : models.chat.vocab);
        prof.addChat(msg, gap, rare, markers);
        prof.addLine(t, msg);
    }

    /** Skin layers and main hand: client options the server passes on to everyone. */
    private void clientSettings(Player p, UUID u) {
        int mask = 0;
        for (net.minecraft.world.entity.player.PlayerModelPart part : net.minecraft.world.entity.player.PlayerModelPart.values())
            if (p.isModelPartShown(part)) mask |= part.getMask();
        PlayerProfile prof = store.getOrCreate(u, System.currentTimeMillis());
        prof.addClient("layers:" + mask);
        prof.addClient("hand:" + (p.getMainArm() == net.minecraft.world.entity.HumanoidArm.LEFT ? "left" : "right"));
    }
}
