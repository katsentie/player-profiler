package dev.profiler.gui;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.analysis.LinkScorer;
import dev.profiler.data.PlayerProfile;
import dev.profiler.ui.DataDoc;
import dev.profiler.ui.Text;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import org.joml.Matrix3x2fStack;

/** Why two accounts look like one person: the probability, every reason with its weight, both side by side. */
public final class CompareScreen extends Screen {
    private final ClickRescue rescue = new ClickRescue();
    private final Screen parent;
    private final PlayerProfile a, b;
    private DocView doc;
    private volatile LinkScorer.Link link;
    private volatile DataDoc data;

    public CompareScreen(Screen parent, PlayerProfile a, PlayerProfile b) {
        super(Component.literal(a.currentName() + " vs " + b.currentName()));
        this.parent = parent;
        this.a = a;
        this.b = b;
        PlayerProfilerMod.analyzer().submitUi(() -> {
            LinkScorer.Link l = PlayerProfilerMod.analyzer().pair(a, b);
            data = DataDoc.compare(l, PlayerProfilerMod.analyzer().models());
            link = l;
            Minecraft.getInstance().execute(() -> { if (doc != null) doc.setDoc(data); });
        });
    }

    private int panelW() { return Math.min(width - 20, 640); }
    private int panelL() { return width / 2 - panelW() / 2; }

    @Override
    protected void init() {
        doc = new DocView(panelL(), 46, panelW(), height - 32 - 46, null);
        doc.setDoc(data);
        addRenderableWidget(doc);
        int bw = 96, x = width / 2 - (4 * bw + 12) / 2;
        boolean one = PlayerProfilerMod.store().groups.same(a.uuid, b.uuid);
        addRenderableWidget(Button.builder(Component.literal(one ? "Unconfirm" : "Confirm alt"), btn -> {
            var groups = PlayerProfilerMod.store().groups;
            if (one) groups.leave(b.uuid); else groups.join(a.uuid, b.uuid);
            PlayerProfilerMod.saveSoon();
            minecraft.gui.setScreen(new CompareScreen(parent, a, b));
        }).bounds(x + 3 * (bw + 4), height - 26, bw, 20).tooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(
            one ? "Take " + b.currentName() + " out of this person's confirmed accounts" : "Mark these two (and anyone already confirmed with either) as one person"))).build());
        addRenderableWidget(Button.builder(Component.literal("Back"), btn -> onClose()).bounds(x, height - 26, bw, 20).build());
        addRenderableWidget(Button.builder(Component.literal(a.currentName()), btn -> open(a)).bounds(x + bw + 4, height - 26, bw, 20).build());
        addRenderableWidget(Button.builder(Component.literal(b.currentName()), btn -> open(b)).bounds(x + 2 * (bw + 4), height - 26, bw, 20).build());
    }

    private void open(PlayerProfile p) {
        Minecraft.getInstance().gui.setScreen(new PlayerScreen(this, p));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        int mx = g.mouseX();
        int my = g.mouseY();
        super.extractRenderState(g);
        rescue.frame(this, mx, my);
        int l = panelL(), r = l + panelW();
        Widgets.head(g, Text.uuid(a.uuid), l, 6, 32);
        g.text(font, a.currentName(), l + 38, 18, 0xFFFFFFFF, true);
        Widgets.head(g, Text.uuid(b.uuid), r - 32, 6, 32);
        g.text(font, b.currentName(), r - 38 - font.width(b.currentName()), 18, 0xFFFFFFFF, true);
        LinkScorer.Link lk = link;
        String p = lk == null ? "..." : Text.verdict(lk);
        int col = lk == null ? 0xFF888888 : 0xFF000000 | Text.verdictColor(lk);
        int big = font.width(p) * 2 <= panelW() - 2 * (44 + Math.max(font.width(a.currentName()), font.width(b.currentName()))) ? 2 : 1;
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(width / 2f - font.width(p) * big / 2f, big == 2 ? 6 : 13);
        pose.scale(big, big);
        g.text(font, p, 0, 0, col, true);
        pose.popMatrix();
        String sub = lk == null ? "" : lk.confirmed() ? "same person" : lk.marked() ? "people" : lk.unknown() ? Text.checksLine(lk) : "same person · " + Text.checksLine(lk);
        // between the two names; the list of what was compared goes first when there is no room
        int room = panelW() - 2 * (44 + Math.max(font.width(a.currentName()), font.width(b.currentName())));
        if (sub != null && font.width(sub) > room && sub.indexOf(':') > 0) sub = sub.substring(0, sub.indexOf(':'));
        g.text(font, sub, width / 2 - font.width(sub) / 2, 26, 0xFF7A7A7A, false);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
        rescue.onEvent(click);
        return super.mouseClicked(click, doubled);
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(parent);
    }
}
