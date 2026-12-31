package dev.profiler.live;

import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;

import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Copies the few packets the profiler needs into a bounded queue, on the network thread, before the
 * game handles them. Packets are immutable records, so reading them here is safe; all work happens
 * later on the client thread ({@link Collector#tick}). Never throws, never blocks.
 */
public final class PacketTap {
    private PacketTap() {}

    public record Sync(int eid, float yaw, float pitch, long t) {}
    public record Swing(int eid) {}
    public record Damage(int victim, int cause) {}
    public record SystemChat(Component text, long t) {}
    /** sent: the sender's own clock when they sent it (signed chat), 0 if unknown. */
    public record PlayerChat(UUID sender, String text, long t, long sent) {}

    public static final int MAX_QUEUE = 20000;
    static final ConcurrentLinkedQueue<Object> QUEUE = new ConcurrentLinkedQueue<>();
    static final AtomicInteger SIZE = new AtomicInteger();
    public static volatile boolean enabled = true;
    public static final AtomicInteger DROPPED = new AtomicInteger();

    public static void onPacket(Packet<?> packet) {
        if (!enabled) return;
        try {
            if (packet instanceof ClientboundBundlePacket b) {
                for (Packet<?> p : b.subPackets()) one(p);
            } else {
                one(packet);
            }
        } catch (Throwable ignored) {
            // the profiler must never break packet handling
        }
    }

    private static void one(Packet<?> packet) {
        Object ev = null;
        if (packet instanceof ClientboundEntityPositionSyncPacket p) {
            ev = new Sync(p.id(), p.values().yRot(), p.values().xRot(), System.currentTimeMillis());
        } else if (packet instanceof ClientboundAnimatePacket p) {
            if (p.getAction() == ClientboundAnimatePacket.SWING_MAIN_HAND || p.getAction() == ClientboundAnimatePacket.SWING_OFF_HAND) ev = new Swing(p.getId());
        } else if (packet instanceof ClientboundDamageEventPacket p) {
            ev = new Damage(p.entityId(), p.sourceCauseId());
        } else if (packet instanceof ClientboundSystemChatPacket p) {
            if (!p.overlay()) ev = new SystemChat(p.content(), System.currentTimeMillis());
        } else if (packet instanceof ClientboundPlayerChatPacket p) {
            long sent = 0;
            try { sent = p.body().timeStamp().toEpochMilli(); } catch (Throwable ignored) { }
            ev = new PlayerChat(p.sender(), p.body().content(), System.currentTimeMillis(), sent);
        }
        if (ev == null) return;
        if (SIZE.get() >= MAX_QUEUE) {
            DROPPED.incrementAndGet();
            return;
        }
        QUEUE.add(ev);
        SIZE.incrementAndGet();
    }

    static Object poll() {
        Object o = QUEUE.poll();
        if (o != null) SIZE.decrementAndGet();
        return o;
    }

    static void clear() {
        QUEUE.clear();
        SIZE.set(0);
    }
}
