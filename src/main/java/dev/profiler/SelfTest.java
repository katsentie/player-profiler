package dev.profiler;

import dev.profiler.core.Models;
import dev.profiler.core.MoveWindow;
import dev.profiler.core.Sensitivity;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;
import dev.profiler.gui.PlayerScreen;
import dev.profiler.gui.ProfilerScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Dev only (-Dplayerprofiler.selftest=true, see build.gradle.kts): in a singleplayer world, runs every
 * command through the real dispatcher, seeds three synthetic profiles (two of them one person), opens each
 * screen, saves a screenshot of each to run/profiler-selftest/, then closes the game.
 */
final class SelfTest {
    private SelfTest() {}

    /** -Pselftest=quiet: screenshots of every screen without touching the mouse, for when the PC is in use. */
    static final boolean QUIET = "quiet".equals(System.getProperty("playerprofiler.selftest"));
    static final boolean ON = QUIET || Boolean.getBoolean("playerprofiler.selftest");
    /** -Pselftest=rescue: every left click is swallowed before the screen; a physical click on a row must still open it. */
    static final boolean RESCUE = "rescue".equals(System.getProperty("playerprofiler.selftest"));
    private static int ticks;
    private static final UUID A = UUID.fromString("5b0e1e7a-3c1f-4c55-9d2e-0a1b2c3d4e01");
    private static final UUID B = UUID.fromString("5b0e1e7a-3c1f-4c55-9d2e-0a1b2c3d4e02");
    private static final UUID C = UUID.fromString("5b0e1e7a-3c1f-4c55-9d2e-0a1b2c3d4e03");

    /** One confirmed person with next to no data. */
    private static final UUID M1 = UUID.fromString("5b0e1e7a-3c1f-4c55-9d2e-0a1b2c3d4e05");
    private static final UUID M2 = UUID.fromString("5b0e1e7a-3c1f-4c55-9d2e-0a1b2c3d4e06");

    private static volatile boolean fakeDown, swallow;

    /**
     * Case 1: the left button goes down over the first row but another mod swallows the click event; the
     * screen must still open the row. Case 2: a normal click on the first row must open it exactly once.
     */
    static void rescueTick(Minecraft mc) {
        if (mc.player == null || mc.getConnection() == null) return;
        ticks++;
        var log = PlayerProfilerMod.LOG;
        if (ticks == 60) {
            seed();
            dev.profiler.gui.ClickRescue.testButton = () -> fakeDown;
        }
        switch (ticks) {
            case 100 -> {
                mc.gui.setScreen(ProfilerScreen.onTab(null, "PLAYERS"));
                net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents.allowMouseClick(mc.gui.screen()).register((screen, click) -> {
                    if (!swallow) return true;
                    log.info("[Player Profiler] SELFTEST RESCUE swallowed a click at {},{}", (int) click.x(), (int) click.y());
                    return false;
                });
            }
            case 110 -> warp(mc, mc.gui.screen().width / 2.0, 46 + 26 + 13 + 12);
            case 115 -> { swallow = true; fakeDown = true; button(mc, 1); }
            case 118 -> { fakeDown = false; button(mc, 0); swallow = false; }
            case 140 -> log.info("[Player Profiler] SELFTEST RESCUE swallowed click on first row -> {}", name(mc));
            case 150 -> mc.gui.setScreen(ProfilerScreen.onTab(null, "PLAYERS"));
            case 160 -> warp(mc, mc.gui.screen().width / 2.0, 46 + 26 + 13 + 12);
            case 165 -> { fakeDown = true; button(mc, 1); }
            case 168 -> { fakeDown = false; button(mc, 0); }
            case 190 -> {
                Object s = mc.gui.screen();
                Object parent = null;
                if (s instanceof PlayerScreen) try {
                    var f = PlayerScreen.class.getDeclaredField("parent"); f.setAccessible(true); parent = f.get(s);
                } catch (Exception e) { parent = e; }
                log.info("[Player Profiler] SELFTEST RESCUE normal click on first row -> {} (parent {})", name(mc),
                    parent == null ? "null" : parent.getClass().getSimpleName());
            }
            case 200 -> { dev.profiler.gui.ClickRescue.testButton = null; mc.stop(); }
            default -> {}
        }
    }

    static void tick(Minecraft mc) {
        if (mc.player == null || mc.getConnection() == null) return;
        ticks++;
        if (QUIET) mc.options.pauseOnLostFocus = false;
        var log = PlayerProfilerMod.LOG;
        if (ticks == 60) seed();
        if (ticks == 100 || ticks == 140) {
            var src = (net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource) mc.getConnection().getSuggestionsProvider();
            var d = net.fabricmc.fabric.api.client.command.v2.ClientCommands.getActiveDispatcher();
            for (String cmd : ticks == 100
                ? new String[]{"profiler", "profiler status", "profiler profile Nobody", "profiler alerts off", "profiler alerts on"}
                : new String[]{"profiler compare Nobody Nobody2", "profiler profile Sputnik_A", "profiler alts Sputnik_A", "profiler compare Sputnik_A RandomGuy"}) {
                try {
                    log.info("[Player Profiler] SELFTEST /{} -> {}", cmd, d.execute(cmd, src));
                } catch (Throwable t) {
                    log.error("[Player Profiler] SELFTEST /{} failed", cmd, t);
                }
            }
        }
        ProfileStore st = PlayerProfilerMod.store();
        switch (ticks) {
            case 200 -> mc.gui.setScreen(ProfilerScreen.onTab(null, "PLAYERS"));
            case 236 -> park(mc);
            case 240 -> shot(mc, "1-players");
            case 244 -> {   // real mouse input through MouseHandler: move onto the first row, then press and release
                var scr = mc.gui.screen();
                warp(mc, scr.width / 2.0, 46 + 26 + 13 + 12);
            }
            case 250 -> button(mc, 1);
            case 251 -> button(mc, 0);
            case 256 -> log.info("[Player Profiler] SELFTEST real click on first player row -> {}", name(mc));
            case 262 -> park(mc);
            case 270 -> shot(mc, "1b-after-click");
            case 275 -> mc.gui.setScreen(ProfilerScreen.onTab(null, "ALTS"));
            case 326 -> park(mc);
            case 330 -> shot(mc, "2-alts");
            // rows: CONFIRMED, the seeded person, LIKELY, then the first pair
            case 334 -> warp(mc, mc.gui.screen().width / 2.0, 46 + 14 + 12 + 3 * 24);
            case 338 -> button(mc, 1);
            case 339 -> button(mc, 0);
            case 344 -> log.info("[Player Profiler] SELFTEST real click on first alt pair -> {}", name(mc));
            case 350 -> park(mc);
            case 360 -> shot(mc, "5-why");
            case 365 -> mc.gui.setScreen(new PlayerScreen(null, st.get(A.toString())));
            case 405 -> park(mc);
            case 410 -> shot(mc, "3-player");
            case 415 -> { if (mc.gui.screen() instanceof PlayerScreen ps) ps.mouseScrolled(ps.width / 2 - 60, 120, 0, -30); }
            case 425 -> shot(mc, "3b-player-scrolled");
            case 428 -> { if (mc.gui.screen() instanceof PlayerScreen ps) ps.showAllForTest(); }
            case 436 -> shot(mc, "3c-player-all-data");
            case 437 -> { if (mc.gui.screen() instanceof PlayerScreen ps) ps.mouseScrolled(ps.width / 2.0, 150, 0, -12); }
            case 447 -> shot(mc, "3d-player-all-data-scrolled");
            case 450 -> { if (mc.gui.screen() instanceof PlayerScreen ps) { ps.showOverviewForTest(); ps.mouseScrolled(ps.width / 2.0, 150, 0, 60); } }
            case 456 -> clickTile(mc, "CHAT");
            case 458 -> button(mc, 1);
            case 459 -> button(mc, 0);
            case 464 -> log.info("[Player Profiler] SELFTEST real click on CHAT tile -> {}", name(mc));
            case 466 -> park(mc);
            case 472 -> shot(mc, "6-messages");
            case 474 -> { if (mc.gui.screen() instanceof dev.profiler.gui.MessagesScreen ms) ms.searchForTest("ngl"); }
            case 480 -> shot(mc, "6b-messages-search");
            case 482 -> { if (mc.gui.screen() != null) mc.gui.screen().onClose(); }
            case 486 -> clickTile(mc, "PING");
            case 488 -> button(mc, 1);
            case 489 -> button(mc, 0);
            case 494 -> log.info("[Player Profiler] SELFTEST real click on PING tile -> {}", name(mc));
            case 496 -> park(mc);
            case 504 -> shot(mc, "7-ping-match");
            case 506 -> mc.gui.setScreen(new dev.profiler.gui.MatchScreen(null, "Played alongside", () -> dev.profiler.ui.Similar.together(st, st.get(A.toString()))));
            case 514 -> shot(mc, "7b-together");
            case 516 -> mc.gui.setScreen(new dev.profiler.gui.MatchScreen(null, "Who says", () -> dev.profiler.ui.Similar.word(st, "ngl")));
            case 524 -> shot(mc, "7c-word");
            case 530 -> mc.gui.setScreen(ProfilerScreen.onTab(null, "SETTINGS"));
            case 555 -> shot(mc, "4-settings");
            case 558 -> { mc.gui.setScreen(ProfilerScreen.onTab(null, "PLAYERS")); ProfilerScreen.searchForTest("sputnic"); }
            case 566 -> shot(mc, "8-close-names");
            case 568 -> { ProfilerScreen.searchForTest("school"); }
            case 576 -> shot(mc, "8b-note-search");
            case 578 -> { ProfilerScreen.searchForTest(""); mc.gui.setScreen(new dev.profiler.gui.NoteScreen(null, st.get(A.toString()))); }
            case 586 -> shot(mc, "9-note");
            case 588 -> mc.gui.setScreen(new PlayerScreen(null, st.get(M1.toString())));
            case 616 -> shot(mc, "10-confirmed-player");
            case 618 -> mc.gui.setScreen(new dev.profiler.gui.CompareScreen(null, st.get(M1.toString()), st.get(M2.toString())));
            case 630 -> shot(mc, "11-confirmed-pair");
            case 632 -> mc.gui.setScreen(new dev.profiler.gui.CompareScreen(null, st.get(A.toString()), st.get(M1.toString())));
            case 646 -> shot(mc, "12-not-enough-data");
            // the buttons that change what is stored, pressed without the real mouse
            case 648 -> mc.gui.setScreen(new dev.profiler.gui.CompareScreen(null, st.get(A.toString()), st.get(C.toString())));
            case 650 -> { press(mc, "Confirm alt"); log.info("[Player Profiler] SELFTEST Confirm alt -> confirmed {}", st.groups.same(A.toString(), C.toString())); }
            case 654 -> shot(mc, "13-just-confirmed");
            case 656 -> { press(mc, "Unconfirm"); log.info("[Player Profiler] SELFTEST Unconfirm -> confirmed {}", st.groups.same(A.toString(), C.toString())); }
            case 658 -> mc.gui.setScreen(new dev.profiler.gui.NoteScreen(null, st.get(B.toString())));
            case 660 -> {
                for (var w : mc.gui.screen().children()) if (w instanceof net.minecraft.client.gui.components.EditBox e) e.setValue("typed note");
                press(mc, "Done");
                log.info("[Player Profiler] SELFTEST note Done -> {}", st.notes.of(B.toString()));
            }
            case 664 -> {
                mc.gui.setScreen(null);
                log.info("[Player Profiler] SELFTEST DONE: profiles {}, collector errors {}, packets dropped {}",
                    st.size(), PlayerProfilerMod.collector().ticksWithError, dev.profiler.live.PacketTap.DROPPED.get());
            }
            case 680 -> mc.stop();
            default -> { }
        }
    }

    private static String name(Minecraft mc) {
        return mc.gui.screen() == null ? "no screen" : mc.gui.screen().getClass().getSimpleName();
    }

    /** Moves the OS cursor to a GUI position; SDL reports the motion, so MouseHandler sees it like a real move. */
    private static double qx, qy;

    private static void warp(Minecraft mc, double gx, double gy) {
        qx = gx;
        qy = gy;
        if (QUIET) return;
        try {
            double sc = mc.getWindow().getGuiScale();
            org.lwjgl.sdl.SDLMouse.SDL_WarpMouseInWindow(mc.getWindow().handle(), (float) (gx * sc), (float) (gy * sc));
        } catch (Throwable t) {
            PlayerProfilerMod.LOG.warn("[Player Profiler] SELFTEST warp failed", t);
        }
    }

    private static void park(Minecraft mc) { warp(mc, 1, 1); }

    private static void clickTile(Minecraft mc, String label) {
        int[] c = mc.gui.screen() instanceof PlayerScreen ps ? ps.tileCenterForTest(label) : null;
        if (c == null) { PlayerProfilerMod.LOG.warn("[Player Profiler] SELFTEST no {} tile on {}", label, name(mc)); return; }
        warp(mc, c[0], c[1]);
    }

    /** Left button press (1) or release (0), through the game's own mouse handler. */
    private static void button(Minecraft mc, int action) {
        if (QUIET) {    // the event a real click becomes, without the real pointer
            var s = mc.gui.screen();
            if (s == null) return;
            var e = new net.minecraft.client.input.MouseButtonEvent(qx, qy, new net.minecraft.client.input.MouseButtonInfo(com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT, 0));
            if (action == 1) s.mouseClicked(e, false); else s.mouseReleased(e);
            return;
        }
        mc.mouseHandler.onButton(mc.getWindow().handle(), new net.minecraft.client.input.MouseButtonInfo(com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT, 0), action);
    }

    /** Clicks the button with this label on the open screen, through the screen's own click handling. */
    private static void press(Minecraft mc, String label) {
        var s = mc.gui.screen();
        for (var w : s.children()) if (w instanceof net.minecraft.client.gui.components.Button b && b.getMessage().getString().equals(label)) {
            var e = new net.minecraft.client.input.MouseButtonEvent(b.getX() + b.getWidth() / 2.0, b.getY() + b.getHeight() / 2.0, new net.minecraft.client.input.MouseButtonInfo(com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT, 0));
            s.mouseClicked(e, false);
            if (mc.gui.screen() == s) s.mouseReleased(e);
            return;
        }
        PlayerProfilerMod.LOG.error("[Player Profiler] SELFTEST no button {} on {}", label, name(mc));
    }

    private static void shot(Minecraft mc, String name) {
        try {
            Path dir = mc.gameDirectory.toPath().resolve("profiler-selftest");
            Files.createDirectories(dir);
            Path out = dir.resolve(name + ".png");
            Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> {
                try (image) {
                    image.writeToFile(out);
                    PlayerProfilerMod.LOG.info("[Player Profiler] SELFTEST screenshot {}", out);
                } catch (Throwable t) {
                    PlayerProfilerMod.LOG.error("[Player Profiler] SELFTEST screenshot failed", t);
                }
            });
        } catch (Throwable t) {
            PlayerProfilerMod.LOG.error("[Player Profiler] SELFTEST screenshot failed", t);
        }
    }

    /** A and B: same 28.52% sensitivity, never online together, A leaves and B joins within a minute, same chat quirks. C: 100%, online with A. */
    private static void seed() {
        ProfileStore st = PlayerProfilerMod.store();
        Models m = PlayerProfilerMod.models();
        long now = System.currentTimeMillis(), day = 86_400_000L, hour = 3_600_000L;
        Random r = new Random(7);
        PlayerProfile a = st.getOrCreate(A, now - 9 * day), b = st.getOrCreate(B, now - 9 * day), c = st.getOrCreate(C, now - 9 * day);
        st.noteName(a, "Sputnik_A", now - 9 * day, "seen");
        st.noteName(b, "Sputnik_B", now - 8 * day, "seen");
        st.noteName(c, "RandomGuy", now - 9 * day, "seen");
        for (int i = 0; i < 8; i++) {
            long s = now - (9 - i) * day + 19 * hour;
            a.addSession(s, s + hour);
            b.addSession(s + hour + 40_000, s + 2 * hour);       // joins 40 s after A leaves
            c.addSession(s + 10 * 60_000, s + 50 * 60_000);      // online with A
            a.addPing(s, List.of(48, 50, 51, 49, 52));
            b.addPing(s, List.of(51, 49, 50, 53, 50));
            c.addPing(s, List.of(140, 150, 139, 145, 160));
        }
        a.lastSeen = now - 3 * hour;
        b.lastSeen = now - 2 * hour;
        sens(a, 31.51, r, 150, now - 9 * day);    // A nudged the slider since
        sens(a, 28.52, r, 300, now - 2 * day);
        sens(b, 28.52, r, 300, now - day);
        sens(c, 100, r, 300, now - day);
        habits(a, 18, 20, 2, 12, 6, 12);
        habits(b, 15, 17, 1, 9, 4, 9);
        habits(c, 1, 20, 10, 14, 0, 14);
        for (int i = 0; i < 5; i++) {
            a.addClient("layers:126"); a.addClient("hand:left");
            b.addClient("layers:126"); b.addClient("hand:left");
            c.addClient("layers:127"); c.addClient("hand:right");
        }
        for (int i = 0; i < 12; i++) {
            a.addClock(1230 + r.nextInt(60));
            b.addClock(1240 + r.nextInt(60));
            c.addClock(-310 + r.nextInt(60));
        }
        a.near.put(C.toString(), 340);
        c.near.put(A.toString(), 340);
        String[] quirk = {"bruh thats so sus ngl", "nah im chillin fr", "wait wut happend", "lmaooo ur so bad ngl", "who wanna team fr",
            "im lagging so hard rn", "gg ez ngl", "thats crazy fr fr", "wut did i even do", "ngl that was clean"};
        String[] other = {"Hello everyone.", "Good game, well played!", "Could someone explain the rules?", "I believe the murderer is Steve.",
            "That was an interesting round.", "Thank you for the help.", "Let's stay together this time.", "Nice shot!"};
        var vocab = m.chat == null ? null : m.chat.vocab;
        for (int i = 0; i < 40; i++) {
            String qa = quirk[r.nextInt(quirk.length)], qb = quirk[r.nextInt(quirk.length)], oc = other[r.nextInt(other.length)];
            a.addChat(qa, 2 + 3 * r.nextDouble(), List.of("ngl", "wut", "happend"), dev.profiler.core.Lingo.markers(qa, dev.profiler.core.ChatStyle.words(qa), vocab));
            b.addChat(qb, 2 + 3 * r.nextDouble(), List.of("ngl", "wut", "happend"), dev.profiler.core.Lingo.markers(qb, dev.profiler.core.ChatStyle.words(qb), vocab));
            c.addChat(oc, 4 + 6 * r.nextDouble(), List.of(), dev.profiler.core.Lingo.markers(oc, dev.profiler.core.ChatStyle.words(oc), vocab));
            long t = now - (40 - i) * 5 * hour;
            a.addLine(t, qa);
            b.addLine(t + 60_000, qb);
            c.addLine(t + 120_000, oc);
        }
        if (m.move != null && m.move.mu != null) {
            for (int i = 0; i < 40; i++) {
                a.addWindow(window(m, r, 0.8));
                b.addWindow(window(m, r, 0.8));
                c.addWindow(window(m, r, -0.8));
            }
        }
        a.hitDealt(C.toString());
        PlayerProfile pass = st.getOrCreate(UUID.fromString("5b0e1e7a-3c1f-4c55-9d2e-0a1b2c3d4e04"), now - hour);
        st.noteName(pass, "Passerby", now - hour, "seen");
        pass.addSession(now - hour, now - hour + 20_000);     // 20 s, nothing else: hidden in the list
        PlayerProfile m1 = st.getOrCreate(M1, now - 5 * day), m2 = st.getOrCreate(M2, now - 5 * day);
        st.noteName(m1, "Main_One", now - 5 * day, "seen");
        st.noteName(m2, "Main_Two", now - 5 * day, "seen");
        m1.addSession(now - 5 * day, now - 5 * day + hour);
        m2.addSession(now - 4 * day, now - 4 * day + hour);
        st.groups.join(M1.toString(), M2.toString());
        st.notes.set(A.toString(), "friend from school");
        PlayerProfilerMod.LOG.info("[Player Profiler] SELFTEST seeded 5 synthetic profiles");
    }

    private static double[] window(Models m, Random r, double shift) {
        double[] f = new double[MoveWindow.NF];
        for (int i = 0; i < f.length; i++) f[i] = m.move.mu[i] + m.move.sd[i] * (shift * (i % 3 == 0 ? 1 : -0.5) + 0.3 * r.nextGaussian());
        return f;
    }

    private static void sens(PlayerProfile p, double pct, Random r, int n, long t0) {
        double step = Sensitivity.step(pct);
        for (int i = 0; i < n; i++) p.addSensDelta((float) (step * (1 + r.nextInt(40)) * (r.nextBoolean() ? 1 : -1)), t0 + i * 1000L);
    }

    private static void habits(PlayerProfile p, int... yesN) {
        for (int h = 0; h < yesN.length / 2; h++)
            for (int i = 0; i < yesN[2 * h + 1]; i++) p.addHabit(h, i < yesN[2 * h]);
    }
}
