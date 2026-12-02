// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java software PnP (perspective-n-point) solver for the CV10 locator hand tracking.
 *
 * <p>The stock {@code libVR6Dof.so} binds its AI detector to Huawei's HiAI/Davinci NPU stack,
 * which does not exist on Qualcomm devices, so the OEM hand pose never becomes valid there.
 * This class provides a platform-independent alternative: given 2D LED-blob pixels (from
 * {@link Cv10KitBlobDetector}) and the 3D LED layout stored in the kit calibration
 * ({@code HandCalibration.ledPositions}), it solves for the rigid transform between the hand and
 * the camera with a Gauss-Newton refinement of the reprojection error, seeded by an IMU/head
 * prior. No Android or native dependency is used, so the whole chain is unit-testable on a plain
 * JVM with synthetic ("fake") data.
 *
 * <p>All poses use Hamilton quaternions {@code {x,y,z,w}} and OpenCV camera convention: +Z
 * forward, +X right, +Y down, projection {@code u = fx*X/Z + cx, v = fy*Y/Z + cy}. The solved
 * transform maps a 3D point in the hand rig frame into the camera frame:
 * {@code p_cam = q * p_hand * q^-1 + t}.
 */
final class Cv10KitPnp {
    /** Pinhole intrinsics fx, fy, cx, cy (pixels), in that order. */
    static final class Intrinsics {
        final double fx, fy, cx, cy;

        Intrinsics(double fx, double fy, double cx, double cy) {
            this.fx = fx;
            this.fy = fy;
            this.cx = cx;
            this.cy = cy;
        }
    }

    /** One 2D observation of a known 3D LED. */
    static final class Pair {
        final double X, Y, Z; // 3D hand-rig coordinates (metres)
        final double u, v;    // observed pixel

        Pair(double x, double y, double z, double u, double v) {
            X = x; Y = y; Z = z; this.u = u; this.v = v;
        }
    }

    /** A solved rigid transform together with fit quality. */
    static final class Pose {
        final double[] q; // {x,y,z,w}
        final double[] t; // {tx,ty,tz}
        final double rmsPixels;
        final int inliers;
        final int pairs;

        Pose(double[] q, double[] t, double rmsPixels, int inliers, int pairs) {
            this.q = q;
            this.t = t;
            this.rmsPixels = rmsPixels;
            this.inliers = inliers;
            this.pairs = pairs;
        }

        boolean usable(int minPairs, double maxRms) {
            return pairs >= minPairs && inliers >= minPairs && Double.isFinite(rmsPixels) && rmsPixels <= maxRms;
        }
    }

    private Cv10KitPnp() {}

    /** Rotate a vector by a Hamilton quaternion. */
    static double[] rotate(double[] q, double x, double y, double z) {
        double qx = q[0], qy = q[1], qz = q[2], qw = q[3];
        // t = 2 * (q_vec cross p)
        double tx = 2 * (qy * z - qz * y);
        double ty = 2 * (qz * x - qx * z);
        double tz = 2 * (qx * y - qy * x);
        return new double[] {
                x + qw * tx + (qy * tz - qz * ty),
                y + qw * ty + (qz * tx - qx * tz),
                z + qw * tz + (qx * ty - qy * tx)
        };
    }

    /** Hamilton product of two quaternions. */
    static double[] conj(double[] q) {
        return new double[] {-q[0], -q[1], -q[2], q[3]};
    }

    static double[] quatMul(double[] a, double[] b) {
        return new double[] {
                a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
                a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
                a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
                a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]
        };
    }

    static double[] quatFromRotationVector(double wx, double wy, double wz) {
        double angle = Math.sqrt(wx * wx + wy * wy + wz * wz);
        if (angle < 1e-12) return new double[] {0, 0, 0, 1};
        double s = Math.sin(angle * 0.5) / angle;
        return new double[] {wx * s, wy * s, wz * s, Math.cos(angle * 0.5)};
    }

    static void normalize(double[] q) {
        double n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (n < 1e-12) {
            q[0] = q[1] = q[2] = 0;
            q[3] = 1;
            return;
        }
        for (int i = 0; i < 4; i++) q[i] /= n;
    }

    /** Project a hand-rig point through a pose; returns {u,v} or null if behind the camera. */
    static double[] project(Pose pose, double x, double y, double z, Intrinsics k) {
        double[] r = rotate(pose.q, x, y, z);
        double xc = r[0] + pose.t[0], yc = r[1] + pose.t[1], zc = r[2] + pose.t[2];
        if (zc <= 1e-4) return null;
        return new double[] {k.fx * xc / zc + k.cx, k.fy * yc / zc + k.cy};
    }

    /**
     * Associate unordered 2D blobs with known 3D LEDs using a prior pose: project each LED with
     * the prior, then greedily pair it with the nearest unused blob within {@code maxPixels}.
     * Each blob and each LED is used at most once.
     */
    static List<Pair> associate(double[][] leds, double[] pixels /* u0,v0,u1,v1,... */,
                                Pose prior, Intrinsics k, double maxPixels) {
        int blobCount = pixels.length / 2;
        boolean[] usedBlob = new boolean[blobCount];
        List<Pair> pairs = new ArrayList<>();
        double maxSq = maxPixels * maxPixels;
        for (double[] led : leds) {
            double[] uv = project(prior, led[0], led[1], led[2], k);
            if (uv == null) continue;
            int best = -1;
            double bestSq = maxSq;
            for (int b = 0; b < blobCount; b++) {
                if (usedBlob[b]) continue;
                double du = pixels[2 * b] - uv[0], dv = pixels[2 * b + 1] - uv[1];
                double d2 = du * du + dv * dv;
                if (d2 < bestSq) { bestSq = d2; best = b; }
            }
            if (best >= 0) {
                usedBlob[best] = true;
                pairs.add(new Pair(led[0], led[1], led[2], pixels[2 * best], pixels[2 * best + 1]));
            }
        }
        return pairs;
    }

    /** Reprojection RMS in pixels over the supplied pairs. */
    static double rms(Pose pose, List<Pair> pairs, Intrinsics k) {
        if (pairs.isEmpty()) return Double.POSITIVE_INFINITY;
        double sum = 0;
        int n = 0;
        for (Pair p : pairs) {
            double[] uv = project(pose, p.X, p.Y, p.Z, k);
            if (uv == null) continue;
            double du = uv[0] - p.u, dv = uv[1] - p.v;
            sum += du * du + dv * dv;
            n++;
        }
        return n == 0 ? Double.POSITIVE_INFINITY : Math.sqrt(sum / n);
    }

    /**
     * Refine a pose by Levenberg-Marquardt minimisation of the reprojection error. Parameters are
     * a 6-vector [wx,wy,wz,tx,ty,tz]: a small body-frame rotation increment and a translation
     * increment. Jacobians are numerical (central differences), which keeps the implementation
     * compact and robust for the small (6x6) normal equations solved here.
     *
     * <p>The LED rig is nearly planar, which makes rotation about the rig normal and the
     * depth/scale weakly observable from 2D alone. When {@code rotationAnchor} is supplied (the
     * hand IMU orientation, in the same camera frame), a soft prior keeps the rotation near that
     * anchor while still allowing small optical correction. Pass null for a pure visual solve.
     */
    static Pose refine(Pose initial, List<Pair> pairs, Intrinsics k, int iterations,
                       double huberPixels, double[] rotationAnchor, double rotationWeight) {
        double[] q = initial.q.clone();
        double[] t = initial.t.clone();
        normalize(q);
        Pose current = new Pose(q, t, rms(initial, pairs, k), 0, pairs.size());
        double lambda = 1e-3;
        double eps = 1e-6;

        for (int iter = 0; iter < iterations; iter++) {
            int m = 2 * pairs.size();
            double[] r = residuals(current, pairs, k);
            double[][] j = new double[m][6];
            for (int c = 0; c < 6; c++) {
                double step = (c < 3 ? eps : eps * 1e-3); // radians vs metres
                Pose plus = perturb(current, c, step);
                Pose minus = perturb(current, c, -step);
                double[] rp = residuals(plus, pairs, k);
                double[] rm = residuals(minus, pairs, k);
                for (int row = 0; row < m; row++) {
                    j[row][c] = (rp[row] - rm[row]) / (2 * step);
                }
            }
            // Robust weights (Huber) suppress a few misassociated blobs.
            double[][] jtj = new double[6][6];
            double[] jtr = new double[6];
            for (int row = 0; row < m; row++) {
                double mag = Math.abs(r[row]);
                double w = mag <= huberPixels ? 1.0 : huberPixels / mag;
                for (int a = 0; a < 6; a++) {
                    jtr[a] -= w * j[row][a] * r[row];
                    for (int b = 0; b < 6; b++) jtj[a][b] += w * j[row][a] * j[row][b];
                }
            }
            // Soft rotation prior: penalise deviation of the current rotation increment from the
            // anchor. We linearise around the anchor quaternion in the same body-frame convention.
            if (rotationAnchor != null && rotationWeight > 0) {
                double[] rel = quatMul(rotationAnchor, conj(current.q)); // anchor * current^-1
                if (rel[3] < 0) for (int i = 0; i < 4; i++) rel[i] = -rel[i];
                double[] rotErr = new double[] {rel[0], rel[1], rel[2]}; // ~ half-angle vector
                for (int a = 0; a < 3; a++) {
                    jtr[a] -= rotationWeight * rotErr[a];
                    jtj[a][a] += rotationWeight;
                }
            }
            for (int a = 0; a < 6; a++) jtj[a][a] += lambda * Math.max(jtj[a][a], 1e-6);
            double[] delta = solve6(jtj, jtr);
            if (delta == null) break;
            // Clamp step size to keep the iteration in a physically sane region.
            double dnorm = Math.sqrt(delta[3] * delta[3] + delta[4] * delta[4] + delta[5] * delta[5]);
            if (dnorm > 0.15) {
                for (int i = 3; i < 6; i++) delta[i] *= 0.15 / dnorm;
            }
            Pose trial = perturb(current, delta);
            // Reject poses that push the rig behind the camera or implausibly far away.
            if (trial.t[2] < 0.05 || trial.t[2] > 3.0) { lambda = Math.min(lambda * 4, 1e6); continue; }
            double trialRms = rms(trial, pairs, k);
            if (trialRms < current.rmsPixels) {
                current = new Pose(trial.q, trial.t, trialRms, countInliers(trial, pairs, k, huberPixels), pairs.size());
                lambda = Math.max(lambda * 0.3, 1e-9);
            } else {
                lambda = Math.min(lambda * 4, 1e6);
            }
        }
        return current;
    }

    /**
     * Estimate a starting pose from the 2D blobs alone, using the known 3D rig geometry: the
     * ratio of the rig's mean radius to the blob cloud's mean pixel radius gives the depth, and
     * aligning the two centroids gives translation. This avoids depending on a good external
     * prior — critical on the first frame, where no previous pose exists.
     *
     * @param priorRotation optional rotation quaternion (e.g. from the head IMU); identity if null
     */
    static Pose seedFromBlobs(double[][] leds, double[] pixels /* u0,v0,... */, Intrinsics k,
                              double[] priorRotation) {
        int n = leds.length;
        int b = pixels.length / 2;
        if (n == 0 || b == 0) {
            double[] q0 = priorRotation == null ? new double[] {0, 0, 0, 1} : priorRotation.clone();
            return new Pose(q0, new double[] {0, 0, 0.30}, 0, 0, 0);
        }
        double[] q = priorRotation == null ? new double[] {0, 0, 0, 1} : priorRotation.clone();
        normalize(q);

        // Medians are robust to the random drop-out a real detector produces.
        double[] colX = new double[n], colY = new double[n], colZ = new double[n];
        double[] colU = new double[b], colV = new double[b];
        for (int i = 0; i < n; i++) { colX[i] = leds[i][0]; colY[i] = leds[i][1]; colZ[i] = leds[i][2]; }
        for (int i = 0; i < b; i++) { colU[i] = pixels[2 * i]; colV[i] = pixels[2 * i + 1]; }
        double lcx = median(colX), lcy = median(colY), lcz = median(colZ);
        double uc = median(colU), vc = median(colV);
        double[] rc = rotate(q, lcx, lcy, lcz);

        // Geometric scale estimate: the outermost LED ring gives the most reliable anchor.
        // The median radius is biased when a tilted ring projects as an ellipse and blobs are
        // dropped; the maximum radius survives both and maps directly to the pixel envelope.
        double[] rad3 = new double[n], rad2 = new double[b];
        for (int i = 0; i < n; i++) rad3[i] = Math.hypot(leds[i][0] - lcx, leds[i][1] - lcy);
        for (int i = 0; i < b; i++) rad2[i] = Math.hypot(pixels[2 * i] - uc, pixels[2 * i + 1] - vc);
        double r3 = 0, r2 = 0;
        for (double x : rad3) r3 = Math.max(r3, x);
        for (double x : rad2) r2 = Math.max(r2, x);
        double z0 = r2 > 1.0 ? 0.5 * (k.fx + k.fy) * r3 / r2 : 0.30;
        z0 = Math.max(0.12, Math.min(1.2, z0));

        // Refine depth within a narrow band around the geometric estimate. A wide Chamfer scan is
        // biased by occluded LEDs (it shrinks the rig to fit sparse blobs), so keep it tight.
        double bestCost = Double.POSITIVE_INFINITY;
        double bestZ = z0;
        for (int step = -4; step <= 4; step++) {
            double z = z0 * (1.0 + step * 0.02); // z0 * [0.92, 1.08]
            if (z < 0.08 || z > 2.0) continue;
            double tx = (uc - k.cx) * z / k.fx - rc[0];
            double ty = (vc - k.cy) * z / k.fy - rc[1];
            Pose candidate = new Pose(q, new double[] {tx, ty, z}, 0, 0, 0);
            double cost = chamfer(candidate, leds, pixels, k);
            if (cost < bestCost) { bestCost = cost; bestZ = z; }
        }
        double tx = (uc - k.cx) * bestZ / k.fx - rc[0];
        double ty = (vc - k.cy) * bestZ / k.fy - rc[1];
        return new Pose(q, new double[] {tx, ty, bestZ}, 0, 0, 0);
    }

    /** Symmetric Chamfer distance (pixels) between projected LEDs and observed blobs. */
    private static double chamfer(Pose pose, double[][] leds, double[] pixels, Intrinsics k) {
        int b = pixels.length / 2;
        double sum = 0;
        int count = 0;
        for (double[] led : leds) {
            double[] uv = project(pose, led[0], led[1], led[2], k);
            if (uv == null) continue;
            double best = Double.POSITIVE_INFINITY;
            for (int i = 0; i < b; i++) {
                double d = Math.hypot(pixels[2 * i] - uv[0], pixels[2 * i + 1] - uv[1]);
                if (d < best) best = d;
            }
            sum += best; count++;
        }
        for (int i = 0; i < b; i++) {
            double best = Double.POSITIVE_INFINITY;
            for (double[] led : leds) {
                double[] uv = project(pose, led[0], led[1], led[2], k);
                if (uv == null) continue;
                double d = Math.hypot(pixels[2 * i] - uv[0], pixels[2 * i + 1] - uv[1]);
                if (d < best) best = d;
            }
            sum += best; count++;
        }
        return count == 0 ? Double.POSITIVE_INFINITY : sum / count;
    }

    private static double median(double[] values) {
        double[] copy = values.clone();
        java.util.Arrays.sort(copy);
        int m = copy.length / 2;
        return copy.length % 2 == 0 ? 0.5 * (copy[m - 1] + copy[m]) : copy[m];
    }

    /** Full solve with an optional IMU rotation anchor. */
    static Pose solve(Pose initial, List<Pair> pairs, Intrinsics k,
                      double[] rotationAnchor, double rotationWeight) {
        Pose refined = refine(initial, pairs, k, 80, 8.0, rotationAnchor, rotationWeight);
        return new Pose(refined.q, refined.t, refined.rmsPixels,
                countInliers(refined, pairs, k, 6.0), pairs.size());
    }

    /** Pure-visual solve (no IMU anchor). */
    static Pose solve(Pose initial, List<Pair> pairs, Intrinsics k) {
        return solve(initial, pairs, k, null, 0);
    }

    /**
     * Robust end-to-end solve from raw blobs: seed from geometry, then iterate
     * associate -> solve -> re-associate, using the improved pose for the next association. The
     * LED rig is a symmetric ring, so first-pass nearest-neighbour pairing can be wrong; the
     * alternation resolves the ambiguity the way ICP resolves point-cloud registration.
     *
     * @return the best pose by inlier reprojection error, or null if too few blobs were seen
     */
    static Pose solveFromBlobs(double[][] leds, double[] pixels, Intrinsics k,
                               double[] rotationAnchor, int minPairs) {
        if (pixels.length / 2 < minPairs) return null;
        Pose seed = seedFromBlobs(leds, pixels, k, rotationAnchor);
        Pose best = null;
        Pose current = seed;
        int bestInliers = -1;
        double bestRms = Double.POSITIVE_INFINITY;
        // Wider gating early; associate() always pairs each LED to its nearest unused blob, and
        // the alternation gradually pulls the pose toward consensus even from a rough seed.
        double[] gateSchedule = {120.0, 70.0, 40.0, 30.0, 25.0, 20.0};
        for (int round = 0; round < gateSchedule.length; round++) {
            List<Pair> pairs = associate(leds, pixels, current, k, gateSchedule[round]);
            if (pairs.size() < minPairs) break;
            Pose solved = solve(current, pairs, k, rotationAnchor, rotationAnchor == null ? 0 : 40.0);
            if (solved == null) break;
            if (solved.inliers > bestInliers ||
                    (solved.inliers == bestInliers && solved.rmsPixels < bestRms)) {
                bestInliers = solved.inliers;
                bestRms = solved.rmsPixels;
                best = solved;
            }
            current = solved;
            if (!Double.isFinite(solved.rmsPixels)) break;
        }
        return bestInliers >= minPairs ? best : (best != null && bestInliers >= 3 ? best : null);
    }

    private static int countInliers(Pose pose, List<Pair> pairs, Intrinsics k, double threshold) {
        int inliers = 0;
        for (Pair p : pairs) {
            double[] uv = project(pose, p.X, p.Y, p.Z, k);
            if (uv == null) continue;
            double du = uv[0] - p.u, dv = uv[1] - p.v;
            if (Math.sqrt(du * du + dv * dv) <= threshold) inliers++;
        }
        return inliers;
    }

    private static double[] residuals(Pose pose, List<Pair> pairs, Intrinsics k) {
        double[] out = new double[2 * pairs.size()];
        int i = 0;
        for (Pair p : pairs) {
            double[] uv = project(pose, p.X, p.Y, p.Z, k);
            if (uv == null) {
                out[i++] = 1e4;
                out[i++] = 1e4;
            } else {
                out[i++] = uv[0] - p.u;
                out[i++] = uv[1] - p.v;
            }
        }
        return out;
    }

    private static Pose perturb(Pose pose, int index, double amount) {
        double[] d = new double[6];
        d[index] = amount;
        return perturb(pose, d);
    }

    private static Pose perturb(Pose pose, double[] d) {
        double[] dq = quatFromRotationVector(d[0], d[1], d[2]);
        double[] q = quatMul(pose.q, dq);
        normalize(q);
        return new Pose(q,
                new double[] {pose.t[0] + d[3], pose.t[1] + d[4], pose.t[2] + d[5]},
                pose.rmsPixels, pose.inliers, pose.pairs);
    }

    /** Solve a 6x6 symmetric system by Gaussian elimination with partial pivoting. */
    private static double[] solve6(double[][] a, double[] b) {
        int n = 6;
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) m[i][j] = a[i][j];
            m[i][n] = b[i];
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int row = col + 1; row < n; row++) {
                if (Math.abs(m[row][col]) > Math.abs(m[pivot][col])) pivot = row;
            }
            if (Math.abs(m[pivot][col]) < 1e-15) return null;
            if (pivot != col) {
                double[] tmp = m[pivot];
                m[pivot] = m[col];
                m[col] = tmp;
            }
            double inv = 1.0 / m[col][col];
            for (int j = col; j <= n; j++) m[col][j] *= inv;
            for (int row = 0; row < n; row++) {
                if (row == col) continue;
                double f = m[row][col];
                if (f == 0) continue;
                for (int j = col; j <= n; j++) m[row][j] -= f * m[col][j];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = m[i][n];
        return x;
    }
}
