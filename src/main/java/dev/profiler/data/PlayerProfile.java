package dev.profiler.data;

import dev.profiler.core.ChatStyle;
import dev.profiler.core.MoveWindow;
import dev.profiler.core.Personality;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything recorded about one account, keyed by UUID (never by name). Only raw evidence is kept;
 * estimates (sensitivity, ping median, alt links, traits, online-together counts) are computed from it.
 *
 * <p>Mutated on the client thread, read by the analysis thread: every method is synchronized, and
 * the analysis thread works on {@link #snapshot()} copies. Sizes are capped so a profile stays small.
 */
public final class PlayerProfile {
    public static final int MAX_SEGS = 80, MAX_SEG_DELTAS = 400, MAX_CLOCK = 60, MAX_TYPING = 150, MAX_STYLE = 80;
    /** Chars per second above this are a paste or two lines sent together, not typing. */
    public static final float MAX_TYPING_CPS = 20f;
    /** Chat messages kept per player (newest win). */
    public static final int MAX_LINES = 3000;
    public static final long SEG_GAP_MS = 5 * 60_000;
    public static final int MAX_SESSIONS = 1000, MAX_PING = 200, MAX_SENS = 2000, MAX_RARE = 250, MAX_LINKS = 40, MAX_SKINS = 6, MAX_NAMES = 30;

    public static final class NameRecord {
        public String name;
        public long first, last;
        public String src;        // "seen" (tab list) or "api" (Mojang/playerdb)
        public NameRecord() {}
        public NameRecord(String name, long t, String src) { this.name = name; this.first = t; this.last = t; this.src = src; }
    }

    /** One chat message as they sent it. */
    public static final class ChatLine {
        public long t;
        public String m;
        public ChatLine() {}
        public ChatLine(long t, String m) { this.t = t; this.m = m; }
    }

    /** Ping over one presence session. */
    public static final class PingSession {
        public long t;
        public int med, p10, p90, n;
    }

    public String uuid;
    public List<NameRecord> names = new ArrayList<>();
    public long firstSeen, lastSeen;
    /** When the current name was last confirmed by a name API (0 = never). */
    public long apiChecked;

    // presence: [start, end] epoch ms while in our tab list
    public List<long[]> sessions = new ArrayList<>();
    public double presenceSeconds;
    public List<PingSession> ping = new ArrayList<>();

    // mouse sensitivity: pitch/yaw deltas between exact sync rotations, one segment per sitting
    // (settings change between sittings, so they are fitted per period, see SensHistory)
    public static final class SensSeg {
        public long from, to;
        public float[] d = new float[0];
        public int n;
    }
    public List<SensSeg> sensSegs = new ArrayList<>();
    public int sensTotal;
    /** Old single buffer (before per-sitting segments); moved into a segment on load. */
    public float[] sens;

    // key-binding habits (Habits): yes count, total count per habit
    public int[] habits = new int[dev.profiler.core.Habits.N * 2];
    // client settings seen on the player entity: "layers:<mask>", "hand:left" -> times seen
    public Map<String, Integer> client = new HashMap<>();
    // signed chat: message timestamp minus arrival time (their clock offset), ms
    public List<Integer> clockMs = new ArrayList<>();
    // chars per second of a message sent soon after their previous one
    public List<Float> typing = new ArrayList<>();
    // linguistic markers (Lingo): key -> count
    public Map<String, Integer> style = new HashMap<>();

    // play style: sums of transformed 20 s window features
    public int moveN;
    public double[] moveSum = new double[MoveWindow.NF], moveSumSq = new double[MoveWindow.NF];
    public double visibleSeconds;
    public int hitsDealt, hitsTaken;

    // chat
    public int msgs;
    public long chatChars;
    public Map<Integer, Float> chat = new HashMap<>();          // hashed style bucket -> count
    public Map<String, Integer> rare = new HashMap<>();         // personal rare words / misspellings -> uses
    public long[] chatCounters = new long[Personality.CHAT_COUNTERS.length];

    // social (other UUID -> count)
    public Map<String, Integer> near = new HashMap<>();         // seconds within 4 blocks
    public Map<String, Integer> hitsOn = new HashMap<>();
    public Map<String, Integer> hitsBy = new HashMap<>();
    public Map<String, Integer> mentions = new HashMap<>();     // their chat mentioning that player's name
    /** Their chat messages, oldest first (from live chat and, once, from older game logs). */
    public List<ChatLine> lines = new ArrayList<>();

    public List<String> skins = new ArrayList<>();             // skin texture hashes

    public transient int version;
    public transient boolean dirty;

    public PlayerProfile() {}

    public PlayerProfile(String uuid, long now) {
        this.uuid = uuid;
        this.firstSeen = now;
        this.lastSeen = now;
    }

    private void touch() { version++; dirty = true; }

    public synchronized String currentName() {
        NameRecord best = null;
        for (NameRecord r : names) if (best == null || r.last > best.last) best = r;
        return best == null ? uuid.substring(0, 8) : best.name;
    }

    public synchronized void seenName(String name, long t, String src) {
        for (NameRecord r : names) {
            if (r.name.equalsIgnoreCase(name)) {
                if (!r.name.equals(name)) r.name = name;
                if (t > r.last) r.last = t;
                if (t < r.first) r.first = t;
                if ("seen".equals(src)) r.src = "seen";
                touch();
                return;
            }
        }
        names.add(new NameRecord(name, t, src));
        while (names.size() > MAX_NAMES) names.remove(0);
        touch();
    }

    public synchronized void addSession(long start, long end) {
        if (end - start < 5000) return;
        // merge with the previous one if it's a quick reconnect (under 20 s)
        if (!sessions.isEmpty()) {
            long[] last = sessions.get(sessions.size() - 1);
            if (start - last[1] < 20_000 && start >= last[0]) {
                last[1] = Math.max(last[1], end);
                presenceSeconds += (end - start) / 1000.0;
                touch();
                return;
            }
        }
        sessions.add(new long[]{start, end});
        presenceSeconds += (end - start) / 1000.0;
        while (sessions.size() > MAX_SESSIONS) sessions.remove(0);
        lastSeen = Math.max(lastSeen, end);
        touch();
    }

    public synchronized void addPing(long t, List<Integer> samples) {
        if (samples.size() < 2) return;
        List<Integer> s = new ArrayList<>(samples);
        s.sort(Integer::compare);
        PingSession p = new PingSession();
        p.t = t;
        p.n = s.size();
        p.med = s.get(s.size() / 2);
        p.p10 = s.get((int) (0.1 * (s.size() - 1)));
        p.p90 = s.get((int) Math.ceil(0.9 * (s.size() - 1)));
        ping.add(p);
        while (ping.size() > MAX_PING) ping.remove(0);
        touch();
    }

    public synchronized void addSensDelta(float d) { addSensDelta(d, System.currentTimeMillis()); }

    public synchronized void addSensDelta(float d, long t) {
        if (!Float.isFinite(d)) return;
        SensSeg s = sensSegs.isEmpty() ? null : sensSegs.get(sensSegs.size() - 1);
        if (s == null || t - s.to > SEG_GAP_MS || t < s.to || s.n >= MAX_SEG_DELTAS) {
            s = new SensSeg();
            s.from = t;
            sensSegs.add(s);
            while (sensSegs.size() > MAX_SEGS) sensSegs.remove(0);
        }
        if (s.n >= s.d.length) s.d = java.util.Arrays.copyOf(s.d, Math.min(MAX_SEG_DELTAS, Math.max(32, s.d.length * 2)));
        s.d[s.n++] = d;
        s.to = t;
        sensTotal++;
        touch();
    }

    /** The segments as the fitter wants them (copies). */
    public synchronized List<dev.profiler.core.SensHistory.Seg> sensSegments() {
        List<dev.profiler.core.SensHistory.Seg> out = new ArrayList<>();
        for (SensSeg s : sensSegs) out.add(new dev.profiler.core.SensHistory.Seg(s.from, s.to, java.util.Arrays.copyOf(s.d, s.n), s.n));
        return out;
    }

    public synchronized void addHabit(int h, boolean yes) {
        if (yes) habits[2 * h]++;
        habits[2 * h + 1]++;
        touch();
    }

    public synchronized void addClient(String key) {
        client.merge(key, 1, Integer::sum);
        if (client.size() > 12) trimSmallest(client, 12);
        dirty = true;
    }

    public synchronized void addClock(int ms) {
        clockMs.add(ms);
        while (clockMs.size() > MAX_CLOCK) clockMs.remove(0);
        touch();
    }

    public synchronized void addWindow(double[] transformed) {
        for (int i = 0; i < MoveWindow.NF && i < transformed.length; i++) {
            moveSum[i] += transformed[i];
            moveSumSq[i] += transformed[i] * transformed[i];
        }
        moveN++;
        touch();
    }

    public synchronized double[] moveMean() {
        if (moveN == 0) return null;
        double[] m = new double[MoveWindow.NF];
        for (int i = 0; i < m.length; i++) m[i] = moveSum[i] / moveN;
        return m;
    }

    public synchronized void addVisible(double seconds) { visibleSeconds += seconds; dirty = true; }

    public synchronized void addChat(String msg, double gapSeconds, java.util.Collection<String> rareWords) {
        addChat(msg, gapSeconds, rareWords, java.util.List.of());
    }

    public synchronized void addChat(String msg, double gapSeconds, java.util.Collection<String> rareWords, java.util.Collection<String> markers) {
        for (String k : markers) style.merge(k, 1, Integer::sum);
        if (style.size() > MAX_STYLE) trimSmallest(style, MAX_STYLE);
        // typing speed: only quick follow-ups say anything (a long gap is thinking or reading, not typing)
        if (gapSeconds >= 0.8 && gapSeconds <= 20 && msg.length() >= 6 && msg.length() / gapSeconds <= MAX_TYPING_CPS) {
            typing.add((float) (msg.length() / gapSeconds));
            while (typing.size() > MAX_TYPING) typing.remove(0);
        }
        float[] tmp = new float[ChatStyle.DIM];
        ChatStyle.addMessage(tmp, msg, gapSeconds);
        for (int i = 0; i < tmp.length; i++) if (tmp[i] != 0) chat.merge(i, tmp[i], Float::sum);
        int[] c = Personality.chatCounts(msg);
        for (int i = 0; i < c.length; i++) chatCounters[i] += c[i];
        for (String w : rareWords) rare.merge(w, 1, Integer::sum);
        if (rare.size() > MAX_RARE) trimSmallest(rare, MAX_RARE);
        msgs++;
        chatChars += msg.length();
        touch();
    }

    public synchronized float[] chatCounts() {
        float[] v = new float[ChatStyle.DIM];
        for (var e : chat.entrySet()) if (e.getKey() >= 0 && e.getKey() < v.length) v[e.getKey()] = e.getValue();
        return v;
    }

    public synchronized void bump(Map<String, Integer> m, String other, int by) {
        m.merge(other, by, Integer::sum);
        if (m.size() > MAX_LINKS) trimSmallest(m, MAX_LINKS);
        touch();
    }

    public synchronized void hitDealt(String victim) { hitsDealt++; bump(hitsOn, victim, 1); }

    public synchronized void hitTaken(String attacker) { hitsTaken++; bump(hitsBy, attacker, 1); }

    public synchronized void addSkin(String hash) {
        if (hash == null || hash.isEmpty() || skins.contains(hash)) return;
        skins.add(hash);
        while (skins.size() > MAX_SKINS) skins.remove(0);
        touch();
    }

    private static void trimSmallest(Map<String, Integer> m, int keep) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(m.entrySet());
        es.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        m.clear();
        for (int i = 0; i < Math.min(keep, es.size()); i++) m.put(es.get(i).getKey(), es.get(i).getValue());
    }

    /** Deep copy for the analysis thread. */
    public synchronized PlayerProfile snapshot() {
        PlayerProfile p = dev.profiler.core.Models.GSON.fromJson(dev.profiler.core.Models.GSON.toJson(this), PlayerProfile.class);
        p.version = version;
        return p;
    }

    public synchronized String toJson() { return dev.profiler.core.Models.GSON.toJson(this); }

    /** Fixes up a profile read from disk (missing arrays from older versions, wrong sizes). */
    public void repair() {
        if (names == null) names = new ArrayList<>();
        if (sessions == null) sessions = new ArrayList<>();
        if (ping == null) ping = new ArrayList<>();
        if (sensSegs == null) sensSegs = new ArrayList<>();
        sensSegs.removeIf(s -> s == null || s.d == null || s.n < 0 || s.n > s.d.length);
        if (sens != null && sens.length > 0 && sensSegs.isEmpty()) {
            // old pooled buffer: one segment (its sittings can't be told apart any more)
            SensSeg s = new SensSeg();
            s.from = firstSeen;
            s.to = lastSeen;
            int n = Math.min(sens.length, Math.min(sensTotal > 0 ? sensTotal : sens.length, MAX_SEG_DELTAS * 4));
            s.d = java.util.Arrays.copyOf(sens, n);
            s.n = n;
            sensSegs.add(s);
        }
        sens = null;
        int tot = 0;
        for (SensSeg s : sensSegs) tot += s.n;
        sensTotal = Math.max(sensTotal, tot);
        if (habits == null || habits.length != dev.profiler.core.Habits.N * 2) habits = new int[dev.profiler.core.Habits.N * 2];
        if (client == null) client = new HashMap<>();
        if (clockMs == null) clockMs = new ArrayList<>();
        if (typing == null) typing = new ArrayList<>();
        if (style == null) style = new HashMap<>();
        if (moveSum == null || moveSum.length != MoveWindow.NF) { moveSum = new double[MoveWindow.NF]; moveSumSq = new double[MoveWindow.NF]; moveN = 0; }
        if (moveSumSq == null || moveSumSq.length != MoveWindow.NF) moveSumSq = new double[MoveWindow.NF];
        if (chat == null) chat = new HashMap<>();
        if (rare == null) rare = new HashMap<>();
        if (chatCounters == null || chatCounters.length != Personality.CHAT_COUNTERS.length) chatCounters = new long[Personality.CHAT_COUNTERS.length];
        if (near == null) near = new HashMap<>();
        if (hitsOn == null) hitsOn = new HashMap<>();
        if (hitsBy == null) hitsBy = new HashMap<>();
        if (mentions == null) mentions = new HashMap<>();
        if (skins == null) skins = new ArrayList<>();
        if (lines == null) lines = new ArrayList<>();
        lines.removeIf(l -> l == null || l.m == null);
        sessions.removeIf(s -> s == null || s.length != 2);
    }

    public synchronized void addLine(long t, String msg) {
        lines.add(new ChatLine(t, msg));
        while (lines.size() > MAX_LINES) lines.remove(0);
        dirty = true;
    }

    /** Adds messages from anywhere in time, skipping ones already kept (same text within 3 s). */
    public synchronized int addLines(java.util.Collection<ChatLine> add) {
        int n = 0;
        for (ChatLine c : add) {
            boolean dup = false;
            for (ChatLine x : lines) if (Math.abs(x.t - c.t) <= 3000 && x.m.equals(c.m)) { dup = true; break; }
            if (dup) continue;
            lines.add(c);
            n++;
        }
        if (n == 0) return 0;
        lines.sort(java.util.Comparator.comparingLong(c -> c.t));
        while (lines.size() > MAX_LINES) lines.remove(0);
        dirty = true;
        return n;
    }
}
