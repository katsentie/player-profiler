package dev.profiler.gui;

import dev.profiler.ui.DataDoc;
import dev.profiler.ui.Text;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Scrollable two-column layout of a {@link DataDoc}: section cards with tables, bars, sparklines and tags. */
public final class DocView extends AbstractWidget {
    private static final int PAD = 6, GAP = 6, ROW = 11, LABEL = 0xFF7A7A7A, VALUE = 0xFFE0E0E0;

    private DataDoc doc;
    private Component empty = Component.literal("...");
    private final Consumer<String> openPlayer;
    private final Widgets.Hits hits = new Widgets.Hits();
    private double scroll;
    private int contentH;

    public DocView(int x, int y, int w, int h, Consumer<String> openPlayer) {
        super(x, y, w, h, Component.literal("all data"));
        this.openPlayer = openPlayer;
    }

    public void setDoc(DataDoc d) { doc = d; }

    private Font font() { return Minecraft.getInstance().font; }

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor g) {
        int mx = g.mouseX();
        int my = g.mouseY();
        int l = getX(), t = getY(), w = getWidth(), h = getHeight();
        hits.clear();
        DataDoc d = doc;
        if (d == null) {
            g.centeredText(font(), empty, l + w / 2, t + h / 2 - 4, 0xFFAAAAAA);
            return;
        }
        int cols = w >= 460 ? 2 : 1, cw = (w - 6 - (cols - 1) * GAP) / cols;
        int[] colY = new int[cols];
        scroll = Math.clamp(scroll, 0, Math.max(0, contentH - h));
        g.enableScissor(l, t, l + w, t + h);
        for (DataDoc.Section s : d.sections) {
            int c = 0;
            for (int i = 1; i < cols; i++) if (colY[i] < colY[c]) c = i;
            int x = l + c * (cw + GAP), y = t + colY[c] - (int) scroll;
            int sh = section(null, s, x, y, cw, 0, 0);
            if (y + sh >= t && y <= t + h) section(g, s, x, y, cw, mx, my);
            colY[c] += sh + GAP;
        }
        g.disableScissor();
        int max = 0;
        for (int v : colY) max = Math.max(max, v);
        contentH = max;
        if (contentH > h) {
            int th = Math.max(16, h * h / contentH);
            int ty = t + (int) ((h - th) * (scroll / (contentH - h)));
            g.fill(l + w - 3, ty, l + w - 1, ty + th, 0x88FFFFFF);
        }
        if (isMouseOver(mx, my)) {
            Widgets.Hits.Zone z = hits.at(mx, my);
            if (z != null && z.tip() != null && !z.tip().isEmpty()) g.setComponentTooltipForNextFrame(font(), z.tip(), mx, my);
        }
    }

    /** Draws (g != null) or measures (g == null) a section card; returns its height. */
    private int section(GuiGraphicsExtractor g, DataDoc.Section s, int x, int y, int w, int mx, int my) {
        Font f = font();
        int h = PAD + ROW + 2;
        List<Integer> hs = new ArrayList<>();
        for (DataDoc.Block b : s.blocks()) {
            int bh = block(null, b, 0, 0, w - 2 * PAD);
            hs.add(bh);
            h += bh + 6;
        }
        h += PAD - 6;
        if (g == null) return h;
        g.fill(x, y, x + w, y + h, 0x99000000);
        g.outline(x, y, w, h, 0x22FFFFFF);
        g.text(f, s.title(), x + PAD, y + PAD, 0xFFFFFFFF, false);
        if (s.note() != null) {
            int nx = x + PAD + f.width(s.title()) + 8;
            g.text(f, Widgets.clip(f, Component.literal(s.note()), x + w - PAD - nx), nx, y + PAD, 0xFF6A6A6A, false);
        }
        int by = y + PAD + ROW + 2;
        for (int i = 0; i < s.blocks().size(); i++) {
            block(g, s.blocks().get(i), x + PAD, by, w - 2 * PAD);
            by += hs.get(i) + 6;
        }
        return h;
    }

    private int block(GuiGraphicsExtractor g, DataDoc.Block b, int x, int y, int w) {
        return switch (b) {
            case DataDoc.KV kv -> kv(g, kv, x, y, w);
            case DataDoc.Table t -> table(g, t, x, y, w);
            case DataDoc.Bars bs -> bars(g, bs, x, y, w);
            case DataDoc.Spark sp -> spark(g, sp, x, y, w);
            case DataDoc.Tags tg -> tags(g, tg, x, y, w);
            case DataDoc.Lines ls -> lines(g, ls, x, y, w);
        };
    }

    private int kv(GuiGraphicsExtractor g, DataDoc.KV kv, int x, int y, int w) {
        Font f = font();
        int need = 0;
        for (String[] p : kv.pairs()) need = Math.max(need, f.width(p[0]) + f.width(p[1]) + 10);
        int per = 2 * need + 10 <= w ? 2 : 1;
        int n = kv.pairs().size(), rows = (n + per - 1) / per;
        if (g == null) return rows * ROW;
        int cw = per == 2 ? (w - 10) / 2 : w;
        for (int i = 0; i < n; i++) {
            int cx = x + (i / rows) * (cw + 10), cy = y + (i % rows) * ROW;
            String k = kv.pairs().get(i)[0], v = kv.pairs().get(i)[1];
            int vw = Math.min(f.width(v), cw - 30);
            g.text(f, Widgets.clip(f, Component.literal(k), cw - vw - 6), cx, cy, LABEL, false);
            g.text(f, Widgets.clip(f, Component.literal(v), vw + 1), cx + cw - vw, cy, VALUE, false);
            if (f.width(v) > vw) hits.add(cx, cy, cw, ROW, List.of(Component.literal(v)), null);
        }
        return rows * ROW;
    }

    private int table(GuiGraphicsExtractor g, DataDoc.Table t, int x, int y, int w) {
        int h = ROW + t.rows().size() * ROW + (t.more() != null ? ROW : 0);
        if (g == null) return h;
        Font f = font();
        int[] cx = new int[t.cols().length + 1];
        cx[0] = x;
        for (int c = 0; c < t.cols().length; c++) cx[c + 1] = cx[c] + Math.round(t.widths()[c] * w);
        cx[t.cols().length] = x + w;
        for (int c = 0; c < t.cols().length; c++) cell(g, f, t.cols()[c], c, cx, y, LABEL);
        g.fill(x, y + ROW - 2, x + w, y + ROW - 1, 0x33FFFFFF);
        int ry = y + ROW;
        for (int i = 0; i < t.rows().size(); i++, ry += ROW) {
            DataDoc.Row r = t.rows().get(i);
            if (i % 2 == 1) g.fill(x, ry - 1, x + w, ry + ROW - 1, 0x14FFFFFF);
            int indent = 0;
            if (r.uuid() != null) {
                Widgets.head(g, Text.uuid(r.uuid()), x, ry, 8);
                indent = 11;
            }
            for (int c = 0; c < r.cells().length && c < t.cols().length; c++) {
                if (c == 0) {
                    g.text(f, Widgets.clip(f, Component.literal(r.cells()[0]), cx[1] - x - indent - 4), x + indent, ry, VALUE, false);
                } else cell(g, f, r.cells()[c], c, cx, ry, VALUE);
            }
            List<Component> tip = r.tip() == null ? null : Widgets.lines(r.tip());
            Runnable click = r.uuid() != null && openPlayer != null ? () -> openPlayer.accept(r.uuid()) : null;
            if (r.uuid() != null && tip == null) tip = List.of(Component.literal("open " + r.cells()[0]).withColor(0xAAAAAA));
            if (tip != null || click != null) hits.add(x, ry - 1, w, ROW, tip, click);
        }
        if (t.more() != null) g.text(f, t.more(), x, ry, 0xFF555555, false);
        return h;
    }

    private static void cell(GuiGraphicsExtractor g, Font f, String s, int c, int[] cx, int y, int color) {
        int room = cx[c + 1] - cx[c] - 4;
        var t = Widgets.clip(f, Component.literal(s), room);
        if (c == 0) g.text(f, t, cx[0], y, color, false);
        else g.text(f, t, cx[c + 1] - f.width(t), y, color, false);
    }

    private int bars(GuiGraphicsExtractor g, DataDoc.Bars bs, int x, int y, int w) {
        int h = bs.bars().size() * ROW;
        if (g == null) return h;
        Font f = font();
        int lw = 0;
        for (DataDoc.Bar b : bs.bars()) lw = Math.max(lw, f.width(b.label()));
        lw = Math.min(lw + 6, w / 2);
        int bx = x + lw, bw = w - lw - 30;
        for (int i = 0; i < bs.bars().size(); i++) {
            DataDoc.Bar b = bs.bars().get(i);
            int ry = y + i * ROW;
            g.text(f, Widgets.clip(f, Component.literal(b.label()), lw - 4), x, ry, 0xFFBBBBBB, false);
            g.fill(bx, ry + 2, bx + bw, ry + 6, 0xFF2A2A2A);
            double v = b.value();
            if (bs.diverging()) {
                int mid = bx + bw / 2, end = mid + (int) Math.round(v * bw / 2);
                g.fill(mid, ry + 1, mid + 1, ry + 7, 0xFF555555);
                int col = Math.abs(v) >= 0.4 ? Text.BAR_HI : Text.BAR;
                g.fill(Math.min(mid, end), ry + 2, Math.max(mid, end) + (end == mid ? 0 : 0), ry + 6, col);
            } else {
                int fw = (int) Math.round(bw * Math.max(0, Math.min(1, v)));
                g.fill(bx, ry + 2, bx + fw, ry + 6, v >= 0.75 || v <= 0.25 ? Text.BAR_HI : Text.BAR);
            }
            g.text(f, b.text(), x + w - f.width(b.text()), ry, VALUE, false);
            if (b.tip() != null) hits.add(x, ry, w, ROW, Widgets.lines(b.tip()), null);
        }
        return h;
    }

    private int spark(GuiGraphicsExtractor g, DataDoc.Spark sp, int x, int y, int w) {
        int ch = 26, h = ch + ROW;
        if (g == null) return h;
        Font f = font();
        double[] v = sp.values();
        double max = 0;
        for (double d : v) max = Math.max(max, d);
        g.fill(x, y + ch, x + w, y + ch + 1, 0xFF2A2A2A);
        if (v.length > 0 && max > 0) {
            double bw = (double) w / v.length;
            for (int i = 0; i < v.length; i++) {
                int x0 = x + (int) Math.round(i * bw), x1 = Math.max(x0 + 1, x + (int) Math.round((i + 1) * bw) - (bw >= 3 ? 1 : 0));
                int bh = Math.max(1, (int) Math.round((ch - 2) * v[i] / max));
                g.fill(x0, y + ch - bh, x1, y + ch, i == v.length - 1 ? 0xFFAAAAAA : Text.BAR);
                if (sp.tips() != null) hits.add(x0, y, Math.max(1, x1 - x0), ch, List.of(Component.literal(sp.tips()[i])), null);
            }
        }
        g.text(f, sp.low(), x, y + ch + 2, 0xFF555555, false);
        g.text(f, sp.high(), x + w - f.width(sp.high()), y + ch + 2, 0xFF555555, false);
        return h;
    }

    private int lines(GuiGraphicsExtractor g, DataDoc.Lines ls, int x, int y, int w) {
        Font f = font();
        int vw = f.width("+10.0") + 4, bw = 36, tx = x + vw + bw + 6, ry = y;
        for (DataDoc.Line l : ls.lines()) {
            var wrapped = f.split(Component.literal(l.text()), Math.max(40, x + w - tx));
            int lh = Math.max(1, wrapped.size()) * (ROW - 1) + 3;
            if (g != null) {
                g.text(f, l.value(), x + vw - 4 - f.width(l.value()), ry, 0xFF000000 | l.color(), false);
                int bx = x + vw, mid = bx + bw / 2, end = mid + (int) Math.round(l.bar() * bw / 2);
                g.fill(bx, ry + 3, bx + bw, ry + 5, 0xFF2A2A2A);
                g.fill(Math.min(mid, end), ry + 2, Math.max(mid, end), ry + 6, 0xFF000000 | l.color());
                g.fill(mid, ry + 1, mid + 1, ry + 7, 0xFF666666);
                for (int k = 0; k < wrapped.size(); k++) g.text(f, wrapped.get(k), tx, ry + k * (ROW - 1), VALUE, false);
                if (l.tip() != null) hits.add(x, ry - 1, w, lh, Widgets.lines(l.tip()), null);
            }
            ry += lh;
        }
        return ry - y;
    }

    private int tags(GuiGraphicsExtractor g, DataDoc.Tags tg, int x, int y, int w) {
        Font f = font();
        int cx = x, cy = y;
        for (String[] t : tg.tags()) {
            int tw = f.width(t[0]) + f.width(t[1]) + 14;
            if (cx + tw > x + w && cx > x) { cx = x; cy += Widgets.CHIP_H + 3; }
            if (g != null) {
                g.fill(cx, cy, cx + tw, cy + Widgets.CHIP_H, 0x1EFFFFFF);
                g.text(f, t[0], cx + 4, cy + 3, VALUE, false);
                g.text(f, t[1], cx + tw - 4 - f.width(t[1]), cy + 3, 0xFF8A8A8A, false);
            }
            cx += tw + 3;
        }
        return cy - y + Widgets.CHIP_H;
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double h, double v) {
        if (!isMouseOver(mx, my)) return false;
        scroll = Math.clamp(scroll - v * 20, 0, Math.max(0, contentH - getHeight()));
        return true;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
        if (!isMouseOver(click.x(), click.y()) || click.button() != ClickRescue.LEFT) return false;
        Widgets.Hits.Zone z = hits.at(click.x(), click.y());
        if (z != null && z.click() != null) {
            z.click().run();
            return true;
        }
        return false;
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput out) {}
}
