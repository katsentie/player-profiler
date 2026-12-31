package dev.profiler.gui;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.data.Notes;
import dev.profiler.data.PlayerProfile;
import dev.profiler.ui.Text;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** Your own note on one account. Saved when you press Done; an empty note removes it. */
public final class NoteScreen extends Screen {
    private final ClickRescue rescue = new ClickRescue();
    private final Screen parent;
    private final PlayerProfile profile;
    private String text;

    public NoteScreen(Screen parent, PlayerProfile p) {
        super(Component.literal("Note on " + p.currentName()));
        this.parent = parent;
        this.profile = p;
        String n = PlayerProfilerMod.store().notes.of(p.uuid);
        this.text = n == null ? "" : n;
    }

    @Override
    protected void init() {
        int w = Math.min(width - 40, 320), x = width / 2 - w / 2, y = height / 2 - 10;
        EditBox box = new EditBox(font, x, y, w, 20, Component.literal("Note"));
        box.setMaxLength(Notes.MAX_LENGTH);
        box.setValue(text);
        box.setResponder(s -> text = s);
        addRenderableWidget(box);
        setInitialFocus(box);
        addRenderableWidget(Button.builder(Component.literal("Done"), b -> {
            PlayerProfilerMod.store().notes.set(profile.uuid, text);
            PlayerProfilerMod.saveSoon();
            onClose();
        }).bounds(width / 2 - 102, y + 28, 100, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Cancel"), b -> onClose()).bounds(width / 2 + 2, y + 28, 100, 20).build());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        int mx = g.mouseX();
        int my = g.mouseY();
        super.extractRenderState(g);
        rescue.frame(this, mx, my);
        int y = height / 2 - 10;
        Widgets.head(g, Text.uuid(profile.uuid), width / 2 - 8, y - 42, 16);
        g.centeredText(font, getTitle(), width / 2, y - 18, 0xFFFFFFFF);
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
