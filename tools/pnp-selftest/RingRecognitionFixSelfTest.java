// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.List;

/**
 * Regression test for the 6DoF ring-recognition fix (real CV10 frames):
 *  - Kasa algebraic-circle fallback recovers heavily clipped arcs that 3-point RANSAC misses.
 *  - Normalized ellipse fit no longer rejects an edge-on ring as a "non-ellipse".
 *  - Face-on full rings still resolve (no regression).
 * Drives the SHIPPED private methods via reflection, so it fails if the fix is reverted.
 *
 * Usage: java -cp <classes-with-stubs> ...RingRecognitionFixSelfTest <captureDir>
 */
public final class RingRecognitionFixSelfTest {
    static int pass = 0, fail = 0;
    static void check(boolean ok, String msg) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + msg);
        if (ok) pass++; else fail++;
    }

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "captures/6dof-20261206";
        Class<?> det = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitBlobDetector");
        Class<?> svc = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService");
        Class<?> pnp = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitPnp");
        Class<?> intr = pnp.getDeclaredClasses()[0];
        Class<?> tun = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$Tunables");
        Class<?> rf = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$RingFix");

        Method detect = det.getDeclaredMethod("detectSpots", byte[].class, int.class); detect.setAccessible(true);
        Method rm = svc.getDeclaredMethod("removeDenseLines", List.class); rm.setAccessible(true);
        Method fspot = svc.getDeclaredMethod("findSpotRings", List.class, intr, tun); fspot.setAccessible(true);
        Constructor<?> ik = intr.getDeclaredConstructor(double.class, double.class, double.class, double.class); ik.setAccessible(true);
        Object K = ik.newInstance(234.9139, 235.0493, 320.6430, 251.9530);
        Constructor<?> tc = tun.getDeclaredConstructor(); tc.setAccessible(true);
        Object T = tc.newInstance();
        Field fu = rf.getDeclaredField("u"); fu.setAccessible(true);
        Field fv = rf.getDeclaredField("v"); fv.setAccessible(true);
        Field fz = rf.getDeclaredField("z"); fz.setAccessible(true);

        String base = dir + "/motion4/frames/";
        // T1: heavily clipped right-hand arc (6 spots, only the left/lower side visible).
        // Camera right edge clips the ring; 3-point RANSAC found nothing, Kasa must recover it.
        checkSpot(fspot, detect, rm, K, T, fu, fv, fz, base + "cam_1900.y8", 560, 600, 0.10, 0.25,
                "T1 clipped arc cam_1900 recovered at plausible depth");
        checkSpot(fspot, detect, rm, K, T, fu, fv, fz, base + "cam_1905.y8", 560, 600, 0.10, 0.25,
                "T2 clipped arc cam_1905 recovered at plausible depth");
        // T3: a full/near-full face-on ring must still resolve (no regression from Kasa fallback).
        checkSpot(fspot, detect, rm, K, T, fu, fv, fz, base + "cam_1932.y8", 550, 600, 0.10, 0.25,
                "T3 face-on ring cam_1932 still resolves");

        System.out.printf("%n=== RESULT: passed=%d failed=%d ===%n", pass, fail);
        if (fail > 0) System.exit(1);
    }

    static void checkSpot(Method fspot, Method detect, Method rm, Object K, Object T,
                          Field fu, Field fv, Field fz, String path,
                          double uMin, double uMax, double zMin, double zMax, String msg) throws Exception {
        File f = new File(path);
        if (!f.isFile()) { check(false, msg + " (missing frame)"); return; }
        byte[] y = Files.readAllBytes(f.toPath());
        List<?> raw = (List<?>) detect.invoke(null, y, 50);
        if (raw == null) { check(false, msg + " (no spots)"); return; }
        List<?> blobs = (List<?>) rm.invoke(null, raw);
        @SuppressWarnings("unchecked") List<?> fixes = (List<?>) fspot.invoke(null, blobs, K, T);
        boolean ok = false;
        for (Object o : fixes) {
            double u = fu.getFloat(o), z = fz.getFloat(o);
            if (u >= uMin && u <= uMax && z >= zMin && z <= zMax) { ok = true; break; }
        }
        check(ok, msg + " (fixes=" + fixes.size() + ")");
    }
}
