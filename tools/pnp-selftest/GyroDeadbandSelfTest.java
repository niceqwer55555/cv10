package org.freedesktop.monado.openxr_runtime;

/**
 * JVM self-test for the OEM predictPose anti-drift guard. No Android/native dependency.
 *
 * <p>Covers the real-device drift mechanism: after gyro bias calibration a small residual rate
 * (~0.02 rad/s) remains; the OLD code (omega > 1e-4) extrapolated it every frame, integrating into
 * a slowly rotating controller. The deadband must hold the pose for that case while still letting
 * genuine turns through. Run:
 * <pre>
 *   javac -d /tmp/gyro Cv10KitPosePredictor.java GyroDeadbandSelfTest.java
 *   java -cp /tmp/gyro org.freedesktop.monado.openxr_runtime.GyroDeadbandSelfTest
 * </pre>
 */
public class GyroDeadbandSelfTest {
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }

    static void near(String name, double got, double want, double tol) {
        check(name + " (got=" + String.format("%.6f", got) + " want=" + want + ")",
                Math.abs(got - want) <= tol);
    }

    /** Angle between two quaternions (radians), sign independent. */
    static double angleBetween(float[] a, float[] b) {
        double dot = Math.abs(a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]);
        dot = Math.max(-1.0, Math.min(1.0, dot));
        return 2.0 * Math.acos(dot);
    }

    static float[] norm(float[] q) {
        double n = Math.sqrt(q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3]);
        return new float[] {(float)(q[0]/n), (float)(q[1]/n), (float)(q[2]/n), (float)(q[3]/n)};
    }

    public static void main(String[] args) {
        float[] ID = {0f, 0f, 0f, 1f};

        System.out.println("\nT1 stationary deadband holds pose (the drift fix)");
        // 0.02 rad/s residual bias over a 70 ms sample -> 0.0014 rad predicted, below 0.004.
        float[] still = Cv10KitPosePredictor.predict(0, 0, 0, 1, 0.02f, 0f, 0f, 70_000_000L);
        near("residual-bias turn suppressed to 0", Cv10KitPosePredictor.appliedTurn(0.02f, 0, 0, 70_000_000L), 0.0, 1e-12);
        check("residual-bias keeps identity orientation", angleBetween(still, ID) < 1e-12);

        System.out.println("\nT2 real turn passes through deadband unattenuated");
        // 0.5 rad/s over 70 ms -> 0.035 rad, well above 0.004: must extrapolate ~0.035 rad.
        float[] turn = Cv10KitPosePredictor.predict(0, 0, 0, 1, 0.5f, 0f, 0f, 70_000_000L);
        near("real-turn angle", angleBetween(turn, ID), 0.035, 2e-3);
        check("real-turn rotates about X axis", turn[0] > 0.01f && Math.abs(turn[1]) < 1e-6);

        System.out.println("\nT3 deadband boundary is exact");
        // deadband/dt = 0.004 / 0.07 = 0.0571428... rad/s
        double rateAtBand = Cv10KitPosePredictor.DEADBAND_RAD / 0.07;
        // At the exact float-rounded boundary the turn is 0 or ~deadband — never a big jump.
        double atBand = Cv10KitPosePredictor.appliedTurn((float) rateAtBand, 0, 0, 70_000_000L);
        check("turn at boundary is 0 or one deadband, no jump",
                atBand < 1e-9 || Math.abs(atBand - Cv10KitPosePredictor.DEADBAND_RAD) < 1e-5);
        near("turn just above boundary passes", Cv10KitPosePredictor.appliedTurn((float) rateAtBand + 0.01f, 0, 0, 70_000_000L), 0.0047, 5e-3);
        near("turn just below boundary is 0", Cv10KitPosePredictor.appliedTurn((float) rateAtBand - 0.01f, 0, 0, 70_000_000L), 0.0, 1e-9);

        System.out.println("\nT4 fast flick capped, no overshoot");
        // 8 rad/s over 100 ms -> 0.8 rad uncapped; must clamp to MAX_PREDICT_RAD=0.35.
        near("fast-flick turn capped", Cv10KitPosePredictor.appliedTurn(8f, 0, 0, 100_000_000L),
                Cv10KitPosePredictor.MAX_PREDICT_RAD, 1e-9);
        float[] fast = Cv10KitPosePredictor.predict(0, 0, 0, 1, 8f, 0f, 0f, 100_000_000L);
        near("fast-flick quaternion angle", angleBetween(fast, ID), 0.35, 2e-3);

        System.out.println("\nT5 rotation axis preserved for 3D omega");
        float[] axis = Cv10KitPosePredictor.predict(0, 0, 0, 1, 0.3f, 0.4f, 0f, 70_000_000L);
        // axis direction should be (0.6,0.8,0) normalized; components ratio ~0.75
        near("3D omega x/y ratio", axis[0] / axis[1], 0.75, 0.05);

        System.out.println("\nT6 non-identity input quaternion handled");
        float[] q0 = norm(new float[] {0f, 0.70710678f, 0f, 0.70710678f}); // 90 deg about Y
        float[] q1 = Cv10KitPosePredictor.predict(q0[0], q0[1], q0[2], q0[3], 0.5f, 0f, 0f, 70_000_000L);
        near("non-identity advanced by ~0.035 rad", angleBetween(q1, q0), 0.035, 2e-3);

        System.out.println("\nT7 bad inputs hold pose (never spin)");
        float[] nan = Cv10KitPosePredictor.predict(0, 0, 0, 1, Float.NaN, 0, 0, 70_000_000L);
        check("NaN omega holds", angleBetween(nan, ID) < 1e-12);
        float[] jump = Cv10KitPosePredictor.predict(0, 0, 0, 1, 1f, 0, 0, 500_000_000L);
        check("dt clock jump holds", angleBetween(jump, ID) < 1e-12);
        float[] zeroDt = Cv10KitPosePredictor.predict(0, 0, 0, 1, 1f, 0, 0, 0L);
        check("zero dt holds", angleBetween(zeroDt, ID) < 1e-12);
        float[] badQ = Cv10KitPosePredictor.predict(0, 0, 0, 0, 0, 0, 0, 70_000_000L);
        near("zero-norm quaternion -> identity", badQ[3], 1.0, 1e-12);

        System.out.println("\nT8 repeated residual bias does NOT accumulate into drift");
        // Simulate 300 frames of a stationary hand with residual bias; the OLD code rotated
        // ~0.0014 rad every frame -> ~0.42 rad total. With the deadband the pose must not move.
        float[] pose = new float[] {0f, 0f, 0f, 1f};
        for (int i = 0; i < 300; i++) {
            pose = Cv10KitPosePredictor.predict(pose[0], pose[1], pose[2], pose[3], 0.02f, 0f, 0f, 70_000_000L);
        }
        near("300-frame accumulated drift", angleBetween(pose, ID), 0.0, 1e-12);

        System.out.println("\nT9 genuine sustained turn still accumulates correctly");
        // A continuous 0.5 rad/s turn over 100 frames of 70 ms = 3.5 rad total. Sum per-frame
        // applied turns (quaternion angle saturates at pi via acos, so measure incrementally).
        double accumulated = 0.0;
        float[] moving = new float[] {0f, 0f, 0f, 1f};
        for (int i = 0; i < 100; i++) {
            accumulated += Cv10KitPosePredictor.appliedTurn(0.5f, 0f, 0f, 70_000_000L);
            moving = Cv10KitPosePredictor.predict(moving[0], moving[1], moving[2], moving[3], 0.5f, 0f, 0f, 70_000_000L);
        }
        near("100-frame real turn total", accumulated, 3.5, 0.05);
        check("moving quaternion stayed unit-norm",
                Math.abs(Math.sqrt(moving[0]*moving[0]+moving[1]*moving[1]+moving[2]*moving[2]+moving[3]*moving[3]) - 1.0) < 1e-5);

        System.out.println("\n=== RESULT: passed=" + passed + " failed=" + failed + " ===");
        if (failed > 0) System.exit(1);
    }
}
