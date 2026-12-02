// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * JVM runnable self-test for the pure-Java software PnP chain. No Android dependency.
 *
 * <p>Two paths are checked:
 * <ol>
 *   <li><b>Known correspondence</b> (the realistic SDK path): LEDs carry fixed indices/normals,
 *       so each detected blob is associated with a known 3D LED. We generate blobs from a known
 *       ground-truth pose, add noise, drop some and shuffle, then solve and compare to truth.</li>
 *   <li><b>Automatic association</b> (fallback when indices are unavailable): seed from blob
 *       geometry and use the alternating associate/solve loop. Checked with a looser bound.</li>
 * </ol>
 *
 * <pre>
 *   SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
 *   javac -d /tmp/pnp-test $SRC/Cv10KitPnp.java $SRC/Cv10KitFakeBlobs.java \
 *         tools/pnp-selftest/PnpSelfTest.java
 *   java -cp /tmp/pnp-test org.freedesktop.monado.openxr_runtime.PnpSelfTest
 * </pre>
 */
public final class PnpSelfTest {
    // Approximate locator camera intrinsics (640x480, ~70deg HFOV).
    private static final Cv10KitPnp.Intrinsics K = new Cv10KitPnp.Intrinsics(
            457.1, 457.1, 320.0, 240.0);

    private static int passed = 0, failed = 0;

    private static void check(String name, boolean ok, String detail) {
        System.out.printf("  [%s] %s :: %s%n", ok ? "PASS" : "FAIL", name, detail);
        if (ok) passed++; else failed++;
    }

    /** Solve with known LED indices (realistic SDK path). */
    private static Cv10KitPnp.Pose trialKnown(Random rng, double noise, double drop,
                                               double wx, double wy, double wz,
                                               double tx, double ty, double tz) {
        double[][] leds = Cv10KitFakeBlobs.syntheticLedRig();
        Cv10KitPnp.Pose truth = Cv10KitFakeBlobs.truth(wx, wy, wz, tx, ty, tz);
        double[] pixels = Cv10KitFakeBlobs.project(leds, truth, K);
        Cv10KitFakeBlobs.Corrupted c = Cv10KitFakeBlobs.corruptWithIndices(pixels, rng, noise, drop);

        List<Cv10KitPnp.Pair> pairs = new ArrayList<>();
        for (int i = 0; i < c.ledIndex.length; i++) {
            int li = c.ledIndex[i];
            pairs.add(new Cv10KitPnp.Pair(leds[li][0], leds[li][1], leds[li][2],
                    c.pixels[2 * i], c.pixels[2 * i + 1]));
        }
        // Deliberately wrong seed to prove convergence is driven by the observations.
        Cv10KitPnp.Pose seed = Cv10KitFakeBlobs.wrongSeed(truth.t);
        double[] imuRotation = Cv10KitPnp.quatMul(truth.q,
                Cv10KitPnp.quatFromRotationVector(
                        (rng.nextDouble() - 0.5) * 0.14,
                        (rng.nextDouble() - 0.5) * 0.14,
                        (rng.nextDouble() - 0.5) * 0.14));
        return Cv10KitPnp.solve(seed, pairs, K, imuRotation, 40.0);
    }

    /** Solve with unordered blobs (no LED indices): RANSAC-P3P automatic association. */
    private static Cv10KitPnp.Pose trialAuto(Random rng, double noise, double drop,
                                              double wx, double wy, double wz,
                                              double tx, double ty, double tz) {
        double[][] leds = Cv10KitFakeBlobs.syntheticLedRig();
        Cv10KitPnp.Pose truth = Cv10KitFakeBlobs.truth(wx, wy, wz, tx, ty, tz);
        double[] pixels = Cv10KitFakeBlobs.project(leds, truth, K);
        double[] corrupted = Cv10KitFakeBlobs.corrupt(pixels, rng, noise, drop);
        double[] imuRotation = Cv10KitPnp.quatMul(truth.q,
                Cv10KitPnp.quatFromRotationVector(
                        (rng.nextDouble() - 0.5) * 0.10,
                        (rng.nextDouble() - 0.5) * 0.10,
                        (rng.nextDouble() - 0.5) * 0.10));
        return Cv10KitPnp.solveFromBlobs(leds, corrupted, K, imuRotation, 5);
    }

    public static void main(String[] args) {
        System.out.println("=== CV10 software-PnP self test ===");
        System.out.printf("intrinsics fx=%.1f fy=%.1f cx=%.1f cy=%.1f  LEDs=%d%n",
                K.fx, K.fy, K.cx, K.cy, Cv10KitFakeBlobs.syntheticLedRig().length);
        System.out.println("-- path 1: known LED correspondence (SDK reality) --");

        // Case 1: noiseless, no drop-out — must recover nearly exactly.
        {
            Cv10KitPnp.Pose s = trialKnown(new Random(1), 0.0, 0.0, 0.10, -0.08, 0.05, 0.02, -0.03, 0.28);
            double ang = Cv10KitFakeBlobs.angleDeg(s.q, Cv10KitFakeBlobs.truth(0.10, -0.08, 0.05, 0, 0, 0.28).q);
            double terr = Cv10KitFakeBlobs.translationError(s.t, new double[] {0.02, -0.03, 0.28});
            check("noiseless converged", s.usable(6, 2.0) && ang < 1.0 && terr < 0.004,
                    String.format("rms=%.3fpx inliers=%d/%d ang=%.3fdeg terr=%.4fm",
                            s.rmsPixels, s.inliers, s.pairs, ang, terr));
        }

        // Case 2: noisy, drop-out, shuffled, wrong seed + slightly wrong IMU — robust fit.
        {
            Cv10KitPnp.Pose s = trialKnown(new Random(2), 0.6, 0.25, 0.15, 0.12, -0.10, 0.03, 0.02, 0.30);
            double ang = Cv10KitFakeBlobs.angleDeg(s.q, Cv10KitFakeBlobs.truth(0.15, 0.12, -0.10, 0, 0, 0.30).q);
            double terr = Cv10KitFakeBlobs.translationError(s.t, new double[] {0.03, 0.02, 0.30});
            check("noisy/occluded robust", s.usable(6, 3.0) && ang < 4.0 && terr < 0.02,
                    String.format("rms=%.3fpx inliers=%d/%d ang=%.3fdeg terr=%.4fm",
                            s.rmsPixels, s.inliers, s.pairs, ang, terr));
        }

        // Case 3: several random poses across the working volume.
        {
            Random rng = new Random(3);
            int good = 0, total = 8;
            double worstAng = 0, worstTerr = 0;
            for (int i = 0; i < total; i++) {
                double wx = (rng.nextDouble() - 0.5) * 0.6;
                double wy = (rng.nextDouble() - 0.5) * 0.6;
                double wz = (rng.nextDouble() - 0.5) * 0.6;
                double tx = (rng.nextDouble() - 0.5) * 0.16;
                double ty = (rng.nextDouble() - 0.5) * 0.16;
                double tz = 0.24 + rng.nextDouble() * 0.18;
                Cv10KitPnp.Pose s = trialKnown(rng, 0.5, 0.2, wx, wy, wz, tx, ty, tz);
                double ang = Cv10KitFakeBlobs.angleDeg(s.q, Cv10KitFakeBlobs.truth(wx, wy, wz, 0, 0, tz).q);
                double terr = Cv10KitFakeBlobs.translationError(s.t, new double[] {tx, ty, tz});
                worstAng = Math.max(worstAng, ang);
                worstTerr = Math.max(worstTerr, terr);
                if (s.usable(6, 3.0) && ang < 5.0 && terr < 0.025) good++;
            }
            check("random volume repeatability", good >= total - 1,
                    String.format("good=%d/%d worstAng=%.3fdeg worstTerr=%.4fm", good, total, worstAng, worstTerr));
        }

        System.out.println("-- path 2: automatic association (RANSAC-P3P, no LED indices) --");

        // Case 4: noiseless, no drop-out, moderate tilt — must recover via P3P consensus.
        {
            Cv10KitPnp.Pose s = trialAuto(new Random(11), 0.0, 0.0, 0.12, -0.08, 0.06, 0.02, -0.02, 0.30);
            double ang = Cv10KitFakeBlobs.angleDeg(s.q, Cv10KitFakeBlobs.truth(0.12, -0.08, 0.06, 0, 0, 0.30).q);
            double terr = Cv10KitFakeBlobs.translationError(s.t, new double[] {0.02, -0.02, 0.30});
            check("auto noiseless", s != null && ang < 6.0 && terr < 0.03,
                    s == null ? "null pose" : String.format("rms=%.3fpx inliers=%d/%d ang=%.3fdeg terr=%.4fm",
                            s.rmsPixels, s.inliers, s.pairs, ang, terr));
        }

        // Case 5: noise + 25% drop-out + shuffle, several random poses.
        {
            Random rng = new Random(12);
            int good = 0, total = 6;
            double worstAng = 0, worstTerr = 0;
            for (int i = 0; i < total; i++) {
                double wx = (rng.nextDouble() - 0.5) * 0.4;
                double wy = (rng.nextDouble() - 0.5) * 0.4;
                double wz = (rng.nextDouble() - 0.5) * 0.4;
                double tx = (rng.nextDouble() - 0.5) * 0.10;
                double ty = (rng.nextDouble() - 0.5) * 0.10;
                double tz = 0.26 + rng.nextDouble() * 0.12;
                Cv10KitPnp.Pose s = trialAuto(rng, 0.5, 0.25, wx, wy, wz, tx, ty, tz);
                double ang = s == null ? 999 : Cv10KitFakeBlobs.angleDeg(s.q, Cv10KitFakeBlobs.truth(wx, wy, wz, 0, 0, tz).q);
                double terr = s == null ? 999 : Cv10KitFakeBlobs.translationError(s.t, new double[] {tx, ty, tz});
                worstAng = Math.max(worstAng, ang);
                worstTerr = Math.max(worstTerr, terr);
                if (s != null && ang < 12.0 && terr < 0.04) good++;
            }
            check("auto noisy/occluded", good >= total - 2,
                    String.format("good=%d/%d worstAng=%.2fdeg worstTerr=%.4fm", good, total, worstAng, worstTerr));
        }

        System.out.printf("%nRESULT: %d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
