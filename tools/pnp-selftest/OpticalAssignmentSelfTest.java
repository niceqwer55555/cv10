// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * JVM self-test for the absolute optical hand path in Cv10KitTrackingService.
 *
 * <p>Feeds SYNTHETIC LED-ring pixel blobs into the REAL measureOpticalHands() / readHand() and
 * checks the regressions reported from the device, without a phone, camera, HID or OpenXR:
 *
 *   T1 bodyToHeadFromTbc keeps the head "up" row on camera +Y (a lifted controller must not
 *      move down; the old -Y row flipped the published vertical twice).
 *   T2 cameraToWorld maps an image point below the optical axis to negative world Y.
 *   T3 moving a ring up in the image raises the published world Y.
 *   T4 one visible ring keeps ONE owner across frames (no left/right hand theft).
 *   T5 the controller without a ring never becomes optically tracked while the ring moves
 *      a little (it must not follow the other hand).
 *   T6 an untracked hand stays at its world anchor when the head turns 90 degrees (moving one
 *      hand must not drag the other through the new head-anchored grip).
 *   T7 a resting ring with 1 px detector noise does not drift (<2 cm) and its locked depth
 *      stays flat (<1 cm).
 *   T8 two rings are assigned left/right by their side of the head frame.
 *
 * Build/run (see tools/pnp-selftest/run-optical-test.ps1):
 *   javac -cp <app-classes>;<android.jar>;<tflite>;<log-stub> -d <out> \
 *       <SRC>/Cv10KitTrackingService.java tools/pnp-selftest/OpticalAssignmentSelfTest.java
 *   java -cp <out>;<app-classes>;<tflite>;<log-stub>;<android.jar> \
 *       org.freedesktop.monado.openxr_runtime.OpticalAssignmentSelfTest
 */
public final class OpticalAssignmentSelfTest {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        System.out.printf("  [%s] %s%n", ok ? "PASS" : "FAIL", name);
        if (ok) passed++; else failed++;
    }

    static void near(String name, float got, float want, float tol) {
        check(name + " (got=" + String.format("%.4f", got) + " want=" + String.format("%.4f", want) + ")",
                Math.abs(got - want) <= tol);
    }

    static void setStatic(String name, Object value) throws Exception {
        Field f = Cv10KitTrackingService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    static Object getStatic(String name) throws Exception {
        Field f = Cv10KitTrackingService.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = target.getClass().getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    // ---- synthetic blobs --------------------------------------------------

    static final float FX = 235f, FY = 235f, CX = 320f, CY = 240f;
    static final double RING_RADIUS = 0.049; // metres, same default as the runtime

    /** One detector blob at an exact raw-image pixel (the refined ux/uy is what PnP uses). */
    static Cv10KitBlobDetector.Blob blob(float u, float v) {
        Cv10KitBlobDetector.Blob b = new Cv10KitBlobDetector.Blob(1.0f, 0, 0);
        b.ux = u;
        b.uy = v;
        return b;
    }

    /** A ring of {@code n} LEDs with pixel centre (u,v) and pixel radius r. */
    static List<Cv10KitBlobDetector.Blob> ring(float u, float v, float r, int n) {
        List<Cv10KitBlobDetector.Blob> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            double a = 2 * Math.PI * i / n;
            out.add(blob((float) (u + r * Math.cos(a)), (float) (v + r * Math.sin(a))));
        }
        return out;
    }

    /** Feed one camera0 spot frame (camera1 empty, stereo disabled). */
    static void feed(List<Cv10KitBlobDetector.Blob> blobs, long atNs) throws Exception {
        Method m = Cv10KitTrackingService.class.getDeclaredMethod(
                "measureOpticalHands", List.class, List.class, long.class, boolean.class);
        m.setAccessible(true);
        m.invoke(null, blobs, null, atNs, true);
    }

    static Object track(boolean right) throws Exception {
        return getStatic(right ? "rightOptical" : "leftOptical");
    }

    static float[] trackPos(boolean right, long now) throws Exception {
        return (float[]) call(track(right), "position", new Class<?>[] {long.class}, now);
    }

    static boolean trackValid(boolean right, long now) throws Exception {
        return (boolean) call(track(right), "valid", new Class<?>[] {long.class}, now);
    }

    static void resetTracks() throws Exception {
        for (String name : new String[] {"leftOptical", "rightOptical"}) {
            Object t = getStatic(name);
            call(t, "reset", new Class<?>[0]);
            call(t, "resetDepth", new Class<?>[0]);
        }
        setStatic("ringOwner", -1);
        setStatic("ringOwnerU", 0f);
        setStatic("ringOwnerV", 0f);
        setStatic("ringOwnerNs", 0L);
        setStatic("opticalBaseLeft", null);
        setStatic("opticalBaseRight", null);
        setStatic("publishedPosLeft", null);
        setStatic("publishedPosRight", null);
        setStatic("gripAnchorLeft", null);
        setStatic("gripAnchorRight", null);
    }

    static Object timedPose(long t, Cv10KitReport.HmdPose pose) throws Exception {
        Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$TimedPose");
        Constructor<?> ctor = cls.getDeclaredConstructor(long.class, Cv10KitReport.HmdPose.class);
        ctor.setAccessible(true);
        return ctor.newInstance(t, pose);
    }

    static Object handInput(long arrival, Cv10KitReport.Hand data) throws Exception {
        Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$HandInput");
        Constructor<?> ctor = cls.getDeclaredConstructor(long.class, Cv10KitReport.Hand.class);
        ctor.setAccessible(true);
        return ctor.newInstance(arrival, data);
    }

    /** Byte-accurate fake kit hand report with a non-zero accelerometer (hasSignal). */
    static Cv10KitReport.Hand fakeHand(boolean right) {
        byte[] report = new byte[128];
        report[0x30] = 0x20;
        int base = right ? 0x55 : 0x31;
        long now = System.nanoTime();
        int ticks = (int) (now / 1_000_000L);
        report[base + 1] = (byte) (ticks >>> 24);
        report[base + 2] = (byte) (ticks >>> 16);
        report[base + 3] = (byte) (ticks >>> 8);
        report[base + 4] = (byte) ticks;
        // Accelerometer body axis pointing "up", small gyro; scale from Cv10KitReport.
        putS16(report, base + 0x05, (short) (9.8f / 0.0047884039f));
        return Cv10KitReport.hand(report, right, now);
    }

    static void putS16(byte[] b, int off, short v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
    }

    static void setHead(float qx, float qy, float qz, float qw) throws Exception {
        long now = System.nanoTime();
        setStatic("latest", timedPose(now, Cv10KitReport.HmdPose.synthetic(
                0f, 0f, 0f, new float[] {qx, qy, qz, qw})));
    }

    static void init() throws Exception {
        long now = System.nanoTime();
        setStatic("trackingHands", true);
        setStatic("trackingWorker", new Thread());
        setStatic("leftInput", handInput(now, null));
        setStatic("rightInput", handInput(now, null));
        setStatic("leftPose", null);
        setStatic("rightPose", null);
        setStatic("pnpLeftPose", null);
        setStatic("pnpRightPose", null);
        setStatic("leftImuNs", 0L);
        setStatic("rightImuNs", 0L);
        setHead(0f, 0f, 0f, 1f);
        setStatic("pnpIntrinsics", new Cv10KitPnp.Intrinsics(FX, FY, CX, CY));
        // REAL per-unit Tbc from the device (CV10_CALIB). With an identity Tbc the synthetic
        // image axes happen to line up with the head axes, which hid the fact that this kit's
        // camera is mounted upside down and yawed ~40 deg: feed the real calibration so the
        // vertical/left-right signs are tested exactly as on the phone.
        double[] tbc = {0.6256, 0.7558, -0.1159, 0.1545, 0.0037, -0.0798, 0.0013};
        setStatic("cameraToBodyQ", new double[] {tbc[0], tbc[1], tbc[2], tbc[3]});
        setStatic("cameraToBodyT", new double[] {tbc[4], tbc[5], tbc[6]});
        setStatic("bodyToHeadR", Cv10KitTrackingService.bodyToHeadFromTbc(tbc));
        resetTracks();
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== CV10 optical assignment / vertical self-test (synthetic blobs) ===\n");
        init();

        // ---- T1: Tbc -> head axis sign -----------------------------------
        System.out.println("T1 bodyToHeadFromTbc keeps camera +Y as head up");
        double[][] r = Cv10KitTrackingService.bodyToHeadFromTbc(new double[] {0, 0, 0, 1, 0, 0, 0});
        check("head up row = camera +Y (r[1][1]=+1)", r[1][1] > 0.99);
        check("head right row = camera +X", r[0][0] > 0.99);
        check("head forward row = -camera Z", r[2][2] < -0.99);

        // ---- T2: camera -> world vertical --------------------------------
        System.out.println("\nT2 cameraToWorld vertical direction (camera mounted flipped)");
        Method c2w = Cv10KitTrackingService.class.getDeclaredMethod(
                "cameraToWorld", float[].class, float.class, float.class, float.class);
        c2w.setAccessible(true);
        float[] head = {0, 0, 0, 0, 0, 0, 1};
        float[] imageDown = (float[]) c2w.invoke(null, head, 0f, 0.1f, 0.3f);
        float[] imageUp = (float[]) c2w.invoke(null, head, 0f, -0.1f, 0.3f);
        check("image +Y (down) maps to world up", imageDown[1] > imageUp[1] + 0.05f);
        check("image -Y (up) maps to world down", imageUp[1] < imageDown[1] - 0.05f);

        // ---- T3: lift the ring -> world Y rises --------------------------
        System.out.println("\nT3 lifting a ring raises the published Y (no double flip)");
        resetTracks();
        long t0 = System.nanoTime();
        feed(ring(320, 240, 70, 8), t0);
        feed(ring(320, 240, 70, 8), t0 + 100_000_000L);   // second fix acquires
        float[] p0 = trackPos(false, t0 + 100_000_000L);
        long t1 = t0 + 300_000_000L;
        setHead(0f, 0f, 0f, 1f);
        // The locator image is vertically inverted relative to the head frame (a controller
        // below the eyes appears at the TOP of the Y8 plane), so moving the ring DOWN in the
        // image must raise the published world Y.
        feed(ring(320, 340, 70, 8), t1);
        float[] p1 = trackPos(false, t1);
        check("ring moved down in the image", p1[1] - p0[1] > 0.05f);
        check("vertical change dominates horizontal",
                Math.abs(p1[1] - p0[1]) > Math.abs(p1[0] - p0[0]));

        // ---- T4: one ring keeps one owner --------------------------------
        System.out.println("\nT4 a single visible ring keeps ONE owning hand");
        resetTracks();
        long t = System.nanoTime();
        for (int i = 0; i < 8; i++) {
            setHead(0f, 0f, 0f, 1f);
            feed(ring(320 + i * 5, 240, 70, 8), t + i * 60_000_000L);
        }
        int owner = (int) getStatic("ringOwner");
        boolean leftValid = trackValid(false, t + 8 * 60_000_000L);
        boolean rightValid = trackValid(true, t + 8 * 60_000_000L);
        check("owner is a real hand (0/1)", owner == 0 || owner == 1);
        check("only the owner's track is valid", leftValid != rightValid);

        // ---- T5: the other hand never follows ----------------------------
        System.out.println("\nT5 a small ring move never wakes the other hand");
        resetTracks();
        t = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            setHead(0f, 0f, 0f, 1f);
            feed(ring(190 + i * 4, 240, 70, 8), t + i * 60_000_000L);
        }
        owner = (int) getStatic("ringOwner");
        boolean otherValid = owner == 0 ? trackValid(true, t + 600_000_000L)
                                        : trackValid(false, t + 600_000_000L);
        check("ring moving 4 px/frame keeps one owner", owner == 0);
        check("other hand stays untracked", !otherValid);

        // ---- T6: untracked hand does not follow a head turn --------------
        System.out.println("\nT6 untracked hand stays put when the head turns 90 deg");
        resetTracks();
        long now = System.nanoTime();
        Cv10KitReport.Hand fake = fakeHand(false);
        setStatic("leftInput", handInput(now, fake));
        Object leftImu = getStatic("leftHandImu");
        Method integrate = leftImu.getClass().getDeclaredMethod("integrate", Cv10KitReport.Hand.class);
        integrate.setAccessible(true);
        integrate.invoke(leftImu, fake);
        integrate.invoke(leftImu, fakeHand(false));
        setStatic("leftImuNs", System.nanoTime());
        setHead(0f, 0f, 0f, 1f);
        float[] out1 = new float[10];
        Cv10KitTrackingService.readHand(false, out1, new long[1]);
        float yaw = (float) Math.toRadians(90);
        setHead(0f, (float) Math.sin(yaw / 2), 0f, (float) Math.cos(yaw / 2));
        float[] out2 = new float[10];
        Cv10KitTrackingService.readHand(false, out2, new long[1]);
        float dx = out2[7] - out1[7], dy = out2[8] - out1[8], dz = out2[9] - out1[9];
        float moved = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        check("position moved < 5 cm on a 90 deg head turn (moved="
                + String.format("%.3f", moved) + ")", moved < 0.05f);

        // ---- T7: resting ring does not drift -----------------------------
        System.out.println("\nT7 resting ring with 1 px noise does not drift");
        resetTracks();
        t = System.nanoTime();
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        float minZ = Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i < 40; i++) {
            setHead(0f, 0f, 0f, 1f);
            float u = 320 + (i % 3 - 1);
            float v = 240 + ((i * 7) % 3 - 1);
            float radius = 70 + (i % 3 - 1);
            long at = t + i * 40_000_000L;
            feed(ring(u, v, radius, 8), at);
            if (i >= 8) {
                float[] p = trackPos(false, at);
                minX = Math.min(minX, p[0]); maxX = Math.max(maxX, p[0]);
                minY = Math.min(minY, p[1]); maxY = Math.max(maxY, p[1]);
                minZ = Math.min(minZ, p[2]); maxZ = Math.max(maxZ, p[2]);
            }
        }
        float rangeX = maxX - minX, rangeY = maxY - minY, rangeZ = maxZ - minZ;
        check("X spread < 2 cm (got " + String.format("%.3f", rangeX) + " m)", rangeX < 0.02f);
        check("Y spread < 2 cm (got " + String.format("%.3f", rangeY) + " m)", rangeY < 0.02f);
        check("locked depth spread < 1 cm (got " + String.format("%.3f", rangeZ) + " m)", rangeZ < 0.01f);

        // ---- T8: two rings -> left/right by side -------------------------
        System.out.println("\nT8 two rings are assigned by their side of the head frame");
        resetTracks();
        t = System.nanoTime();
        List<Cv10KitBlobDetector.Blob> both = new ArrayList<>();
        both.addAll(ring(200, 240, 70, 8));
        both.addAll(ring(440, 240, 70, 8));
        for (int i = 0; i < 2; i++) {
            setHead(0f, 0f, 0f, 1f);
            feed(both, t + i * 60_000_000L);
        }
        float[] lp = trackPos(false, t + 120_000_000L);
        float[] rp = trackPos(true, t + 120_000_000L);
        check("left-side ring is left of the right-side ring", lp[0] < rp[0] - 0.05f);
        check("both hands stay 10+ cm apart",
                Math.abs(lp[0] - rp[0]) > 0.10f);

        // ---- T9: smooth lateral motion follows the ring ------------------
        System.out.println("\nT9 a ring swept sideways moves the published hand smoothly");
        resetTracks();
        t = System.nanoTime();
        float[] start = null, end = null;
        for (int i = 0; i < 12; i++) {
            setHead(0f, 0f, 0f, 1f);
            feed(ring(200 + i * 10, 240, 70, 8), t + i * 70_000_000L);
            if (i == 2) start = trackPos(false, t + i * 70_000_000L);
            if (i == 11) end = trackPos(false, t + i * 70_000_000L);
        }
        float sweepX = end[0] - start[0], sweepY = end[1] - start[1];
        float sweep = (float) Math.hypot(sweepX, sweepY);
        check("sweep moved 4-15 cm (got " + String.format("%.3f", sweep) + " m)",
                sweep > 0.04f && sweep < 0.15f);
        check("sweep direction follows the image (dx=" + String.format("%.3f", sweepX) + ")",
                sweepX > 0.03f);

        // ---- T10: vertical motion follows the ring -----------------------
        System.out.println("\nT10 a ring swept vertically moves the published hand");
        resetTracks();
        t = System.nanoTime();
        float[] v0 = null, v1 = null;
        for (int i = 0; i < 12; i++) {
            setHead(0f, 0f, 0f, 1f);
            feed(ring(320, 240 + i * 10, 70, 8), t + i * 70_000_000L);
            if (i == 2) v0 = trackPos(false, t + i * 70_000_000L);
            if (i == 11) v1 = trackPos(false, t + i * 70_000_000L);
        }
        check("vertical sweep moved > 4 cm (got "
                + String.format("%.3f", v1[1] - v0[1]) + ")", v1[1] - v0[1] > 0.04f);

        // ---- T11: sparse fixes cannot re-seed the depth ------------------
        System.out.println("\nT11 sparse fixes at other depths keep the locked depth");
        resetTracks();
        t = System.nanoTime();
        feed(ring(320, 240, 70, 8), t);
        feed(ring(320, 240, 70, 8), t + 100_000_000L);
        float[] base = trackPos(false, t + 100_000_000L);
        feed(ring(320, 240, 50, 8), t + 2_100_000_000L);   // 23 cm if re-seeded
        float[] sparse1 = trackPos(false, t + 2_100_000_000L);
        feed(ring(320, 240, 90, 8), t + 4_100_000_000L);   // 13 cm if re-seeded
        float[] sparse2 = trackPos(false, t + 4_100_000_000L);
        check("2.1 s fix did not move the depth (z="
                + String.format("%.3f", sparse1[2]) + ")",
                Math.abs(sparse1[2] - base[2]) < 0.01f);
        check("4.1 s fix did not move the depth (z="
                + String.format("%.3f", sparse2[2]) + ")",
                Math.abs(sparse2[2] - base[2]) < 0.01f);

        System.out.println("\n=== RESULT: passed=" + passed + " failed=" + failed + " ===");
        if (failed > 0) System.exit(1);
    }

    private OpticalAssignmentSelfTest() {}
}
