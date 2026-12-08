// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * SOURCE-LEVEL true-6DoF test. This closes the gap left by CameraDriftEndToEndSelfTest, which
 * injected pnpRightPose directly and therefore never exercised the camera -> PnP -> pose path.
 *
 * <p>Here we drive the REAL private fuseHandOptical(Cv10KitPnp.Pose, right, nowNs), i.e. the exact
 * function the camera worker calls on every solved frame. It rotates the camera-frame hand point
 * by the head quaternion at EXPOSURE and latches it relative to the grip anchor. We verify:
 *
 *   T1 a camera-frame hand translation is encoded as a WORLD pose translation (this is the
 *      "genuine 6DoF" property that a head-locked arm model cannot provide), and the magnitude
 *      matches the physical hand motion.
 *   T2 feeding the same optical fix while the SLAM head POSITION drifts does NOT move the pose:
 *      fuseHandOptical uses only the exposure-time quaternion, never the drifting head position.
 *   T3 the pose follows the head quaternion at EXPOSURE (a head turn with the hand fixed in the
 *      camera frame rotates the world point), proving the optical path consumes head orientation.
 *
 * Pure JVM, no device/Android deps. Drives the exact runtime code via reflection.
 */
public final class True6DoFSourceTest {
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
    static double d3(float[] a, float[] b) {
        double d = 0; for (int i = 0; i < 3; i++) { double x = a[i] - b[i]; d += x * x; }
        return Math.sqrt(d);
    }

    static final Method FUSE;
    static {
        try {
            FUSE = Cv10KitTrackingService.class.getDeclaredMethod(
                    "fuseHandOptical", Cv10KitPnp.Pose.class, boolean.class, long.class);
            FUSE.setAccessible(true);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** Feed one solved PnP frame into the real fuseHandOptical and return the published pose XYZ. */
    static float[] feed(double[] t, float[] qHead, long ns) throws Exception {
        Cv10KitTrackingService.setHeadOrientation(qHead[0], qHead[1], qHead[2], qHead[3]);
        Cv10KitPnp.Pose pnp = new Cv10KitPnp.Pose(new double[]{1, 0, 0, 0}, t, 1.0, 8, 8);
        FUSE.invoke(null, pnp, true, ns);
        Object tp = getStatic("pnpRightPose");
        Field pf = tp.getClass().getDeclaredField("pose"); pf.setAccessible(true);
        Cv10KitReport.HmdPose p = (Cv10KitReport.HmdPose) pf.get(tp);
        return new float[]{p.x, p.y, p.z};
    }

    static void callReset(Object o, String method) throws Exception {
        Method m = o.getClass().getDeclaredMethod(method);
        m.setAccessible(true); m.invoke(o);
    }
    static void reset() throws Exception {
        callReset(getStatic("rightVio"), "reset");
        callReset(getStatic("rightOpticalAnchor"), "reset");
        setStatic("gripAnchorRight", null);
        setStatic("pnpRightPose", null);
        setStatic("vioRightPose", null);
        // A fixed grip anchor so a pose change can only come from the optical delta.
        setStatic("gripAnchorRight", new float[]{0.20f, 1.35f, -0.45f});
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== TRUE-6DoF source-level test (REAL fuseHandOptical) ===\n");
        float[] ID = {0f, 0f, 0f, 1f};

        // ---- T1: camera-frame hand translation -> world pose translation (genuine 6DoF) ----
        System.out.println("T1 hand translation is encoded as world 6DoF translation");
        reset();
        long t0 = System.nanoTime();
        float[] base = feed(new double[]{0.0, 0.0, -0.10}, ID, t0); // latch zero
        float[] last = base;
        // Move the hand +0.25 m in camera X over 20 solved frames (each <0.40 m jump guard).
        for (int i = 1; i <= 20; i++) {
            double tx = 0.25 * i / 20.0;
            last = feed(new double[]{tx, 0.0, -0.10}, ID, t0 + i * 20_000_000L);
        }
        // Hold the hand at the new position so the VIO Kalman smoother converges onto the target.
        for (int i = 21; i <= 100; i++) {
            last = feed(new double[]{0.25, 0.0, -0.10}, ID, t0 + i * 20_000_000L);
        }
        System.out.printf("   base=(%.3f,%.3f,%.3f) after=(%.3f,%.3f,%.3f) dx=%.3f%n",
                base[0], base[1], base[2], last[0], last[1], last[2], last[0] - base[0]);
        check("T1a hand +0.25m camera-X moves world pose >0.18m (real 6DoF, not head-lock)",
                last[0] - base[0] > 0.18);
        check("T1b translation magnitude tracks physics (0.25m +/- 0.12)",
                Math.abs((last[0] - base[0]) - 0.25) < 0.12);

        // ---- T2: SLAM head POSITION drift does not move the pose ----
        System.out.println("T2 SLAM head position drift is not added to the pose");
        reset();
        long t1 = System.nanoTime();
        float[] q0 = feed(new double[]{0.0, 0.0, -0.10}, ID, t1); // latch
        // Drift the SLAM 'latest' head position far away, keep the optical fix + quaternion fixed.
        Cv10KitReport.HmdPose drifted = Cv10KitReport.HmdPose.synthetic(3.0f, 4.0f, -2.0f, ID);
        setStatic("latest", timedPose(t1, drifted));
        float[] q1 = feed(new double[]{0.0, 0.0, -0.10}, ID, t1 + 20_000_000L);
        System.out.printf("   before=(%.3f,%.3f,%.3f) after=(%.3f,%.3f,%.3f) drift=%.4f%n",
                q0[0], q0[1], q0[2], q1[0], q1[1], q1[2], d3(q0, q1));
        check("T2 pose ignores a 3m+ SLAM head-position drift (<2cm)", d3(q0, q1) < 0.02);

        // ---- T3: pose follows head quaternion at exposure ----
        System.out.println("T3 optical pose rotates with the head quaternion at exposure");
        reset();
        long t2 = System.nanoTime();
        float[] r0 = feed(new double[]{0.0, 0.0, -0.10}, ID, t2); // latch at identity
        // Head yaws 90 degrees in small steps (a real turn is gradual, and each optical delta
        // must stay under the 0.40 m per-frame jump guard). Keep the camera-frame point fixed;
        // the latched world point must rotate with the exposure quaternion. With camPoint
        // ~ (0,0,0.32), after 90 deg about Y the world point shifts ~0.32 m in X.
        float[] r3 = r0;
        for (int i = 1; i <= 18; i++) {
            double ang = Math.PI * 0.5 * i / 18.0;
            float qy = (float)Math.sin(ang * 0.5), qw = (float)Math.cos(ang * 0.5);
            r3 = feed(new double[]{0.0, 0.0, -0.10}, new float[]{0f, qy, 0f, qw},
                    t2 + i * 20_000_000L);
        }
        System.out.printf("   latched=(%.3f,%.3f,%.3f) after 90deg yaw=(%.3f,%.3f,%.3f)%n",
                r0[0], r0[1], r0[2], r3[0], r3[1], r3[2]);
        check("T3 head yaw rotates the world optical point (|d|>0.10m)", d3(r0, r3) > 0.10);

        System.out.printf("%n=== RESULT: passed=%d failed=%d ===%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    static Object timedPose(long t, Cv10KitReport.HmdPose pose) throws Exception {
        Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$TimedPose");
        var ctor = cls.getDeclaredConstructor(long.class, Cv10KitReport.HmdPose.class);
        ctor.setAccessible(true);
        return ctor.newInstance(t, pose);
    }
}
