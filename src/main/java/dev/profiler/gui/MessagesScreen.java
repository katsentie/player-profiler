package dev.profiler.gui;

import dev.profiler.data.PlayerProfile;
import dev.profiler.ui.Similar;
import dev.profiler.ui.Text;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Everything a player said in chat that this client saw, newest day first, with a search box. */
public final class MessagesScreen extends Screen {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ROOT);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    private final Screen parent;
    private final PlayerProfile profile;
    private final UUID uuid;
    private final ClickRescue rescue = new ClickRescue();
    private String query;
    private EditBox search;
    private Widgets.TextPanel panel;
    private int shown, total;

    public MessagesScreen(Screen parent, PlayerProfile p, String filter) {
        super(Component.literal(p.currentName() + " - messages"));
        this.parent = parent;
        this.profile = p;
        this.uuid = Text.uuid(p.uuid);
        this.query = filter == null ? "" : filter;
    }

    private int panelW() { return Math.min(width - 20, 560); }
    private int panelL() { return width / 2 - panelW() / 2; }

    @Override
    protected void init() {
        int top = 44;
        search = new EditBox(font, panelL(), top, panelW(), 18, Component.literal("Search"));
        search.setMaxLength(60);
        search.setValue(query);
        search.setHint(Component.literal("Search their messages").withStyle(ChatFormatting.DARK_GRAY));
        search.setResponder(s -> { query = s; refresh(); });
        addRenderableWidget(search);
        panel = new Widgets.TextPanel(panelL(), top + 22, panelW(), height - 32 - top - 22);
        addRenderableWidget(panel);
        int bw = 100;
        addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(width / 2 - bw - 4, height - 26, bw, 20).build());
        Button prof = Button.builder(Component.literal("Profile"), b -> minecraft.gui.setScreen(new PlayerScreen(this, profile)))
            .bounds(width / 2 + 4, height - 26, bw, 20).build();
        prof.active = !(parent instanceof PlayerScreen);
        addRenderableWidget(prof);
        refresh();
    }

    private void refresh() {
        if (panel == null) return;
        List<PlayerProfile.ChatLine> all = Similar.lines(profile, null);
        List<PlayerProfile.ChatLine> ls = query.isBlank() ? all : Similar.lines(profile, query);
        total = all.size();
        shown = ls.size();
        List<Component> out = new ArrayList<>();
        // days newest first, messages in order within a day
        int end = ls.size();
        while (end > 0) {
            LocalDate day = date(ls.get(end - 1).t);
            int start = end - 1;
            while (start > 0 && date(ls.get(start - 1).t).equals(day)) start--;
            if (!out.isEmpty()) out.add(Component.empty());
            out.add(Component.literal(DAY.format(day)).withColor(Text.ACCENT));
            for (int i = start; i < end; i++) {
                PlayerProfile.ChatLine l = ls.get(i);
                MutableComponent c = Component.literal(TIME.format(Instant.ofEpochMilli(l.t).atZone(ZoneId.systemDefault())) + "  ").withColor(0x6A6A6A);
                c.append(highlight(l.m));
                out.add(c);
            }
            end = start;
        }
        if (out.isEmpty()) out.add(Component.literal(total == 0
            ? "No messages from them yet. New ones are kept from now on, and older ones come from your game logs."
            : "No message contains \"" + query + "\".").withColor(0x8A8A8A));
        panel.setLines(out);
    }

    private static LocalDate date(long t) { return Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate(); }

    /** The message with the searched text in gold. */
    private Component highlight(String m) {
        if (query.isBlank()) return Component.literal(m).withColor(0xFFFFFF);
        MutableComponent c = Component.empty();
        String lo = m.toLowerCase(Locale.ROOT), q = query.toLowerCase(Locale.ROOT);
        int from = 0, i;
        while ((i = lo.indexOf(q, from)) >= 0) {
            if (i > from) c.append(Component.literal(m.substring(from, i)).withColor(0xFFFFFF));
            c.append(Component.literal(m.substring(i, i + q.length())).withColor(Text.ACCENT));
            from = i + q.length();
        }
        if (from < m.length()) c.append(Component.literal(m.substring(from)).withColor(0xFFFFFF));
        return c;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        int mx = g.mouseX();
        int my = g.mouseY();
        super.extractRenderState(g);
        rescue.frame(this, mx, my);
        int l = panelL();
        Widgets.head(g, uuid, l, 6, 32);
        g.text(font, profile.currentName(), l + 40, 9, 0xFFFFFFFF, true);
        String sub = query.isBlank() ? total + " messages" : shown + " of " + total + " messages";
        g.text(font, sub, l + 40, 22, 0xFF8A8A8A, false);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
        rescue.onEvent(click);
        return super.mouseClicked(click, doubled);
    }

    /** Dev selftest only. */
    public void searchForTest(String q) { search.setValue(q); }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
