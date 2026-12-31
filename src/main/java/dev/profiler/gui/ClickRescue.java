package dev.profiler.gui;

import dev.profiler.PlayerProfilerMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import org.lwjgl.sdl.SDLMouse;
import org.lwjgl.sdl.SDLVideo;

/**
 * Left clicks that never reach the screen as an event get replayed from the raw button state.
 *
 * <p>Added when real clicks on rows did nothing. The cause was the rows looking for button 0 while the game
 * sends 1 for left, not another mod; that is fixed (2026-12-22) and this stays only as a fallback. If the log
 * never shows a replay again it can go.
 * Each frame this reads the left button straight from SDL. A press with no matching {@code mouseClicked}
 * a few frames later is sent to the screen as a normal click, and logged so the culprit can be found.
 */
public final class ClickRescue {
    /** Self-test only: stands in for the physical left button. */
    public static volatile java.util.function.BooleanSupplier testButton;

    /** 1 since the game moved to SDL (it was 0 before). */
    static final int LEFT = com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT;

    private static final int SETTLE_FRAMES = 3;
    private static final long SETTLE_MS = 80, SLACK_MS = 250;

    private boolean primed, wasDown;
    private int frames = -1;
    private long edgeAt, lastEventAt;
    private double ex, ey;

    /** The screen received a real left click. */
    void onEvent(MouseButtonEvent e) {
        if (e.button() == LEFT) lastEventAt = System.currentTimeMillis();
    }

    /** Once per frame, from extractRenderState, with the mouse in GUI coordinates. */
    void frame(Screen s, int mx, int my) {
        boolean down;
        try {
            java.util.function.BooleanSupplier t = testButton;
            if (t != null) {
                down = t.getAsBoolean();
            } else {
                // SDL's button state also follows clicks made in other windows: only trust it while this
                // window has the keyboard focus and the pointer is over it
                Minecraft mc = Minecraft.getInstance();
                long win = mc.getWindow().handle();
                down = mc.isWindowActive()
                    && (SDLVideo.SDL_GetWindowFlags(win) & SDLVideo.SDL_WINDOW_INPUT_FOCUS) != 0
                    && SDLMouse.SDL_GetMouseFocus() == win
                    && (SDLMouse.nSDL_GetMouseState(0L, 0L) & SDLMouse.SDL_BUTTON_LMASK) != 0;
            }
        } catch (Throwable t) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!primed) {
            // the button may still be held from the click that opened this screen: that press isn't ours
            primed = true;
            wasDown = down;
            return;
        }
        if (down && !wasDown) {
            frames = 0;
            edgeAt = now;
            ex = mx;
            ey = my;
        }
        wasDown = down;
        if (frames < 0 || ++frames < SETTLE_FRAMES || now - edgeAt < SETTLE_MS) return;
        frames = -1;
        if (lastEventAt >= edgeAt - SLACK_MS) return; // the event arrived normally
        double x = ex, y = ey;
        PlayerProfilerMod.LOG.info("[Player Profiler] a left click at {},{} on {} never arrived as an event (another mod took it); replaying it",
            (int) x, (int) y, s.getClass().getSimpleName());
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.gui.screen() != s) return;
            MouseButtonEvent e = new MouseButtonEvent(x, y, new MouseButtonInfo(LEFT, 0));
            s.mouseClicked(e, false);
            if (mc.gui.screen() == s) s.mouseReleased(e);
        });
    }
}
