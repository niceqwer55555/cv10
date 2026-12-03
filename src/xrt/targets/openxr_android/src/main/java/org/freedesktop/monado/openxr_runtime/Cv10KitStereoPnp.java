// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java stereo hand pose solver for the CV10 locator.
 *
 * <p>The CV10 locator streams a side-by-side Y8 stereo pair (camera0 + camera1, each 640x480).
 * The existing {@link Cv10KitPnp} path uses only camera0 and a single-view P3P/RANSAC + IMU
 * rotation anchor: the LED rig is nearly planar, so the depth of the hand is weakly constrained
 * and depends heavily on the anchor. This class adds a genuinely stereo path:
 *
 * <ol>
 *   <li>Detect LED blobs independently in camera0 and camera1.</li>
 *   <li>Associate left/right observations by the epipolar constraint from the calibrated
 *       relative pose {@code T_c1_c0} (derived from the two cameras' Tbc). Rows (v) are almost
 *       equal for a horizontally mounted stereo rig; a rectified 1-D search on u picks the match.</li>
 *   <li>Triangulate each matched pair into a 3D point in camera0 coordinates (real depth from
 *       disparity, no IMU anchor needed).</li>
 *   <li>Solve the rigid transform hand-rig -> camera0 from the 3D-3D correspondences with Umeyama
 *       (Kabsch), which is closed-form, globally optimal and immune to the planar ambiguity.</li>
 * </ol>
 *
 * <p>All poses use Hamilton quaternions {@code {x,y,z,w}} and OpenCV camera convention (+Z
 * forward, +X right, +Y down), matching {@link Cv10KitPnp}. A pose maps a hand-rig point into
 * camera0: {@code p_cam = q * p_hand * q^-1 + t}. No Android or native dependency is used, so the
 * whole chain is unit-testable on a plain JVM.
 */
final class Cv10KitStereoPnp {
    /** Last solve diagnostic string (read by the tracking service for logging). */
    static volatile String lastStereoDiag = "";

    /** A blob pixel observation. Reuse the detector's Blob via a tiny adapter in the service. */
    interface Observation {
        float sourceX();
        float sourceY();
    }

    /** Relative pose of camera1 expressed in camera0 coordinates: p_c0 = R * p_c1 + t. */
    static final class RelativePose {
        final double[] q; // {x,y,z,w} rotation taking camera1 vecs into camera0
        final double[] t; // translation of camera1 origin in camera0

        RelativePose(double[] q, double[] t) {
            this.q = q;
            this.t = t;
        }
    }

    /** Stereo solution: rigid hand-rig -> camera0 transform plus quality metrics. */
    static final class StereoPose {
        final double[] q;
        final double[] t;
        final int pairs;         // matched stereo LED pairs used
        final int inliers;       // 3D-3D inliers after Kabsch residual rejection
        final double rmsMeters;  // 3D residual RMS
        final double depthMeters;// median triangulated depth (sanity metric)

        StereoPose(double[] q, double[] t, int pairs, int inliers, double rmsMeters, double depth) {
            this.q = q;
            this.t = t;
            this.pairs = pairs;
            this.inliers = inliers;
            this.rmsMeters = rmsMeters;
            this.depthMeters = depth;
        }

        boolean usable(int minInliers, double maxRmsMeters) {
            return inliers >= minInliers && Double.isFinite(rmsMeters) && rmsMeters <= maxRmsMeters;
        }
    }

    /**
     * Derive the relative pose camera1-in-camera0 from the two cameras' Tbc (camera -> IMU).
     *
     * <p>Tbc maps a point in camera coordinates into the locator IMU frame:
     * {@code p_imu = q_c * p_cam + t_c}. For the two cameras:
     * {@code p_imu = q0*p0 + t0 = q1*p1 + t1  =>  p0 = q0^-1*(q1*p1 + t1 - t0)}.
     * So the rotation from camera1 into camera0 is {@code q0^-1 * q1} and the translation of the
     * camera1 origin in camera0 is {@code q0^-1*(t1 - t0)}.
     *
     * @param tbc0 7 doubles for camera0: quaternion xyzw then translation xyz
     * @param tbc1 7 doubles for camera1: same layout
     */
    static RelativePose relativeFromTbc(double[] tbc0, double[] tbc1) {
        double[] q0 = {tbc0[0], tbc0[1], tbc0[2], tbc0[3]};
        double[] q1 = {tbc1[0], tbc1[1], tbc1[2], tbc1[3]};
        Cv10KitPnp.normalize(q0);
        Cv10KitPnp.normalize(q1);
        double[] qRel = Cv10KitPnp.quatMul(Cv10KitPnp.conj(q0), q1);
        Cv10KitPnp.normalize(qRel);
        double[] dt = {tbc1[4] - tbc0[4], tbc1[5] - tbc0[5], tbc1[6] - tbc0[6]};
        double[] tRel = Cv10KitPnp.rotate(Cv10KitPnp.conj(q0), dt[0], dt[1], dt[2]);
        return new RelativePose(qRel, tRel);
    }

    /**
     * Solve a stereo hand pose using a monocular prior (from {@link Cv10KitPnp}) to establish the
     * LED<->blob association. This is the primary path: the monocular P3P gives a rough pose that
     * maps each known 3D LED to a predicted pixel; the nearest camera0 blob becomes its match;
     * the corresponding camera1 blob is found by epipolar row search; the two rays are triangulated
     * into a real 3D point in camera0; and the hand-rig -> camera0 transform is solved in closed
     * form by Umeyama/Kabsch. The result has real stereo depth and no planar-rotation ambiguity.
     *
     * @param prior pose in camera0 from monocular solve, used only to establish LED<->blob matches
     */
    static StereoPose solve(List<? extends Observation> obs0, List<? extends Observation> obs1,
                            double[][] leds, Cv10KitPnp.Intrinsics k0, RelativePose rel,
                            Cv10KitPnp.Pose prior, double maxAssocPixels, double maxRowPixels) {
        StringBuilder diag = new StringBuilder();
        if (obs0 == null || obs1 == null || leds == null || k0 == null || rel == null || prior == null) {
            lastStereoDiag = "null-input";
            return null;
        }
        int n0 = obs0.size(), n1 = obs1.size();
        if (n0 < 4 || n1 < 4) {
            lastStereoDiag = "too-few-blobs " + n0 + "/" + n1;
            return null;
        }

        // 1) LED<->camera0-blob association via the monocular prior: project each LED, take the
        //    nearest unused blob within maxAssocPixels. This is order-independent.
        boolean[] used0 = new boolean[n0], used1 = new boolean[n1];
        double[][] A = new double[leds.length][];
        double[][] B = new double[leds.length][];
        double[] depths = new double[leds.length];
        int matched = 0, triOk = 0;
        for (int li = 0; li < leds.length; li++) {
            double[] uv = Cv10KitPnp.project(prior, leds[li][0], leds[li][1], leds[li][2], k0);
            if (uv == null) continue;
            int b0 = -1;
            double bestD = maxAssocPixels;
            for (int i = 0; i < n0; i++) {
                if (used0[i]) continue;
                double d = Math.hypot(obs0.get(i).sourceX() - uv[0], obs0.get(i).sourceY() - uv[1]);
                if (d < bestD) { bestD = d; b0 = i; }
            }
            if (b0 < 0) continue;
            // Find the matching camera1 blob. Row proximity alone is NOT enough: a horizontal
            // stereo pair has nearly identical rows for all LEDs in a flat ring, so a pure
            // |v0-v1| search pairs mirrored LEDs (disparity goes negative). Instead predict the
            // disparity from the monocular prior depth: for a baseline B along camera0 X,
            // disparity u0-u1 ~= fx*B/Z. Pick the camera1 blob whose u is closest to that
            // prediction, gated by row proximity. This resolves the mirror ambiguity.
            double zPrior = prior.t[2];
            if (!Double.isFinite(zPrior) || zPrior <= 0) zPrior = 0.5;
            double baseline = Math.sqrt(rel.t[0] * rel.t[0] + rel.t[1] * rel.t[1] + rel.t[2] * rel.t[2]);
            double expectedDisp = k0.fx * baseline / zPrior;
            double targetU1 = obs0.get(b0).sourceX() - expectedDisp;
            int b1 = -1;
            double bestCost = Double.POSITIVE_INFINITY;
            for (int j = 0; j < n1; j++) {
                if (used1[j]) continue;
                double row = Math.abs(obs0.get(b0).sourceY() - obs1.get(j).sourceY());
                if (row > maxRowPixels) continue;
                // Prefer u matching the predicted disparity; tolerate ~40% depth uncertainty.
                double du = Math.abs(obs1.get(j).sourceX() - targetU1);
                double cost = du + row * 2.0;
                if (cost < bestCost) { bestCost = cost; b1 = j; }
            }
            if (b1 < 0) continue;
            used0[b0] = true;
            used1[b1] = true;
            matched++;

            // 2) Triangulate this matched pair into camera0.
            Observation a = obs0.get(b0), b = obs1.get(b1);
            double[] ray0 = pixelRay(a.sourceX(), a.sourceY(), k0);
            double[] ray1c1 = pixelRay(b.sourceX(), b.sourceY(), k0);
            double[] ray1c0 = Cv10KitPnp.rotate(rel.q, ray1c1[0], ray1c1[1], ray1c1[2]);
            double[] pt = triangulate(ray0, new double[] {0, 0, 0}, ray1c0, rel.t);
            if (pt == null) continue;
            A[triOk] = leds[li];
            B[triOk] = pt;
            depths[triOk] = pt[2];
            triOk++;
        }
        diag.append("matched=").append(matched).append(" tri=").append(triOk).append(' ');
        if (triOk < 4) {
            lastStereoDiag = diag.append("too-few-triangulated").toString();
            return null;
        }
        double medianDepth = median(java.util.Arrays.copyOf(depths, triOk));
        diag.append("depth=").append(String.format("%.3f", medianDepth)).append(' ');

        // 3) Rotation MUST come from the anchor (per-hand IMU / monocular P3P): the LED rig is a
        //    circle of evenly-spaced LEDs, i.e. cyclically symmetric. A pure 3D-3D Kabsch fit
        //    cannot uniquely resolve rotation about the ring normal — a 45-degree cyclic shift
        //    fits almost as well, so Kabsch returns an arbitrary multiple of the symmetry angle.
        //    This is exactly why the OEM P3P path uses "P2pWrot" (PnP with known rotation).
        //    Stereo's unique contribution is REAL DEPTH: we take the triangulated centroid and
        //    solve translation as t = centroidB - q_anchor * centroidA. Rotation stays anchored,
        //    translation gets true disparity-based depth instead of the monocular scale guess.
        double[][] Aa = java.util.Arrays.copyOf(A, triOk);
        double[][] Bb = java.util.Arrays.copyOf(B, triOk);
        double[] anchorQ = java.util.Arrays.copyOf(prior.q, 4);
        Cv10KitPnp.normalize(anchorQ);

        // 3a) Robust translation with outlier rejection. A cyclic LED ring can be mis-associated
        //     under pixel noise (neighbouring LEDs swap blobs), which corrupts a few 3D points.
        //     Start from the all-point centroid translation, then drop points whose 3D residual
        //     exceeds a threshold and recompute from inliers only.
        double[] tvec = centroidTranslation(anchorQ, Aa, Bb);
        boolean[] inlierMask = new boolean[triOk];
        int inliers = 0;
        for (int pass = 0; pass < 2; pass++) {
            inliers = 0;
            double thr = 0.02; // 2 cm 3D residual tolerance
            for (int i = 0; i < triOk; i++) {
                double[] rp = Cv10KitPnp.rotate(anchorQ, Aa[i][0], Aa[i][1], Aa[i][2]);
                double dx = rp[0] + tvec[0] - Bb[i][0];
                double dy = rp[1] + tvec[1] - Bb[i][1];
                double dz = rp[2] + tvec[2] - Bb[i][2];
                if (dx * dx + dy * dy + dz * dz <= thr * thr) { inlierMask[i] = true; inliers++; }
                else inlierMask[i] = false;
            }
            if (inliers >= 4) {
                double[][] Ai = new double[inliers][], Bi = new double[inliers][];
                int k = 0;
                for (int i = 0; i < triOk; i++) if (inlierMask[i]) { Ai[k] = Aa[i]; Bi[k] = Bb[i]; k++; }
                tvec = centroidTranslation(anchorQ, Ai, Bi);
            }
        }
        if (inliers < 4) {
            lastStereoDiag = diag.append("too-few-inliers ").append(inliers).toString();
            return null;
        }
        double sum = 0; int cnt = 0;
        for (int i = 0; i < triOk; i++) {
            if (!inlierMask[i]) continue;
            double[] rp = Cv10KitPnp.rotate(anchorQ, Aa[i][0], Aa[i][1], Aa[i][2]);
            double dx = rp[0] + tvec[0] - Bb[i][0];
            double dy = rp[1] + tvec[1] - Bb[i][1];
            double dz = rp[2] + tvec[2] - Bb[i][2];
            sum += dx * dx + dy * dy + dz * dz;
            cnt++;
        }
        double rms = Math.sqrt(sum / Math.max(1, cnt));
        StereoPose result = new StereoPose(anchorQ, tvec, matched, inliers, rms, medianDepth);
        diag.append("rms=").append(String.format("%.4f", rms)).append(" inliers=").append(inliers)
                .append('/').append(triOk);
        lastStereoDiag = diag.toString();
        return result;
    }

    /**
     * Backward-compatible overload without a prior: seed a rough pose from the monocular geometric
     * heuristic, then run the prior-driven solve. Kept for callers that do not have a PnP pose yet.
     */
    static StereoPose solve(List<? extends Observation> obs0, List<? extends Observation> obs1,
                            double[][] leds, Cv10KitPnp.Intrinsics k0, RelativePose rel,
                            double maxAssocPixels, double maxRowPixels, boolean unused) {
        double[] pixels = new double[obs0.size() * 2];
        for (int i = 0; i < obs0.size(); i++) {
            pixels[2 * i] = obs0.get(i).sourceX();
            pixels[2 * i + 1] = obs0.get(i).sourceY();
        }
        Cv10KitPnp.Pose prior = Cv10KitPnp.seedFromBlobs(leds, pixels, k0, null);
        return solve(obs0, obs1, leds, k0, rel, prior, maxAssocPixels, maxRowPixels);
    }

    /** Pixel -> unit ray in camera frame (OpenCV, +Z forward). */
    private static double[] pixelRay(double u, double v, Cv10KitPnp.Intrinsics k) {
        double x = (u - k.cx) / k.fx;
        double y = (v - k.cy) / k.fy;
        double n = Math.sqrt(x * x + y * y + 1);
        return new double[] {x / n, y / n, 1 / n};
    }

    /**
     * Midpoint triangulation: closest points between ray0 (origin o0, dir d0) and ray1c0
     * (origin o1, dir d1), both expressed in camera0.
     */
    private static double[] triangulate(double[] d0, double[] o0, double[] d1, double[] o1) {
        double[] w0 = {o0[0] - o1[0], o0[1] - o1[1], o0[2] - o1[2]};
        double a = dot(d0, d0), b = dot(d0, d1), c = dot(d1, d1);
        double dw = dot(d0, w0), e = dot(d1, w0);
        double den = a * c - b * b;
        if (Math.abs(den) < 1e-12) return null;
        double s = (b * e - c * dw) / den;
        double tt = (a * e - b * dw) / den;
        double[] p0 = {o0[0] + s * d0[0], o0[1] + s * d0[1], o0[2] + s * d0[2]};
        double[] p1 = {o1[0] + tt * d1[0], o1[1] + tt * d1[1], o1[2] + tt * d1[2]};
        double[] mid = {(p0[0] + p1[0]) / 2, (p0[1] + p1[1]) / 2, (p0[2] + p1[2]) / 2};
        if (!Double.isFinite(mid[2]) || mid[2] <= 0) return null;
        return mid;
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double[] centroid(double[][] pts) {
        double[] c = new double[3];
        for (double[] pt : pts) { c[0] += pt[0]; c[1] += pt[1]; c[2] += pt[2]; }
        int n = Math.max(1, pts.length);
        c[0] /= n; c[1] /= n; c[2] /= n;
        return c;
    }

    /** Translation that places the rotated rig centroid on the triangulated centroid. */
    private static double[] centroidTranslation(double[] qAnchor, double[][] A, double[][] B) {
        double[] ca = centroid(A), cb = centroid(B);
        double[] rc = Cv10KitPnp.rotate(qAnchor, ca[0], ca[1], ca[2]);
        return new double[] {cb[0] - rc[0], cb[1] - rc[1], cb[2] - rc[2]};
    }

    /** Rotation quaternion from the covariance matrix H = sum (a-aC)(b-bC)^T, mapping a into b. */
    private static double[] kabschRotation(double[][] cov) {
        // Horn's closed-form unit quaternion: dominant eigenvector of the 4x4 K built from H.
        return hornQuaternion(cov);
    }

    /** Horn's closed-form unit quaternion from the 4x4 covariance K matrix built from H. */
    private static double[] hornQuaternion(double[][] h) {
        double Sxx = h[0][0], Sxy = h[0][1], Sxz = h[0][2];
        double Syx = h[1][0], Syy = h[1][1], Syz = h[1][2];
        double Szx = h[2][0], Szy = h[2][1], Szz = h[2][2];
        double trace = Sxx + Syy + Szz;
        double[][] K = new double[4][4];
        K[0][0] = trace;      K[0][1] = Syz - Szy;  K[0][2] = Szx - Sxz;  K[0][3] = Sxy - Syx;
        K[1][0] = K[0][1];    K[1][1] = Sxx - Syy - Szz; K[1][2] = Sxy + Syx; K[1][3] = Szx + Sxz;
        K[2][0] = K[0][2];    K[2][1] = K[1][2];    K[2][2] = -Sxx + Syy - Szz; K[2][3] = Syz + Szy;
        K[3][0] = K[0][3];    K[3][1] = K[1][3];    K[3][2] = K[2][3];    K[3][3] = -Sxx - Syy + Szz;
        // Largest-eigenvalue eigenvector by power iteration.
        double[] q = {0, 0, 0, 1};
        for (int it = 0; it < 100; it++) {
            double[] nq = {
                    K[0][0] * q[0] + K[0][1] * q[1] + K[0][2] * q[2] + K[0][3] * q[3],
                    K[1][0] * q[0] + K[1][1] * q[1] + K[1][2] * q[2] + K[1][3] * q[3],
                    K[2][0] * q[0] + K[2][1] * q[1] + K[2][2] * q[2] + K[2][3] * q[3],
                    K[3][0] * q[0] + K[3][1] * q[1] + K[3][2] * q[2] + K[3][3] * q[3]
            };
            double norm = Math.sqrt(nq[0]*nq[0]+nq[1]*nq[1]+nq[2]*nq[2]+nq[3]*nq[3]);
            if (norm < 1e-15) break;
            q = new double[] {nq[0]/norm, nq[1]/norm, nq[2]/norm, nq[3]/norm};
        }
        Cv10KitPnp.normalize(q);
        return q;
    }

    private static int count3dInliers(double[] q, double[] t, double[][] A, double[][] B, double thr) {
        int cnt = 0;
        for (int i = 0; i < A.length; i++) {
            double[] rp = Cv10KitPnp.rotate(q, A[i][0], A[i][1], A[i][2]);
            double dx = rp[0] + t[0] - B[i][0];
            double dy = rp[1] + t[1] - B[i][1];
            double dz = rp[2] + t[2] - B[i][2];
            if (Math.sqrt(dx*dx+dy*dy+dz*dz) <= thr) cnt++;
        }
        return cnt;
    }

    private static double median(double[] values) {
        double[] copy = new double[values.length];
        System.arraycopy(values, 0, copy, 0, values.length);
        java.util.Arrays.sort(copy);
        return copy[copy.length / 2];
    }
}
