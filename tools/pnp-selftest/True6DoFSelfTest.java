// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * True-6DoF regression test. Drives the REAL Cv10KitTrackingService.readHand() via reflection,
 * injecting fabricated HID reports / PnP poses / IMU samples. No device, no Android runtime.
 *
 * Verifies the fix for the "default no_stock_sdk=1 silently disables real 6DoF" bug:
 *   T1 headSlamEnabled() defaults ON (head SLAM has no NPU dependency), OFF when cv10.head_slam=0.
 *   T2 no SDK/PnP: readHand falls back to HAND_IMU with independent per-hand orientation.
 *   T3 PnP present + per-hand IMU: readHand emits PnP real translation COMBINED with that
 *      hand's IMU orientation — i.e. a genuine 6DoF pose (not the old head-orientation copy).
 *   T4 PnP present but IMU unavailable: falls back to PnP position only (head orientation).
 *   T5 all switches off -> tracked=0 (native would leave the controller grey).
 */
public final class True6DoFSelfTest {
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

    static final long NOW = System.nanoTime();

    /** Build a genuine Cv10KitReport.Hand from a byte-accurate kit HID report. */
    static Cv10KitReport.Hand hand(boolean right, float gx, float gy, float gz) { return hand(right, gx, gy, gz, 1); }
    static Cv10KitReport.Hand hand(boolean right, float gx, float gy, float gz, int accAxis) {
        byte[] report = new byte[128];
        report[0x30] = 0x20;                       // hand-record marker
        int base = right ? 0x55 : 0x31;            // right hand at 0x55, left at 0x31
        // clock ticks (u32 BE at +1): use a fresh large value in ms so deviceNs is sane.
        int ticks = (int)(NOW / 1_000_000L);
        report[base + 1] = (byte)(ticks >>> 24);
        report[base + 2] = (byte)(ticks >>> 16);
        report[base + 3] = (byte)(ticks >>> 8);
        report[base + 4] = (byte) ticks;
        // gyro at +0x0b/0d/0f, s16 LE, scale 0.0021305280 => raw = value/scale
        putS16(report, base + 0x0b, (short)(gx / 0.0021305280f));
        putS16(report, base + 0x0d, (short)(gy / 0.0021305280f));
        putS16(report, base + 0x0f, (short)(gz / 0.0021305280f));
        // acc at +0x05/07/09: choose which body axis is 'up' so alignUp yields distinct
        // initial orientations for the two hands (proves per-hand independence).
        float g = 9.8f / 0.0047884039f;
        putS16(report, base + 0x05, (short)(accAxis == 0 ? g : 0));
        putS16(report, base + 0x07, (short)(accAxis == 1 ? g : 0));
        putS16(report, base + 0x09, (short)(accAxis == 2 ? g : 0));
        return Cv10KitReport.hand(report, right, NOW);
    }
    static void putS16(byte[] b, int off, short v) {
        b[off] = (byte) v; b[off + 1] = (byte)(v >>> 8);
    }

    /** Reflectively create a TimedPose (private static final class). */
    static Object timedPose(long t, Cv10KitReport.HmdPose pose) throws Exception {
        Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$TimedPose");
        var ctor = cls.getDeclaredConstructor(long.class, Cv10KitReport.HmdPose.class);
        ctor.setAccessible(true);
        return ctor.newInstance(t, pose);
    }
    /** Reflectively create a HandInput. */
    static Object handInput(long arrival, Cv10KitReport.Hand data) throws Exception {
        Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$HandInput");
        var ctor = cls.getDeclaredConstructor(long.class, Cv10KitReport.Hand.class);
        ctor.setAccessible(true);
        return ctor.newInstance(arrival, data);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== True-6DoF fix self-test (drives REAL readHand via reflection) ===\n");

        // ---- T1: head SLAM switch ----
        System.out.println("T1 head SLAM switch (libarvr_slam.so has no NPU dependency)");
        Method headSlamEnabled = Cv10KitTrackingService.class.getDeclaredMethod("headSlamEnabled");
        headSlamEnabled.setAccessible(true);
        System.setProperty("cv10.head_slam", "1");
        check("headSlamEnabled default/ON", (boolean) headSlamEnabled.invoke(null));
        System.setProperty("cv10.head_slam", "0");
        check("headSlamEnabled OFF when cv10.head_slam=0", !(boolean) headSlamEnabled.invoke(null));
        System.clearProperty("cv10.head_slam");
        check("headSlamEnabled back to default ON", (boolean) headSlamEnabled.invoke(null));

        // Ensure all feature switches are at their defaults (ON).
        System.setProperty("cv10.no_stock_sdk", "1");
        System.setProperty("cv10.pnp_solver", "1");
        System.setProperty("cv10.hand_imu_orientation", "1");
        System.setProperty("cv10.synthetic_grip", "1");

        // Enable handsRequested(): needs trackingHands=true and trackingWorker!=null.
        setStatic("trackingHands", true);
        Object fakeWorker = new Thread();
        setStatic("trackingWorker", fakeWorker);

        // Fresh hand inputs for both hands.
        Cv10KitReport.Hand lh = hand(false, 0f, 0f, 0f);
        Cv10KitReport.Hand rh = hand(true, 0f, 0f, 0f);
        setStatic("leftInput", handInput(NOW, lh));
        setStatic("rightInput", handInput(NOW, rh));
        // No SDK pose, no PnP yet.
        setStatic("leftPose", null);
        setStatic("rightPose", null);
        setStatic("pnpLeftPose", null);
        setStatic("pnpRightPose", null);
        setStatic("latest", null);

        // ---- T2: HAND_IMU fallback, independent per-hand orientation ----
        System.out.println("\nT2 HAND_IMU fallback with independent per-hand orientation");
        Object leftImu = getStatic("leftHandImu");
        Object rightImu = getStatic("rightHandImu");
        Method integrateHand = leftImu.getClass().getDeclaredMethod("integrate", Cv10KitReport.Hand.class);
        integrateHand.setAccessible(true);
        // Feed DIFFERENT gyro to each hand: left rotates about Y, right about X.
        Cv10KitReport.Hand lhSpin = hand(false, 0f, 2.0f, 0f, 0);
        Cv10KitReport.Hand rhSpin = hand(true, 2.0f, 0f, 0f, 1);
        integrateHand.invoke(leftImu, lhSpin);
        integrateHand.invoke(rightImu, rhSpin);
        // Need a second sample for Mahony to actually integrate (first only aligns up).
        Cv10KitReport.Hand lhSpin2 = hand(false, 0f, 2.0f, 0f, 0);
        Cv10KitReport.Hand rhSpin2 = hand(true, 2.0f, 0f, 0f, 1);
        integrateHand.invoke(leftImu, lhSpin2);
        integrateHand.invoke(rightImu, rhSpin2);
        setStatic("leftImuNs", NOW);
        setStatic("rightImuNs", NOW);

        float[] outL = new float[10], outR = new float[10];
        long[] tsL = new long[1], tsR = new long[1];
        long tL = Cv10KitTrackingService.readHand(false, outL, tsL);
        long tR = Cv10KitTrackingService.readHand(true, outR, tsR);
        check("readHand L tracked (out[4]=1)", tL > 0 && outL[4] == 1f);
        check("readHand R tracked (out[4]=1)", tR > 0 && outR[4] == 1f);
        // Normalized quaternion?
        float nL = outL[0]*outL[0]+outL[1]*outL[1]+outL[2]*outL[2]+outL[3]*outL[3];
        float nR = outR[0]*outR[0]+outR[1]*outR[1]+outR[2]*outR[2]+outR[3]*outR[3];
        check("L quaternion unit norm", Math.abs(nL - 1f) < 1e-3f);
        check("R quaternion unit norm", Math.abs(nR - 1f) < 1e-3f);
        // Different rotations => different orientations.
        float dot = outL[0]*outR[0]+outL[1]*outR[1]+outL[2]*outR[2]+outL[3]*outR[3];
        check("L/R orientations independent (|dot|<0.999)", Math.abs(dot) < 0.999f);

        // ---- T3: PnP translation + per-hand IMU orientation = true 6DoF ----
        System.out.println("\nT3 PnP real translation combined with per-hand IMU rotation (TRUE 6DoF)");
        // PnP pose with a distinct real translation (0.12, -0.45, -0.33) and a DIFFERENT
        // (head-ish) orientation, so we can prove readHand picked the IMU orientation instead.
        Cv10KitReport.HmdPose pnpPose = Cv10KitReport.HmdPose.synthetic(
                0.12f, -0.45f, -0.33f, new float[]{0f, 0f, 0f, 1f});
        setStatic("pnpLeftPose", timedPose(NOW, pnpPose));
        // capture current IMU quat for left
        Method qx = leftImu.getClass().getDeclaredMethod("qx");
        Method qy = leftImu.getClass().getDeclaredMethod("qy");
        Method qz = leftImu.getClass().getDeclaredMethod("qz");
        Method qw = leftImu.getClass().getDeclaredMethod("qw");
        qx.setAccessible(true); qy.setAccessible(true); qz.setAccessible(true); qw.setAccessible(true);
        float iqx = (float) qx.invoke(leftImu), iqy = (float) qy.invoke(leftImu);
        float iqz = (float) qz.invoke(leftImu), iqw = (float) qw.invoke(leftImu);

        float[] outP = new float[10];
        long[] tsP = new long[1];
        long tP = Cv10KitTrackingService.readHand(false, outP, tsP);
        check("PnP path tracked", tP > 0 && outP[4] == 1f);
        near("PnP real translation X -> out[7]", outP[7], 0.12f, 1e-4f);
        near("PnP real translation Y -> out[8]", outP[8], -0.45f, 1e-4f);
        near("PnP real translation Z -> out[9]", outP[9], -0.33f, 1e-4f);
        // Orientation MUST be the per-hand IMU (not the PnP head orientation {0,0,0,1}).
        near("orientation qx = LEFT IMU qx", outP[0], iqx, 1e-5f);
        near("orientation qy = LEFT IMU qy", outP[1], iqy, 1e-5f);
        near("orientation qz = LEFT IMU qz", outP[2], iqz, 1e-5f);
        near("orientation qw = LEFT IMU qw", outP[3], iqw, 1e-5f);

        // ---- T4: PnP present but IMU stale -> position only ----
        System.out.println("\nT4 PnP position retained when per-hand IMU is stale");
        setStatic("leftImuNs", 0L);
        float[] outNoImu = new float[10];
        long t4 = Cv10KitTrackingService.readHand(false, outNoImu, new long[1]);
        check("still tracked from PnP alone", t4 > 0 && outNoImu[4] == 1f);
        near("PnP translation preserved", outNoImu[7], 0.12f, 1e-4f);
        near("orientation falls back to PnP head {0,0,0,1}", outNoImu[3], 1f, 1e-4f);
        setStatic("leftImuNs", NOW);

        // ---- T5: all fallbacks off -> untracked ----
        System.out.println("\nT5 every fallback disabled -> tracked=0 (native leaves controller grey)");
        setStatic("pnpLeftPose", null);
        System.setProperty("cv10.hand_imu_orientation", "0");
        System.setProperty("cv10.synthetic_grip", "0");
        // Need fresh input still; clear left IMU ns too.
        setStatic("leftImuNs", 0L);
        float[] outOff = new float[10];
        long t5 = Cv10KitTrackingService.readHand(false, outOff, new long[1]);
        check("tracked=0 when all fallbacks disabled", outOff[4] == 0f);
        System.setProperty("cv10.hand_imu_orientation", "1");
        System.setProperty("cv10.synthetic_grip", "1");

        System.out.println("\n=== RESULT: passed=" + passed + " failed=" + failed + " ===");
        if (failed > 0) System.exit(1);
    }
}
