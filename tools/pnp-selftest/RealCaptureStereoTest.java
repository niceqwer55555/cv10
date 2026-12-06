// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline stereo-depth verification on the REAL CV10 capture (captures/6dof-20261206).
 *
 * <p>Reads the device calibration (cam0/cam1 intrinsics + stereo relative pose), detects LED
 * spots in a real stereo Y8 frame pair with the same raw-pixel algorithm the runtime uses, matches
 * them by the measured epipolar geometry, and triangulates depth with each camera's OWN
 * intrinsics (the ab1464e fix) versus the old single-k0 path. This proves the depth fix on real
 * device data, not just synthetic rigs.
 *
 * <p>Usage:
 * <pre>
 *   javac -d /tmp/realcap Cv10KitPnp.java Cv10KitP3p.java Cv10KitStereoPnp.java RealCaptureStereoTest.java
 *   java -cp /tmp/realcap ...RealCaptureStereoTest captures/6dof-20261206
 * </pre>
 */
public class RealCaptureStereoTest {
    static final int W = 640, H = 480;
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "  [PASS] " : "  [FAIL] ") + name);
        if (ok) passed++; else failed++;
    }

    /** Raw-pixel LED spot detector, same algorithm as Cv10KitBlobDetector.detectSpots. */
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
                        merged = true;
                        break;
                    }
                }
                if (!merged) peaks.add(new float[] {x, y, v});
            }
        }
        for (float[] p : peaks) {
            int x = (int) p[0], y = (int) p[1];
            int core = 0;
            for (int dy = -2; dy <= 2; dy++) {
                int base = (y + dy) * W;
                for (int dx = -2; dx <= 2; dx++)
                    if ((y8[base + x + dx] & 0xff) >= 240) core++;
            }
            if (core > 40) continue;
            double sx = 0, sy = 0, sw = 0;
            for (int dy = -2; dy <= 2; dy++) {
                int base = (y + dy) * W;
                for (int dx = -2; dx <= 2; dx++) {
                    int v = y8[base + x + dx] & 0xff;
                    if (v < threshold) continue;
                    double w = v - threshold + 1;
                    sx += w * (x + dx); sy += w * (y + dy); sw += w;
                }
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
        File calibFile = new File(root, "calibration.txt");
        if (!calibFile.isFile()) throw new IOException("missing " + calibFile);

        float[] k0 = null, k1 = null, relQ = null, relT = null;
        Pattern kw = Pattern.compile("^cam0_k\\s*=\\s*(.+)$", Pattern.MULTILINE);
        Pattern k1w = Pattern.compile("^cam1_k\\s*=\\s*(.+)$", Pattern.MULTILINE);
        Pattern rq = Pattern.compile("^stereo_rel_qxyzw\\s*=\\s*(.+)$", Pattern.MULTILINE);
        Pattern rt = Pattern.compile("^stereo_rel_txyz_m\\s*=\\s*(.+)$", Pattern.MULTILINE);
        String txt = new String(Files.readAllBytes(calibFile.toPath()));
        Matcher m;
        if ((m = kw.matcher(txt)).find()) k0 = parseVec(m.group(1));
        if ((m = k1w.matcher(txt)).find()) k1 = parseVec(m.group(1));
        if ((m = rq.matcher(txt)).find()) relQ = parseVec(m.group(1));
        if ((m = rt.matcher(txt)).find()) relT = parseVec(m.group(1));
        if (k0 == null || k1 == null || relQ == null || relT == null)
            throw new IOException("incomplete calibration.txt");

        Cv10KitPnp.Intrinsics ik0 = new Cv10KitPnp.Intrinsics(k0[0], k0[1], k0[2], k0[3]);
        Cv10KitPnp.Intrinsics ik1 = new Cv10KitPnp.Intrinsics(k1[0], k1[1], k1[2], k1[3]);
        Cv10KitStereoPnp.RelativePose rel =
                new Cv10KitStereoPnp.RelativePose(
                        new double[] {relQ[0], relQ[1], relQ[2], relQ[3]},
                        new double[] {relT[0], relT[1], relT[2]});

        System.out.println("=== Real-capture stereo depth (device calibration) ===");
        System.out.printf("cam0 fx=%.1f cy=%.1f | cam1 fx=%.1f cy=%.1f (cy diff %.1f px)%n",
                k0[0], k0[3], k1[0], k1[3], Math.abs(k0[3] - k1[3]));

        String[] frames = {"4830", "4860", "4890", "5010", "5040"};
        List<Double> fixedMedians = new ArrayList<>();
        for (String fr : frames) {
            File f0 = new File(root, "frames/cam_" + fr + ".y8");
            File f1 = new File(root, "frames/cam1_" + fr + ".y8");
            if (!f0.isFile() || !f1.isFile()) continue;
            List<Spot> b0 = detectSpots(Files.readAllBytes(f0.toPath()), 200);
            List<Spot> b1 = detectSpots(Files.readAllBytes(f1.toPath()), 200);

            List<Double> depthsFix = new ArrayList<>(), depthsBug = new ArrayList<>();
            // Pair by measured epipolar row + rough disparity, then triangulate both ways.
            for (Spot s0 : b0) {
                Spot best = null;
                double bestScore = Double.MAX_VALUE;
                for (Spot s1 : b1) {
                    double row = Math.abs(s0.y - s1.y);
                    double disp = s0.x - s1.x;
                    if (row > 40 || disp < -200 || disp > 300) continue;
                    double score = row + 0.3 * Math.abs(disp - 120);
                    if (score < bestScore) { bestScore = score; best = s1; }
                }
                if (best == null) continue;
                double[] fix = Cv10KitStereoPnp.triangulatePoint(
                        s0.x, s0.y, best.x, best.y, ik0, ik1, rel);
                double[] bug = Cv10KitStereoPnp.triangulatePoint(
                        s0.x, s0.y, best.x, best.y, ik0, ik0, rel);
                if (fix != null && fix[2] > 0.1 && fix[2] < 1.0) depthsFix.add(fix[2]);
                if (bug != null && bug[2] > 0.1 && bug[2] < 1.0) depthsBug.add(bug[2]);
            }
            if (depthsFix.isEmpty()) { System.out.println("frame " + fr + ": no valid pairs"); continue; }
            double medFix = median(depthsFix), medBug = depthsBug.isEmpty() ? Double.NaN : median(depthsBug);
            fixedMedians.add(medFix);
            System.out.printf("frame %s: blobs=%d/%d pairs=%d | fixed=%.3fm spread=%.3f | old-k0=%.3fm%n",
                    fr, b0.size(), b1.size(), depthsFix.size(), medFix,
                    max(depthsFix) - min(depthsFix), medBug);
        }

        System.out.println("=== VERDICT ===");
        check("real frames produced stereo depth", fixedMedians.size() >= 3);
        double spread = max(fixedMedians) - min(fixedMedians);
        check("fixed depth stable across static frames (< 6 cm spread, got "
                + String.format("%.3f", spread) + " m)", spread < 0.06);
        double med = median(fixedMedians);
        check("fixed depth in physical arm range 0.30-0.75 m (got "
                + String.format("%.3f", med) + " m)", med > 0.30 && med < 0.75);
        System.out.println("=== RESULT: passed=" + passed + " failed=" + failed + " ===");
    }

    static double median(List<Double> v) {
        double[] a = new double[v.size()];
        for (int i = 0; i < v.size(); i++) a[i] = v.get(i);
        java.util.Arrays.sort(a);
        return a[a.length / 2];
    }
    static double max(List<Double> v) { double m = -1e9; for (double x : v) m = Math.max(m, x); return m; }
    static double min(List<Double> v) { double m = 1e9; for (double x : v) m = Math.min(m, x); return m; }
}
