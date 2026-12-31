package dev.profiler.trainer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.profiler.core.MoveWindow;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Reads the Murder Game recordings (dfc/games/features/v2, see v2/FORMAT.md) and runs every
 * player's ticks through {@link MoveWindow}, exactly as the mod does live.
 */
final class V2Corpus {
    record Win(String name, String round, double[] f) {}

    /** Per player and round: what the personality inputs need. */
    static final class PlayerRound {
        String name, round;
        int visibleTicks, hitsDealt, hitsTaken, chatMsgs;
        final int[] habits = new int[dev.profiler.core.Habits.N * 2];   // yes, total per habit (Habits)
        double presentMinutes;
    }

    final List<Win> windows = new ArrayList<>();
    final Map<String, PlayerRound> playerRounds = new HashMap<>();
    final Map<String, String> nameToUuid = new HashMap<>();
    final Map<String, List<String[]>> roundChat = new HashMap<>();   // name -> [round, text]
    int rounds;

    static V2Corpus read(File dir) throws Exception {
        V2Corpus c = new V2Corpus();
        File[] folders = dir.listFiles(File::isDirectory);
        if (folders == null) return c;
        java.util.Arrays.sort(folders);
        for (File f : folders) {
            File meta = new File(f, "meta.json"), ticks = new File(f, "ticks.csv.gz");
            if (!meta.isFile() || !ticks.isFile()) continue;
            JsonObject m = JsonParser.parseString(Files.readString(meta.toPath(), StandardCharsets.UTF_8)).getAsJsonObject();
            if (!"live".equals(str(m, "source"))) continue;
            try {
                c.readRound(f, m);
                c.rounds++;
            } catch (Exception e) {
                System.err.println("skip round " + f.getName() + ": " + e);
            }
        }
        return c;
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    private record Ev(int t, int kind, String who, int key, boolean empty) {}

    private void readRound(File f, JsonObject m) throws Exception {
        String rid = f.getName();
        String self = str(m, "self");
        int dur = m.has("durationTicks") && !m.get("durationTicks").isJsonNull() ? m.get("durationTicks").getAsInt() : 0;
        String recorder = str(m, "recorder");
        boolean oldAnim = recorder != null && recorder.startsWith("murder-recorder 1 ");
        // --- events: held, swing, damage, chat, player_info
        Map<String, List<Ev>> evs = new HashMap<>();
        Map<String, PlayerRound> prs = new HashMap<>();
        java.util.Set<String> lobby = new java.util.HashSet<>();
        try (BufferedReader r = gz(new File(f, "events.jsonl.gz"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.indexOf("\"e\":\"held\"") >= 0) {
                    JsonObject e = JsonParser.parseString(line).getAsJsonObject();
                    if (!"mainhand".equals(str(e, "slot"))) continue;
                    JsonElement it = e.get("item");
                    boolean empty = it == null || it.isJsonNull();
                    int key = empty ? 0 : (str(it.getAsJsonObject(), "id") + "|" + str(it.getAsJsonObject(), "name")).hashCode();
                    String who = str(e, "who");
                    if (who != null) evs.computeIfAbsent(who, k -> new ArrayList<>()).add(new Ev(e.get("t").getAsInt(), 0, who, key, empty));
                } else if (!oldAnim && line.indexOf("\"e\":\"swing\"") >= 0) {
                    JsonObject e = JsonParser.parseString(line).getAsJsonObject();
                    String who = str(e, "who");
                    if (who != null && !who.startsWith("#")) evs.computeIfAbsent(who, k -> new ArrayList<>()).add(new Ev(e.get("t").getAsInt(), 1, who, 0, false));
                } else if (line.indexOf("\"e\":\"damage\"") >= 0) {
                    JsonObject e = JsonParser.parseString(line).getAsJsonObject();
                    String cause = str(e, "cause"), victim = str(e, "victim");
                    if (cause != null && !cause.startsWith("#") && victim != null && !victim.startsWith("#") && !cause.equals(victim)) {
                        pr(prs, cause, rid).hitsDealt++;
                        pr(prs, victim, rid).hitsTaken++;
                    }
                } else if (line.indexOf("\"e\":\"chat\"") >= 0 && line.indexOf("⏵ ") >= 0) {
                    JsonObject e = JsonParser.parseString(line).getAsJsonObject();
                    String text = str(e, "text");
                    if (text == null) continue;
                    int i = text.indexOf("⏵ ");
                    String rest = text.substring(i + 2);
                    int colon = rest.indexOf(": ");
                    if (colon >= 3 && colon <= 16 && rest.substring(0, colon).matches("[A-Za-z0-9_]+")) {
                        String name = rest.substring(0, colon);
                        pr(prs, name, rid).chatMsgs++;
                        roundChat.computeIfAbsent(name, k -> new ArrayList<>()).add(new String[]{rid, rest.substring(colon + 2)});
                    }
                } else if (line.indexOf("\"e\":\"player_info\"") >= 0 || line.indexOf("\"e\":\"lobby\"") >= 0) {
                    JsonObject e = JsonParser.parseString(line).getAsJsonObject();
                    if ("lobby".equals(str(e, "e"))) {
                        for (JsonElement p : e.getAsJsonArray("players")) {
                            String n = str(p.getAsJsonObject(), "name");
                            if (n != null) lobby.add(n);
                        }
                    } else {
                        String n = str(e, "name"), u = str(e, "uuid");
                        if (n != null && u != null) nameToUuid.put(n, u);
                    }
                }
            }
        } catch (java.io.FileNotFoundException ignored) {
        }
        for (List<Ev> l : evs.values()) l.sort((a, b) -> Integer.compare(a.t, b.t));
        // --- ticks, grouped by tick
        Map<String, MoveWindow> wins = new HashMap<>();
        Map<String, dev.profiler.core.Habits> habs = new HashMap<>();
        Map<String, int[]> evPos = new HashMap<>();
        try (BufferedReader r = gz(new File(f, "ticks.csv.gz"))) {
            String header = r.readLine();
            String[] cols = header.split(",");
            Map<String, Integer> ix = new HashMap<>();
            for (int i = 0; i < cols.length; i++) ix.put(cols[i], i);
            int cT = ix.get("tick"), cN = ix.get("name"), cX = ix.get("x"), cY = ix.get("y"), cZ = ix.get("z"),
                cYaw = ix.get("yaw"), cP = ix.get("pitch"), cH = ix.getOrDefault("headYaw", -1), cB = ix.getOrDefault("bodyYaw", -1),
                cG = ix.get("ground"), cS = ix.get("sprint"), cC = ix.get("crouch"), cU = ix.get("using");
            List<String[]> group = new ArrayList<>();
            int curT = Integer.MIN_VALUE;
            String line;
            while (true) {
                line = r.readLine();
                String[] row = line == null ? null : line.split(",", -1);
                int t = row == null ? Integer.MAX_VALUE : Integer.parseInt(row[cT]);
                if (t != curT && !group.isEmpty()) {
                    int n = group.size();
                    double[][] pos = new double[n][3];
                    for (int i = 0; i < n; i++) {
                        String[] g = group.get(i);
                        pos[i][0] = Double.parseDouble(g[cX]); pos[i][1] = Double.parseDouble(g[cY]); pos[i][2] = Double.parseDouble(g[cZ]);
                    }
                    for (int i = 0; i < n; i++) {
                        String[] g = group.get(i);
                        String name = g[cN];
                        // nearest other player (the recording player included, as live sees the local player too)
                        double best = Double.POSITIVE_INFINITY;
                        for (int j = 0; j < n; j++) {
                            if (j == i) continue;
                            double dx = pos[i][0] - pos[j][0], dy = pos[i][1] - pos[j][1], dz = pos[i][2] - pos[j][2];
                            best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
                        }
                        if (name.equals(self)) continue;
                        PlayerRound p = pr(prs, name, rid);
                        p.visibleTicks++;
                        MoveWindow w = wins.computeIfAbsent(name, k -> new MoveWindow((feat, a, b) -> windows.add(new Win(k, rid, MoveWindow.transform(feat)))));
                        // events up to this tick
                        List<Ev> el = evs.get(name);
                        if (el != null) {
                            int[] ep = evPos.computeIfAbsent(name, k -> new int[1]);
                            while (ep[0] < el.size() && el.get(ep[0]).t <= curT) {
                                Ev e = el.get(ep[0]++);
                                if (e.kind == 0) w.held(e.t, e.key, e.empty);
                                else w.swing(e.t);
                            }
                        }
                        final PlayerRound hp = p;
                        habs.computeIfAbsent(name, k -> new dev.profiler.core.Habits((h, yes) -> { if (yes) hp.habits[2 * h]++; hp.habits[2 * h + 1]++; }))
                            .sample(curT, pos[i][0], pos[i][2], "1".equals(g[cG]), "1".equals(g[cS]), "1".equals(g[cC]));
                        float yaw = Float.parseFloat(g[cYaw]), pitch = Float.parseFloat(g[cP]);
                        float head = cH >= 0 && !g[cH].isEmpty() ? Float.parseFloat(g[cH]) : yaw;
                        float body = cB >= 0 && !g[cB].isEmpty() ? Float.parseFloat(g[cB]) : yaw;
                        w.sample(curT, pos[i][0], pos[i][1], pos[i][2], yaw, pitch, head, body,
                            "1".equals(g[cG]), "1".equals(g[cS]), "1".equals(g[cC]), "1".equals(g[cU]),
                            Double.isFinite(best) ? (float) best : Float.NaN);
                    }
                    group.clear();
                }
                if (row == null) break;
                curT = t;
                group.add(row);
            }
        }
        for (MoveWindow w : wins.values()) w.flush();
        double minutes = (dur + 1200) / 1200.0;
        for (String n : lobby) if (!n.equals(self)) pr(prs, n, rid);
        for (PlayerRound p : prs.values()) {
            if (p.name.equals(self)) continue;
            p.presentMinutes = minutes;
            playerRounds.put(rid + "|" + p.name, p);
        }
    }

    private static PlayerRound pr(Map<String, PlayerRound> m, String name, String rid) {
        return m.computeIfAbsent(name, k -> {
            PlayerRound p = new PlayerRound();
            p.name = k;
            p.round = rid;
            return p;
        });
    }

    static BufferedReader gz(File f) throws Exception {
        return new BufferedReader(new InputStreamReader(new GZIPInputStream(new FileInputStream(f), 1 << 16), StandardCharsets.UTF_8), 1 << 16);
    }
}
