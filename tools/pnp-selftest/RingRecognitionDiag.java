// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

/**
 * DIAGNOSTIC: measures 6DoF LED-ring recognition on REAL CV10 frames (motion3/motion4).
 * Drives the REAL Cv10KitBlobDetector.detectSpots + Cv10KitTrackingService.findEllipseRings /
 * findSpotRings via reflection, so the numbers reflect the shipped recogniser, not a copy.
 *
 * Usage (needs the Android stub classes on the classpath, same CORE set as CameraDriftEndToEnd):
 *   java -cp <classes> org.freedesktop.monado.openxr_runtime.RingRecognitionDiag <captureDir>
 */
public final class RingRecognitionDiag {
    static final int W = 640, H = 480;

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "captures/6dof-20261206";
        Class<?> blobCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitBlobDetector$Blob");
        Class<?> detCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitBlobDetector");
        Class<?> svcCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService");
        Class<?> pnpCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitPnp");
        Class<?> tunCls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$Tunables");

        Method detectSpots = detCls.getDeclaredMethod("detectSpots", byte[].class, int.class);
        detectSpots.setAccessible(true);
        Method frameMean = svcCls.getDeclaredMethod("frameMean", byte[].class);
        frameMean.setAccessible(true);
        Method removeDenseLines = svcCls.getDeclaredMethod("removeDenseLines", List.class);
        removeDenseLines.setAccessible(true);
        Method findEllipse = svcCls.getDeclaredMethod("findEllipseRings", List.class, pnpCls.getDeclaredClasses()[0], tunCls);
        findEllipse.setAccessible(true);
        Method findSpot = svcCls.getDeclaredMethod("findSpotRings", List.class, pnpCls.getDeclaredClasses()[0], tunCls);
        findSpot.setAccessible(true);

        // Intrinsics from calibration.txt: cam0_k = fx fy cx cy
        Constructor<?> ikCtor = pnpCls.getDeclaredClasses()[0].getDeclaredConstructor(double.class, double.class, double.class, double.class);
        ikCtor.setAccessible(true);
        Object ik = ikCtor.newInstance(234.9139, 235.0493, 320.6430, 251.9530);

        Constructor<?> tunCtor = tunCls.getDeclaredConstructor();
        tunCtor.setAccessible(true);
        Object tun = tunCtor.newInstance();
        Field minConf = tunCls.getDeclaredField("minConf"); minConf.setAccessible(true);
        Field maxBlobs = null;
        try { maxBlobs = svcCls.getDeclaredField("MAX_SPOT_BLOBS"); maxBlobs.setAccessible(true); } catch (Exception ignore) {}

        for (String sub : new String[]{"motion4", "motion3"}) {
            File fd = new File(dir, sub + "/frames");
            if (!fd.isDirectory()) continue;
            File[] cams = fd.listFiles((d, n) -> n.startsWith("cam_") && n.endsWith(".y8"));
            if (cams == null || cams.length == 0) continue;
            Arrays.sort(cams);
            // sample up to 80 frames evenly
            int step = Math.max(1, cams.length / 80);
            int ledFrames = 0, blobsSum = 0, spotsHigh = 0;
            int ellipse0 = 0, ellipse1 = 0, ellipse2 = 0;
            int spot0 = 0, spot1 = 0;
            for (int i = 0; i < cams.length; i += step) {
                byte[] y8 = Files.readAllBytes(cams[i].toPath());
                if (y8.length < W * H) continue;
                int mean = (Integer) frameMean.invoke(null, y8);
                if (mean > 15) continue; // not an LED (short-exposure) frame
                @SuppressWarnings("unchecked")
                List<?> raw = (List<?>) detectSpots.invoke(null, y8, 50);
                if (raw == null) continue;
                @SuppressWarnings("unchecked")
                List<?> blobs = (List<?>) removeDenseLines.invoke(null, raw);
                ledFrames++; blobsSum += blobs.size();
                if (blobs.size() > 56) spotsHigh++;
                try {
                    @SuppressWarnings("unchecked")
                    List<?> e = (List<?>) findEllipse.invoke(null, blobs, ik, tun);
                    if (e.size() == 0) ellipse0++; else if (e.size() == 1) ellipse1++; else ellipse2++;
                    @SuppressWarnings("unchecked")
                    List<?> s = (List<?>) findSpot.invoke(null, blobs, ik, tun);
                    if (s.size() == 0) spot0++; else if (s.size() == 1) spot1++;
                } catch (Throwable t) {
                    System.out.println("  reflect invoke err: " + t);
                    break;
                }
            }
            System.out.printf("[%s] LEDframes=%d avgBlobs=%.1f blobs>56=%d%n",
                    sub, ledFrames, (double) blobsSum / Math.max(1, ledFrames), spotsHigh);
            System.out.printf("   ellipse fixes: 0 rings=%d  1 ring=%d  >=2 rings=%d%n",
                    ellipse0, ellipse1, ellipse2);
            System.out.printf("   circle-RANSAC: 0 rings=%d  1 ring=%d%n", spot0, spot1);
        }
    }
}
