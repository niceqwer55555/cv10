// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Offline verification that the rc.109 stereo-depth chain follows real forward/back motion.
 *
 * <p>Uses the SAME code path the runtime uses once {@code debug.cv10.stereo_depth} is on:
 * {@link Cv10KitStereoPnp#solveGeometric} with each camera's OWN intrinsics, the factory 16-LED
 * rig, and the measured stereo relative pose — over the real motion4 push/pull capture
 * (534 stereo pairs). Asserts the recovered depth is NOT locked: it must span a physical range
 * that reflects the hand moving toward/away from the glasses.
 *
 * <p>This test pairs with {@link StereoDepthToggleSelfTest}: that one proves the default-on
 * switch (without which this chain never runs); this one proves the chain itself recovers the
 * motion. Run with real LFS frames present ({@code git lfs pull}).
 */
public class Motion4DepthFollowTest {
    static final int W = 640, H = 480;
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        System.out.printf("  %-64s %s%n", name, ok ? "PASS" : "FAIL");
        if (ok) passed++; else failed++;
    }

    /** Factory 16-LED rig, copied verbatim from Cv10KitTrackingService.FACTORY_LEFT_RIG. */
    static final double[][] RIG = {
        {-0.03461199999, -0.01824500039, -0.0004009999975},
        {-0.02458499931, -0.02863300033, 0.01512499992},
        {-0.02280299924, -0.03153999895, -0.0006489999942},
        {-0.01320699975, -0.03861699998, 0.007300000172},
        {0.02163100056, -0.04873700067, -0.0004689999914},
        {0.02324599959, -0.04717199877, 0.0147040002},
        {0.04557599872, -0.03809799999, -0.0001979999943},
        {0.05782699957, -0.01700400002, 0.01553000044},
        {0.05781399831, 0.017368, 0.002092000097},
        {0.05349399894, 0.02955600061, 0.01378799975},
        {0.04351000115, 0.03948900104, -0.0009319999954},
        {0.02411299944, 0.0469009988, 0.01507699955},
        {0.01345700026, 0.04914300144, 0.004269999918},
        {-0.01466600038, 0.0375970006, -5.600000077e-05},
        {-0.02023000084, 0.03164200112, 0.01525500044},
        {-0.03329300135, 0.02099700086, 0.002231999999},
    };

    static final class Spot {
        final float x, y;
        Spot(float x, float y) { this.x = x; this.y = y; }
    }

    static List<Spot> detectSpots(byte[] y8, int threshold) {
        List<Spot> out = new ArrayList<>();
        if (y8 == null || y8.length < W * H) return out;
        final int radius = 3, suppressSq = 100;
        List<float[]> peaks = new ArrayList<>();
        for (int y = radius; y < H - radius; y++) {
            int row = y * W;
            for (int x = radius; x < W - radius; x++) {
                int v = y8[row + x] & 0xff;
                if (v < threshold) continue;
                boolean peak = true;
                for (int dy = -radius; dy <= radius && peak; dy++) {
                    int base = row + dy * W;
                    for (int dx = -radius; dx <= radius; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        if ((y8[base + x + dx] & 0xff) > v) { peak = false; break; }
                    }
                }
                if (!peak) continue;
                boolean merged = false;
                for (float[] p : peaks) {
                    float dx = p[0] - x, dy = p[1] - y;
                    if (dx * dx + dy * dy < suppressSq) {
                        if (v > p[2]) { p[0] = x; p[1] = y; p[2] = v; }
                        merged = true; break;
                    }
                }
                if (!merged) peaks.add(new float[] {x, y, v});
            }
        }
        for (float[] p : peaks) {
            int x = (int) p[0], y = (int) p[1];
            int core = 0;
            for (int dy = -2; dy <= 2; dy++)
                for (int dx = -2; dx <= 2; dx++)
                    if ((y8[(y + dy) * W + x + dx] & 0xff) >= 240) core++;
            if (core > 40) continue;
            double sx = 0, sy = 0, sw = 0;
            for (int dy = -2; dy <= 2; dy++)
                for (int dx = -2; dx <= 2; dx++) {
                    int v = y8[(y + dy) * W + x + dx] & 0xff;
                    if (v < threshold) continue;
                    double w = v - threshold + 1;
                    sx += w * (x + dx); sy += w * (y + dy); sw += w;
                }
            if (sw > 0) out.add(new Spot((float) (sx / sw), (float) (sy / sw)));
        }
        return out;
    }

    static final class Obs implements Cv10KitStereoPnp.Observation {
        final float x, y;
        Obs(float x, float y) { this.x = x; this.y = y; }
        public float sourceX() { return x; }
        public float sourceY() { return y; }
    }

    static float[] parseVec(String s) {
        String[] p = s.trim().split("\\s+");
        float[] v = new float[p.length];
        for (int i = 0; i < p.length; i++) v[i] = Float.parseFloat(p[i]);
        return v;
    }

    public static void main(String[] args) throws IOException {
        String root = args.length > 0 ? args[0] : "captures/6dof-20261206";
        String txt = new String(Files.readAllBytes(new File(root, "calibration.txt").toPath()));
        float[] k0 = null, k1 = null, rq = null, rt = null;
        for (String line : txt.split("\\R")) {
            if (line.startsWith("cam0_k")) k0 = parseVec(line.split("=", 2)[1]);
            else if (line.startsWith("cam1_k")) k1 = parseVec(line.split("=", 2)[1]);
            else if (line.startsWith("stereo_rel_qxyzw")) rq = parseVec(line.split("=", 2)[1]);
            else if (line.startsWith("stereo_rel_txyz_m")) rt = parseVec(line.split("=", 2)[1]);
        }
        if (k0 == null || k1 == null || rq == null || rt == null)
            throw new IOException("incomplete calibration.txt");
        Cv10KitPnp.Intrinsics ik0 = new Cv10KitPnp.Intrinsics(k0[0], k0[1], k0[2], k0[3]);
        Cv10KitPnp.Intrinsics ik1 = new Cv10KitPnp.Intrinsics(k1[0], k1[1], k1[2], k1[3]);
        Cv10KitStereoPnp.RelativePose rel = new Cv10KitStereoPnp.RelativePose(
                new double[] {rq[0], rq[1], rq[2], rq[3]}, new double[] {rt[0], rt[1], rt[2]});

        File framesDir = new File(root, "motion4/frames");
        List<Integer> tags = new ArrayList<>();
        for (File f : framesDir.listFiles()) {
            String n = f.getName();
            if (n.startsWith("cam_") && n.endsWith(".y8")) {
                try { tags.add(Integer.parseInt(n.substring(4, n.length() - 3))); }
                catch (NumberFormatException ignored) { }
            }
        }
        tags.sort(Comparator.naturalOrder());
        System.out.println("=== Motion4 forward/back depth follow (rc.109 code path) ===");
        System.out.printf("frames=%d, cam0 fx=%.1f cy=%.1f | cam1 fx=%.1f cy=%.1f%n",
                tags.size(), k0[0], k0[3], k1[0], k1[3]);

        List<double[]> traj = new ArrayList<>(); // {frameTag, depth}
        for (int tag : tags) {
            File f0 = new File(framesDir, "cam_" + tag + ".y8");
            File f1 = new File(framesDir, "cam1_" + tag + ".y8");
            if (!f0.isFile() || !f1.isFile()) continue;
            byte[] b0 = Files.readAllBytes(f0.toPath()), b1 = Files.readAllBytes(f1.toPath());
            if (b0.length < W * H || b1.length < W * H) continue; // LFS pointer guard
            List<Spot> s0 = detectSpots(b0, 200), s1 = detectSpots(b1, 200);
            if (s0.size() < 4 || s1.size() < 4) continue;
            List<Cv10KitStereoPnp.Observation> o0 = new ArrayList<>(), o1 = new ArrayList<>();
            for (Spot s : s0) o0.add(new Obs(s.x, s.y));
            for (Spot s : s1) o1.add(new Obs(s.x, s.y));
            // Same call as rc.109: per-camera intrinsics, factory rig, no rotation prior, 200px row gate.
            Cv10KitStereoPnp.StereoPose pose = Cv10KitStereoPnp.solveGeometric(
                    o0, o1, RIG, ik0, ik1, rel, new double[] {0, 0, 0, 1}, 200.0);
            if (pose == null || !pose.usable(4, 0.08)) continue;
            double z = pose.depthMeters;
            if (z < 0.12 || z > 0.90) continue;
            traj.add(new double[] {tag, z, pose.inliers});
        }

        System.out.printf("solved %d/%d frames (inliers>=4, rms<=0.08, depth 0.12-0.90 m)%n",
                traj.size(), tags.size());
        System.out.println("=== VERDICT ===");
        check("enough frames solved (>= 40)", traj.size() >= 40);
        if (traj.isEmpty()) {
            check("depth trajectory spans motion", false);
            System.out.println("=== RESULT: passed=" + passed + " failed=" + failed + " ===");
            return;
        }
        double zmin = Double.MAX_VALUE, zmax = -Double.MAX_VALUE;
        for (double[] p : traj) { zmin = Math.min(zmin, p[1]); zmax = Math.max(zmax, p[1]); }
        double span = zmax - zmin;
        System.out.printf("depth range %.3f - %.3f m (span %.3f m)%n", zmin, zmax, span);
        // Print coarse trajectory for eyeballing the push/pull cycles.
        int step = Math.max(1, traj.size() / 16);
        StringBuilder sb = new StringBuilder("trajectory (frame:depth): ");
        for (int i = 0; i < traj.size(); i += step)
            sb.append(String.format("%d:%.2f ", (int) traj.get(i)[0], traj.get(i)[1]));
        System.out.println(sb);
        // A locked monocular depth gives a near-constant z; real forward/back motion spans >0.15 m.
        check("depth follows forward/back motion (span > 0.15 m, got "
                + String.format("%.3f", span) + ")", span > 0.15);
        check("depth stays physical (median 0.20-0.80 m)", medianDepth(traj) > 0.20 && medianDepth(traj) < 0.80);
        System.out.println("=== RESULT: passed=" + passed + " failed=" + failed + " ===");
    }

    static double medianDepth(List<double[]> traj) {
        double[] a = new double[traj.size()];
        for (int i = 0; i < traj.size(); i++) a[i] = traj.get(i)[1];
        java.util.Arrays.sort(a);
        return a[a.length / 2];
    }
}
