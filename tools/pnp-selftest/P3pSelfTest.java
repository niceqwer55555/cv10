// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.List;
import java.util.Random;

/**
 * Standalone JVM test for the closed-form P3P solver. Verifies that from three known 3D rig
 * points and their (noisy) image rays, the solver recovers the ground-truth pose — independently
 * of Cv10KitPnp's iterative refinement and association logic.
 */
public final class P3pSelfTest {
    private static final Cv10KitPnp.Intrinsics K = new Cv10KitPnp.Intrinsics(
            457.1, 457.1, 320.0, 240.0);

    private static int passed = 0, failed = 0;
    private static void check(String name, boolean ok, String detail) {
        System.out.printf("  [%s] %s :: %s%n", ok ? "PASS" : "FAIL", name, detail);
        if (ok) passed++; else failed++;
    }

    /** Pixel -> unit ray in camera frame. */
    private static double[] ray(double u, double v, Cv10KitPnp.Intrinsics k) {
        double x = (u - k.cx) / k.fx, y = (v - k.cy) / k.fy, z = 1.0;
        double n = Math.sqrt(x * x + y * y + z * z);
        return new double[] {x / n, y / n, z / n};
    }

    /** Pick the P3P candidate closest in translation+rotation to a reference pose. */
    private static Cv10KitPnp.Pose bestMatch(List<Cv10KitPnp.Pose> cands, Cv10KitPnp.Pose ref) {
        Cv10KitPnp.Pose best = null;
        double bestErr = Double.POSITIVE_INFINITY;
        for (Cv10KitPnp.Pose p : cands) {
            double err = Cv10KitFakeBlobs.translationError(p.t, ref.t)
                    + 0.05 * Cv10KitFakeBlobs.angleDeg(p.q, ref.q);
            if (err < bestErr) { bestErr = err; best = p; }
        }
        return best;
    }

    public static void main(String[] args) {
        System.out.println("=== CV10 closed-form P3P self test ===");
        double[][] leds = Cv10KitFakeBlobs.syntheticLedRig();

        // Test 1: three well-spread LEDs, noiseless, known pose.
        {
            Cv10KitPnp.Pose truth = Cv10KitFakeBlobs.truth(0.12, -0.09, 0.07, 0.02, -0.01, 0.30);
            int[] ids = {0, 5, 11}; // spread across both rings
            double[][] pts = new double[3][];
            double[][] rays = new double[3][];
            for (int i = 0; i < 3; i++) {
                pts[i] = leds[ids[i]];
                double[] uv = Cv10KitPnp.project(truth, pts[i][0], pts[i][1], pts[i][2], K);
                rays[i] = ray(uv[0], uv[1], K);
            }
            List<Cv10KitPnp.Pose> cands = Cv10KitP3p.solve(pts, rays);
            Cv10KitPnp.Pose best = bestMatch(cands, truth);
            double ang = best == null ? 999 : Cv10KitFakeBlobs.angleDeg(best.q, truth.q);
            double terr = best == null ? 999 : Cv10KitFakeBlobs.translationError(best.t, truth.t);
            check("noiseless P3P", cands.size() >= 1 && ang < 1.5 && terr < 0.01,
                    String.format("cands=%d ang=%.3fdeg terr=%.5fm", cands.size(), ang, terr));
        }

        // Test 2: pixel noise, several random poses/triplets.
        {
            Random rng = new Random(7);
            int good = 0, total = 12;
            double worstAng = 0, worstTerr = 0;
            for (int t = 0; t < total; t++) {
                double wx = (rng.nextDouble() - 0.5) * 0.5;
                double wy = (rng.nextDouble() - 0.5) * 0.5;
                double wz = (rng.nextDouble() - 0.5) * 0.5;
                double tx = (rng.nextDouble() - 0.5) * 0.14;
                double ty = (rng.nextDouble() - 0.5) * 0.14;
                double tz = 0.24 + rng.nextDouble() * 0.16;
                Cv10KitPnp.Pose truth = Cv10KitFakeBlobs.truth(wx, wy, wz, tx, ty, tz);

                // pick three distinct LEDs
                int a = rng.nextInt(leds.length), b, c;
                do { b = rng.nextInt(leds.length); } while (b == a);
                do { c = rng.nextInt(leds.length); } while (c == a || c == b);
                int[] ids = {a, b, c};
                double[][] pts = new double[3][];
                double[][] rays = new double[3][];
                for (int i = 0; i < 3; i++) {
                    pts[i] = leds[ids[i]];
                    double[] uv = Cv10KitPnp.project(truth, pts[i][0], pts[i][1], pts[i][2], K);
                    double noise = 0.3;
                    double u = uv[0] + rng.nextGaussian() * noise;
                    double v = uv[1] + rng.nextGaussian() * noise;
                    rays[i] = ray(u, v, K);
                }
                List<Cv10KitPnp.Pose> cands = Cv10KitP3p.solve(pts, rays);
                Cv10KitPnp.Pose best = bestMatch(cands, truth);
                double ang = best == null ? 999 : Cv10KitFakeBlobs.angleDeg(best.q, truth.q);
                double terr = best == null ? 999 : Cv10KitFakeBlobs.translationError(best.t, truth.t);
                worstAng = Math.max(worstAng, ang);
                worstTerr = Math.max(worstTerr, terr);
                // P3P is a minimal solver: with 0.3px noise on a tiny rig, a few-degree error is OK.
                if (best != null && ang < 8.0 && terr < 0.02) good++;
            }
            check("noisy P3P random triplets", good >= total - 2,
                    String.format("good=%d/%d worstAng=%.2fdeg worstTerr=%.4fm", good, total, worstAng, worstTerr));
        }

        System.out.printf("%nRESULT: %d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
