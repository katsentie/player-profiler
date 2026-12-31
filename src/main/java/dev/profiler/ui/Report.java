package dev.profiler.ui;

import dev.profiler.PlayerProfilerMod;
import dev.profiler.analysis.Summary;
import dev.profiler.core.Models;
import dev.profiler.core.Personality;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Builds the readable profile of a player, as lines shared by the chat command and the GUI. */
public final class Report {
    private Report() {}

    private static final SimpleDateFormat DAY = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT);

    public static String day(long t) {
        synchronized (DAY) { return DAY.format(new Date(t)); }
    }

    /** "3 min ago", "5 d ago". */
    public static String ago(long t) {
        if (t <= 0) return "never";
        long s = Math.max(0, (System.currentTimeMillis() - t) / 1000);
        if (s < 90) return "just now";
        if (s < 5400) return s / 60 + " min ago";
        if (s < 172800) return s / 3600 + " h ago";
        return s / 86400 + " d ago";
    }

    public static MutableComponent kv(String k, Component v) {
        return Component.literal(k + ": ").withStyle(ChatFormatting.GRAY).append(v);
    }

    public static MutableComponent kv(String k, String v) {
        return kv(k, Component.literal(v).withStyle(ChatFormatting.WHITE));
    }

    private static final SimpleDateFormat DAY_ONLY = new SimpleDateFormat("d MMM", Locale.ROOT);

    public static String dayOnly(long t) {
        synchronized (DAY_ONLY) { return DAY_ONLY.format(new Date(t)); }
    }

    /** "now", "12m", "5h", "3d". */
    public static String agoShort(long t) {
        if (t <= 0) return "-";
        long s = Math.max(0, (System.currentTimeMillis() - t) / 1000);
        if (s < 90) return "now";
        if (s < 5400) return s / 60 + "m";
        if (s < 172800) return s / 3600 + "h";
        return s / 86400 + "d";
    }

    /**
     * The profile in a few chat lines: stats, setup, writing, words, personality. Every item has its detail
     * on hover. Analysis thread.
     */
    public static List<Component> lines(Summary s, Models m) {
        Facts f = Facts.of(s, m, PlayerProfilerMod.store());
        List<Component> out = new ArrayList<>();
        if (!f.aka.isEmpty()) out.add(Component.literal("aka " + String.join(", ", f.aka)).withStyle(ChatFormatting.DARK_GRAY));
        MutableComponent stats = Component.empty();
        for (int i = 0; i < f.tiles.size(); i++) {
            Facts.Tile t = f.tiles.get(i);
            if (i > 0) stats.append(Component.literal("  "));
            stats.append(Component.literal(t.label().toLowerCase(Locale.ROOT) + " ").withStyle(ChatFormatting.DARK_GRAY))
                .append(Component.literal(t.value()).withStyle(st -> st.withColor(t.color()).withHoverEvent(new HoverEvent.ShowText(tip(t.tip())))));
        }
        out.add(stats);
        chipLine(out, "setup", f.group(Facts.SETUP));
        chipLine(out, "writes", f.group(Facts.WRITING));
        chipLine(out, "words", f.group(Facts.WORDS));
        String pers = Personality.describe(s.traitPct, 3);
        out.add(Component.literal("traits ").withStyle(ChatFormatting.DARK_GRAY).append(Component.literal(
            (s.archetype != null ? s.archetype + "; " : "") + pers.replace(" pct)", ")")).withStyle(ChatFormatting.GRAY)));
        faceLine(out, "near", f.near);
        faceLine(out, "fights", f.fights);
        return out;
    }

    static Component tip(List<String> lines) {
        return Component.literal(String.join("\n", lines)).withStyle(ChatFormatting.GRAY);
    }

    private static void chipLine(List<Component> out, String label, List<Facts.Chip> cs) {
        if (cs.isEmpty()) return;
        MutableComponent c = Component.literal(label + " ").withStyle(ChatFormatting.DARK_GRAY);
        for (int i = 0; i < cs.size(); i++) {
            Facts.Chip ch = cs.get(i);
            if (i > 0) c.append(Component.literal(" · ").withStyle(ChatFormatting.DARK_GRAY));
            c.append(Component.literal(ch.text()).withStyle(st -> st.withColor(ch.color()).withHoverEvent(new HoverEvent.ShowText(tip(ch.tip())))));
        }
        out.add(c);
    }

    private static void faceLine(List<Component> out, String label, List<Facts.Face> fs) {
        if (fs.isEmpty()) return;
        MutableComponent c = Component.literal(label + " ").withStyle(ChatFormatting.DARK_GRAY);
        for (int i = 0; i < fs.size(); i++) {
            if (i > 0) c.append(Component.literal(" "));
            c.append(Text.player(fs.get(i).uuid(), fs.get(i).name()));
        }
        out.add(c);
    }

    /** A UUID as a clickable name (or "you", or a short UUID for someone never profiled). */
    public static Component who(ProfileStore st, String uuid) {
        PlayerProfile p = st.get(uuid);
        if (p != null) return Text.player(uuid, p.currentName());
        var me = Minecraft.getInstance().player;
        if (me != null && me.getUUID().toString().equals(uuid)) return Component.literal("you").withStyle(ChatFormatting.WHITE);
        return Component.literal(uuid.substring(0, 8)).withStyle(ChatFormatting.WHITE);
    }

    public static String nameOf(ProfileStore st, String uuid) {
        PlayerProfile p = st.get(uuid);
        return p != null ? p.currentName() : uuid.substring(0, 8);
    }
}
