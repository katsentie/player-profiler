package dev.profiler;

import dev.profiler.analysis.Analyzer;
import dev.profiler.analysis.LinkScorer;
import dev.profiler.command.ProfilerCommands;
import dev.profiler.core.Models;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;
import dev.profiler.live.Collector;
import dev.profiler.live.Config;
import dev.profiler.live.NameApi;
import dev.profiler.live.PacketTap;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Player Profiler: profiles every player you meet, by UUID, and links likely alt accounts.
 * Collection runs on the client thread (cheap), models on an analysis thread, disk on an IO thread,
 * name lookups on their own thread. Nothing is ever sent to the game server.
 */
public final class PlayerProfilerMod implements ClientModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("player-profiler");

    private static Models models = new Models();
    private static ProfileStore store;
    private static Analyzer analyzer;
    private static Collector collector;
    private static NameApi names;
    private static Config config;
    private static Path dir;
    private static ScheduledExecutorService io;
    private static final Map<String, Long> alerted = new ConcurrentHashMap<>();
    private static long lastRenameCheck;

    public static Models models() { return models; }
    public static ProfileStore store() { return store; }
    public static Analyzer analyzer() { return analyzer; }
    public static Collector collector() { return collector; }
    public static NameApi names() { return names; }
    public static Config config() { return config; }
    public static Path dir() { return dir; }

    private static String selfName() {
        try { return net.minecraft.client.Minecraft.getInstance().getUser().getName(); } catch (Throwable t) { return null; }
    }

    @Override
    public void onInitializeClient() {
        try {
            dir = FabricLoader.getInstance().getConfigDir().resolve("player-profiler");
            config = Config.load(dir);
            PacketTap.enabled = config.enabled;
            Models m = Models.fromResources();
            if (m != null) models = m;
            LOG.info("[Player Profiler] models: movement {}, chat {}, sensitivity prior n={}, ping prior n={}, traits {}",
                models.move != null, models.chat != null && models.chat.idf != null, models.sens.n, models.ping.n, models.traits != null);
            store = new ProfileStore(dir);
            analyzer = new Analyzer(store, models);
            names = new NameApi(dir, config);
            collector = new Collector(store, PlayerProfilerMod::onJoin);
            io = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "player-profiler-io");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
            io.execute(() -> guard("load", store::loadAll));
            io.execute(() -> guard("chat import", () -> dev.profiler.live.ChatImport.runOnce(store, dir,
                FabricLoader.getInstance().getGameDir().resolve("logs"), selfName())));
            io.scheduleWithFixedDelay(() -> guard("save", () -> { store.saveDirty(); analyzer.saveCache(); }), 60, 60, TimeUnit.SECONDS);
            io.scheduleWithFixedDelay(() -> guard("inbox", PlayerProfilerMod::inbox), 5, 5, TimeUnit.SECONDS);
            ClientTickEvents.END_CLIENT_TICK.register(PlayerProfilerMod::onTick);
            ClientLifecycleEvents.CLIENT_STOPPING.register(c -> shutdown());
            ClientCommandRegistrationCallback.EVENT.register((d, ctx) -> ProfilerCommands.register(d));
            dev.profiler.gui.Keys.register();
        } catch (Throwable t) {
            LOG.error("[Player Profiler] failed to start; the game continues without it", t);
            PacketTap.enabled = false;
        }
    }

    private static void guard(String what, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            LOG.warn("[Player Profiler] {} failed", what, t);
        }
    }

    private static final boolean SELFTEST = SelfTest.ON || SelfTest.RESCUE;

    private static void onTick(Minecraft mc) {
        try { dev.profiler.gui.Keys.tick(mc); } catch (Throwable t) { LOG.warn("[Player Profiler] key handling failed", t); }
        if (collector == null || !config.enabled) return;
        if (SELFTEST) try { if (SelfTest.RESCUE) SelfTest.rescueTick(mc); else SelfTest.tick(mc); } catch (Throwable t) { LOG.error("[Player Profiler] SELFTEST error", t); }
        try {
            collector.tick(mc);
            long now = System.currentTimeMillis();
            if (now - lastRenameCheck > 5 * 60_000 && store.isLoaded()) {
                lastRenameCheck = now;
                renameCheck(now);
            }
        } catch (Throwable t) {
            LOG.warn("[Player Profiler] tick failed", t);
        }
    }

    /** One background name check every 5 minutes for a regular who hasn't been seen in a while (renames). */
    private static void renameCheck(long now) {
        if (!config.nameApi) return;
        long cutoff = now - config.renameCheckDays * 86_400_000L;
        PlayerProfile pick = null;
        for (PlayerProfile p : store.all()) {
            if (p.lastSeen > cutoff || p.sessions.size() < 3) continue;
            if (now - p.apiChecked < config.renameCheckDays * 86_400_000L) continue;
            if (pick == null || p.presenceSeconds > pick.presenceSeconds) pick = p;
        }
        if (pick == null) return;
        final PlayerProfile target = pick;
        synchronized (target) { target.apiChecked = now; }
        names.currentName(UUID.fromString(target.uuid), false, r -> {
            if (r.status() == NameApi.Status.FOUND && r.name() != null)
                Minecraft.getInstance().execute(() -> store.noteName(target, r.name(), r.time(), "api"));
        });
    }

    private static void onJoin(PlayerProfile p) {
        if (!config.joinAlerts || !store.isLoaded()) return;
        Long last = alerted.get(p.uuid);
        long now = System.currentTimeMillis();
        if (last != null && now - last < 30 * 60_000) return;
        alerted.put(p.uuid, now);
        analyzer.checkJoin(p, config.alertProbability, link -> say(alertLine(link)));
    }

    private static Component alertLine(LinkScorer.Link l) {
        MutableComponent c = dev.profiler.ui.Text.prefix();
        c.append(dev.profiler.ui.Text.player(l.a().uuid, l.a().name));
        c.append(Component.literal(" is likely an alt of ").withStyle(ChatFormatting.GRAY));
        c.append(dev.profiler.ui.Text.player(l.b().uuid, l.b().name));
        c.append(Component.literal(" (" + dev.profiler.ui.Text.pct(l.probability()) + ") ").withColor(dev.profiler.ui.Text.WARN));
        Component hover = dev.profiler.ui.Text.reasons(l);
        c.append(Component.literal(l.reasonText(3)).withStyle(s -> s.withColor(0xDDDDDD)
            .withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowText(hover))
            .withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/profiler why " + l.a().name + " " + l.b().name))));
        return c;
    }

    /** Loads what the offline tools dropped in inbox/ (IO thread), and says so in chat. */
    private static void inbox() {
        java.util.Set<String> online = new java.util.HashSet<>();
        for (UUID u : collector.onlineUuids()) online.add(u.toString());
        ProfileStore.InboxResult r = store.applyInbox(online);
        if (r.isEmpty()) return;
        for (String u : r.changed()) analyzer.forget(u);
        if (!r.changed().isEmpty() || r.groupFiles() > 0) analyzer.invalidate();
        store.saveDirty();
        MutableComponent c = dev.profiler.ui.Text.prefix().append(Component.literal("updated live: ").withStyle(ChatFormatting.GRAY));
        int n = 0;
        for (String u : r.changed()) {
            PlayerProfile p = store.get(u);
            if (p == null) continue;
            if (n++ > 0) c.append(Component.literal(", ").withStyle(ChatFormatting.GRAY));
            if (n > 8) { c.append(Component.literal("+" + (r.changed().size() - 8) + " more").withStyle(ChatFormatting.GRAY)); break; }
            c.append(dev.profiler.ui.Text.player(p.uuid, p.currentName()));
        }
        if (r.groupFiles() > 0) c.append(Component.literal((n > 0 ? "; " : "") + "alt groups").withStyle(ChatFormatting.GRAY));
        if (!r.skipped().isEmpty()) c.append(Component.literal("; kept live data for " + String.join(", ", r.skipped())).withStyle(ChatFormatting.DARK_GRAY));
        say(c);
    }

    /** Writes changed profiles now (IO thread). */
    public static void saveSoon() {
        if (io != null && store != null) io.execute(() -> guard("save", store::saveDirty));
    }

    /** Shows a line in the local chat HUD only (never sent to the server). Safe from any thread. */
    public static void say(Component c) {
        if (SELFTEST) LOG.info("[Player Profiler] chat: {}", c.getString());
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            try {
                if (mc.gui != null) mc.gui.hud.getChat().addClientSystemMessage(c);
            } catch (Throwable t) {
                LOG.info("[Player Profiler] {}", c.getString());
            }
        });
    }

    private static void shutdown() {
        try {
            if (collector != null) collector.disconnect();
            if (store != null) store.saveDirty();
            if (analyzer != null) analyzer.saveCache();
            if (names != null) names.shutdown();
            if (analyzer != null) analyzer.shutdown();
            if (io != null) io.shutdownNow();
        } catch (Throwable t) {
            LOG.warn("[Player Profiler] shutdown save failed", t);
        }
    }
}
