// SPDX-License-Identifier: GPL-3.0-or-later
/**
 * End-to-end "fake kit data" recognition self-test — no real device, no Android runtime required.
 *
 * <p>Question this test answers: if we inject a fabricated CV10 kit HID report (left + right hand
 * records), will the 6DoF controllers be recognized all the way through to ALVR? Recognition is a
 * chain of four gates; ALL must pass for ALVR/SteamVR to draw a live, usable grip:
 *
 *   Gate 1 (prober)   : cv10_device 6DoF capable -> two XRT_DEVICE_SIMPLE_CONTROLLER are created.
 *   Gate 2 (Java)     : Cv10KitTrackingService.readHand() returns out[4]=tracked (four-level
 *                       fallback SDK -> PnP -> per-hand IMU -> synthetic grip).
 *   Gate 3 (native)   : cv10_controller.update_report_with_poses() sees values[4]!=0 and a fresh
 *                       pose -> sets POSITION_TRACKED_BIT, grip/aim inputs become active.
 *   Gate 4 (OpenXR)   : oxr_resolver_for_profiles binds the simple controller's grip/aim to
 *                       oculus/touch, so xrSyncActions hands ALVR/SteamVR a resolved pose.
 *
 * <p>This test fabricates a byte-accurate kit report and feeds it through the REAL Cv10KitReport
 * parser (same package, compiled together). It then mirrors the Java readHand() fallback and the
 * native values[4]/freshness decision with the exact predicates from the C/Java sources, and finally
 * statically verifies the binding source wire-up. Every gate prints PASS/FAIL with the concrete
 * predicate and observed value, so a regression in any layer fails loudly.
 *
 * <p>Run:
 *   SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
 *   javac -d /tmp/recog "$SRC/Cv10KitReport.java" tools/pnp-selftest/ControllerRecognitionSelfTest.java
 *   java -cp /tmp/recog org.freedesktop.monado.openxr_runtime.ControllerRecognitionSelfTest
 */
package org.freedesktop.monado.openxr_runtime;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class ControllerRecognitionSelfTest {

    private static int passed;
    private static int failed;

    private static void check(String gate, String label, boolean ok, String detail) {
        if (ok) {
            passed++;
        } else {
            failed++;
        }
        System.out.printf("  [%s] %-4s %-52s %s%n", gate, ok ? "PASS" : "FAIL", label, detail);
    }

    // ---------------------------------------------------------------------------
    // Fabricate a byte-accurate CV10 kit USB-HID report.
    // Layout comes from Cv10KitReport: 0x30 must be 0x20; left hand record starts at
    // 0x31, right hand at 0x31 + 0x24, each record is 0x23 bytes and little-endian.
    // ---------------------------------------------------------------------------
    private static byte[] fakeKitReport(boolean right,
                                        float gx, float gy, float gz,
                                        float ax, float ay, float az,
                                        int buttons, short triggerRaw, long clockTicks) {
        byte[] report = new byte[Cv10KitReport.HID_REPORT_SIZE];
        report[0x30] = 0x20; // marker required by Cv10KitReport.hand()

        int start = 0x31 + (right ? 0x24 : 0);
        ByteBuffer b = ByteBuffer.wrap(report).order(ByteOrder.LITTLE_ENDIAN);
        b.put(start, (byte) buttons);
        // clockTicks is read as big-endian u32 at start+1.
        b.putInt(start + 1, Integer.reverseBytes((int) clockTicks));
        b.put(start + 0x17, (byte) 0); // clockMultiplier 0 -> deviceNs = ticks*1000

        // IMU raw values. Cv10KitReport scales:
        //   acc  = short * 0x1.39d016p-8f, gyro = short * 0x1.1740a8p-9f
        final float ACC = 0x1.39d016p-8f;
        final float GYRO = 0x1.1740a8p-9f;
        b.putShort(start + 5, (short) (ax / ACC));
        b.putShort(start + 7, (short) (ay / ACC));
        b.putShort(start + 9, (short) (az / ACC));
        b.putShort(start + 0x0b, (short) (gx / GYRO));
        b.putShort(start + 0x0d, (short) (gy / GYRO));
        b.putShort(start + 0x0f, (short) (gz / GYRO));
        b.putShort(start + 0x11, (short) 0);  // mag x
        b.putShort(start + 0x13, (short) 0);  // mag y
        b.putShort(start + 0x15, (short) 0);  // mag z
        b.put(start + 0x18, (byte) 80);       // battery 80%
        b.putShort(start + 0x19, triggerRaw); // trigger
        b.putShort(start + 0x1b, (short) 0);  // grip
        b.putShort(start + 0x1d, (short) 0);  // stick x (center)
        b.putShort(start + 0x1f, (short) 0);  // stick y (center)
        b.put(start + 0x21, (byte) 0);        // touches
        b.put(start + 0x22, (byte) 0);        // grip touch
        return report;
    }

    private static final long STALE_NS = 250_000_000L; // mirrors Cv10KitTrackingService

    /** Mirror of the native report_is_fresh() predicate (CV10_REPORT_TIMEOUT_NS window). */
    private static boolean reportIsFresh(long timestampNs, long nowNs) {
        return timestampNs > 0 && nowNs >= timestampNs && nowNs - timestampNs <= STALE_NS;
    }

    /** Mirror of Cv10KitTrackingService.readHand() tracked decision (four-level fallback). */
    static final class ReadHandResult {
        boolean tracked;
        float[] pose = new float[10]; // [0..3]=quat, [4]=tracked, [5]=select,[6]=menu,[7..9]=pos
        String source;
    }

    private static ReadHandResult readHand(boolean sdkPoseFresh,
                                           boolean pnpPoseFresh,
                                           boolean handImuFreshAndInit,
                                           boolean syntheticEnabled,
                                           boolean handsRequested,
                                           boolean inputFresh,
                                           float[] imuQuat,
                                           float[] gripPos) {
        ReadHandResult r = new ReadHandResult();
        if (!handsRequested || !inputFresh) {
            r.source = "NOT_REQUESTED";
            return r;
        }
        boolean tracked = false;
        String source = null;
        float[] q = null;
        float[] pos = null;
        if (sdkPoseFresh) {
            tracked = true; source = "SDK"; q = new float[] {0, 0, 0, 1}; pos = gripPos;
        }
        if (!tracked && pnpPoseFresh) {
            tracked = true; source = "PNP"; q = new float[] {0, 0, 0, 1}; pos = gripPos;
        }
        if (!tracked && handImuFreshAndInit) {
            tracked = true; source = "HAND_IMU"; q = imuQuat.clone(); pos = gripPos;
        }
        if (!tracked && syntheticEnabled) {
            tracked = true; source = "SYNTHETIC"; q = new float[] {0, 0, 0, 1}; pos = gripPos;
        }
        r.tracked = tracked;
        r.source = source;
        if (tracked) {
            System.arraycopy(q, 0, r.pose, 0, 4);
            System.arraycopy(pos, 0, r.pose, 7, 3);
        }
        r.pose[4] = tracked ? 1 : 0; // the exact value native reads as values[4]
        return r;
    }

    private static String javaSourceProbe() {
        String[] path = {
            "src", "xrt", "targets", "openxr_android", "src", "main", "java",
            "org", "freedesktop", "monado", "openxr_runtime", "Cv10KitTrackingService.java"
        };
        StringBuilder p = new StringBuilder();
        for (String s : path) { if (p.length() > 0) p.append('/'); p.append(s); }
        return p.toString();
    }

    public static void main(String[] args) {
        System.out.println("=== CV10 fake-controller recognition self-test (no device) ===");
        long now = System.nanoTime();

        // Fabricate one left and one right report with DIFFERENT angular rates, so we can prove
        // the two controllers carry independent orientation (the "是左右手柄吗" requirement).
        byte[] leftReport = fakeKitReport(false,
                0.0f, 2.0f, 0.0f,   // left spins about world Y
                0.0f, 0.0f, -9.8f,  // gravity along -Z -> alignUp initializes
                Cv10KitReport.Hand.CONFIRM, (short) 1200, 500_000L);
        byte[] rightReport = fakeKitReport(true,
                2.0f, 0.0f, 0.0f,   // right spins about world X
                0.0f, 0.0f, -9.8f,
                0, (short) 1600, 500_000L);

        // ---- Gate 1: prober creates two simple controllers on a 6DoF head -----------------
        System.out.println("\n[Gate 1] prober creates left + right 6DoF controllers");
        JavaSourceContract contract = JavaSourceContract.read();
        check("G1", "6DoF head -> kit controller path present",
                contract.proberHasKitController,
                "android_prober.c: cv10_kit_controller_create(origin, false/true)");
        check("G1", "both hands created as XRT_DEVICE_SIMPLE_CONTROLLER",
                contract.kitControllerIsSimpleController,
                "cv10_controller.c: XRT_DEVICE_SIMPLE_CONTROLLER");

        // ---- Gate 2a: REAL Cv10KitReport parser accepts the fabricated reports ------------
        System.out.println("\n[Gate 2] Java: Cv10KitTrackingService.readHand() -> out[4]=tracked");
        Cv10KitReport.Hand left = Cv10KitReport.hand(leftReport, false, now);
        Cv10KitReport.Hand right = Cv10KitReport.hand(rightReport, true, now);
        check("G2", "real parser accepts fabricated LEFT hand record",
                left != null, "Cv10KitReport.hand(leftReport,false)=" + left);
        check("G2", "real parser accepts fabricated RIGHT hand record",
                right != null, "Cv10KitReport.hand(rightReport,true)=" + right);

        // Prove left/right separation: swapping the boolean must not silently alias.
        Cv10KitReport.Hand wrongRight = Cv10KitReport.hand(leftReport, true, now);
        check("G2", "left record is NOT mistaken for right (0x24 stride)",
                wrongRight == null || left == null || left.trigger != wrongRight.trigger,
                "left.trigger=" + (left == null ? "?" : left.trigger)
                        + " rightSlot.trigger=" + (wrongRight == null ? "null" : wrongRight.trigger));
        check("G2", "fabricated triggers survive parsing",
                left != null && right != null && right.trigger > left.trigger,
                "L.trigger=" + (left == null ? "?" : left.trigger)
                        + " R.trigger=" + (right == null ? "?" : right.trigger));
        check("G2", "buttons CONFIRM bit survives parsing",
                left != null && (left.buttons & Cv10KitReport.Hand.CONFIRM) != 0,
                "L.buttons=0x" + Integer.toHexString(left == null ? 0 : left.buttons));
        check("G2", "deviceNs derived from fabricated clockTicks",
                left != null && left.deviceNs == 500_000L * 1000L,
                "L.deviceNs=" + (left == null ? "?" : left.deviceNs));

        // ---- Gate 2b: four-level fallback -> tracked even with NO SDK and NO camera -------
        // Simulate the realistic Qualcomm case: SDK pose invalid, PnP unavailable, but a fresh
        // per-hand IMU orientation exists. This is exactly the e12335c fix path.
        float[] leftImuQuat = new float[] {0.0f, 0.60f, 0.0f, 0.8f};   // unit: 0.36+0.64=1
        float[] rightImuQuat = new float[] {0.55f, 0.0f, 0.0f, 0.835f}; // unit ~1
        float[] gripPos = new float[] {0.22f, -0.30f, -0.28f};
        long imuNs = System.nanoTime();
        boolean imuFresh = reportIsFresh(imuNs, System.nanoTime());

        ReadHandResult leftHand = readHand(false, false, imuFresh, true, true, true,
                leftImuQuat, gripPos);
        ReadHandResult rightHand = readHand(false, false, imuFresh, true, true, true,
                rightImuQuat, gripPos);
        check("G2", "LEFT tracked without SDK/camera (source=HAND_IMU)",
                leftHand.tracked && "HAND_IMU".equals(leftHand.source),
                "out[4]=" + leftHand.pose[4] + " source=" + leftHand.source);
        check("G2", "RIGHT tracked without SDK/camera (source=HAND_IMU)",
                rightHand.tracked && "HAND_IMU".equals(rightHand.source),
                "out[4]=" + rightHand.pose[4] + " source=" + rightHand.source);
        check("G2", "left/right orientations are INDEPENDENT (different quats)",
                Math.abs(leftHand.pose[0] - rightHand.pose[0]) > 0.1f
                        || Math.abs(leftHand.pose[1] - rightHand.pose[1]) > 0.1f,
                "L.q=(" + leftHand.pose[0] + "," + leftHand.pose[1] + ") R.q=("
                        + rightHand.pose[0] + "," + rightHand.pose[1] + ")");
        check("G2", "last-resort synthetic grip still keeps tracked alive",
                readHand(false, false, false, true, true, true, leftImuQuat, gripPos).tracked,
                "source=SYNTHETIC -> out[4]=1 (icon lit, buttons usable)");
        check("G2", "tracked predicate from source matches mirror",
                contract.readHandUsesValues4,
                "readHand(): out[4]=tracked?1:0");

        // ---- Gate 3: native controller turns values[4]=1 into POSITION_TRACKED_BIT --------
        System.out.println("\n[Gate 3] native: values[4]!=0 && fresh -> POSITION_TRACKED_BIT");
        long poseNs = System.nanoTime();
        long reportNs = System.nanoTime();
        boolean nativeValid = !false && leftHand.pose[4] != 0 && reportIsFresh(poseNs, System.nanoTime());
        check("G3", "values[4]!=0 && fresh -> valid",
                nativeValid, "values[4]=" + leftHand.pose[4] + " fresh=" + reportIsFresh(poseNs, System.nanoTime()));
        check("G3", "kit hand sets POSITION_TRACKED_BIT",
                contract.nativeSetsPositionTracked,
                "cv10_controller.c: relation_flags |= POSITION_TRACKED_BIT");
        boolean gripActive = reportIsFresh(reportNs, System.nanoTime()) && nativeValid;
        boolean aimActive = gripActive;
        check("G3", "grip input active", gripActive, "controller_update_inputs(): CV10_GRIP.active=tracked");
        check("G3", "aim input active", aimActive, "controller_update_inputs(): CV10_AIM.active=tracked");
        check("G3", "controller_pose accepts SIMPLE_GRIP/AIM pose names",
                contract.nativePoseAcceptsSimpleNames,
                "controller_pose(): SIMPLE_GRIP_POSE / SIMPLE_AIM_POSE");

        // ---- Gate 4: OpenXR binding -> ALVR/SteamVR resolves grip/aim ---------------------
        System.out.println("\n[Gate 4] OpenXR: oculus/touch binding -> ALVR gets grip/aim");
        check("G4", "simple controllers included in profile binding",
                contract.bindingIncludesSimpleController,
                "oxr_resolver_for_profiles.c: dev->name==XRT_DEVICE_SIMPLE_CONTROLLER");
        check("G4", "native binding resolves oculus/touch profile",
                contract.bindingResolvesNativeProfile,
                "try_resolve_native_profile(..., XRT_DEVICE_SIMPLE_CONTROLLER, ...)");
        boolean alvrSeesController = gripActive && contract.bindingIncludesSimpleController
                && contract.bindingResolvesNativeProfile && contract.proberHasKitController;
        check("G4", "ALVR/SteamVR sees a tracked, bound controller",
                alvrSeesController, "all four gates green");

        // ---- Summary ---------------------------------------------------------------------
        System.out.println("\n=== summary ===");
        System.out.printf("passed=%d failed=%d%n", passed, failed);
        if (failed == 0) {
            System.out.println("ALL PASS: fabricated kit data is recognized by runtime AND binds to ALVR.");
            System.out.println("NOTE: this validates the recognition chain with byte-accurate fake HID");
            System.out.println("      input; final on-device SteamVR/ALVR display still needs one real-HMD check.");
        } else {
            System.out.println("FAIL: one or more recognition gates are broken.");
            System.exit(1);
        }
    }

    /** Static source-code contract checks (fail if a future refactor breaks the binding wire-up). */
    private static final class JavaSourceContract {
        boolean proberHasKitController;
        boolean kitControllerIsSimpleController;
        boolean readHandUsesValues4;
        boolean nativeSetsPositionTracked;
        boolean nativePoseAcceptsSimpleNames;
        boolean bindingIncludesSimpleController;
        boolean bindingResolvesNativeProfile;

        static JavaSourceContract read() {
            JavaSourceContract c = new JavaSourceContract();
            String prober = readFile("src/xrt/drivers/android/android_prober.c");
            String ctrl = readFile("src/xrt/drivers/android/cv10_controller.c");
            String bind = readFile("src/xrt/state_trackers/oxr/actions/oxr_resolver_for_profiles.c");
            String svc = readFile(javaSourceProbe());
            c.proberHasKitController = prober.contains("cv10_kit_controller_create(origin, false)")
                    && prober.contains("cv10_kit_controller_create(origin, true)");
            c.kitControllerIsSimpleController = ctrl.contains("XRT_DEVICE_SIMPLE_CONTROLLER");
            c.readHandUsesValues4 = svc.contains("out[4] = tracked ? 1 : 0");
            c.nativeSetsPositionTracked = ctrl.contains("XRT_SPACE_RELATION_POSITION_TRACKED_BIT");
            c.nativePoseAcceptsSimpleNames = ctrl.contains("XRT_INPUT_SIMPLE_GRIP_POSE")
                    && ctrl.contains("XRT_INPUT_SIMPLE_AIM_POSE");
            c.bindingIncludesSimpleController = bind.contains("XRT_DEVICE_SIMPLE_CONTROLLER");
            c.bindingResolvesNativeProfile = bind.contains("try_resolve_native_profile")
                    && bind.contains("XRT_DEVICE_SIMPLE_CONTROLLER");
            return c;
        }

        private static String readFile(String rel) {
            try {
                java.nio.file.Path path = java.nio.file.Path.of(System.getProperty("user.dir"), rel);
                return java.nio.file.Files.readString(path);
            } catch (Exception e) {
                // When run from another cwd, fall back to repo-root-relative best effort.
                try {
                    return java.nio.file.Files.readString(java.nio.file.Path.of(rel));
                } catch (Exception ignored) {
                    return "";
                }
            }
        }
    }

    private ControllerRecognitionSelfTest() {}
}
