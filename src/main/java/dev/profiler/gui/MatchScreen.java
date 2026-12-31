package dev.profiler.gui;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.data.PlayerProfile;
import dev.profiler.ui.Similar;
import dev.profiler.ui.Text;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** A list of players sharing something (or tied to someone); click one to open them. */
public final class MatchScreen extends Screen {
    private final Screen parent;
    private final ClickRescue rescue = new ClickRescue();
    private volatile Similar.Result result;
    private Widgets.Rows list;

    public MatchScreen(Screen parent, String loadingTitle, Supplier<Similar.Result> compute) {
        super(Component.literal(loadingTitle));
        this.parent = parent;
        PlayerProfilerMod.analyzer().submitUi(() -> {
            Similar.Result r;
            try {
                r = compute.get();
            } catch (RuntimeException e) {
                PlayerProfilerMod.LOG.warn("[Player Profiler] list failed", e);
                r = new Similar.Result(loadingTitle, "couldn't build this list: " + e, List.of());
            }
            result = r;
            Minecraft.getInstance().execute(this::fill);
        });
    }

    private int panelW() { return Math.min(width - 20, 460); }
    private int panelL() { return width / 2 - panelW() / 2; }

    @Override
    protected void init() {
        list = new Widgets.Rows(panelL(), 40, panelW(), height - 34 - 40);
        addRenderableWidget(list);
        addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(width / 2 - 50, height - 26, 100, 20).build());
        fill();
    }

    private void fill() {
        if (list == null) return;
        Similar.Result r = result;
        List<Widgets.Rows.Row> rows = new ArrayList<>();
        if (r != null) for (Similar.Match m : r.rows()) {
            PlayerProfile other = PlayerProfilerMod.store().get(m.uuid());
            Runnable click = other == null ? null : m.word() != null
                ? () -> minecraft.gui.setScreen(new MessagesScreen(this, other, m.word()))
                : () -> minecraft.gui.setScreen(new PlayerScreen(this, other));
            rows.add(new Widgets.Rows.Row(Text.uuid(m.uuid()), null, Component.literal(m.name()),
                m.detail() == null || m.detail().isEmpty() ? null : Component.literal(m.detail()).withColor(0x777777),
                Component.literal(m.value()).withColor(m.color()), null, click));
        }
        list.setRows(rows);
        list.setEmpty(Component.literal(r == null ? "loading..." : "nobody yet"));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        int mx = g.mouseX();
        int my = g.mouseY();
        super.extractRenderState(g);
        rescue.frame(this, mx, my);
        Similar.Result r = result;
        String t = r == null ? getTitle().getString() : r.title() + "  " + r.rows().size();
        g.text(font, t, panelL(), 10, 0xFFFFFFFF, true);
        if (r != null) g.text(font, Widgets.clip(font, Component.literal(r.note()), panelW()), panelL(), 24, 0xFF8A8A8A, false);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
        rescue.onEvent(click);
        return super.mouseClicked(click, doubled);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
