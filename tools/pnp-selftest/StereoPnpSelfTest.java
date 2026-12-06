// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * JVM self-test for the pure-Java stereo PnP solver. No Android / native dependency.
 *
 * <p>Generates a synthetic stereo rig (two calibrated cameras with a known baseline), places a
 * hand LED rig at a known pose, projects the LEDs into both cameras, adds pixel noise, then feeds
 * the observations to {@link Cv10KitStereoPnp} and checks that it recovers the pose. This proves
 * the stereo chain (relative pose -> epipolar association -> triangulation -> 3D-3D solve) is
 * mathematically correct before any real camera frame is available.
 */
public final class StereoPnpSelfTest {
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    static final class Pix implements Cv10KitStereoPnp.Observation {
        final float u, v;
        Pix(float u, float v) { this.u = u; this.v = v; }
        public float sourceX() { return u; }
        public float sourceY() { return v; }
    }

    static final Cv10KitPnp.Intrinsics K = new Cv10KitPnp.Intrinsics(480.0, 480.0, 320.0, 240.0);

    /** Build a horizontal stereo rig: camera1 = camera0 translated by +B on X, no rotation. */
    static double[] tbcForCamera(double[] q, double[] t) {
        double[] out = new double[7];
        System.arraycopy(q, 0, out, 0, 4);
        System.arraycopy(t, 0, out, 4, 3);
        return out;
    }

    /** Project a hand-rig point through a cam0 pose; returns {u0,v0,u1,v1} or null. */
    static double[] projectBoth(double[] q, double[] t, double[] pHand,
                                double[] qRel, double[] tRel, Cv10KitPnp.Intrinsics k) {
        return projectBoth(q, t, pHand, qRel, tRel, k, k);
    }

    /** Same projection but camera1 uses its own intrinsics (real kit: cy differs ~12 px). */
    static double[] projectBoth(double[] q, double[] t, double[] pHand,
                                double[] qRel, double[] tRel,
                                Cv10KitPnp.Intrinsics k0, Cv10KitPnp.Intrinsics k1) {
        double[] pc0 = Cv10KitPnp.rotate(q, pHand[0], pHand[1], pHand[2]);
        double[] c0 = {pc0[0] + t[0], pc0[1] + t[1], pc0[2] + t[2]};
        if (c0[2] <= 0.05) return null;
        double u0 = k0.fx * c0[0] / c0[2] + k0.cx;
        double v0 = k0.fy * c0[1] / c0[2] + k0.cy;
        // camera1 coordinates: p_c1 = qRel^-1 * (p_c0 - tRel)
        double[] shifted = {c0[0] - tRel[0], c0[1] - tRel[1], c0[2] - tRel[2]};
        double[] c1 = Cv10KitPnp.rotate(Cv10KitPnp.conj(qRel), shifted[0], shifted[1], shifted[2]);
        if (c1[2] <= 0.05) return null;
        double u1 = k1.fx * c1[0] / c1[2] + k1.cx;
        double v1 = k1.fy * c1[1] / c1[2] + k1.cy;
        return new double[] {u0, v0, u1, v1};
    }

    public static void main(String[] args) {
        System.out.println("=== StereoPnpSelfTest ===\n");

        // Stereo rig: camera0 at origin, camera1 at +0.06 m X (6 cm baseline), both looking +Z.
        double baseline = 0.06;
        double[] qIdent = {0, 0, 0, 1};
        double[] tbc0 = tbcForCamera(qIdent, new double[] {0, 0, 0});
        double[] tbc1 = tbcForCamera(qIdent, new double[] {baseline, 0, 0});
        Cv10KitStereoPnp.RelativePose rel = Cv10KitStereoPnp.relativeFromTbc(tbc0, tbc1);

        System.out.println("T1 relative pose from Tbc");
        check("rel translation X = baseline", Math.abs(rel.t[0] - baseline) < 1e-6);
        check("rel translation Y = 0", Math.abs(rel.t[1]) < 1e-6);
        check("rel rotation ~identity", Cv10KitPnp.quatAngleDeg(rel.q, qIdent) < 0.01);

        // Hand LED rig: a ring of 8 LEDs in the hand XZ plane at radius 5 cm.
        int ledCount = 8;
        double radius = 0.05;
        double[][] leds = new double[ledCount][3];
        for (int i = 0; i < ledCount; i++) {
            double a = 2 * Math.PI * i / ledCount;
            leds[i] = new double[] {radius * Math.cos(a), 0, radius * Math.sin(a)};
        }

        // True hand pose in camera0: at (0.02, 0.05, 0.5) with a 20-degree yaw.
        double[] qTrue = Cv10KitPnp.quatFromRotationVector(0, 0.35, 0);
        double[] tTrue = {0.02, 0.05, 0.50};

        System.out.println("\nT2 project synthetic LED pairs into both cameras");
        List<Pix> obs0 = new ArrayList<>(), obs1 = new ArrayList<>();
        for (double[] led : leds) {
            double[] uv = projectBoth(qTrue, tTrue, led, rel.q, rel.t, K);
            if (uv == null) continue;
            obs0.add(new Pix((float) uv[0], (float) uv[1]));
            obs1.add(new Pix((float) uv[2], (float) uv[3]));
        }
        check("all 8 LEDs visible in stereo", obs0.size() == 8 && obs1.size() == 8);

        System.out.println("\nT3 solve stereo pose from noisy observations (0.3 px noise)");
        Random rng = new Random(42);
        List<Pix> n0 = new ArrayList<>(), n1 = new ArrayList<>();
        for (int i = 0; i < obs0.size(); i++) {
            Pix a = obs0.get(i), b = obs1.get(i);
            n0.add(new Pix(a.u + (float) (rng.nextGaussian() * 0.3), a.v + (float) (rng.nextGaussian() * 0.3)));
            n1.add(new Pix(b.u + (float) (rng.nextGaussian() * 0.3), b.v + (float) (rng.nextGaussian() * 0.3)));
        }
        // Monocular prior: use the TRUE pose as the association seed (in production this comes
        // from Cv10KitPnp.solveFromBlobs; here we isolate the stereo depth+refinement step).
        Cv10KitPnp.Pose prior = new Cv10KitPnp.Pose(qTrue, tTrue, 0, 0, 0);
        Cv10KitStereoPnp.StereoPose solved = Cv10KitStereoPnp.solve(n0, n1, leds, K, rel, prior, 10.0, 6.0);
        check("stereo solve returned a pose", solved != null);
        if (solved != null) {
            System.out.println("     diag: " + Cv10KitStereoPnp.lastStereoDiag);
            System.out.println(String.format("     t=(%.3f,%.3f,%.3f) depth=%.3f rms=%.4f inliers=%d",
                    solved.t[0], solved.t[1], solved.t[2], solved.depthMeters, solved.rmsMeters, solved.inliers));
            check("inliers >= 6", solved.inliers >= 6);
            check("usable fit (rms < 0.02 m)", solved.usable(6, 0.02));
            check("depth ~ 0.5 m", Math.abs(solved.depthMeters - 0.50) < 0.06);
            double dt = Math.sqrt(
                    (solved.t[0]-tTrue[0])*(solved.t[0]-tTrue[0]) +
                    (solved.t[1]-tTrue[1])*(solved.t[1]-tTrue[1]) +
                    (solved.t[2]-tTrue[2])*(solved.t[2]-tTrue[2]));
            check("translation error < 3 cm (real stereo depth)", dt < 0.03);
            // Rotation is intentionally taken from the anchor (IMU/monocular): a circular LED
            // rig is cyclically symmetric so stereo/Kabsch cannot resolve rotation about its
            // normal. Assert we preserved the anchor rotation exactly, which is the design.
            double ang = Cv10KitPnp.quatAngleDeg(solved.q, qTrue);
            System.out.println(String.format("     translation err=%.4f m rot-vs-anchor=%.2f deg", dt, ang));
            check("rotation preserved from anchor (< 0.1 deg)", ang < 0.1);
        }

        System.out.println("\nT4 association robustness: shuffled + 2 noise blobs in each view");
        List<Pix> s0 = new ArrayList<>(), s1 = new ArrayList<>();
        // Add 2 false blobs with rows far from any LED row.
        s0.add(new Pix(50, 20)); s0.add(new Pix(600, 460));
        s1.add(new Pix(60, 22)); s1.add(new Pix(590, 455));
        for (int i = 0; i < obs0.size(); i++) { s0.add(obs0.get(i)); s1.add(obs1.get(i)); }
        Cv10KitStereoPnp.StereoPose solved2 = Cv10KitStereoPnp.solve(s0, s1, leds, K, rel, prior, 10.0, 6.0);
        check("still solves with 2 noise blobs/view", solved2 != null);
        if (solved2 != null) {
            System.out.println("     diag: " + Cv10KitStereoPnp.lastStereoDiag);
            check("noise case usable", solved2.usable(6, 0.02));
        }

        System.out.println("\nT5 degenerate inputs are rejected cleanly");
        check("null obs rejected", Cv10KitStereoPnp.solve(null, n1, leds, K, rel, prior, 10, 6) == null);
        List<Pix> few = new ArrayList<>();
        few.add(new Pix(100, 100)); few.add(new Pix(200, 120));
        check("too few blobs rejected", Cv10KitStereoPnp.solve(few, few, leds, K, rel, prior, 10, 6) == null);

        // THE REAL-DEVICE FAILURE CASE (root cause of matched=0~1/16 on HelloXR):
        // the association prior used to be a WORLD-frame (gravity-aligned) IMU quaternion fed in
        // as if it were a camera-frame rotation, plus a collapsed ~0.05 m depth. The old
        // prior-projection solver projected all LEDs to wrong pixels and paired 0~1 blobs.
        // Pure-geometry association must ignore that bad prior entirely and still recover the
        // translation from stereo disparity alone.
        System.out.println("\nT6 wrong world-frame rotation + 0.05m depth prior (real-device case)");
        double[] qBadWorld = Cv10KitPnp.quatFromRotationVector(0, 0, Math.PI / 2); // 90 deg roll about Z
        Cv10KitPnp.Pose badPrior = new Cv10KitPnp.Pose(qBadWorld, new double[] {0, 0, 0.05}, 0, 0, 0);
        Cv10KitStereoPnp.StereoPose solved6 = Cv10KitStereoPnp.solve(n0, n1, leds, K, rel, badPrior, 35.0, 16.0);
        check("still solves with a wrong-frame prior", solved6 != null);
        if (solved6 != null) {
            System.out.println("     diag: " + Cv10KitStereoPnp.lastStereoDiag);
            double dt6 = Math.sqrt(
                    (solved6.t[0]-tTrue[0])*(solved6.t[0]-tTrue[0]) +
                    (solved6.t[1]-tTrue[1])*(solved6.t[1]-tTrue[1]) +
                    (solved6.t[2]-tTrue[2])*(solved6.t[2]-tTrue[2]));
            System.out.println(String.format("     translation err=%.4f m", dt6));
            check("translation correct despite bad prior (< 3 cm)", dt6 < 0.03);
            check("enough pairs despite bad prior", solved6.pairs >= 6);
            check("shape quality usable", solved6.usable(6, 0.02));
            // The bad rotation is only carried as the output anchor, never used for association.
            check("bad anchor rotation not used to associate (pairs>=6)", solved6.pairs >= 6);
        }

        // Mirror ambiguity: a horizontal stereo pair would pair a ring LED with its mirrored
        // neighbour by row alone. The physical disparity gate must reject those (their disparity
        // goes negative or out of range), so mirror blobs must not corrupt the solution.
        System.out.println("\nT7 mirrored-row blobs are rejected by disparity gate");
        List<Pix> m0 = new ArrayList<>(), m1 = new ArrayList<>();
        // Keep the REAL camera1 blobs, then append mirror-image intruders at the SAME rows.
        // A row-only matcher would grab the mirrors; the disparity gate + consensus must not.
        for (int i = 0; i < obs0.size(); i++) m0.add(obs0.get(i));
        for (int i = 0; i < obs1.size(); i++) m1.add(obs1.get(i));
        for (int i = 0; i < obs1.size(); i++) {
            Pix b = obs1.get(i);
            m1.add(new Pix((float)(2 * K.cx - b.u), b.v)); // mirrored u -> wrong disparity
        }
        Cv10KitStereoPnp.StereoPose solved7 = Cv10KitStereoPnp.solve(m0, m1, leds, K, rel, prior, 35.0, 16.0);
        check("solves without mirror corruption", solved7 != null);
        if (solved7 != null) {
            double dt7 = Math.sqrt(
                    (solved7.t[0]-tTrue[0])*(solved7.t[0]-tTrue[0]) +
                    (solved7.t[1]-tTrue[1])*(solved7.t[1]-tTrue[1]) +
                    (solved7.t[2]-tTrue[2])*(solved7.t[2]-tTrue[2]));
            System.out.println(String.format("     diag: %s translation err=%.4f m",
                    Cv10KitStereoPnp.lastStereoDiag, dt7));
            check("mirror case translation still correct (< 3 cm)", dt7 < 0.03);
        }

        // Real-device case: the kit's Tbc puts camera1 at NEGATIVE X relative to camera0
        // (rel.t[0] ~ -0.28 m), so the physical disparity u0-u1 is NEGATIVE. The old code
        // hard-coded a positive disparity window and paired mirror noise (matched 19, tri 0).
        System.out.println("\nT8 negative-X baseline (real kit geometry)");
        double[] tbc0n = tbcForCamera(qIdent, new double[] {0, 0, 0});
        double[] tbc1n = tbcForCamera(qIdent, new double[] {-baseline, 0, 0});
        Cv10KitStereoPnp.RelativePose relNeg = Cv10KitStereoPnp.relativeFromTbc(tbc0n, tbc1n);
        check("rel X is negative", relNeg.t[0] < 0);
        List<Pix> n0neg = new ArrayList<>(), n1neg = new ArrayList<>();
        for (double[] led : leds) {
            double[] uv = projectBoth(qTrue, tTrue, led, relNeg.q, relNeg.t, K);
            if (uv == null) continue;
            n0neg.add(new Pix((float) uv[0], (float) uv[1]));
            n1neg.add(new Pix((float) uv[2], (float) uv[3]));
        }
        Cv10KitStereoPnp.StereoPose solved8 = Cv10KitStereoPnp.solve(
                n0neg, n1neg, leds, K, relNeg, prior, 35.0, 16.0);
        check("negative-X stereo solves", solved8 != null);
        if (solved8 != null) {
            double dt8 = Math.sqrt(
                    (solved8.t[0]-tTrue[0])*(solved8.t[0]-tTrue[0]) +
                    (solved8.t[1]-tTrue[1])*(solved8.t[1]-tTrue[1]) +
                    (solved8.t[2]-tTrue[2])*(solved8.t[2]-tTrue[2]));
            System.out.println(String.format("     diag: %s translation err=%.4f m",
                    Cv10KitStereoPnp.lastStereoDiag, dt8));
            check("negative-X translation correct (< 3 cm)", dt8 < 0.03);
            check("negative-X enough pairs", solved8.pairs >= 6);
        }

        // Real kit geometry: measured Tbc has ~45 deg relative rotation between the two
        // locator cameras. True same-LED pairs then have disp ~280-330 px and ROW differences
        // of 40-80 px — both far outside the old rectified-stereo gates (disp<=188, row<=16),
        // so every true correspondence was filtered and only noise pairs survived (tri=0).
        System.out.println("\nT9 real kit Tbc: rotated stereo, large disparity + row offset");
        double[] tbc0r = {0.6256337520948505, 0.7558221673539403, -0.11591035753626278,
                0.1545317073998968, 0.003673037978001406, -0.07976945890017141, 0.0013120672717813059};
        double[] tbc1r = {0.7481784014289604, 0.6320225096060221, 0.15448601475665585,
                -0.13004114053297675, 0.001965668728386445, 0.04021426995972406, 0.0033267900452016476};
        Cv10KitStereoPnp.RelativePose relReal = Cv10KitStereoPnp.relativeFromTbc(tbc0r, tbc1r);
        check("real baseline ~0.12m", Math.abs(Math.sqrt(
                relReal.t[0]*relReal.t[0]+relReal.t[1]*relReal.t[1]+relReal.t[2]*relReal.t[2]) - 0.12) < 0.01);
        // With a 45 deg rotated camera1 a hand at x=0.02 projects its LEDs to u1<0 (outside
        // camera1's 640px image). Use a position offset to the RIGHT so both views see the rig.
        double[] tTrueReal = {0.22, 0.05, 0.55};
        List<Pix> r0 = new ArrayList<>(), r1 = new ArrayList<>();
        for (double[] led : leds) {
            double[] uv = projectBoth(qTrue, tTrueReal, led, relReal.q, relReal.t, K);
            if (uv == null || uv[2] < 0 || uv[2] > 640 || uv[3] < 0 || uv[3] > 480) continue;
            r0.add(new Pix((float) uv[0], (float) uv[1]));
            r1.add(new Pix((float) uv[2], (float) uv[3]));
        }
        // With a 45 deg camera split only part of the ring is visible in both views — that's
        // the real constraint; the solver only needs >=4 correspondences.
        check("enough LEDs visible in both real cameras", r0.size() >= 4);
        Cv10KitStereoPnp.StereoPose solved9 = Cv10KitStereoPnp.solve(
                r0, r1, leds, K, relReal, prior, 35.0, 16.0);
        System.out.println("     projected disp range: " + (r0.isEmpty() ? "n/a" : String.format("%.0f..%.0f",
                r0.get(0).u - r1.get(0).u, r0.get(r0.size()-1).u - r1.get(r1.size()-1).u)));
        if (!r0.isEmpty()) for (int z = 0; z < Math.min(3, r0.size()); z++)
            System.out.printf("     p%d: u0=%.0f v0=%.0f u1=%.0f v1=%.0f disp=%.0f row=%.0f%n",
                    z, r0.get(z).u, r0.get(z).v, r1.get(z).u, r1.get(z).v,
                    r0.get(z).u-r1.get(z).u, Math.abs(r0.get(z).v-r1.get(z).v));
        System.out.println("     diag after solve: " + Cv10KitStereoPnp.lastStereoDiag);
        check("real-geometry stereo solves", solved9 != null);
        if (solved9 != null) {
            double dt9 = Math.sqrt(
                    (solved9.t[0]-tTrueReal[0])*(solved9.t[0]-tTrueReal[0]) +
                    (solved9.t[1]-tTrueReal[1])*(solved9.t[1]-tTrueReal[1]) +
                    (solved9.t[2]-tTrueReal[2])*(solved9.t[2]-tTrueReal[2]));
            System.out.println(String.format("     diag: %s translation err=%.4f m",
                    Cv10KitStereoPnp.lastStereoDiag, dt9));
            check("real-geometry translation correct (< 4 cm)", dt9 < 0.04);
            check("real-geometry enough pairs (>=4)", solved9.pairs >= 4);
            check("real-geometry triangulated inliers", solved9.inliers >= 4);
        }

        // Per-ring triangulation used by the absolute ring tracker: two pixels -> one camera0
        // point, with camera1 using its OWN intrinsics (a shared focal is not guaranteed).
        System.out.println("\nT10 per-ring triangulatePoint with distinct per-camera intrinsics");
        Cv10KitPnp.Intrinsics k1 = new Cv10KitPnp.Intrinsics(241.7, 239.2, 315.0, 247.3);
        double[] pTrue = {0.25, 0.02, 0.50};
        double u0 = K.fx * pTrue[0] / pTrue[2] + K.cx;
        double v0 = K.fy * pTrue[1] / pTrue[2] + K.cy;
        double[] shifted = {pTrue[0] - relReal.t[0], pTrue[1] - relReal.t[1], pTrue[2] - relReal.t[2]};
        double[] p1 = Cv10KitPnp.rotate(Cv10KitPnp.conj(relReal.q), shifted[0], shifted[1], shifted[2]);
        check("test point visible in camera1", p1[2] > 0.05);
        double u1 = k1.fx * p1[0] / p1[2] + k1.cx;
        double v1 = k1.fy * p1[1] / p1[2] + k1.cy;
        double[] tri = Cv10KitStereoPnp.triangulatePoint(u0, v0, u1, v1, K, k1, relReal);
        check("triangulatePoint returns a point", tri != null);
        if (tri != null) {
            double err = Math.sqrt((tri[0]-pTrue[0])*(tri[0]-pTrue[0])
                    + (tri[1]-pTrue[1])*(tri[1]-pTrue[1])
                    + (tri[2]-pTrue[2])*(tri[2]-pTrue[2]));
            double reproj = Cv10KitStereoPnp.reprojectionError(tri, u1, v1, k1, relReal);
            System.out.println(String.format("     err=%.6f m reproj=%.4f px", err, reproj));
            check("triangulated point < 1 mm", err < 0.001);
            check("reprojection < 0.01 px", reproj < 0.01);
        }
        check("depth-out-of-range rejected", Cv10KitStereoPnp.triangulatePoint(
                K.cx, K.cy, k1.cx, k1.cy, K, k1, relReal) == null);

        // T11: full solveGeometric with DISTINCT per-camera intrinsics (rc.109 API). The two
        // CV10 modules are calibrated independently, so reusing k0 for camera1 rays biases every
        // triangulated point. Locks the k0/k1 overload: it must exist, beat the legacy k0/k0 path,
        // and stay near truth. Uses the measured (rotated) Tbc geometry to avoid the degenerate
        // pure-translation pairing artifact.
        System.out.println("\nT11 solveGeometric with distinct per-camera intrinsics");
        Cv10KitPnp.Intrinsics k1Far = new Cv10KitPnp.Intrinsics(470.0, 470.0, 314.0, 240.0);
        double[] t11 = {0.22, 0.05, 0.55};
        double[] q11 = Cv10KitPnp.quatFromRotationVector(0, 0.30, 0);
        Cv10KitPnp.Pose prior11 = new Cv10KitPnp.Pose(q11, t11, 0, 0, 0);
        double[][] ledT11 = new double[8][3];
        for (int i = 0; i < 8; i++) {
            double a = 2 * Math.PI * i / 8;
            ledT11[i] = new double[] {0.05 * Math.cos(a), 0, 0.05 * Math.sin(a)};
        }
        List<Cv10KitStereoPnp.Observation> o0_11 = new ArrayList<>(), o1_11 = new ArrayList<>();
        for (double[] p : ledT11) {
            double[] uv = projectBoth(q11, t11, p, relReal.q, relReal.t, K, k1Far);
            if (uv == null) continue;
            o0_11.add(new Pix((float) uv[0], (float) uv[1]));
            o1_11.add(new Pix((float) uv[2], (float) uv[3]));
        }
        Cv10KitStereoPnp.StereoPose fixed11 = Cv10KitStereoPnp.solveGeometric(
                o0_11, o1_11, ledT11, K, k1Far, relReal, q11, 16.0);
        Cv10KitStereoPnp.StereoPose legacy11 = Cv10KitStereoPnp.solveGeometric(
                o0_11, o1_11, ledT11, K, relReal, q11, 16.0);
        check("distinct-intrinsics solve exists with >=4 inliers",
                fixed11 != null && fixed11.inliers >= 4);
        if (fixed11 != null) {
            double err = Math.sqrt((fixed11.t[0]-t11[0])*(fixed11.t[0]-t11[0])
                    + (fixed11.t[1]-t11[1])*(fixed11.t[1]-t11[1])
                    + (fixed11.t[2]-t11[2])*(fixed11.t[2]-t11[2]));
            System.out.println(String.format("     fixed trans err=%.4f m depth=%.4f (truth ~0.55)",
                    err, fixed11.depthMeters));
            check("distinct-intrinsics translation < 3 cm", err < 0.03);
            check("distinct-intrinsics depth near truth (0.42-0.68 m)",
                    fixed11.depthMeters > 0.42 && fixed11.depthMeters < 0.68);
            if (legacy11 != null) {
                double errL = Math.sqrt((legacy11.t[0]-t11[0])*(legacy11.t[0]-t11[0])
                        + (legacy11.t[1]-t11[1])*(legacy11.t[1]-t11[1])
                        + (legacy11.t[2]-t11[2])*(legacy11.t[2]-t11[2]));
                System.out.println(String.format("     legacy(single-k0) trans err=%.4f m", errL));
                check("distinct intrinsics not worse than single-k0", err <= errL + 1e-6);
            }
        }

        System.out.println("\n=== RESULT: passed=" + passed + " failed=" + failed + " ===");
        if (failed > 0) System.exit(1);
    }
}
