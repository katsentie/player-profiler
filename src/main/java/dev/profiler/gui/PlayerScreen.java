package dev.profiler.gui;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.analysis.LinkScorer;
import dev.profiler.core.Personality;
import dev.profiler.data.PlayerProfile;
import dev.profiler.live.NameApi;
import dev.profiler.ui.Facts;
import dev.profiler.ui.Report;
import dev.profiler.ui.Text;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * One account at a glance: stat tiles, an hours strip, chips for setup / writing / words, trait bars,
 * the people they hang around and fight, and likely alts. Every item explains itself on hover.
 */
public final class PlayerScreen extends Screen {
    private final ClickRescue rescue = new ClickRescue();
    private final Screen parent;
    private final PlayerProfile profile;
    private final UUID uuid;
    private Widgets.Rows alts;
    private int altCount, altStrong, altConfirmed;
    /** Too little recorded about this account itself for "no alts found" to mean anything. */
    private volatile boolean thinProfile;
    private final Widgets.Hits hits = new Widgets.Hits();

    private volatile Facts facts;
    private volatile dev.profiler.ui.DataDoc data;
    private static boolean showAll;     // remembered between players
    private DocView doc;
    private volatile List<LinkScorer.Link> links;
    private String nameStatus;
    private double scroll;
    private int contentH;

    public PlayerScreen(Screen parent, PlayerProfile p) {
        super(Component.literal(p.currentName()));
        this.parent = parent;
        this.profile = p;
        this.uuid = Text.uuid(p.uuid);
        load();
    }

    private int groupsSeen;

    private void load() {
        groupsSeen = PlayerProfilerMod.store().groups.version;
        PlayerProfilerMod.analyzer().submitUi(() -> {
            var an = PlayerProfilerMod.analyzer();
            Facts f = Facts.of(an.summary(profile), an.models(), PlayerProfilerMod.store());
            List<LinkScorer.Link> as = an.alts(profile, 40);
            facts = f;
            thinProfile = an.thin(profile);
            links = as;
            data = dev.profiler.ui.DataDoc.of(an.summary(profile), an.models(), PlayerProfilerMod.store(), an.population());
            minecraft().execute(() -> {
                fillAlts();
                if (doc != null) doc.setDoc(data);
            });
        });
    }

    private static net.minecraft.client.Minecraft minecraft() { return net.minecraft.client.Minecraft.getInstance(); }

    private int panelW() { return Math.min(width - 20, 640); }
    private int panelL() { return width / 2 - panelW() / 2; }
    private int top() { return 46; }
    private int bottom() { return height - 32; }
    private int leftW() { return (int) (panelW() * 0.62); }
    private int rightL() { return panelL() + leftW() + 8; }
    private int rightW() { return panelW() - leftW() - 8; }

    @Override
    protected void init() {
        int tw = 64, tx = panelL() + panelW() - 2 * tw - 4;
        Button ov = Button.builder(Component.literal("Overview"), b -> { showAll = false; rebuildWidgets(); }).bounds(tx, 8, tw, 20).build();
        Button al = Button.builder(Component.literal("All data"), b -> { showAll = true; rebuildWidgets(); }).bounds(tx + tw + 4, 8, tw, 20).build();
        ov.active = showAll;
        al.active = !showAll;
        addRenderableWidget(ov);
        addRenderableWidget(al);
        alts = null;
        doc = null;
        if (showAll) {
            doc = new DocView(panelL(), top(), panelW(), bottom() - top(), u -> {
                PlayerProfile other = PlayerProfilerMod.store().get(u);
                if (other != null && !u.equals(profile.uuid)) minecraft().gui.setScreen(new PlayerScreen(this, other));
            });
            doc.setDoc(data);
            addRenderableWidget(doc);
        } else {
            alts = new Widgets.Rows(rightL(), top() + 12, rightW(), bottom() - top() - 12);
            addRenderableWidget(alts);
        }
        int bw = 100;
        int bx = width / 2 - (3 * bw + 8) / 2;
        addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(bx, height - 26, bw, 20).build());
        addRenderableWidget(Button.builder(Component.literal(PlayerProfilerMod.store().notes.of(profile.uuid) == null ? "Add note" : "Edit note"),
            b -> minecraft().gui.setScreen(new NoteScreen(this, profile))).bounds(bx + 2 * (bw + 4), height - 26, bw, 20)
            .tooltip(Tooltip.create(Component.literal("A note only you see. The player search finds it too."))).build());
        Button names = Button.builder(Component.literal("Check name"), b -> lookupName())
            .bounds(bx + bw + 4, height - 26, bw, 20)
            .tooltip(Tooltip.create(Component.literal("Ask Mojang / playerdb.co for this account's current name")))
            .build();
        names.active = PlayerProfilerMod.config().nameApi && Text.hasHead(uuid);
        if (groupsSeen != PlayerProfilerMod.store().groups.version) load();     // confirmed or undone on another screen
        addRenderableWidget(names);
        fillAlts();
    }

    private void fillAlts() {
        if (alts == null) return;
        List<Widgets.Rows.Row> rows = new ArrayList<>();
        List<LinkScorer.Link> as = links;
        altCount = altStrong = altConfirmed = 0;
        if (as != null) for (LinkScorer.Link l : as) if (l.confirmed()) altConfirmed++;
        if (altConfirmed > 0) {
            rows.add(Widgets.Rows.Row.section("CONFIRMED", null));
            for (LinkScorer.Link l : as) {
                PlayerProfile other = l.confirmed() ? PlayerProfilerMod.store().get(l.b().uuid) : null;
                if (other == null) continue;
                rows.add(new Widgets.Rows.Row(Text.uuid(other.uuid), null, Component.literal(other.currentName()),
                    Component.literal(LinkScorer.dur((long) (other.presenceSeconds * 1000)) + " seen · " + Report.agoShort(other.lastSeen)).withColor(0x777777),
                    null, null, () -> minecraft().gui.setScreen(new PlayerScreen(this, other))));
            }
        }
        int likelyAt = rows.size();
        if (as != null) for (LinkScorer.Link l : as) {
            if (l.confirmed()) continue;
            if (l.probability() < LinkScorer.LIST_MIN) break;
            altCount++;
            if (l.probability() >= LinkScorer.SHOW_MIN) altStrong++;
            PlayerProfile other = PlayerProfilerMod.store().get(l.b().uuid);
            boolean weak = l.probability() < LinkScorer.SHOW_MIN;
            rows.add(new Widgets.Rows.Row(Text.uuid(l.b().uuid), null, Component.literal(l.b().name).withColor(weak ? 0x8A8A8A : 0xFFFFFF),
                l.unknown() ? Component.literal("little data").withColor(Text.verdictColor(l)) : Text.tags(l, 3),
                (l.unknown() ? Component.literal("?").withColor(Text.verdictColor(l))
                    : Component.literal(Text.pct(l.probability())).withColor(Text.pctColor(l.probability()))).append(Text.checksTag(l)),
                Text.reasonLines(l), other == null ? null : () -> minecraft().gui.setScreen(new CompareScreen(this, profile, other))));
        }
        String none = as == null ? "loading..." : !dev.profiler.analysis.Analyzer.comparable(profile) ? "under 5 min together"
            : thinProfile ? "not enough data to tell" : "nobody above 1%";
        int weaker = altCount - altStrong;
        if (altConfirmed > 0) rows.add(likelyAt, Widgets.Rows.Row.section("LIKELY", altCount == 0 ? none
            : altStrong == 0 ? weaker + " weaker" : weaker == 0 ? "" + altStrong : altStrong + ", " + weaker + " weaker"));
        alts.setRows(rows);
        alts.setEmpty(Component.literal(none));
    }

    private void lookupName() {
        if (uuid == null) return;
        nameStatus = "checking...";
        PlayerProfilerMod.names().currentName(uuid, true, r -> minecraft().execute(() -> {
            if (r.status() == NameApi.Status.FOUND && r.name() != null) {
                PlayerProfilerMod.store().noteName(profile, r.name(), r.time(), "api");
                nameStatus = "now " + r.name();
            } else if (r.status() == NameApi.Status.NOT_FOUND) {
                nameStatus = "account not found";
            } else {
                nameStatus = "lookup failed, try later";
            }
        }));
    }

    // ------------------------------------------------------------------------------------------ render

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        int mx = g.mouseX();
        int my = g.mouseY();
        super.extractRenderState(g);
        rescue.frame(this, mx, my);
        hits.clear();
        header(g);
        if (showAll) return;
        // with confirmed ones the LIKELY heading carries the other counts: both don't fit up here
        String head = "ALTS" + (altConfirmed > 0 ? "  " + altConfirmed + " confirmed"
            : altCount == 0 ? "" : "  " + altStrong + " likely, " + (altCount - altStrong) + " weaker");
        g.text(font, Widgets.clip(font, Component.literal(head), rightW()), rightL(), top() + 1, 0xFF7A7A7A, false);
        int l = panelL(), t = top(), b = bottom(), w = leftW();
        Facts f = facts;
        if (f == null) {
            g.text(font, "...", l, t, 0xFF7A7A7A, false);
            return;
        }
        scroll = Math.clamp(scroll, 0, Math.max(0, contentH - (b - t)));
        g.fill(l - 4, t - 4, l + w + 2, b + 2, 0x66000000);
        g.enableScissor(l, t, l + w, b);
        int y = t - (int) scroll;
        y = tiles(g, f, l, y, w, mx, my);
        y = hoursStrip(g, f, l, y + 4, w);
        y = chips(g, "SETUP", f.group(Facts.SETUP), l, y + 8, w, mx, my);
        y = chips(g, "WRITING", f.group(Facts.WRITING), l, y, w, mx, my);
        y = chips(g, "WORDS", f.group(Facts.WORDS), l, y, w, mx, my);
        y = traits(g, f, l, y, w);
        y = faces(g, "NEAR", f.near, l, y, w);
        y = faces(g, "FIGHTS", f.fights, l, y, w);
        g.disableScissor();
        contentH = y + (int) scroll - t;
        if (contentH > b - t) {
            int th = Math.max(16, (b - t) * (b - t) / contentH);
            int ty = t + (int) ((b - t - th) * (scroll / (contentH - (b - t))));
            g.fill(l + w - 3, ty, l + w - 1, ty + th, 0x88FFFFFF);
        }
        if (mx >= l && mx < l + w && my >= t && my < b) {
            Widgets.Hits.Zone z = hits.at(mx, my);
            if (z != null && z.tip() != null) g.setComponentTooltipForNextFrame(font, z.tip(), mx, my);
        }
    }

    private void header(GuiGraphicsExtractor g) {
        int l = panelL();
        Widgets.head(g, uuid, l, 6, 32);
        String name = profile.currentName();
        g.text(font, Component.literal(name), l + 40, 8, 0xFFFFFFFF, true);
        boolean on = uuid != null && PlayerProfilerMod.collector().onlineUuids().contains(uuid);
        Component status = on ? Component.literal("● online").withColor(Text.GOOD) : Component.literal(Report.ago(profile.lastSeen)).withColor(Text.DIM);
        g.text(font, status, l + 48 + font.width(name), 8, 0xFFFFFFFF, false);
        String note = PlayerProfilerMod.store().notes.of(profile.uuid);
        int nx = l + 58 + font.width(name) + font.width(status);
        if (note != null) g.text(font, Widgets.clip(font, Component.literal(note).withColor(Text.ACCENT), panelL() + panelW() - 2 * 64 - 12 - nx), nx, 8, 0xFFFFFFFF, false);
        Facts f = facts;
        if (f != null && !f.aka.isEmpty())
            g.text(font, Widgets.clip(font, Component.literal("aka " + String.join(", ", f.aka)), panelW() - 44 - 2 * 64 - 8), l + 40, 19, 0xFF8A8A8A, false);
        String sub = profile.uuid + (nameStatus == null ? "" : "   " + nameStatus);
        g.text(font, sub, l + 40, 30, 0xFF555555, false);
    }

    private int tiles(GuiGraphicsExtractor g, Facts f, int l, int y, int w, int mx, int my) {
        int per = w >= 330 ? 3 : 2, gap = 4, tw = (w - gap * (per - 1)) / per;
        for (int i = 0; i < f.tiles.size(); i++) {
            Facts.Tile t = f.tiles.get(i);
            int x = l + (i % per) * (tw + gap), ty = y + (i / per) * (Widgets.TILE_H + gap);
            Widgets.tile(g, x, ty, tw, t.label(), t.value(), t.color(), t.sub());
            String[] act = tileAction(t);
            List<Component> tip = Widgets.lines(t.tip());
            if (act != null) {
                tip = new ArrayList<>(tip);
                tip.add(Component.literal("click: " + act[0]).withColor(Text.ACCENT));
                if (mx >= x && mx < x + tw && my >= ty && my < ty + Widgets.TILE_H) g.outline(x, ty, tw, Widgets.TILE_H, 0xAA000000 | Text.ACCENT);
            }
            tileRects.put(t.label(), new int[]{x + tw / 2, ty + Widgets.TILE_H / 2});
            hits.add(x, ty, tw, Widgets.TILE_H, tip, act == null ? null : () -> openTile(t.label()));
        }
        int rows = (f.tiles.size() + per - 1) / per;
        return y + rows * (Widgets.TILE_H + gap);
    }

    /** 24 bars: share of their time online per hour of the day (local time). */
    private int hoursStrip(GuiGraphicsExtractor g, Facts f, int l, int y, int w) {
        int h = 24;
        g.fill(l, y, l + w, y + h, 0x99000000);
        g.text(font, "HOURS", l + 7, y + 8, 0xFF7A7A7A, false);
        int x0 = l + 44, bw = Math.max(3, (w - 50) / 24);
        double max = 0;
        for (double v : f.hours) max = Math.max(max, v);
        for (int i = 0; i < 24; i++) {
            int x = x0 + i * bw;
            double v = f.hours[i];
            int bh = max <= 0 ? 0 : (int) Math.round(15 * v / max);
            g.fill(x, y + 19, x + bw - 1, y + 20, 0xFF2A2A2A);
            if (bh > 0) g.fill(x, y + 19 - bh, x + bw - 1, y + 19, v >= 0.6 * max ? 0xFFAAAAAA : Text.BAR);
            hits.add(x, y, bw, h, List.of(Component.literal(String.format(Locale.ROOT, "%02d:00", i)).withColor(0xFFFFFF),
                Component.literal(String.format(Locale.ROOT, "%.0f%% of their time", 100 * v)).withColor(0xAAAAAA)), null);
        }
        for (int i = 0; i < 24; i += 6) g.text(font, String.valueOf(i), x0 + i * bw, y + 21, 0xFF555555, false);
        return y + h + 8;
    }

    private int chips(GuiGraphicsExtractor g, String label, List<Facts.Chip> cs, int l, int y, int w, int mx, int my) {
        if (cs.isEmpty()) return y;
        int lw = 52, x = l + lw;
        g.text(font, label, l, y + 3, 0xFF7A7A7A, false);
        for (Facts.Chip c : cs) {
            int cw = Widgets.chipW(c.text());
            if (x + cw > l + w - 4 && x > l + lw) { x = l + lw; y += Widgets.CHIP_H + 3; }
            boolean hov = mx >= x && mx < x + cw && my >= y && my < y + Widgets.CHIP_H;
            Widgets.chip(g, x, y, c.text(), c.color(), hov);
            List<Component> tip = new ArrayList<>(Widgets.lines(c.tip()));
            tip.add(Component.literal(c.group().equals(Facts.WORDS) ? "click: who else says it" : "click: who else has this").withColor(Text.ACCENT));
            hits.add(x, y, cw, Widgets.CHIP_H, tip, () -> openChip(c));
            x += cw + 3;
        }
        return y + Widgets.CHIP_H + 6;
    }

    /** Percentile bars against the Murder Game training players, two columns. */
    private int traits(GuiGraphicsExtractor g, Facts f, int l, int y, int w) {
        if (f.traits == null) return y;
        boolean any = false;
        for (double v : f.traits) any |= Double.isFinite(v);
        if (!any) return y;
        int lw = 52;
        g.text(font, "TRAITS", l, y + 1, 0xFF7A7A7A, false);
        if (f.archetype != null) {
            Widgets.chip(g, l + lw, y - 2, f.archetype, 0xFFFFFF, false);
            hits.add(l + lw, y - 2, Widgets.chipW(f.archetype), Widgets.CHIP_H,
                Widgets.lines(List.of("play-style group", "nearest of the groups found in training")), null);
            y += Widgets.CHIP_H + 3;
        }
        int n = Personality.TRAITS.length, nameW = 0;
        for (String[] tr : Personality.TRAITS) nameW = Math.max(nameW, font.width(tr[0]));
        nameW += 6;
        int cols = (w - lw) / 2 - nameW >= 50 ? 2 : 1, colW = (w - lw) / cols, perCol = (n + cols - 1) / cols;
        for (int i = 0; i < n; i++) {
            int cx = l + lw + (i / perCol) * colW, ry = y + (i % perCol) * 11;
            String name = Personality.TRAITS[i][0];
            g.text(font, name, cx, ry, 0xFFBBBBBB, false);
            int bx = cx + nameW, bw = colW - nameW - 12;
            double p = i < f.traits.length ? f.traits[i] : Double.NaN;
            g.fill(bx, ry + 2, bx + bw, ry + 6, 0xFF2A2A2A);
            g.fill(bx + bw / 2, ry + 1, bx + bw / 2 + 1, ry + 7, 0xFF555555);
            List<String> tip = new ArrayList<>();
            if (Double.isFinite(p)) {
                int fw = (int) Math.round(bw * Math.max(0, Math.min(1, p / 100.0)));
                boolean strong = p >= 75 || p <= 25;
                g.fill(bx, ry + 2, bx + fw, ry + 6, strong ? Text.BAR_HI : Text.BAR);
                tip.add(name + ": " + Personality.ordinal((int) Math.round(p)) + " percentile");
                tip.add(p >= 50 ? Personality.WORDS[i][1] : Personality.WORDS[i][2]);
            } else {
                tip.add(name + ": not enough data");
            }
            hits.add(cx, ry, colW, 11, Widgets.lines(tip), null);
        }
        return y + perCol * 11 + 8;
    }

    private int faces(GuiGraphicsExtractor g, String label, List<Facts.Face> fs, int l, int y, int w) {
        if (fs.isEmpty()) return y;
        int lw = 52, x = l + lw, s = 16;
        g.text(font, label, l, y + 4, 0xFF7A7A7A, false);
        for (Facts.Face fc : fs) {
            if (x + s > l + w) break;
            Widgets.head(g, Text.uuid(fc.uuid()), x, y, s);
            PlayerProfile other = PlayerProfilerMod.store().get(fc.uuid());
            hits.add(x, y, s, s, List.of(Component.literal(fc.name()),
                    Component.literal(fc.n() + fc.unit()).withColor(0xAAAAAA)),
                other == null ? null : () -> minecraft().gui.setScreen(new PlayerScreen(this, other)));
            x += s + 4;
        }
        return y + s + 6;
    }

    /** What clicking a tile opens: {hint}. Null when the tile opens nothing. */
    private String[] tileAction(Facts.Tile t) {
        boolean has = !"-".equals(t.value());
        return switch (t.label()) {
            case "SENS" -> has ? new String[]{"players with this sensitivity"} : null;
            case "PING" -> has ? new String[]{"players with this ping"} : null;
            case "PLAYED" -> new String[]{"who they play alongside"};
            case "CHAT" -> new String[]{"read their messages"};
            case "HITS" -> new String[]{"everyone they fought"};
            default -> null;
        };
    }

    private void openTile(String label) {
        var an = PlayerProfilerMod.analyzer();
        var st = PlayerProfilerMod.store();
        Screen next = switch (label) {
            case "SENS" -> new MatchScreen(this, "Sensitivity like " + profile.currentName(), () -> dev.profiler.ui.Similar.sens(an, st, profile));
            case "PING" -> new MatchScreen(this, "Ping like " + profile.currentName(), () -> dev.profiler.ui.Similar.ping(an, st, profile));
            case "PLAYED" -> new MatchScreen(this, "Played alongside " + profile.currentName(), () -> dev.profiler.ui.Similar.together(st, profile));
            case "CHAT" -> new MessagesScreen(this, profile, null);
            case "HITS" -> new MatchScreen(this, "Fights of " + profile.currentName(), () -> dev.profiler.ui.Similar.fights(st, profile));
            default -> null;
        };
        if (next != null) minecraft().gui.setScreen(next);
    }

    private void openChip(Facts.Chip c) {
        var an = PlayerProfilerMod.analyzer();
        minecraft().gui.setScreen(new MatchScreen(this, "\"" + c.text() + "\"", () -> dev.profiler.ui.Similar.chip(an, PlayerProfilerMod.store(), profile, c)));
    }

    private final java.util.Map<String, int[]> tileRects = new java.util.HashMap<>();

    /** Dev selftest only: screen position of a tile's centre, or null before it is drawn. */
    public int[] tileCenterForTest(String label) { return tileRects.get(label); }

    /** Dev selftest only. */
    public void showOverviewForTest() {
        showAll = false;
        rebuildWidgets();
    }

    /** Dev selftest only. */
    public void showAllForTest() {
        showAll = true;
        rebuildWidgets();
    }

    // ------------------------------------------------------------------------------------------ input

    private boolean inLeft(double mx, double my) {
        return !showAll && mx >= panelL() && mx < panelL() + leftW() && my >= top() && my < bottom();
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double h, double v) {
        if (inLeft(mx, my)) {
            scroll = Math.clamp(scroll - v * 18, 0, Math.max(0, contentH - (bottom() - top())));
            return true;
        }
        return super.mouseScrolled(mx, my, h, v);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
        rescue.onEvent(click);
        if (click.button() == ClickRescue.LEFT && inLeft(click.x(), click.y())) {
            Widgets.Hits.Zone z = hits.at(click.x(), click.y());
            if (z != null && z.click() != null) {
                z.click().run();
                return true;
            }
        }
        return super.mouseClicked(click, doubled);
    }

    @Override
    public void onClose() {
        minecraft().gui.setScreen(parent);
    }
}
