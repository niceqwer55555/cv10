// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DIAGNOSTIC: per-frame REJECTION-REASON histogram for 6DoF ellipse ring fitting on real
 * CV10 frames. Calls the REAL private methods via reflection for clustering + fitEllipse,
 * and replicates fitEllipseOnce's exact gates to report WHY it returns null.
 *
 * Usage: java -cp <classes> org.freedesktop.monado.openxr_runtime.RingRejectDiag <captureDir>
 */
public final class RingRejectDiag {
    static final int W = 640, H = 480;
    static Method mPx, mPy;

    static class Hist {
        int fitNull, tooFew, ab, gap, zbad, center, accepted, groups;
        Map<String,Integer> onceReason = new LinkedHashMap<>();
        void reason(String r) { onceReason.merge(r, 1, Integer::sum); }
        @Override public String toString() {
            return String.format("groups=%d fit_null=%d too_few=%d ab=%d gap=%d z=%d center=%d ACCEPT=%d",
                    groups, fitNull, tooFew, ab, gap, zbad, center, accepted);
        }
    }

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "captures/6dof-20261206";
        Class<?> detCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitBlobDetector");
        Class<?> svcCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService");
        Class<?> pnpCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitPnp");
        Class<?> intrCls = pnpCls.getDeclaredClasses()[0];
        Class<?> tunCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$Tunables");
        Class<?> ellCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$EllipseFit");
        Class<?> blobCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitBlobDetector$Blob");

        mPx = blobCls.getDeclaredMethod("pixelX"); mPx.setAccessible(true);
        mPy = blobCls.getDeclaredMethod("pixelY"); mPy.setAccessible(true);
        Method detectSpots = detCls.getDeclaredMethod("detectSpots", byte[].class, int.class); detectSpots.setAccessible(true);
        Method frameMean = svcCls.getDeclaredMethod("frameMean", byte[].class); frameMean.setAccessible(true);
        Method removeDenseLines = svcCls.getDeclaredMethod("removeDenseLines", List.class); removeDenseLines.setAccessible(true);
        Method splitClusters = svcCls.getDeclaredMethod("splitRingClusters", ArrayList.class); splitClusters.setAccessible(true);
        Method fitEllipse = svcCls.getDeclaredMethod("fitEllipse", List.class); fitEllipse.setAccessible(true);
        Method ellipseGap = svcCls.getDeclaredMethod("ellipseGapDeg", ellCls, List.class); ellipseGap.setAccessible(true);

        Field fA = ellCls.getDeclaredField("a"); fA.setAccessible(true);
        Field fB = ellCls.getDeclaredField("b"); fB.setAccessible(true);
        Field fCx = ellCls.getDeclaredField("cx"); fCx.setAccessible(true);
        Field fCy = ellCls.getDeclaredField("cy"); fCy.setAccessible(true);

        Constructor<?> ikCtor = intrCls.getDeclaredConstructor(double.class, double.class, double.class, double.class); ikCtor.setAccessible(true);
        Object ik = ikCtor.newInstance(234.9139, 235.0493, 320.6430, 251.9530);
        Field fx = intrCls.getDeclaredField("fx"); fx.setAccessible(true);
        Field fy = intrCls.getDeclaredField("fy"); fy.setAccessible(true);
        double focus = 0.5 * (fx.getDouble(ik) + fy.getDouble(ik));

        Constructor<?> tunCtor = tunCls.getDeclaredConstructor(); tunCtor.setAccessible(true);
        Object tun = tunCtor.newInstance();
        Field fMinConf = tunCls.getDeclaredField("minConf"); fMinConf.setAccessible(true);
        Field fRingR = tunCls.getDeclaredField("ringRadius"); fRingR.setAccessible(true);
        Field fDepth = tunCls.getDeclaredField("depthScale"); fDepth.setAccessible(true);
        float minConf = fMinConf.getFloat(tun);
        float ringR = fRingR.getFloat(tun);
        float depthScale = fDepth.getFloat(tun);

        for (String sub : new String[]{"motion4", "motion3"}) {
            File fd = new File(dir, sub + "/frames");
            if (!fd.isDirectory()) continue;
            File[] cams = fd.listFiles((d, n) -> n.startsWith("cam_") && n.endsWith(".y8"));
            if (cams == null || cams.length == 0) continue;
            Arrays.sort(cams);
            int step = Math.max(1, cams.length / 120);
            Hist h = new Hist();
            for (int i = 0; i < cams.length; i += step) {
                byte[] y8 = Files.readAllBytes(cams[i].toPath());
                if (y8.length < W * H) continue;
                if ((Integer) frameMean.invoke(null, y8) > 15) continue;
                List<?> raw = (List<?>) detectSpots.invoke(null, y8, 50);
                if (raw == null) continue;
                List<?> blobs = (List<?>) removeDenseLines.invoke(null, raw);
                ArrayList<Object> pts = new ArrayList<>();
                for (Object b : blobs) {
                    Field fc = b.getClass().getDeclaredField("confidence"); fc.setAccessible(true);
                    if ((Float) fc.get(b) >= minConf) pts.add(b);
                }
                if (pts.size() < 5) { h.tooFew++; continue; }
                List<?> groups = (List<?>) splitClusters.invoke(null, pts);
                for (Object grp : groups) {
                    @SuppressWarnings("unchecked") List<Object> group = (List<Object>) grp;
                    h.groups++;
                    if (group.size() < 5) { h.tooFew++; continue; }
                    // report fitEllipseOnce reason on the full group
                    h.reason(fitOnceReason(group));
                    Object e = fitEllipse.invoke(null, group);
                    if (e == null) { h.fitNull++; continue; }
                    double a = fA.getDouble(e), b = fB.getDouble(e);
                    if (a < 12 || a > 200 || b / a < 0.10) { h.ab++; continue; }
                    double gap = (Double) ellipseGap.invoke(null, e, group);
                    if (gap > 230.0) { h.gap++; continue; }
                    double z = focus * ringR * depthScale / a;
                    if (z < 0.10 || z > 1.1) { h.zbad++; continue; }
                    double cx = fCx.getDouble(e), cy = fCy.getDouble(e);
                    if (cx < -32 || cx > W + 32 || cy < -32 || cy > H + 32) { h.center++; continue; }
                    h.accepted++;
                }
            }
            System.out.printf("[%s] sampled frames=%d  %s%n", sub, cams.length / step, h);
            System.out.printf("   fitEllipseOnce reasons: %s%n", h.onceReason);
        }
    }

    /** Exact replication of the CURRENT fitEllipseOnce gates; returns why it bails. */
    static String fitOnceReason(List<Object> pts) throws Exception {
        double mx = 0, my = 0;
        for (Object bp : pts) { mx += ((Number) mPx.invoke(bp)).doubleValue(); my += ((Number) mPy.invoke(bp)).doubleValue(); }
        mx /= pts.size(); my /= pts.size();
        double ss = 0;
        for (Object bp : pts) {
            double dx = ((Number) mPx.invoke(bp)).doubleValue() - mx, dy = ((Number) mPy.invoke(bp)).doubleValue() - my;
            ss += dx * dx + dy * dy;
        }
        double scale = Math.sqrt(ss / pts.size());
        if (scale < 1e-6) return "degenerate";
        double[][] ata = new double[5][5];
        double[] atb = new double[5];
        for (Object bp : pts) {
            double x = (((Number) mPx.invoke(bp)).doubleValue() - mx) / scale;
            double y = (((Number) mPy.invoke(bp)).doubleValue() - my) / scale;
            double[] row = {x * y, y * y, x, y, 1.0};
            for (int i = 0; i < 5; i++) {
                atb[i] += row[i] * -x * x;
                for (int j = 0; j < 5; j++) ata[i][j] += row[i] * row[j];
            }
        }
        double[] sol = solveLinear5(ata, atb);
        if (sol == null) return "singular";
        double Bn = sol[0], Cn = sol[1], Dn = sol[2], En = sol[3], Fn = sol[4];
        double bq = Bn, cq = Cn;
        double dq = -2 * mx - Bn * my + Dn * scale;
        double eq = -Bn * mx - 2 * Cn * my + En * scale;
        double fq = mx * mx + Bn * mx * my + Cn * my * my - Dn * scale * mx - En * scale * my + Fn * scale * scale;
        double den = 4 * cq - bq * bq;
        if (den <= 1e-12) return "den_nonellipse";
        double cx = (bq * eq - 2 * cq * dq) / den;
        double cy = (bq * dq - 2 * eq) / den;
        double val = cx * cx + bq * cx * cy + cq * cy * cy + dq * cx + eq * cy + fq;
        if (!(val < 0)) return "empty_conic";
        double tr = 1 + cq, det = cq - bq * bq / 4;
        double disc = Math.sqrt(Math.max(0, tr * tr / 4 - det));
        double l1 = tr / 2 + disc, l2 = tr / 2 - disc;
        if (l1 <= 1e-12 || l2 <= 1e-12) return "eigen_leak";
        double a = Math.sqrt(-val / l1), b = Math.sqrt(-val / l2);
        if (a < b) { double t = a; a = b; b = t; }
        if (!(a >= 12 && a <= 220)) return "a_range";
        if (b / a < 0.10) return "b_ratio";
        if (cx < -80 || cx > 720 || cy < -80 || cy > 560) return "center_once";
        double angle = 0.5 * Math.atan2(bq, 1 - cq);
        double c = Math.cos(angle), s = Math.sin(angle);
        double sum = 0;
        for (Object bp : pts) {
            double dx = ((Number) mPx.invoke(bp)).doubleValue() - cx, dy = ((Number) mPy.invoke(bp)).doubleValue() - cy;
            double u = c * dx + s * dy, v = -s * dx + c * dy;
            double f = (u * u) / (a * a) + (v * v) / (b * b) - 1.0;
            double gu = 2.0 * u / (a * a), gv = 2.0 * v / (b * b);
            double gx = c * gu - s * gv, gy = s * gu + c * gv;
            double d = Math.abs(f) / Math.max(1e-9, Math.hypot(gx, gy));
            sum += d * d;
        }
        double rms = Math.sqrt(sum / pts.size());
        if (rms > Math.max(4.0, 0.12 * a)) return "rms";
        return "OK";
    }

    static double[] solveLinear5(double[][] a, double[] b) {
        int n = 5;
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) { System.arraycopy(a[i], 0, m[i], 0, n); m[i][n] = b[i]; }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int row = col + 1; row < n; row++) if (Math.abs(m[row][col]) > Math.abs(m[pivot][col])) pivot = row;
            if (Math.abs(m[pivot][col]) < 1e-12) return null;
            if (pivot != col) { double[] t = m[pivot]; m[pivot] = m[col]; m[col] = t; }
            double inv = 1.0 / m[col][col];
            for (int j = col; j <= n; j++) m[col][j] *= inv;
            for (int row = 0; row < n; row++) { if (row == col) continue; double f = m[row][col]; if (f == 0) continue;
                for (int j = col; j <= n; j++) m[row][j] -= f * m[col][j]; }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = m[i][n];
        return x;
    }
}
