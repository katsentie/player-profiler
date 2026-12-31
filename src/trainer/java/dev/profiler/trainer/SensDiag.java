package dev.profiler.trainer;

import dev.profiler.core.Sensitivity;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Why do sensitivity fits disagree? Splits each player's sync deltas by axis, by the tick gap between the
 * two samples and by size, and measures how far each delta sits from a whole number of steps.
 * Run: ./gradlew sensDiag
 */
final class SensDiag {
    public static void main(String[] args) throws Exception {
        File replays = new File(args[0]);
        List<File> srcs = new ArrayList<>();
        File[] zips = replays.listFiles((d, n) -> n.endsWith(".zip") && !n.startsWith("Murder trial"));
        if (zips != null) srcs.addAll(Arrays.asList(zips));
        File[] dirs = new File(replays.getParentFile(), "temp/recording").listFiles(File::isDirectory);
        if (dirs != null) srcs.addAll(Arrays.asList(dirs));
        for (int i = 1; i < args.length; i++) for (String x : args[i].split(";")) if (!x.isBlank()) srcs.add(new File(x.trim()));
        List<Flashback> fbs = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (File f : srcs) {
            try {
                Flashback fb = Flashback.read(f);
                if (fb.recordingName != null && fb.recordingName.startsWith("Murder trial")) continue;
                if (fb.recordingUuid != null && !ids.add(fb.recordingUuid)) continue;
                fbs.add(fb);
            } catch (Exception e) {
                System.err.println(f + ": " + e);
            }
        }
        System.out.printf("recordings %d%n", fbs.size());
        for (int r = 0; r < fbs.size(); r++) System.out.printf("  #%d %s ticks %d%n", r, fbs.get(r).file, fbs.get(r).tick);

        // residual buckets: axis x gap x size
        String[] gapB = {"1-20", "21-40", "41-60", "61-100", "101+"};
        String[] kB = {"1-3", "4-10", "11-30", "31-100", "101+"};
        double[][][] sum = new double[2][5][5];
        int[][][] cnt = new int[2][5][5];
        Map<UUID, List<String>> perPlayer = new HashMap<>();
        double maxAbsYaw = 0;
        int[] gapHist = new int[8];

        for (int r = 0; r < fbs.size(); r++) {
            for (Flashback.PlayerData p : fbs.get(r).players.values()) {
                List<float[]> s = p.sync;
                if (s.size() < 40) continue;
                float[] all = new float[s.size() * 2], pit = new float[s.size()], yaw = new float[s.size()];
                int na = 0, np = 0, ny = 0;
                List<float[]> meta = new ArrayList<>();   // {delta, axis, gap}
                for (int i = 1; i < s.size(); i++) {
                    maxAbsYaw = Math.max(maxAbsYaw, Math.abs(s.get(i)[0]));
                    int gap = (int) (s.get(i)[2] - s.get(i - 1)[2]);
                    gapHist[Math.min(7, gap / 20)]++;
                    float dp = Sensitivity.pitchDelta(s.get(i - 1)[1], s.get(i)[1]);
                    float dy = Sensitivity.yawDelta(s.get(i - 1)[0], s.get(i)[0]);
                    if (Float.isFinite(dp)) { all[na++] = dp; pit[np++] = dp; meta.add(new float[]{dp, 0, gap}); }
                    if (Float.isFinite(dy)) { all[na++] = dy; yaw[ny++] = dy; meta.add(new float[]{dy, 1, gap}); }
                }
                Sensitivity.Estimate ea = Sensitivity.estimate(all, na), ep = Sensitivity.estimate(pit, np), ey = Sensitivity.estimate(yaw, ny);
                String line = String.format(Locale.ROOT, "#%d all %s | pitch %s | yaw %s", r, f(ea), f(ep), f(ey));
                perPlayer.computeIfAbsent(p.uuid, k -> new ArrayList<>()).add(p.name + " " + line);
                // residuals against the pitch-only fit when it is strong (pitch can't suffer yaw's float growth)
                Sensitivity.Estimate ref = ep != null && ep.confident() && ep.score() > 0.9 ? ep : null;
                if (ref == null) continue;
                double step = Sensitivity.step(ref.pct());
                for (float[] m : meta) {
                    double k = Math.abs(m[0]) / step;
                    double ph = Math.abs(k - Math.rint(k));
                    int gi = m[2] <= 20 ? 0 : m[2] <= 40 ? 1 : m[2] <= 60 ? 2 : m[2] <= 100 ? 3 : 4;
                    int ki = k < 3.5 ? 0 : k < 10.5 ? 1 : k < 30.5 ? 2 : k < 100.5 ? 3 : 4;
                    sum[(int) m[1]][gi][ki] += ph;
                    cnt[(int) m[1]][gi][ki]++;
                }
            }
        }
        System.out.printf("max |sync yaw| seen: %.1f (over 180 = server does not wrap)%n", maxAbsYaw);
        System.out.print("tick gap between sync samples (20-tick bins): ");
        System.out.println(Arrays.toString(gapHist));
        System.out.println("\nmean |distance to nearest whole step| (0 = exact, 0.25 = random), vs the pitch-only fit:");
        for (int a = 0; a < 2; a++) {
            System.out.println(a == 0 ? "PITCH  gap\\steps " + String.join("  ", kB) : "YAW    gap\\steps " + String.join("  ", kB));
            for (int gi = 0; gi < 5; gi++) {
                StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "  %-7s", gapB[gi]));
                for (int ki = 0; ki < 5; ki++)
                    sb.append(cnt[a][gi][ki] < 10 ? "      -     " : String.format(Locale.ROOT, " %.3f(%4d)", sum[a][gi][ki] / cnt[a][gi][ki], cnt[a][gi][ki]));
                System.out.println(sb);
            }
        }
        System.out.println("\ncross-scores (score of each value on each recording's deltas; [gaps <= 20 ticks only]):");
        for (int r = 0; r < fbs.size(); r++) for (Flashback.PlayerData p : fbs.get(r).players.values()) {
            if (!"PlayerC".equals(p.name) && !"PlayerD".equals(p.name)) continue;
            List<Double> d = new ArrayList<>(), dShort = new ArrayList<>();
            for (int i = 1; i < p.sync.size(); i++) {
                int gap = (int) (p.sync.get(i)[2] - p.sync.get(i - 1)[2]);
                float dp = Sensitivity.pitchDelta(p.sync.get(i - 1)[1], p.sync.get(i)[1]);
                float dy = Sensitivity.yawDelta(p.sync.get(i - 1)[0], p.sync.get(i)[0]);
                for (float x : new float[]{dp, dy}) if (Float.isFinite(x)) { d.add((double) x); if (gap <= 20) dShort.add((double) x); }
            }
            StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "  %s #%d n%d:", p.name, r, d.size()));
            for (double pct : new double[]{107.51, 107.98, 31.51, 33.10})
                sb.append(String.format(Locale.ROOT, "  %.2f%%=%.3f [%.3f]", pct, cos(d, pct), cos(dShort, pct)));
            System.out.println(sb);
            if (p.name.equals("PlayerC") && d.size() < 120) {
                StringBuilder ks = new StringBuilder("    deltas in steps of 107.51 / 107.98: ");
                for (double x : d) ks.append(String.format(Locale.ROOT, "%.2f/%.2f ", x / Sensitivity.step(107.51), x / Sensitivity.step(107.98)));
                System.out.println(ks);
            }
        }
        System.out.println("\nplayers in 2+ recordings:");
        for (var e : perPlayer.entrySet()) if (e.getValue().size() >= 2) for (String l : e.getValue()) System.out.println("  " + l);
        System.out.println("\nall players (all | pitch only | yaw only):");
        for (var e : perPlayer.entrySet()) for (String l : e.getValue()) System.out.println("  " + l);
    }

    static double cos(List<Double> d, double pct) {
        double st = Sensitivity.step(pct), s = 0;
        for (double x : d) s += Math.cos(2 * Math.PI * x / st);
        return d.isEmpty() ? Double.NaN : s / d.size();
    }

    static String f(Sensitivity.Estimate e) {
        return e == null ? "      -              " : String.format(Locale.ROOT, "%6.2f%% s%.2f n%4d", e.pct(), e.score(), e.n());
    }
}
