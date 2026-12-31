package dev.profiler.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import dev.profiler.PlayerProfilerMod;
import dev.profiler.analysis.Analyzer;
import dev.profiler.analysis.LinkScorer;
import dev.profiler.analysis.Summary;
import dev.profiler.data.PlayerProfile;
import dev.profiler.data.ProfileStore;
import dev.profiler.live.NameApi;
import dev.profiler.ui.Report;
import dev.profiler.ui.Text;
import net.minecraft.network.chat.ClickEvent;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

/**
 * /profiler status | profile &lt;name&gt; | alts &lt;name&gt; | names &lt;name&gt; | compare &lt;a&gt; &lt;b&gt; | alerts on|off.
 * Client-side only. Work happens on the analysis thread; results arrive as local chat lines.
 */
public final class ProfilerCommands {
    private ProfilerCommands() {}

    private static final SuggestionProvider<FabricClientCommandSource> NAMES = (ctx, b) -> {
        String rem = b.getRemaining().toLowerCase(Locale.ROOT);
        int n = 0;
        for (String s : PlayerProfilerMod.collector().tabNames().keySet()) {
            if (s.toLowerCase(Locale.ROOT).startsWith(rem)) { b.suggest(s); if (++n > 50) break; }
        }
        if (rem.length() >= 2) for (String s : PlayerProfilerMod.store().allNamesLower()) {
            if (s.startsWith(rem)) { b.suggest(s); if (++n > 80) break; }
        }
        return b.buildFuture();
    };

    public static void register(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(literal("profiler")
            .executes(c -> help())
            .then(literal("status").executes(c -> status()))
            .then(literal("gui").executes(c -> gui()))
            .then(literal("profile").then(argument("name", StringArgumentType.word()).suggests(NAMES)
                .executes(c -> withPlayer(c, "name", ProfilerCommands::profile))))
            .then(literal("alts").then(argument("name", StringArgumentType.word()).suggests(NAMES)
                .executes(c -> withPlayer(c, "name", ProfilerCommands::alts))))
            .then(literal("names").then(argument("name", StringArgumentType.word()).suggests(NAMES)
                .executes(c -> names(StringArgumentType.getString(c, "name")))))
            .then(literal("compare").then(argument("a", StringArgumentType.word()).suggests(NAMES)
                .then(argument("b", StringArgumentType.word()).suggests(NAMES).executes(ProfilerCommands::compare))))
            // what clicking a name / an alt in chat runs: open the screens
            .then(literal("open").then(argument("name", StringArgumentType.word()).suggests(NAMES)
                .executes(c -> open(StringArgumentType.getString(c, "name"), null))))
            .then(literal("messages").then(argument("name", StringArgumentType.word()).suggests(NAMES)
                .executes(c -> messages(StringArgumentType.getString(c, "name")))))
            .then(literal("why").then(argument("a", StringArgumentType.word()).suggests(NAMES)
                .then(argument("b", StringArgumentType.word()).suggests(NAMES)
                    .executes(c -> open(StringArgumentType.getString(c, "a"), StringArgumentType.getString(c, "b"))))))
            .then(literal("same").then(argument("a", StringArgumentType.word()).suggests(NAMES)
                .then(argument("b", StringArgumentType.word()).suggests(NAMES)
                    .executes(c -> same(StringArgumentType.getString(c, "a"), StringArgumentType.getString(c, "b"))))))
            .then(literal("different").then(argument("a", StringArgumentType.word()).suggests(NAMES)
                .then(argument("b", StringArgumentType.word()).suggests(NAMES)
                    .executes(c -> different(StringArgumentType.getString(c, "a"), StringArgumentType.getString(c, "b"))))))
            .then(literal("notsame").then(argument("name", StringArgumentType.word()).suggests(NAMES)
                .executes(c -> notSame(StringArgumentType.getString(c, "name")))))
            .then(literal("note").then(argument("name", StringArgumentType.word()).suggests(NAMES)
                .executes(c -> note(StringArgumentType.getString(c, "name"), null))
                .then(argument("text", StringArgumentType.greedyString())
                    .executes(c -> note(StringArgumentType.getString(c, "name"), StringArgumentType.getString(c, "text"))))))
            .then(literal("alerts")
                .then(literal("on").executes(c -> alerts(true)))
                .then(literal("off").executes(c -> alerts(false)))));
    }

    // ------------------------------------------------------------------------------------------ output helpers

    static void line(String text, ChatFormatting color) {
        PlayerProfilerMod.say(Component.literal(text).withStyle(color));
    }

    static void head(String text) {
        MutableComponent c = Text.prefix();
        c.append(Component.literal(text).withStyle(ChatFormatting.WHITE));
        PlayerProfilerMod.say(c);
    }

    static void kv(String k, String v) {
        MutableComponent c = Component.literal("  " + k + ": ").withStyle(ChatFormatting.GRAY);
        c.append(Component.literal(v).withStyle(ChatFormatting.WHITE));
        PlayerProfilerMod.say(c);
    }

    /** "no profile for X", then the closest names if it was nearly right (click one to open it). */
    private static int noProfile(String name) {
        MutableComponent c = Text.prefix().append(Component.literal("no profile for " + name + " yet").withStyle(ChatFormatting.WHITE));
        List<PlayerProfile> close = PlayerProfilerMod.store().similarNames(name, 5);
        for (int i = 0; i < close.size(); i++)
            c.append(Component.literal(i == 0 ? ". Did you mean " : ", ").withStyle(ChatFormatting.GRAY)).append(Text.player(close.get(i).uuid, close.get(i).currentName()));
        PlayerProfilerMod.say(c);
        return 0;
    }

    /** Shows your note on a player, or sets it ("clear" removes it). */
    private static int note(String name, String text) {
        PlayerProfile p = resolve(name);
        if (p == null) return noProfile(name);
        var notes = PlayerProfilerMod.store().notes;
        if (text != null) {
            notes.set(p.uuid, text.equalsIgnoreCase("clear") ? "" : text);
            PlayerProfilerMod.saveSoon();
        }
        String n = notes.of(p.uuid);
        PlayerProfilerMod.say(Text.prefix().append(Text.player(p.uuid, p.currentName()))
            .append(Component.literal(n == null ? ": no note" : ": " + n).withStyle(ChatFormatting.GRAY)));
        return 1;
    }

    /** Opens a player's screen, or with two names the "why" screen for the pair. */
    private static int open(String an, String bn) {
        PlayerProfile a = resolve(an), b = bn == null ? null : resolve(bn);
        if (a == null || (bn != null && b == null)) {
            return noProfile(a == null ? an : bn);
        }
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.execute(() -> mc.execute(() -> mc.gui.setScreen(b == null ? new dev.profiler.gui.PlayerScreen(null, a) : new dev.profiler.gui.CompareScreen(null, a, b))));
        return 1;
    }

    /** Opens everything a player said in chat. */
    private static int messages(String name) {
        PlayerProfile p = resolve(name);
        if (p == null) {
            return noProfile(name);
        }
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.execute(() -> mc.execute(() -> mc.gui.setScreen(new dev.profiler.gui.MessagesScreen(null, p, null))));
        return 1;
    }

    private static int gui() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        // a screen opened while the chat screen is closing would be closed with it: open it next tick
        mc.execute(() -> mc.execute(() -> mc.gui.setScreen(new dev.profiler.gui.ProfilerScreen(null))));
        return 1;
    }

    private static int help() {
        head("commands");
        line("  /profiler gui              browse players, alts and settings", ChatFormatting.GRAY);
        line("  /profiler profile <name>   everything known about a player", ChatFormatting.GRAY);
        line("  /profiler alts <name>      likely alt accounts, with reasons", ChatFormatting.GRAY);
        line("  /profiler names <name>     name history (own + Mojang/playerdb)", ChatFormatting.GRAY);
        line("  /profiler compare <a> <b>  how likely two accounts are one person", ChatFormatting.GRAY);
        line("  /profiler messages <name>  everything they said in chat", ChatFormatting.GRAY);
        line("  /profiler status           what's recorded so far", ChatFormatting.GRAY);
        line("  /profiler same <a> <b>     mark two accounts as one person (their alts pool)", ChatFormatting.GRAY);
        line("  /profiler notsame <name>   take an account out of its group", ChatFormatting.GRAY);
        line("  /profiler different <a> <b>  two different people: never list them as alts", ChatFormatting.GRAY);
        line("  /profiler note <name> [text]  your own note on a player (\"clear\" removes it)", ChatFormatting.GRAY);
        line("  /profiler alerts on|off    join alerts for likely alts", ChatFormatting.GRAY);
        return 1;
    }

    private static int status() {
        ProfileStore s = PlayerProfilerMod.store();
        int sens = 0, chat = 0, move = 0;
        for (PlayerProfile p : s.all()) {
            if (p.sensTotal >= 50) sens++;
            if (p.msgs >= 15) chat++;
            if (p.moveN >= 6) move++;
        }
        head("status");
        kv("profiles", s.size() + (s.isLoaded() ? "" : " (still loading)"));
        kv("with 50+ sensitivity samples", String.valueOf(sens));
        kv("with 15+ chat messages", String.valueOf(chat));
        kv("with 6+ play-style samples", String.valueOf(move));
        kv("players in tab now", String.valueOf(PlayerProfilerMod.collector().presentCount()));
        kv("name lookups queued", PlayerProfilerMod.names().queued() + (PlayerProfilerMod.names().backoffSeconds() > 0 ? " (backing off " + PlayerProfilerMod.names().backoffSeconds() + " s)" : ""));
        kv("join alerts", PlayerProfilerMod.config().joinAlerts ? "on" : "off");
        kv("data folder", PlayerProfilerMod.dir().toString());
        return 1;
    }

    /** Confirms two accounts are one person: the alt lists then compare everyone against the whole group. */
    private static int same(String an, String bn) {
        PlayerProfile a = resolve(an), b = resolve(bn);
        if (a == null || b == null) { head("no profile for " + (a == null ? an : bn)); return 0; }
        if (a == b) { head("that's the same account"); return 0; }
        ProfileStore s = PlayerProfilerMod.store();
        s.groups.join(a.uuid, b.uuid);
        PlayerProfilerMod.saveSoon();
        MutableComponent c = Text.prefix().append(Component.literal("one person: ").withStyle(ChatFormatting.GRAY));
        int n = 0;
        for (String u : s.groups.of(a.uuid)) {
            PlayerProfile p = s.get(u);
            if (p == null) continue;
            if (n++ > 0) c.append(Component.literal(", ").withStyle(ChatFormatting.GRAY));
            c.append(Text.player(p.uuid, p.currentName()));
        }
        PlayerProfilerMod.say(c);
        return 1;
    }

    private static int different(String an, String bn) {
        PlayerProfile a = resolve(an), b = resolve(bn);
        if (a == null || b == null) { head("no profile for " + (a == null ? an : bn)); return 0; }
        if (a == b) { head("that's the same account"); return 0; }
        PlayerProfilerMod.store().groups.separate(a.uuid, b.uuid);
        PlayerProfilerMod.saveSoon();
        head(a.currentName() + " and " + b.currentName() + " won't be listed as alts of each other");
        return 1;
    }

    private static int notSame(String name) {
        PlayerProfile p = resolve(name);
        if (p == null) { head("no profile for " + name); return 0; }
        boolean was = PlayerProfilerMod.store().groups.leave(p.uuid);
        PlayerProfilerMod.saveSoon();
        head(was ? p.currentName() + " is no longer grouped" : p.currentName() + " wasn't in a group");
        return 1;
    }

    private static int alerts(boolean on) {
        PlayerProfilerMod.config().joinAlerts = on;
        PlayerProfilerMod.config().save(PlayerProfilerMod.dir());
        head("join alerts " + (on ? "on" : "off"));
        return 1;
    }

    /** Finds a profile by name: tab list first, then any stored name (current or old). */
    static PlayerProfile resolve(String name) {
        UUID u = PlayerProfilerMod.collector().tabUuid(name);
        if (u != null) {
            PlayerProfile p = PlayerProfilerMod.store().get(u.toString());
            if (p != null) return p;
        }
        List<PlayerProfile> ps = PlayerProfilerMod.store().byName(name);
        return ps.isEmpty() ? null : ps.get(0);
    }

    private static int withPlayer(CommandContext<FabricClientCommandSource> c, String arg, Consumer<PlayerProfile> f) {
        String name = StringArgumentType.getString(c, arg);
        PlayerProfile p = resolve(name);
        if (p == null) {
            return noProfile(name);
        }
        head("working on " + p.currentName() + "...");
        PlayerProfilerMod.analyzer().submitUi(() -> f.accept(p));
        return 1;
    }

    // ------------------------------------------------------------------------------------------ profile

    static String day(long t) { return Report.day(t); }

    private static void profile(PlayerProfile p) {
        Analyzer an = PlayerProfilerMod.analyzer();
        Summary s = an.summary(p);
        MutableComponent h = Text.prefix().append(Text.player(s.uuid, s.name)).append(Component.literal("  " + s.uuid).withStyle(ChatFormatting.DARK_GRAY));
        PlayerProfilerMod.say(h);
        for (Component c : Report.lines(s, an.models())) PlayerProfilerMod.say(Component.literal("  ").append(c));
        PlayerProfilerMod.say(Component.literal("  ").append(Component.literal("[likely alts]").withStyle(st -> st.withColor(Text.ACCENT)
            .withClickEvent(new ClickEvent.RunCommand("/profiler alts " + s.name))))
            .append(Component.literal("  ")).append(Component.literal("[name history]").withStyle(st -> st.withColor(Text.ACCENT)
            .withClickEvent(new ClickEvent.RunCommand("/profiler names " + s.name))))
            .append(Component.literal("  ")).append(Component.literal("[messages]").withStyle(st -> st.withColor(Text.ACCENT)
            .withClickEvent(new ClickEvent.RunCommand("/profiler messages " + s.name)))));
    }

    // ------------------------------------------------------------------------------------------ alts

    private static void alts(PlayerProfile p) {
        List<LinkScorer.Link> ls = PlayerProfilerMod.analyzer().alts(p, 10 + PlayerProfilerMod.store().groups.of(p.uuid).size());
        List<LinkScorer.Link> known = ls.stream().filter(LinkScorer.Link::confirmed).toList();
        if (!known.isEmpty()) {
            PlayerProfilerMod.say(Text.prefix().append(Component.literal("confirmed alts of ").withStyle(ChatFormatting.WHITE)).append(Text.player(p.uuid, p.currentName())));
            for (LinkScorer.Link l : known) PlayerProfilerMod.say(Component.literal("  ").append(Text.player(l.b().uuid, l.b().name)));
        }
        PlayerProfilerMod.say(Text.prefix().append(Component.literal("likely alts of ").withStyle(ChatFormatting.WHITE)).append(Text.player(p.uuid, p.currentName()))
            .append(Component.literal("  (hover for reasons, click for the full comparison)").withStyle(ChatFormatting.DARK_GRAY)));
        int shown = 0;
        for (LinkScorer.Link l : ls) {
            if (l.confirmed()) continue;
            if (l.probability() < LinkScorer.LIST_MIN) break;
            PlayerProfilerMod.say(Text.altLine(l, 4));
            shown++;
        }
        if (shown == 0) line("  no account above " + Math.round(100 * LinkScorer.LIST_MIN) + "% (alts need 5+ min together and evidence on both sides)", ChatFormatting.GRAY);
    }

    private static int compare(CommandContext<FabricClientCommandSource> c) {
        String an = StringArgumentType.getString(c, "a"), bn = StringArgumentType.getString(c, "b");
        PlayerProfile a = resolve(an), b = resolve(bn);
        if (a == null || b == null) {
            return noProfile(a == null ? an : bn);
        }
        PlayerProfilerMod.analyzer().submitUi(() -> {
            LinkScorer.Link l = PlayerProfilerMod.analyzer().pair(a, b);
            head(String.format(Locale.ROOT, "%s vs %s: %.1f%% same person (log-likelihood ratio %+.1f, prior 1 in %.0f)",
                a.currentName(), b.currentName(), 100 * l.probability(), l.llr(), LinkScorer.priorOddsInv));
            if (l.unknown()) line("  not enough data to tell: a low number here doesn't mean two people", ChatFormatting.YELLOW);
            if (Text.checksLine(l) != null) line("  " + Text.checksLine(l), ChatFormatting.GRAY);
            if (l.checks() != null) for (LinkScorer.Check k : l.checks()) if (!k.have()) line("    no " + Text.kindName(k.kind()) + ": " + k.missing(), ChatFormatting.DARK_GRAY);
            if (l.reasons().isEmpty()) line("  no comparable evidence on both sides yet", ChatFormatting.GRAY);
            for (LinkScorer.Reason r : l.reasons())
                line(String.format(Locale.ROOT, "  %+.1f  %s", r.llr(), r.text()), r.llr() >= 0 ? ChatFormatting.GREEN : ChatFormatting.RED);
        });
        return 1;
    }

    // ------------------------------------------------------------------------------------------ names

    private static int names(String name) {
        PlayerProfile p = resolve(name);
        head("names for " + name);
        if (p != null) {
            List<PlayerProfile.NameRecord> rs;
            synchronized (p) { rs = new ArrayList<>(p.names); }
            rs.sort((a, b) -> Long.compare(a.first, b.first));
            kv("uuid", p.uuid);
            for (PlayerProfile.NameRecord r : rs)
                kv(r.name, day(r.first) + " .. " + day(r.last) + (r.src.equals("api") ? " (from name API)" : ""));
            PlayerProfilerMod.names().currentName(UUID.fromString(p.uuid), true, r -> {
                if (r.status() == NameApi.Status.FOUND) {
                    kv("current name (" + r.source() + ")", r.name());
                    net.minecraft.client.Minecraft.getInstance().execute(() -> PlayerProfilerMod.store().noteName(p, r.name(), r.time(), "api"));
                } else kv("current name", r.status() == NameApi.Status.NOT_FOUND ? "account not found (" + r.source() + ")" : "unknown right now (" + r.source() + "), try later");
            });
        } else {
            line("  not met yet; asking Mojang who owns the name...", ChatFormatting.GRAY);
        }
        PlayerProfilerMod.names().owner(name, true, r -> {
            switch (r.status()) {
                case FOUND -> {
                    kv("'" + name + "' is owned now by", r.uuid() + " (" + r.source() + ")"
                        + (p != null && !p.uuid.equals(r.uuid()) ? "  <- a different account than the one you met!" : ""));
                }
                case NOT_FOUND -> kv("'" + name + "'", "no current owner per " + r.source() + " on " + day(r.time()) + " (could be released or renamed; not proof)");
                default -> kv("'" + name + "'", "owner unknown right now (" + r.source() + "): rate limited or offline, not 'doesn't exist'");
            }
        });
        line("  (Mojang removed name history in 2022: older names only show if this mod saw them.)", ChatFormatting.DARK_GRAY);
        return 1;
    }
}
