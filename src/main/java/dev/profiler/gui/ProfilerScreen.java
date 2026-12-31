package dev.profiler.gui;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.analysis.LinkScorer;
import dev.profiler.analysis.Summary;
import dev.profiler.data.PlayerProfile;
import dev.profiler.live.Config;
import dev.profiler.live.PacketTap;
import dev.profiler.ui.Report;
import dev.profiler.ui.Text;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Main screen: Players, Alts and Settings tabs (vanilla style). Opened by /profiler gui, a key or Mod Menu. */
public final class ProfilerScreen extends Screen {
    private final ClickRescue rescue = new ClickRescue();
    private enum Tab { PLAYERS, ALTS, SETTINGS }

    private enum Sort {
        ONLINE("online first"), RECENT("last seen"), TIME("most time"), CHAT("most chat");
        final String label;
        Sort(String l) { label = l; }
    }

    // remembered while the game runs, so reopening lands where you were
    private static Tab tab = Tab.PLAYERS;
    private static Sort sort = Sort.ONLINE;
    private int hidden;
    private static String query = "";

    private final Screen parent;
    private Widgets.Rows list;
    private EditBox search;

    // Alts tab: the scan runs on by itself (AltScan); this screen shows what it has so far
    private static long altScanAt;
    private long altShownAt;
    private boolean altLive;

    /** Opens on a given tab ("PLAYERS", "ALTS", "SETTINGS"). */
    public static ProfilerScreen onTab(Screen parent, String t) {
        tab = Tab.valueOf(t);
        return new ProfilerScreen(parent);
    }

    /** Dev selftest only: types into the search box of the open Players tab. */
    public static void searchForTest(String q) {
        if (net.minecraft.client.Minecraft.getInstance().gui.screen() instanceof ProfilerScreen s && s.search != null) s.search.setValue(q);
    }

    public ProfilerScreen(Screen parent) {
        super(Component.literal("Player Profiler"));
        this.parent = parent;
    }

    private int top() { return 46; }
    private int bottom() { return height - 34; }
    private int panelW() { return Math.min(width - 40, 460); }
    private int panelL() { return width / 2 - panelW() / 2; }

    @Override
    protected void init() {
        int tw = 100, gap = 4, total = tw * 3 + gap * 2, tx = width / 2 - total / 2;
        tabButton(tx, "Players", Tab.PLAYERS);
        tabButton(tx + tw + gap, "Alts", Tab.ALTS);
        tabButton(tx + 2 * (tw + gap), "Settings", Tab.SETTINGS);
        switch (tab) {
            case PLAYERS -> initPlayers();
            case ALTS -> initAlts();
            case SETTINGS -> initSettings();
        }
        addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose()).bounds(width / 2 - 60, height - 28, 120, 20).build());
    }

    private void tabButton(int x, String label, Tab t) {
        Button b = Button.builder(Component.literal(label), btn -> {
            if (tab != t) { tab = t; rebuildWidgets(); }
        }).bounds(x, 22, 100, 20).build();
        b.active = tab != t;
        addRenderableWidget(b);
    }

    // ------------------------------------------------------------------------------------------ players

    private void initPlayers() {
        int sw = 110;
        search = new EditBox(font, panelL(), top(), panelW() - sw - 4, 20, Component.literal("Search"));
        search.setMaxLength(36);
        search.setValue(query);
        search.setHint(Component.literal("Search names, notes or UUID").withStyle(ChatFormatting.DARK_GRAY));
        search.setResponder(s -> { query = s.trim(); refreshPlayers(); });
        addRenderableWidget(search);
        setInitialFocus(search);
        addRenderableWidget(Button.builder(Component.literal("Sort: " + sort.label), b -> {
            sort = Sort.values()[(sort.ordinal() + 1) % Sort.values().length];
            b.setMessage(Component.literal("Sort: " + sort.label));
            refreshPlayers();
        }).bounds(panelL() + panelW() - sw, top(), sw, 20).build());
        list = new Widgets.Rows(panelL(), top() + 26, panelW(), bottom() - top() - 26);
        list.setColumns(new String[]{"SENS", "PING", "TIME", "CHAT", "SEEN"}, new int[]{56, 36, 46, 36, 32});
        addRenderableWidget(list);
        refreshPlayers();
    }

    private void refreshPlayers() {
        if (list == null || PlayerProfilerMod.store() == null) return;
        String q = query.toLowerCase(Locale.ROOT);
        Set<UUID> online = PlayerProfilerMod.collector().onlineUuids();
        List<PlayerProfile> ps = new ArrayList<>();
        hidden = 0;
        for (PlayerProfile p : PlayerProfilerMod.store().all()) {
            if (!q.isEmpty() && !matches(p, q)) continue;
            // a name that only flashed past in the tab list isn't worth a row (a search still finds it)
            if (q.isEmpty() && !worthShowing(p) && PlayerProfilerMod.store().notes.of(p.uuid) == null) { hidden++; continue; }
            ps.add(p);
        }
        Comparator<PlayerProfile> recent = Comparator.comparingLong((PlayerProfile p) -> p.lastSeen).reversed();
        Comparator<PlayerProfile> c = switch (sort) {
            case ONLINE -> Comparator.comparing((PlayerProfile p) -> !online.contains(Text.uuid(p.uuid))).thenComparing(recent);
            case RECENT -> recent;
            case TIME -> Comparator.comparingDouble((PlayerProfile p) -> p.presenceSeconds).reversed();
            case CHAT -> Comparator.comparingInt((PlayerProfile p) -> p.msgs).reversed();
        };
        ps.sort(c);
        List<Widgets.Rows.Row> rows = new ArrayList<>();
        for (PlayerProfile p : ps) {
            if (rows.size() >= 400) break;
            rows.add(playerRow(p, online.contains(Text.uuid(p.uuid))));
        }
        // names that are close but don't contain it: for one you half remember
        List<PlayerProfile> close = new ArrayList<>(PlayerProfilerMod.store().similarNames(q, 20));
        close.removeAll(new HashSet<>(ps));
        if (!close.isEmpty()) {
            rows.add(Widgets.Rows.Row.section("CLOSE NAMES", null));
            for (PlayerProfile p : close) rows.add(playerRow(p, online.contains(Text.uuid(p.uuid))));
        }
        list.setRows(rows);
        int n = PlayerProfilerMod.store().size();
        list.setEmpty(Component.literal(n == 0 ? "No players yet: everyone you meet on a server shows up here."
            : "No player matches \"" + query + "\"."));
    }

    /** Five minutes or more together, or a measured sensitivity. */
    static boolean worthShowing(PlayerProfile p) {
        synchronized (p) {
            return dev.profiler.analysis.Analyzer.comparable(p);
        }
    }

    private static boolean matches(PlayerProfile p, String q) {
        if (p.uuid.startsWith(q)) return true;
        String note = PlayerProfilerMod.store().notes.of(p.uuid);
        if (note != null && note.toLowerCase(Locale.ROOT).contains(q)) return true;
        synchronized (p) {
            for (PlayerProfile.NameRecord r : p.names) if (r.name.toLowerCase(Locale.ROOT).contains(q)) return true;
        }
        return false;
    }

    private Widgets.Rows.Row playerRow(PlayerProfile p, boolean on) {
        String name = p.currentName();
        List<String> aka = new ArrayList<>();
        synchronized (p) { for (PlayerProfile.NameRecord r : p.names) if (!r.name.equals(name)) aka.add(r.name); }
        Summary s = PlayerProfilerMod.analyzer().cached(p.uuid);
        Component none = Component.literal("-").withColor(0x555555);
        List<Component> cols = new ArrayList<>();
        cols.add(s != null && s.hasSens() ? Component.literal(String.format(Locale.ROOT, "%.2f%%", s.sens.pct())) : none);
        cols.add(s != null && Double.isFinite(s.pingFloor) ? Component.literal(String.format(Locale.ROOT, "%.0f", s.pingFloor)) : none);
        cols.add(Component.literal(LinkScorer.dur((long) (p.presenceSeconds * 1000))));
        cols.add(p.msgs > 0 ? Component.literal(String.valueOf(p.msgs)) : none);
        cols.add(on ? Component.literal("●").withColor(Text.GOOD) : Component.literal(Report.agoShort(p.lastSeen)).withColor(Text.DIM));
        String note = PlayerProfilerMod.store().notes.of(p.uuid);
        Component detail = aka.isEmpty() ? null : Component.literal("aka " + String.join(", ", aka)).withColor(0x777777);
        if (note != null) detail = Component.literal(note).withColor(Text.ACCENT).append(detail == null ? Component.empty() : Component.literal("  ").append(detail));
        return new Widgets.Rows.Row(Text.uuid(p.uuid), null, Component.literal(name), detail, null,
            null, () -> minecraft.gui.setScreen(new PlayerScreen(this, p)), cols);
    }

    // ------------------------------------------------------------------------------------------ alts

    private void initAlts() {
        list = new Widgets.Rows(panelL(), top() + 14, panelW(), bottom() - top() - 14);
        addRenderableWidget(list);
        Button rescan = Button.builder(Component.literal("Rescan"), b -> scanAlts(true)).bounds(panelL() + panelW() - 60, top() - 3, 60, 16)
            .tooltip(Tooltip.create(Component.literal("Compares everyone with everyone again: a few minutes, slowly in the background so the game doesn't notice. You can close this screen meanwhile.")))
            .build();
        addRenderableWidget(rescan);
        if (System.currentTimeMillis() - altScanAt > 60_000) scanAlts(false);
        showAlts();
    }

    /** all: compare everyone again even if that was already done since the game started. */
    private void scanAlts(boolean all) {
        var scan = PlayerProfilerMod.analyzer().scan;
        if (scan.running() || !PlayerProfilerMod.store().isLoaded()) return;
        altScanAt = System.currentTimeMillis();
        boolean everyone = all || !scan.coveredAll();
        Set<UUID> online = PlayerProfilerMod.collector().onlineUuids();
        List<PlayerProfile> ps = new ArrayList<>(PlayerProfilerMod.store().all());
        ps.removeIf(p -> !worthShowing(p));
        // who you are looking at now first, then who you know best
        java.util.LinkedHashSet<PlayerProfile> targets = new java.util.LinkedHashSet<>();
        for (PlayerProfile p : ps) if (online.contains(Text.uuid(p.uuid))) targets.add(p);
        ps.sort(Comparator.comparingLong((PlayerProfile p) -> p.lastSeen).reversed());
        targets.addAll(ps.subList(0, Math.min(60, ps.size())));
        if (everyone) {
            ps.sort(Comparator.comparingDouble((PlayerProfile p) -> p.presenceSeconds).reversed());
            targets.addAll(ps);
        }
        scan.start(new ArrayList<>(targets), everyone, () -> {});
        showAlts();
    }

    private void showAlts() {
        if (list == null) return;
        List<Widgets.Rows.Row> rows = new ArrayList<>();
        var st = PlayerProfilerMod.store();
        List<List<PlayerProfile>> people = new ArrayList<>();
        for (Set<String> g : st.groups.all()) {
            List<PlayerProfile> ps = dev.profiler.ui.Similar.members(st, g);
            if (!ps.isEmpty()) people.add(ps);
        }
        people.sort(Comparator.comparingDouble((List<PlayerProfile> ps) -> -ps.get(0).presenceSeconds));
        rows.add(Widgets.Rows.Row.section("CONFIRMED", people.isEmpty() ? "open a pair and press Confirm alt" : people.size() + (people.size() == 1 ? " person" : " people")));
        for (List<PlayerProfile> ps : people) rows.add(personRow(ps));
        // a pair confirmed or ruled out since the scan leaves the list at once
        var scan = PlayerProfilerMod.analyzer().scan;
        altShownAt = System.currentTimeMillis();
        List<LinkScorer.Link> ls = scan.pairs().stream().limit(200)
            .filter(l -> !st.groups.same(l.a().uuid, l.b().uuid) && !st.groups.apart(l.a().uuid, l.b().uuid)).toList();
        rows.add(Widgets.Rows.Row.section("LIKELY", scan.running() && ls.isEmpty() ? "scanning..." : ls.isEmpty() ? "nobody new above 10%" : ls.size() + (ls.size() == 1 ? " pair" : " pairs")));
        for (LinkScorer.Link l : ls) {
            MutableComponent title = Component.literal(l.a().name)
                .append(Component.literal("  ↔  ").withStyle(ChatFormatting.DARK_GRAY))
                .append(Component.literal(l.b().name));
            Component right = Component.literal(Text.pct(l.probability())).withColor(Text.pctColor(l.probability()) | 0xFF000000).append(Text.checksTag(l));
            List<Component> tip = Text.reasonLines(l);
            PlayerProfile pa = PlayerProfilerMod.store().get(l.a().uuid), pb = PlayerProfilerMod.store().get(l.b().uuid);
            rows.add(new Widgets.Rows.Row(Text.uuid(l.a().uuid), Text.uuid(l.b().uuid), title, Text.tags(l, 4), right, tip,
                pa == null || pb == null ? null : () -> minecraft.gui.setScreen(new CompareScreen(this, pa, pb))));
        }
        list.setRows(rows);
    }

    /** One confirmed person: every account's head and name. */
    private Widgets.Rows.Row personRow(List<PlayerProfile> ps) {
        List<UUID> heads = new ArrayList<>();
        List<String> names = new ArrayList<>(), tip = new ArrayList<>();
        double secs = 0;
        long last = 0;
        for (PlayerProfile p : ps) {
            if (heads.size() < 6) heads.add(Text.uuid(p.uuid));
            names.add(p.currentName());
            secs += p.presenceSeconds;
            last = Math.max(last, p.lastSeen);
            tip.add(p.currentName() + "  " + LinkScorer.dur((long) (p.presenceSeconds * 1000)) + " seen · " + Report.agoShort(p.lastSeen));
        }
        tip.add(0, "you confirmed these are one person");
        List<String> ids = ps.stream().map(p -> p.uuid).toList();
        return new Widgets.Rows.Row(heads.get(0), heads.size() > 1 ? heads.get(1) : null, Component.literal(String.join(", ", names)),
            Component.literal(ps.size() + " accounts · " + LinkScorer.dur((long) (secs * 1000)) + " seen · " + Report.agoShort(last)).withColor(0x777777),
            null, Widgets.lines(tip), () -> minecraft.gui.setScreen(new MatchScreen(this, "One person", () -> dev.profiler.ui.Similar.group(PlayerProfilerMod.store(), ids))),
            null, heads.size() > 2 ? List.copyOf(heads.subList(2, heads.size())) : List.of(), false);
    }

    // ------------------------------------------------------------------------------------------ settings

    private void initSettings() {
        Config c = PlayerProfilerMod.config();
        int colW = 170, cx = width / 2, lx = cx - colW - 6, rx = cx + 6, y = top() + 6, step = 24;
        addRenderableWidget(toggle(lx, y, colW, "Profiler", c.enabled, "Turns all recording off without removing the mod.",
            v -> { c.enabled = v; PacketTap.enabled = v; }));
        addRenderableWidget(toggle(lx, y + step, colW, "Join alerts", c.joinAlerts,
            "A chat line (only you see it) when someone who looks like another player's alt joins.", v -> c.joinAlerts = v));
        addRenderableWidget(toggle(lx, y + 2 * step, colW, "Name lookups", c.nameApi,
            "Ask Mojang / playerdb.co for current names (rate limited). Nothing else is ever sent anywhere.", v -> c.nameApi = v));
        addRenderableWidget(new IntSlider(rx, y, colW, "Alert at", "%", 30, 95, (int) Math.round(c.alertProbability * 100),
            v -> c.alertProbability = v / 100.0));
        addRenderableWidget(new IntSlider(rx, y + step, colW, "Lookup gap", " s", 2, 30, (int) (c.apiIntervalMs / 1000),
            v -> c.apiIntervalMs = Math.max(1500, v * 1000L)));
        addRenderableWidget(new IntSlider(rx, y + 2 * step, colW, "Rename check after", " d", 3, 60, c.renameCheckDays,
            v -> c.renameCheckDays = v));
        addRenderableWidget(Button.builder(Component.literal("Open data folder"), b -> {
            try {
                String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
                String dir = PlayerProfilerMod.dir().toAbsolutePath().toString();
                new ProcessBuilder(os.contains("win") ? "explorer.exe" : os.contains("mac") ? "open" : "xdg-open", dir).start();
            } catch (Throwable t) {
                PlayerProfilerMod.LOG.warn("[Player Profiler] can't open folder", t);
            }
        }).bounds(lx, y + 3 * step + 8, colW, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Save now"), b -> PlayerProfilerMod.saveSoon())
            .bounds(rx, y + 3 * step + 8, colW, 20).build());
    }

    private CycleButton<Boolean> toggle(int x, int y, int w, String label, boolean value, String tip, Consumer<Boolean> set) {
        CycleButton<Boolean> b = CycleButton.onOffBuilder(value).create(x, y, w, 20, Component.literal(label), (btn, v) -> {
            set.accept(v);
            saveConfig();
        });
        b.setTooltip(Tooltip.create(Component.literal(tip)));
        return b;
    }

    private static void saveConfig() {
        PlayerProfilerMod.config().save(PlayerProfilerMod.dir());
    }

    private final class IntSlider extends AbstractSliderButton {
        private final String label, unit;
        private final int min, max;
        private final IntConsumer set;

        IntSlider(int x, int y, int w, String label, String unit, int min, int max, int cur, IntConsumer set) {
            super(x, y, w, 20, Component.empty(), (double) (Math.clamp(cur, min, max) - min) / (max - min));
            this.label = label; this.unit = unit; this.min = min; this.max = max; this.set = set;
            updateMessage();
        }

        private int cur() { return min + (int) Math.round(value * (max - min)); }

        @Override
        protected void updateMessage() { setMessage(Component.literal(label + ": " + cur() + unit)); }

        @Override
        protected void applyValue() {
            set.accept(cur());
            saveConfig();
        }
    }

    // ------------------------------------------------------------------------------------------ render

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        int mx = g.mouseX();
        int my = g.mouseY();
        super.extractRenderState(g);
        rescue.frame(this, mx, my);
        g.centeredText(font, Component.literal("Player Profiler"), width / 2, 8, 0xFFFFFFFF);
        if (tab == Tab.PLAYERS && hidden > 0)
            g.text(font, Widgets.clip(font, Component.literal(hidden + " hidden (under 5 min)").withColor(0x5A5A5A), width / 2 - 66 - panelL()),
                panelL(), height - 22, 0xFFFFFFFF, false);
        if (tab == Tab.ALTS) {
            var scan = PlayerProfilerMod.analyzer().scan;
            // follow the scan; once more after it ends
            if (list != null && System.currentTimeMillis() - altShownAt > 1000 && (scan.running() || altLive)) { altLive = scan.running(); showAlts(); }
            String altStatus = scan.running() ? "comparing players: " + scan.done() + " / " + scan.total() : scan.coveredAll() ? "compared everyone" : "";
            g.text(font, Component.literal(altStatus).withStyle(ChatFormatting.GRAY),
                panelL(), top() + 1, 0xFFFFFFFF, false);
        }
        if (tab == Tab.SETTINGS) {
            var st = PlayerProfilerMod.store();
            int y = top() + 6 + 3 * 24 + 8 + 20 + 10;
            List<Component> info = List.of(
                Component.literal(st.size() + " profiles" + (st.isLoaded() ? "" : " (loading)") + "  ·  " + PlayerProfilerMod.collector().presentCount()
                    + " in tab  ·  " + PlayerProfilerMod.names().queued() + " lookups queued"),
                Component.literal("hotkeys: Controls > Player Profiler"));
            for (Component c : info) {
                if (y + 9 > height - 32) break;
                g.centeredText(font, Widgets.clip(font, c.copy().withStyle(ChatFormatting.GRAY), width - 20), width / 2, y, 0xFFFFFFFF);
                y += 11;
            }
        }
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
