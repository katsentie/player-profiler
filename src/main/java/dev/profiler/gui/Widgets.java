package dev.profiler.gui;

import dev.profiler.ui.Text;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import org.joml.Matrix3x2fStack;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Small vanilla-style widgets for the profiler screens. */
public final class Widgets {
    private Widgets() {}

    /** Draws a player head by scaling the 8 px head sprite text component. */
    public static void head(GuiGraphicsExtractor g, UUID uuid, int x, int y, int size) {
        if (!Text.hasHead(uuid)) {
            g.fill(x, y, x + size, y + size, 0xFF3A3A3A);
            g.outline(x, y, size, size, 0xFF555555);
            return;
        }
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x, y);
        float sc = size / 8f;
        pose.scale(sc, sc);
        g.text(Minecraft.getInstance().font, Text.head(uuid), 0, 0, 0xFFFFFFFF, false);
        pose.popMatrix();
    }

    /** Scrollable list of player rows: head (or two), title, grey detail line, right label, hover tooltip. */
    public static final class Rows extends AbstractWidget {
        /** head null: no head at all. more: further heads after the first two. */
        public record Row(UUID head, UUID head2, Component title, Component detail, Component right, List<Component> tooltip, Runnable onClick, List<Component> cols,
                          List<UUID> more, boolean section) {
            public Row(UUID head, UUID head2, Component title, Component detail, Component right, List<Component> tooltip, Runnable onClick, List<Component> cols) {
                this(head, head2, title, detail, right, tooltip, onClick, cols, List.of(), false);
            }

            /** A heading between rows, with a note on the right. */
            public static Row section(String title, String note) {
                return new Row(null, null, Component.literal(title).withColor(Text.ACCENT), null, note == null ? null : Component.literal(note).withColor(0x7A7A7A),
                    null, null, null, List.of(), true);
            }

            public Row(UUID head, UUID head2, Component title, Component detail, Component right, List<Component> tooltip, Runnable onClick) {
                this(head, head2, title, detail, right, tooltip, onClick, null);
            }
        }

        private static final int H = 24, HEAD = 16, HEADER = 13;
        private List<Row> rows = new ArrayList<>();
        private String[] headers;
        private int[] colW;
        private Component empty = Component.literal("Nothing here yet.");
        private double scroll;

        public Rows(int x, int y, int w, int h) {
            super(x, y, w, h, Component.literal("players"));
        }

        public void setRows(List<Row> r) {
            rows = r;
            scroll = Math.clamp(scroll, 0, maxScroll());
        }

        public void setEmpty(Component c) { empty = c; }

        /** Right-aligned value columns (rightmost last) with small headers above them. */
        public void setColumns(String[] headers, int[] widths) {
            this.headers = headers;
            this.colW = widths;
        }

        private int headerH() { return headers == null ? 0 : HEADER; }

        private int colsW() {
            int w = 0;
            if (colW != null) for (int c : colW) w += c;
            return w;
        }

        private double maxScroll() { return Math.max(0, rows.size() * H - (getHeight() - headerH())); }

        @Override
        protected void extractWidgetRenderState(GuiGraphicsExtractor g) {
            int mx = g.mouseX();
            int my = g.mouseY();
            Font font = Minecraft.getInstance().font;
            int l = getX(), t = getY(), r = l + getWidth(), b = t + getHeight();
            g.fill(l, t, r, b, 0x88000000);
            g.outline(l, t, getWidth(), getHeight(), 0xFF000000);
            if (rows.isEmpty()) {
                g.centeredText(font, empty, l + getWidth() / 2, t + getHeight() / 2 - 4, 0xFFAAAAAA);
                return;
            }
            Row hoveredRow = null;
            if (headers != null) {
                int cx = r - 10;
                for (int c = headers.length - 1; c >= 0; c--) {
                    g.text(font, headers[c], cx - font.width(headers[c]), t + 3, 0xFF6A6A6A, false);
                    cx -= colW[c];
                }
                g.fill(l + 1, t + HEADER - 1, r - 1, t + HEADER, 0x33FFFFFF);
                t += HEADER;
            }
            g.enableScissor(l + 1, t + 1, r - 1, b - 1);
            for (int i = 0; i < rows.size(); i++) {
                int y = t - (int) scroll + i * H;
                if (y + H < t || y > b) continue;
                Row row = rows.get(i);
                if (row.section()) {
                    g.fill(l + 1, y, r - 1, y + H - 1, 0x44000000);
                    int rw = row.right() == null ? 0 : font.width(row.right()) + 10;
                    g.text(font, clip(font, row.title(), r - l - 14 - rw), l + 5, y + 9, 0xFFFFFFFF, false);
                    if (row.right() != null) g.text(font, row.right(), r - 8 - font.width(row.right()), y + 9, 0xFFFFFFFF, false);
                    continue;
                }
                boolean hov = mx >= l && mx < r - 6 && my >= Math.max(y, t) && my < Math.min(y + H, b);
                if (hov) {
                    g.fill(l + 1, y, r - 1, y + H, 0x33FFFFFF);
                    hoveredRow = row;
                }
                g.fill(l + 1, y + H - 1, r - 1, y + H, 0x22FFFFFF);
                int x = l + 5;
                head(g, row.head(), x, y + (H - HEAD) / 2, HEAD);
                x += HEAD + 3;
                if (row.head2() != null) {
                    head(g, row.head2(), x, y + (H - HEAD) / 2, HEAD);
                    x += HEAD + 3;
                }
                for (UUID u : row.more()) {
                    head(g, u, x, y + (H - HEAD) / 2, HEAD);
                    x += HEAD + 3;
                }
                x += 3;
                int rightW = row.right() == null ? 0 : font.width(row.right()) + 10;
                if (row.cols() != null && colW != null) {
                    int cx = r - 10;
                    for (int c = Math.min(row.cols().size(), colW.length) - 1; c >= 0; c--) {
                        Component v = row.cols().get(c);
                        if (v != null) g.text(font, v, cx - font.width(v), y + 8, 0xFFFFFFFF, false);
                        cx -= colW[c];
                    }
                    rightW = colsW() + 4;
                }
                int maxW = r - 8 - rightW - x;
                if (row.detail() == null) {
                    g.text(font, clip(font, row.title(), maxW), x, y + 8, 0xFFFFFFFF, false);
                } else {
                    g.text(font, clip(font, row.title(), maxW), x, y + 3, 0xFFFFFFFF, false);
                    g.text(font, clip(font, row.detail(), maxW), x, y + 13, 0xFF9A9A9A, false);
                }
                if (row.right() != null) g.text(font, row.right(), r - 8 - font.width(row.right()), y + 8, 0xFFFFFFFF, false);
            }
            g.disableScissor();
            double max = maxScroll();
            if (max > 0) {
                int vh = b - t;
                int th = Math.max(16, vh * vh / (rows.size() * H));
                int ty = t + (int) ((vh - th) * (scroll / max));
                g.fill(r - 5, t, r - 1, b, 0x55000000);
                g.fill(r - 5, ty, r - 1, ty + th, 0xFFBBBBBB);
            }
            if (hoveredRow != null && hoveredRow.tooltip() != null && !hoveredRow.tooltip().isEmpty())
                g.setComponentTooltipForNextFrame(font, hoveredRow.tooltip(), mx, my);
        }

        @Override
        public boolean mouseScrolled(double mx, double my, double h, double v) {
            if (!isMouseOver(mx, my)) return false;
            scroll = Math.clamp(scroll - v * H * 0.75, 0, maxScroll());
            return true;
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
            if (!isMouseOver(click.x(), click.y()) || click.button() != ClickRescue.LEFT) return false;
            if (click.y() < getY() + headerH()) return false;
            int i = (int) ((click.y() - getY() - headerH() + scroll) / H);
            if (i >= 0 && i < rows.size() && rows.get(i).onClick() != null) {
                rows.get(i).onClick().run();
                return true;
            }
            return false;
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput out) {}
    }

    /** Wrapped, scrollable lines of styled text. */
    public static final class TextPanel extends AbstractWidget {
        private List<Component> lines = new ArrayList<>();
        private List<FormattedCharSequence> wrapped = new ArrayList<>();
        private double scroll;

        public TextPanel(int x, int y, int w, int h) {
            super(x, y, w, h, Component.literal("profile"));
        }

        public void setLines(List<Component> ls) {
            lines = ls;
            Font font = Minecraft.getInstance().font;
            wrapped = new ArrayList<>();
            for (Component c : ls) wrapped.addAll(font.split(c, getWidth() - 12));
            scroll = Math.clamp(scroll, 0, maxScroll());
        }

        private double maxScroll() { return Math.max(0, wrapped.size() * 10 + 8 - getHeight()); }

        @Override
        protected void extractWidgetRenderState(GuiGraphicsExtractor g) {
            Font font = Minecraft.getInstance().font;
            int l = getX(), t = getY(), r = l + getWidth(), b = t + getHeight();
            g.fill(l, t, r, b, 0x88000000);
            g.outline(l, t, getWidth(), getHeight(), 0xFF000000);
            g.enableScissor(l + 1, t + 1, r - 1, b - 1);
            for (int i = 0; i < wrapped.size(); i++) {
                int y = t + 4 - (int) scroll + i * 10;
                if (y + 10 < t || y > b) continue;
                g.text(font, wrapped.get(i), l + 5, y, 0xFFFFFFFF, false);
            }
            g.disableScissor();
            double max = maxScroll();
            if (max > 0) {
                int th = Math.max(16, (int) (getHeight() * (double) getHeight() / (wrapped.size() * 10 + 8)));
                int ty = t + (int) ((getHeight() - th) * (scroll / max));
                g.fill(r - 5, t, r - 1, b, 0x55000000);
                g.fill(r - 5, ty, r - 1, ty + th, 0xFFBBBBBB);
            }
        }

        @Override
        public boolean mouseScrolled(double mx, double my, double h, double v) {
            if (!isMouseOver(mx, my)) return false;
            scroll = Math.clamp(scroll - v * 15, 0, maxScroll());
            return true;
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput out) {}
    }

    /** Hover areas collected while drawing (tooltip and optional click). */
    public static final class Hits {
        public record Zone(int x, int y, int w, int h, List<Component> tip, Runnable click) {}
        private final List<Zone> zones = new ArrayList<>();
        public void clear() { zones.clear(); }
        public void add(int x, int y, int w, int h, List<Component> tip, Runnable click) { zones.add(new Zone(x, y, w, h, tip, click)); }
        public Zone at(double mx, double my) {
            for (int i = zones.size() - 1; i >= 0; i--) {
                Zone z = zones.get(i);
                if (mx >= z.x && mx < z.x + z.w && my >= z.y && my < z.y + z.h) return z;
            }
            return null;
        }
    }

    public static List<Component> lines(List<String> ls) {
        List<Component> out = new ArrayList<>();
        for (int i = 0; i < ls.size(); i++)
            out.add(Component.literal(ls.get(i)).withStyle(i == 0 ? net.minecraft.ChatFormatting.WHITE : net.minecraft.ChatFormatting.GRAY));
        return out;
    }

    public static final int TILE_H = 36;

    /** A stat tile: small label and note on top, the value at double size below. */
    public static void tile(GuiGraphicsExtractor g, int x, int y, int w, String label, String value, int color, String sub) {
        Font font = Minecraft.getInstance().font;
        g.fill(x, y, x + w, y + TILE_H, 0x99000000);
        g.outline(x, y, w, TILE_H, 0x22FFFFFF);
        g.text(font, label, x + 6, y + 5, 0xFF7A7A7A, false);
        if (sub != null && font.width(label) + font.width(sub) + 16 <= w) g.text(font, sub, x + w - 5 - font.width(sub), y + 5, 0xFF8A8A8A, false);
        int vw = font.width(value);
        Matrix3x2fStack pose = g.pose();
        if (vw * 2 <= w - 12) {
            pose.pushMatrix();
            pose.translate(x + 6, y + 17);
            pose.scale(2, 2);
            g.text(font, value, 0, 0, 0xFF000000 | color, true);
            pose.popMatrix();
        } else {
            g.text(font, value, x + 6, y + 21, 0xFF000000 | color, true);
        }
    }

    public static final int CHIP_H = 13;

    public static int chipW(String text) { return Minecraft.getInstance().font.width(text) + 10; }

    /** A rounded-looking tag in a colour. */
    public static void chip(GuiGraphicsExtractor g, int x, int y, String text, int color, boolean hover) {
        Font font = Minecraft.getInstance().font;
        int w = chipW(text);
        int bg = (hover ? 0x60000000 : 0x38000000) | color;
        g.fill(x + 1, y, x + w - 1, y + CHIP_H, bg);
        g.fill(x, y + 1, x + 1, y + CHIP_H - 1, bg);
        g.fill(x + w - 1, y + 1, x + w, y + CHIP_H - 1, bg);
        g.text(font, text, x + 5, y + 3, 0xFF000000 | color, false);
    }

    /** Text cut to a pixel width with "..." (keeps the style of the first part). */
    static FormattedCharSequence clip(Font font, Component c, int w) {
        if (w <= 0) return FormattedCharSequence.EMPTY;
        if (font.width(c) <= w) return c.getVisualOrderText();
        var parts = font.split(c, Math.max(10, w - font.width("...")));
        return parts.isEmpty() ? FormattedCharSequence.EMPTY : FormattedCharSequence.composite(parts.get(0), Component.literal("...").getVisualOrderText());
    }
}
