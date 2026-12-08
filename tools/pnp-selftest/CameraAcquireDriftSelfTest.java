// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Reproduces the ORIGINAL bug report: "no camera first, then put the controller into the camera
 * view -> the controller drifts." Drives the REAL readHand() + fuseHandOptical() via reflection,
 * with a consistent head pose per frame (as the runtime publishes camera frame and head pose
 * together).
 *
 * Timeline:
 *   Phase A (NO camera): lastCameraFrameNs stale, no optical fix -> head-locked arm pose.
 *   Phase B (controller enters camera): fresh camera frames + optical PnP fixes; the first fix
 *      latches the anchor. We let the published pose fully converge onto the optical target.
 *   Phase C (hand still in view): optical fixes keep arriving while the SLAM head POSITION drifts
 *      2.4 m. The published controller must NOT drift.
 *   Phase D: after acquisition, a real hand translation must still be followed (true 6DoF).
 *
 * Assertions:
 *   T1 convergence: after entering the camera, the pose converges to the optical target (not the
 *      head-locked arm pose) and the transition is smooth (no single-frame teleport).
 *   T2 post-acquisition drift: with the hand still in view, 2.4 m of SLAM head-position drift
 *      must move the published controller < 6 cm.
 *   T3 a real hand translation after acquisition is still followed (still true 6DoF).
 */
public final class CameraAcquireDriftSelfTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean ok) {
        System.out.printf("  [%s] %s%n", ok ? "PASS" : "FAIL", name);
        if (ok) passed++; else failed++;
    }
    static void setStatic(String name, Object value) throws Exception {
        Field f = Cv10KitTrackingService.class.getDeclaredField(name);
        f.setAccessible(true); f.set(null, value);
    }
    static Object getStatic(String name) throws Exception {
        Field f = Cv10KitTrackingService.class.getDeclaredField(name);
        f.setAccessible(true); return f.get(null);
    }
    static final long NOW = System.nanoTime();
    static double d3(float[] a, float[] b) {
        double d = 0; for (int i = 0; i < 3; i++) { double x = a[i] - b[i]; d += x * x; }
        return Math.sqrt(d);
    }
    static String f3(float[] a){ return a==null?"null":String.format("(%.3f,%.3f,%.3f)",a[0],a[1],a[2]); }

    static final Method FUSE;
    static {
        try {
            FUSE = Cv10KitTrackingService.class.getDeclaredMethod(
                    "fuseHandOptical", Cv10KitPnp.Pose.class, boolean.class, long.class);
            FUSE.setAccessible(true);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static Cv10KitReport.Hand hand(boolean right) {
        byte[] report = new byte[128];
        report[0x30] = 0x20;
        int base = right ? 0x55 : 0x31;
        int ticks = (int)(NOW / 1_000_000L);
        report[base+1]=(byte)(ticks>>>24); report[base+2]=(byte)(ticks>>>16);
        report[base+3]=(byte)(ticks>>>8);  report[base+4]=(byte)ticks;
        putS16(report, base+0x05, (short)(9.8f/0.0047884039f)); // acc +X -> IMU aligned
        return Cv10KitReport.hand(report, right, NOW);
    }
    static void putS16(byte[] b,int off,short v){ b[off]=(byte)v; b[off+1]=(byte)(v>>>8); }
    static Object timedPose(long t, Cv10KitReport.HmdPose pose) throws Exception {
        Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$TimedPose");
        var ctor = cls.getDeclaredConstructor(long.class, Cv10KitReport.HmdPose.class);
        ctor.setAccessible(true); return ctor.newInstance(t, pose);
    }
    static Object handInput(long arrival, Cv10KitReport.Hand data) throws Exception {
        Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$HandInput");
        var ctor = cls.getDeclaredConstructor(long.class, Cv10KitReport.Hand.class);
        ctor.setAccessible(true); return ctor.newInstance(arrival, data);
    }

    static void callReset(Object o, String method) throws Exception {
        Method m = o.getClass().getDeclaredMethod(method); m.setAccessible(true); m.invoke(o);
    }
    static void resetAll() throws Exception {
        setStatic("rightPose", null); setStatic("leftPose", null);
        setStatic("pnpRightPose", null); setStatic("pnpLeftPose", null);
        setStatic("vioRightPose", null); setStatic("vioLeftPose", null);
        setStatic("gripAnchorRight", null); setStatic("gripAnchorLeft", null);
        setStatic("opticalBaseRight", null); setStatic("opticalBaseLeft", null);
        setStatic("opticalBaseAtNsRight", 0L);
        setStatic("armWristZeroRight", null); setStatic("armWristZeroLeft", null);
        setStatic("armWristZeroAtNsRight", 0L); setStatic("armWristZeroAtNsLeft", 0L);
        setStatic("smoothedDeltaRight", null); setStatic("smoothedDeltaLeft", null);
        setStatic("smoothedArmRight", null); setStatic("smoothedArmLeft", null);
        setStatic("armZeroEaseNsRight", 0L); setStatic("armZeroEaseNsLeft", 0L);
        setStatic("publishedPosRight", null); setStatic("publishedPosLeft", null);
        setStatic("publishedPosAtNsRight", 0L); setStatic("publishedPosAtNsLeft", 0L);
        setStatic("rightAnchorFromOther", false); setStatic("leftAnchorFromOther", false);
        setStatic("lastOpticalQualityRight", 1f); setStatic("lastOpticalQualityLeft", 1f);
        callReset(getStatic("rightVio"), "reset");
        callReset(getStatic("rightOpticalAnchor"), "reset");
        callReset(getStatic("rightArm"), "reset");
        callReset(getStatic("rightOptical"), "reset");
    }

    /**
     * One coherent frame: camera exposure, head pose, track validity and readHand all share the
     * SAME head pose (as the runtime does). camX is the hand position in the camera frame; pass
     * camFresh=false for NO camera (stale, no optical fix).
     */
    static float[] tick(boolean camFresh, double camX, float headX, float headYaw) throws Exception {
        long now = System.nanoTime() - 500_000L;
        float qy = (float)Math.sin(headYaw*0.5), qw=(float)Math.cos(headYaw*0.5);
        float[] q = new float[]{0f,qy,0f,qw};
        // 1) Publish the head pose for this frame FIRST (both optical exposure and readHand use it).
        setStatic("latest", timedPose(now, Cv10KitReport.HmdPose.synthetic(headX,1.6f,0f,q)));
        // 2) Hand input/IMU freshness.
        setStatic("rightInput", handInput(now, hand(true)));
        setStatic("rightImuNs", now);
        setStatic("lastCameraFrameNs", camFresh ? now : now - 5_000_000_000L);
        // 3) High-rate VIO prediction on EVERY frame (the runtime's updateHand() calls
        //    vio.predict() per HID sample). This injects process noise so P does not collapse to
        //    zero — without it the Kalman gain dies and the filter freezes after a long still.
        Object vio = getStatic("rightVio");
        Method predict = vio.getClass().getDeclaredMethod("predict", long.class, double.class, double.class, double.class);
        predict.setAccessible(true);
        predict.invoke(vio, now, 0.0, 0.0, 0.0);
        // 4) Optical fix for this frame (same head pose), plus a valid optical track.
        if (camFresh) {
            Cv10KitTrackingService.setHeadOrientation(q[0],q[1],q[2],q[3]);
            Cv10KitPnp.Pose pnp = new Cv10KitPnp.Pose(new double[]{1,0,0,0},
                    new double[]{camX,0.0,-0.10}, 1.0, 8, 8);
            FUSE.invoke(null, pnp, true, now - 1_000_000L);
            Object tr = getStatic("rightOptical");
            Field px=tr.getClass().getDeclaredField("px"), py=tr.getClass().getDeclaredField("py"), pz=tr.getClass().getDeclaredField("pz");
            Field lm=tr.getClass().getDeclaredField("lastMeasureNs"), va=tr.getClass().getDeclaredField("valid");
            px.setAccessible(true); py.setAccessible(true); pz.setAccessible(true); lm.setAccessible(true); va.setAccessible(true);
            px.setFloat(tr, 0.20f); py.setFloat(tr, 1.35f); pz.setFloat(tr, -0.45f);
            lm.setLong(tr, now); va.setBoolean(tr, true);
        }
        // 5) readHand publishes.
        float[] out = new float[10]; long[] ts = new long[1];
        Cv10KitTrackingService.readHand(true, out, ts);
        return out[4] == 1f ? new float[]{out[7],out[8],out[9]} : null;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== Camera-acquisition drift test (REAL readHand + fuseHandOptical) ===\n");
        System.setProperty("cv10.no_stock_sdk","1");
        System.setProperty("cv10.pnp_solver","1");
        System.setProperty("cv10.hand_imu_orientation","1");
        System.setProperty("cv10.synthetic_grip","1");
        setStatic("trackingHands", true);
        setStatic("trackingWorker", new Thread());
        Object tune = getStatic("tune");
        Field abs = tune.getClass().getDeclaredField("absolute"); abs.setAccessible(true); abs.setBoolean(tune, true);
        Field lp = tune.getClass().getDeclaredField("lockPosition"); lp.setAccessible(true); lp.setBoolean(tune, false);
        Object rImu = getStatic("rightHandImu");
        Method integrate = rImu.getClass().getDeclaredMethod("integrate", Cv10KitReport.Hand.class);
        integrate.setAccessible(true);

        resetAll();
        integrate.invoke(rImu, hand(true)); integrate.invoke(rImu, hand(true));
        setStatic("rightImuNs", NOW);

        // ---------- Phase A: NO camera ----------
        float[] lastNoCam = null;
        for (int i=0;i<30;i++) { try { Thread.sleep(12); } catch (InterruptedException ie) { }
            float[] p = tick(false, 0.0, 0f, 0f); if (p!=null) lastNoCam=p; }
        System.out.printf("Phase A (no camera) last=%s%n", f3(lastNoCam));

        // ---------- Phase B: controller enters camera -> converge onto optical target ----------
        float[] settle=null; float[] prevAcq=null; double maxStep=0;
        for (int i=0;i<110;i++) {
            try { Thread.sleep(12); } catch (InterruptedException ie) { }
            float[] p = tick(true, 0.0, 0f, 0f);
            if (p!=null) { if (prevAcq!=null) maxStep=Math.max(maxStep,d3(prevAcq,p)); prevAcq=p; settle=p; }
        }
        System.out.printf("Phase B converged=%s maxStepPerFrame=%.3f%n", f3(settle), maxStep);
        // The optical target is ~ (0.20,-0.22,-0.45); arm pose was ~(0.20,1.38,-0.45).
        check("T1a converged onto optical pose, not arm (Y < 0.4)", settle[1] < 0.4);
        check("T1b no single-frame teleport during acquisition (<0.15m)", maxStep < 0.15);

        // ---------- Phase C: hand still in view, SLAM head position drifts 0 -> 2.4 m ----------
        float[] c0=null, c1=null;
        for (int i=0;i<90;i++) {
            try { Thread.sleep(12); } catch (InterruptedException ie) { }
            float headX = 2.4f * i / 89.0f;
            float[] p = tick(true, 0.0, headX, 0f);
            if (p!=null) { if (c0==null) c0=p; c1=p; }
        }
        System.out.printf("Phase C first=%s last=%s drift=%.4f%n", f3(c0), f3(c1), d3(c0,c1));
        check("T2 still hand ignores 2.4m SLAM head-position drift (<6cm)", d3(c0,c1) < 0.06);

        // ---------- Phase D: real hand translation after acquisition is still followed ----------
        float[] d0=null, d1=null;
        for (int i=0;i<140;i++) {
            try { Thread.sleep(12); } catch (InterruptedException ie) { }
            // Gradual real hand translation +0.25 m between frames 30..70, then hold so the
            // VIO Kalman filter converges (each per-frame delta <0.15 m clears the jump guard).
            double camX = (i<30) ? 0.0 : (i>=70 ? 0.25 : 0.25*(i-30)/40.0);
            float[] p = tick(true, camX, 0f, 0f);
            if (p!=null) { if (d0==null) d0=p; d1=p; }
        }
        System.out.printf("Phase D real hand +0.25m: first=%s last=%s dx=%.3f%n",
                f3(d0), f3(d1), d1[0]-d0[0]);
        check("T3 after acquisition, real hand +0.25m still followed (>0.15m)", (d1[0]-d0[0]) > 0.15);

        System.out.printf("%n=== RESULT: passed=%d failed=%d ===%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
