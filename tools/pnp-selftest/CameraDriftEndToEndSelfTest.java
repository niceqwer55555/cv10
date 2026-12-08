// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * End-to-end test for TRUE 6DoF position with camera-drift immunity. Drives the REAL
 * Cv10KitTrackingService.readHand() via reflection (no device, no Android runtime).
 *
 * The runtime has two optical position sources:
 *   - pnpRightPose / vioRightPose: written by fuseHandOptical()/Cv10KitOpticalAnchor — rotates the
 *     camera-frame point by the head pose at CAMERA EXPOSURE and NEVER adds SLAM head position.
 *     This is the ANTI-DRIFT source and the true-6DoF position source.
 *   - OpticalTrack.position(): cameraToWorld(headPoseAt()) — DOES add SLAM position drift. Legacy.
 *
 * TRUE 6DoF mode (default, lockPosition=0) must publish the anti-drift source:
 *   T1 a physically still hand stays put even when the legacy track carries a phantom SLAM drift
 *   T2 a genuine hand translation is followed 1:1 (it is really 6DoF, not head-locked)
 *   T3 the head may yaw freely without moving a still hand (drift immunity through a head turn)
 * HEAD-LOCK mode (lockPosition=1) is the explicit 3DoF-style fallback:
 *   T4 a head yaw carries the controller with it (that is what head-lock means)
 */
public final class CameraDriftEndToEndSelfTest {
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
    static Cv10KitReport.HmdPose syn(float x,float y,float z){ return Cv10KitReport.HmdPose.synthetic(x,y,z,new float[]{0,0,0,1}); }
    static double dist(float[] a,float[] b){ double d=0; for(int i=0;i<3;i++){double x=a[i]-b[i];d+=x*x;} return Math.sqrt(d); }

    static void resetState() throws Exception {
        setStatic("rightPose", null); setStatic("leftPose", null);
        setStatic("pnpRightPose", null); setStatic("pnpLeftPose", null);
        setStatic("vioRightPose", null); setStatic("vioLeftPose", null);
        setStatic("gripAnchorRight", null); setStatic("gripAnchorLeft", null);
        setStatic("opticalBaseRight", null); setStatic("opticalBaseLeft", null);
        setStatic("armWristZeroRight", null); setStatic("armWristZeroLeft", null);
        setStatic("armWristZeroAtNsRight", 0L); setStatic("armWristZeroAtNsLeft", 0L);
        setStatic("smoothedDeltaRight", null); setStatic("smoothedDeltaLeft", null);
        setStatic("smoothedArmRight", null); setStatic("smoothedArmLeft", null);
        setStatic("armZeroEaseNsRight", 0L); setStatic("armZeroEaseNsLeft", 0L);
        setStatic("publishedPosRight", null); setStatic("publishedPosLeft", null);
        setStatic("rightAnchorFromOther", false); setStatic("leftAnchorFromOther", false);
        setStatic("lastOpticalQualityRight", 1f); setStatic("lastOpticalQualityLeft", 1f);
        Object rArm = getStatic("rightArm"); Method reset = rArm.getClass().getDeclaredMethod("reset"); reset.setAccessible(true); reset.invoke(rArm);
        Object lArm = getStatic("leftArm"); reset.invoke(lArm);
        // Reset the legacy OpticalTrack so a prior run's fix can't leak in.
        Object rTrack = getStatic("rightOptical"); Method treset = rTrack.getClass().getDeclaredMethod("reset"); treset.setAccessible(true); treset.invoke(rTrack);
    }

    /** Feed one legacy-track fix (may be stale/drifting) and one anti-drift PnP pose, then read. */
    static float[] step(long now, float[] antiDriftPos, float[] legacyTrackPos,
                        boolean injectLegacy, boolean injectAntiDrift,
                        float headYaw) throws Exception {
        // Use a real timestamp slightly in the past so fresh() (sample.timeNs <= readHand's
        // System.nanoTime()) accepts it; the caller sleeps between steps to advance real time.
        now = System.nanoTime() - 500_000L;
        setStatic("rightInput", handInput(now, hand(true)));
        setStatic("rightImuNs", now);
        setStatic("lastCameraFrameNs", now); // camera fresh
        // Head pose: identity orientation rotated by headYaw, fixed position (no SLAM drift here).
        float qy = (float)Math.sin(headYaw*0.5), qw=(float)Math.cos(headYaw*0.5);
        Cv10KitReport.HmdPose hp = Cv10KitReport.HmdPose.synthetic(0f,1.6f,0f,new float[]{0f,qy,0f,qw});
        setStatic("latest", timedPose(now, hp));
        if (injectAntiDrift && antiDriftPos != null) {
            setStatic("pnpRightPose", timedPose(now, syn(antiDriftPos[0],antiDriftPos[1],antiDriftPos[2])));
            setStatic("vioRightPose", timedPose(now, syn(antiDriftPos[0],antiDriftPos[1],antiDriftPos[2])));
        }
        if (injectLegacy && legacyTrackPos != null) {
            // Seed the OpticalTrack directly via reflection on its private fields so valid(now)=true.
            Object tr = getStatic("rightOptical");
            Field px=tr.getClass().getDeclaredField("px"), py=tr.getClass().getDeclaredField("py"), pz=tr.getClass().getDeclaredField("pz");
            Field lm=tr.getClass().getDeclaredField("lastMeasureNs"), va=tr.getClass().getDeclaredField("valid");
            px.setAccessible(true); py.setAccessible(true); pz.setAccessible(true); lm.setAccessible(true); va.setAccessible(true);
            px.setFloat(tr, legacyTrackPos[0]); py.setFloat(tr, legacyTrackPos[1]); pz.setFloat(tr, legacyTrackPos[2]);
            lm.setLong(tr, now); va.setBoolean(tr, true);
        }
        float[] out = new float[10]; long[] ts = new long[1];
        Cv10KitTrackingService.readHand(true, out, ts);
        return out[4] == 1f ? new float[]{out[7],out[8],out[9]} : null;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== TRUE-6DoF end-to-end (drives REAL readHand via reflection) ===\n");
        System.setProperty("cv10.no_stock_sdk","1");
        System.setProperty("cv10.pnp_solver","1");
        System.setProperty("cv10.hand_imu_orientation","1");
        System.setProperty("cv10.synthetic_grip","1");
        setStatic("trackingHands", true);
        setStatic("trackingWorker", new Thread());
        Object t = getStatic("tune");
        Field abs = t.getClass().getDeclaredField("absolute"); abs.setAccessible(true); abs.setBoolean(t, true);
        Field lp = t.getClass().getDeclaredField("lockPosition"); lp.setAccessible(true);

        // ---------- T1/T2: TRUE 6DoF (lockPosition=0) ----------
        lp.setBoolean(t, false);
        resetState();
        // Initialize IMU for both integrate calls.
        Object rImu = getStatic("rightHandImu");
        Method integrate = rImu.getClass().getDeclaredMethod("integrate", Cv10KitReport.Hand.class);
        integrate.setAccessible(true); integrate.invoke(rImu, hand(true)); integrate.invoke(rImu, hand(true));
        setStatic("rightImuNs", NOW);

        float[] still = new float[]{0.20f,1.35f,-0.45f};        // anti-drift: hand physically still
        float[] stillLegacy = new float[]{0.20f,1.35f,-0.45f};  // legacy track initial
        float[] p0 = null, p1 = null;
        for (int i=0;i<40;i++) {
            long now = NOW + i*20_000_000L;
            try { Thread.sleep(20); } catch (InterruptedException ie) { }
            // Legacy track carries a phantom 0->0.6m SLAM drift; anti-drift source stays still.
            float[] legacy = new float[]{stillLegacy[0]+i*0.015f, stillLegacy[1], stillLegacy[2]};
            float[] p = step(now, still, legacy, true, true, 0f);
            if (p != null) { if (p0==null) p0=p; p1=p; }
        }
        System.out.printf("T1/T2 first=(%.3f,%.3f,%.3f) last=(%.3f,%.3f,%.3f)%n", p0[0],p0[1],p0[2],p1[0],p1[1],p1[2]);
        check("T1 still hand ignores 0.6m legacy SLAM drift (<5cm)", dist(p0,p1) < 0.05);

        // T2: now the hand genuinely translates +0.30m (anti-drift source moves), legacy stays.
        resetState();
        integrate.invoke(rImu, hand(true)); integrate.invoke(rImu, hand(true));
        float[] q0=null, q1=null;
        for (int i=0;i<30;i++) {
            long now = NOW + i*20_000_000L;
            try { Thread.sleep(20); } catch (InterruptedException ie) { }
            float hx = (i>=15) ? 0.20f+0.30f : 0.20f; // step real hand motion at halfway
            float[] antidr = new float[]{hx,1.35f,-0.45f};
            float[] p = step(now, antidr, stillLegacy, true, true, 0f);
            if (p!=null) { if (q0==null) q0=p; q1=p; }
        }
        System.out.printf("T2 real hand +0.30m: first=(%.3f,%.3f,%.3f) last=(%.3f,%.3f,%.3f)%n", q0[0],q0[1],q0[2],q1[0],q1[1],q1[2]);
        check("T2 real 6DoF hand motion followed (>0.20m)", Math.abs(q1[0]-q0[0]) > 0.20);

        // T3: head yaws 0->90deg, anti-drift source still -> published hand must not move.
        resetState();
        integrate.invoke(rImu, hand(true)); integrate.invoke(rImu, hand(true));
        float[] r0=null, r1=null;
        for (int i=0;i<40;i++) {
            long now = NOW + i*20_000_000L;
            try { Thread.sleep(20); } catch (InterruptedException ie) { }
            float yaw = (float)(Math.PI*0.5*i/39.0);
            float[] p = step(now, still, stillLegacy, true, true, yaw);
            if (p!=null) { if (r0==null) r0=p; r1=p; }
        }
        System.out.printf("T3 head yaw 90deg: first=(%.3f,%.3f,%.3f) last=(%.3f,%.3f,%.3f)%n", r0[0],r0[1],r0[2],r1[0],r1[1],r1[2]);
        check("T3 90deg head yaw does not move a still hand (<5cm)", dist(r0,r1) < 0.05);

        // ---------- T4: HEAD-LOCK fallback (lockPosition=1) carries the hand with head yaw ----------
        lp.setBoolean(t, true);
        resetState();
        integrate.invoke(rImu, hand(true)); integrate.invoke(rImu, hand(true));
        float[] s0=null, s1=null;
        for (int i=0;i<40;i++) {
            long now = NOW + i*20_000_000L;
            try { Thread.sleep(20); } catch (InterruptedException ie) { }
            float yaw = (float)(Math.PI*0.5*i/39.0);
            float[] p = step(now, still, stillLegacy, true, true, yaw);
            if (p!=null) { if (s0==null) s0=p; s1=p; }
        }
        System.out.printf("T4 head-lock yaw: first=(%.3f,%.3f,%.3f) last=(%.3f,%.3f,%.3f)%n", s0[0],s0[1],s0[2],s1[0],s1[1],s1[2]);
        check("T4 head-lock carries hand with 90deg yaw (>10cm)", dist(s0,s1) > 0.10);

        System.out.printf("%n=== RESULT: passed=%d failed=%d ===%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
