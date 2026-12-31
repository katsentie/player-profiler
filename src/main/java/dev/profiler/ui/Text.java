package dev.profiler.ui;

import dev.profiler.analysis.LinkScorer;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.ObjectContents;
import net.minecraft.network.chat.contents.objects.PlayerSprite;
import net.minecraft.world.item.component.ResolvableProfile;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Chat and GUI text: the [Profiler] prefix, inline player heads, clickable names.
 * Clicks only ever run /profiler client commands (Fabric handles them locally, they never reach the server).
 */
public final class Text {
    private Text() {}

    /** Warm gold accent used for the prefix and names. */
    public static final int ACCENT = 0xE2B04A;
    /** Bar / chart fill colours: plain grey, and the accent for what stands out. */
    public static final int BAR = 0xFF5E5E5E, BAR_HI = 0xFF000000 | ACCENT;
    public static final int GOOD = 0x6EE07A, BAD = 0xFF6B6B, WARN = 0xFFD166, DIM = 0xA0A0A0;

    public static MutableComponent prefix() {
        return Component.literal("[").withStyle(ChatFormatting.DARK_GRAY)
            .append(Component.literal("Profiler").withColor(ACCENT))
            .append(Component.literal("] ").withStyle(ChatFormatting.DARK_GRAY));
    }

    /** Real accounts have version-4 UUIDs and a skin to draw. */
    public static boolean hasHead(UUID u) {
        return u != null && u.version() == 4;
    }

    public static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** Inline 8x8 head sprite (vanilla object text component; the skin resolves by itself). */
    public static MutableComponent head(UUID u) {
        if (!hasHead(u)) return Component.empty();
        return MutableComponent.create(new ObjectContents(new PlayerSprite(ResolvableProfile.createUnresolved(u), true), Optional.empty()));
    }

    /** "<head> Name" where clicking the name opens the profile in chat. */
    public static MutableComponent player(String uuid, String name) {
        MutableComponent c = Component.empty();
        UUID u = uuid(uuid);
        if (hasHead(u)) c.append(head(u)).append(" ");
        c.append(Component.literal(name).withStyle(s -> s.withColor(ACCENT)
            .withClickEvent(new ClickEvent.RunCommand("/profiler open " + name))
            .withHoverEvent(new HoverEvent.ShowText(Component.literal("Click: open " + name).withStyle(ChatFormatting.GRAY)))));
        return c;
    }

    public static int pctColor(double p) {
        return p >= 0.5 ? WARN : p >= 0.1 ? 0xFFFFFF : DIM;
    }

    public static String pct(double p) {
        return p >= 0.995 ? ">99%" : p < 0.005 ? "<1%" : String.format(Locale.ROOT, "%.0f%%", 100 * p);
    }

    /** What to call a link: your own mark, the probability, or that there was too little to compare. */
    public static String verdict(LinkScorer.Link l) {
        if (l.marked()) return l.confirmed() ? "confirmed" : "different";
        return l.unknown() ? "not enough data" : pct(l.probability());
    }

    public static int verdictColor(LinkScorer.Link l) {
        return l.confirmed() ? ACCENT : l.unknown() ? DIM : pctColor(l.probability());
    }

    /** "compared 2 of 5: sens, chat", or null when it wasn't worked out. */
    public static String checksLine(LinkScorer.Link l) {
        if (l.checks() == null || l.marked()) return null;
        java.util.List<String> have = new java.util.ArrayList<>();
        for (LinkScorer.Check c : l.checks()) if (c.have()) have.add(kindName(c.kind()));
        return "compared " + have.size() + " of " + l.checks().size() + (have.isEmpty() ? "" : ": " + String.join(", ", have));
    }

    /** A short dim "2/5" for lists. */
    public static Component checksTag(LinkScorer.Link l) {
        return l.checks() == null || l.marked() ? Component.empty() : Component.literal("  " + l.checked() + "/" + l.checks().size()).withColor(0x6A6A6A);
    }

    /** Hover text listing every reason of a link with its weight. */
    public static Component reasons(LinkScorer.Link l) {
        MutableComponent c = Component.literal(String.format(Locale.ROOT, "%s vs %s: %s\n", l.a().name, l.b().name, headline(l)))
            .withStyle(ChatFormatting.WHITE);
        if (l.reasons().isEmpty()) c.append(Component.literal("no comparable evidence yet").withStyle(ChatFormatting.GRAY));
        for (int i = 0; i < l.reasons().size(); i++) {
            LinkScorer.Reason r = l.reasons().get(i);
            c.append(Component.literal(String.format(Locale.ROOT, "%s%+.1f  %s", i == 0 ? "" : "\n", r.llr(), r.text()))
                .withColor(r.llr() >= 0 ? GOOD : BAD));
        }
        return c;
    }

    /** Hover lines of a link: a header, then each reason with its weight, in colour. */
    public static java.util.List<Component> reasonLines(LinkScorer.Link l) {
        java.util.List<Component> out = new java.util.ArrayList<>();
        out.add(Component.literal(l.b().name + "  " + headline(l)).withColor(0xFFFFFF));
        if (checksLine(l) != null) out.add(Component.literal(checksLine(l)).withColor(DIM));
        if (l.checks() != null && !l.marked()) for (LinkScorer.Check c : l.checks())
            if (!c.have()) out.add(Component.literal("no " + kindName(c.kind()) + ": " + c.missing()).withColor(0x7A7A7A));
        if (l.reasons().isEmpty()) out.add(Component.literal("no comparable evidence yet").withColor(DIM));
        for (LinkScorer.Reason r : l.sorted())
            out.add(Component.literal(String.format(Locale.ROOT, "%+.1f ", r.llr())).withColor(r.llr() >= 0 ? GOOD : BAD)
                .append(Component.literal(r.text()).withColor(0xCCCCCC)));
        out.add(Component.literal("click: see why").withColor(0x6A6A6A));
        return out;
    }

    private static String headline(LinkScorer.Link l) {
        return l.marked() ? (l.confirmed() ? "confirmed, same person" : "marked as different people")
            : l.unknown() ? "not enough data to tell" : pct(l.probability()) + " same person";
    }

    private static final java.util.Map<String, String> KIND = java.util.Map.ofEntries(
        java.util.Map.entry("sens", "sens"), java.util.Map.entry("time", "timing"), java.util.Map.entry("swap", "swap"),
        java.util.Map.entry("hours", "hours"), java.util.Map.entry("ping", "ping"), java.util.Map.entry("move", "movement"),
        java.util.Map.entry("habit", "keys"), java.util.Map.entry("chat", "chat"), java.util.Map.entry("silent", "silent"),
        java.util.Map.entry("typing", "typing"), java.util.Map.entry("lang", "language"), java.util.Map.entry("kb", "keyboard"),
        java.util.Map.entry("client", "layers"), java.util.Map.entry("clock", "clock"), java.util.Map.entry("skin", "skin"),
        java.util.Map.entry("data", "little data"), java.util.Map.entry("null", "common here"),
        java.util.Map.entry("same", "confirmed"), java.util.Map.entry("social", "friends too"));

    public static String kindName(String kind) { return KIND.getOrDefault(kind, kind); }

    /** The strongest kinds of evidence as coloured words: green for, red against (brighter = stronger). */
    public static MutableComponent tags(LinkScorer.Link l, int max) {
        java.util.Map<String, Double> by = new java.util.LinkedHashMap<>();
        for (LinkScorer.Reason r : l.reasons()) by.merge(r.kind(), r.llr(), Double::sum);
        java.util.List<java.util.Map.Entry<String, Double>> es = new java.util.ArrayList<>(by.entrySet());
        es.removeIf(e -> Math.abs(e.getValue()) < 0.3);
        es.sort((a, b) -> Double.compare(Math.abs(b.getValue()), Math.abs(a.getValue())));
        MutableComponent c = Component.empty();
        for (int i = 0; i < Math.min(max, es.size()); i++) {
            double v = es.get(i).getValue();
            boolean strong = Math.abs(v) >= 2;
            int col = v > 0 ? (strong ? GOOD : 0x4E9E58) : (strong ? BAD : 0xA85050);
            if (i > 0) c.append(Component.literal(" "));
            c.append(Component.literal((v > 0 ? "+" : "-") + KIND.getOrDefault(es.get(i).getKey(), es.get(i).getKey())).withColor(col));
        }
        if (es.isEmpty()) c.append(Component.literal("no strong evidence").withColor(DIM));
        return c;
    }

    /** One alt line: "<head> Name 52%: reasons" with the full breakdown on hover and a compare click. */
    public static MutableComponent altLine(LinkScorer.Link l, int maxReasons) {
        MutableComponent c = Component.literal("  ");
        c.append(player(l.b().uuid, l.b().name));
        c.append(Component.literal(" " + verdict(l)).withColor(verdictColor(l))).append(checksTag(l));
        c.append(Component.literal(": ").withStyle(ChatFormatting.DARK_GRAY));
        Component hover = reasons(l);
        c.append(Component.literal(l.reasonText(maxReasons)).withStyle(s -> s.withColor(0xDDDDDD)
            .withHoverEvent(new HoverEvent.ShowText(hover))
            .withClickEvent(new ClickEvent.RunCommand("/profiler why " + l.a().name + " " + l.b().name))));
        return c;
    }
}
