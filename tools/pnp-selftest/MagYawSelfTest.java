package org.freedesktop.monado.openxr_runtime;

/**
 * JVM self-test for {@link Cv10KitMagYawFuser}, the self-calibrating geomagnetic yaw fusion.
 * No Android/native dependency. Run:
 * <pre>
 *   javac -d /tmp/magyaw Cv10KitMagYawFuser.java MagYawSelfTest.java
 *   java -cp /tmp/magyaw org.freedesktop.monado.openxr_runtime.MagYawSelfTest
 * </pre>
 */
public final class MagYawSelfTest {
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }

    static void near(String name, double got, double want, double tol) {
        check(name + " (got=" + String.format("%.6f", got) + " want=" + String.format("%.6f", want) + ")",
                Math.abs(got - want) <= tol);
    }

    /** Quaternion about world Y by angle a: (0, sin(a/2), 0, cos(a/2)). */
    static float[] yawQuat(double a) {
        return new float[] {0f, (float) Math.sin(a / 2), 0f, (float) Math.cos(a / 2)};
    }

    /**
     * Simulate a raw magnetometer reading. The earth field is fixed in WORLD coordinates with a
     * horizontal (north, +Z) part and a vertical (+Y) part; the controller is rotated by
     * yaw (about world Y) and pitch (about world X). The reading is that world field expressed in
     * the BODY frame, plus hard-iron offset b and per-axis scale s, mapped into the UNSIGNED
     * 16-bit domain (centre ~32768) like the HID.
     */
    static float[] magReading(double yaw, double pitch, double[] b, double[] s,
                              double bh, double bv) {
        // World field vector (up is +Y, north is +Z).
        double[] w = {0.0, bv, bh};
        // Body = R^T * world, with R = Ry(yaw) * Rx(pitch) (body->world).
        // Apply inverse rotations: Rx(-pitch) then Ry(-yaw).
        double cy = Math.cos(-yaw), sy = Math.sin(-yaw);
        double cp = Math.cos(-pitch), sp = Math.sin(-pitch);
        // Rx(-pitch): rotates about X.
        double y1 = cp * w[1] - sp * w[2];
        double z1 = sp * w[1] + cp * w[2];
        double x1 = w[0];
        // Ry(-yaw): rotates about Y.
        double x2 = cy * x1 + sy * z1;
        double z2 = -sy * x1 + cy * z1;
        double y2 = y1;
        return new float[] {
                (float) (32768 + b[0] + x2 * s[0]),
                (float) (32768 + b[1] + y2 * s[1]),
                (float) (32768 + b[2] + z2 * s[2])
        };
    }

    /** yaw-only reading with zero vertical field (backwards-compatible shorthand). */
    static float[] magReading(double yaw, double[] b, double[] s, double field) {
        return magReading(yaw, 0.0, b, s, field, 0.0);
    }

    /**
     * Reading with a FULL 3x3 soft-iron matrix (scale + cross-axis misalignment). body = M * R^T*w
     * with M having off-diagonal shears, so the locus is a TILTED ellipsoid that a diagonal
     * (per-axis) soft-iron fit cannot undo. Column-major 9 entries, row r col c = M[r*3+c].
     */
    static float[] magReadingShear(double yaw, double pitch, double[] b, double[] M,
                                   double bh, double bv) {
        return magReadingShear(yaw, pitch, 0.0, b, M, bh, bv);
    }

    /** Full 3-DOF variant: world->body rotation R^T, then reading = M * (R^T * world). */
    static float[] magReadingShear(double yaw, double pitch, double roll, double[] b, double[] M,
                                   double bh, double bv) {
        double[] w = {0.0, bv, bh};
        // Inverse rotations to express the world field in the body frame: Rz(-roll),
        // Rx(-pitch), Ry(-yaw), matching the yaw/pitch order of magReading().
        double cr = Math.cos(-roll), sr = Math.sin(-roll);
        double x1 = cr*w[0] - sr*w[1];
        double y1 = sr*w[0] + cr*w[1];
        double z1 = w[2];
        double cp = Math.cos(-pitch), sp = Math.sin(-pitch);
        double y2 = cp*y1 - sp*z1;
        double z2 = sp*y1 + cp*z1;
        double cy = Math.cos(-yaw), sy = Math.sin(-yaw);
        double x3 = cy*x1 + sy*z2;
        double z3 = -sy*x1 + cy*z2;
        double[] body = {x3, y2, z3};
        double[] out = new double[3];
        for (int r = 0; r < 3; r++)
            out[r] = M[r*3]*body[0] + M[r*3+1]*body[1] + M[r*3+2]*body[2];
        return new float[] {
                (float)(32768 + b[0] + out[0]),
                (float)(32768 + b[1] + out[1]),
                (float)(32768 + b[2] + out[2])
        };
    }

    /** Hamilton product a⊗b, matching Cv10KitTrackingService.quatMul. */
    static float[] quatMul(float[] a, float[] b) {
        float ax=a[0],ay=a[1],az=a[2],aw=a[3], bx=b[0],by=b[1],bz=b[2],bw=b[3];
        return new float[] {
                aw*bx + ax*bw + ay*bz - az*by,
                aw*by - ax*bz + ay*bw + az*bx,
                aw*bz + ax*by - ay*bx + az*bw,
                aw*bw - ax*bx - ay*by - az*bz
        };
    }

    public static void main(String[] args) {
        System.out.println("=== Cv10KitMagYawFuser self-test ===");

        double[] hardIron = {520.0, -330.0, 810.0};   // unknown to the fuser
        double[] scale = {140.0, 138.0, 142.0};       // unknown to the fuser
        double field = 1000.0;

        // --- T1: not calibrated before warmup -> no correction ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            float[] q = yawQuat(0.3);
            float[] m = magReading(0.0, hardIron, scale, field);
            check("T1 uncalibrated returns zero", f.correction(q[0],q[1],q[2],q[3], m[0],m[1],m[2], 0,0,0) == 0f);
        }

        // A realistic earth field: horizontal north +Z, vertical +Y (inclination ~45 deg).
        double bh = field, bv = 700.0;

        // --- T2: self-calibration converges despite hard-iron + unknown scale (attitude diversity) ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            for (int i = 0; i < 1500; i++) {
                // Sweep yaw a full turn and rock pitch so all three axes see spread.
                double yaw = 2 * Math.PI * i / 1500.0;
                double pitch = 0.6 * Math.sin(2 * 2 * Math.PI * i / 1500.0);
                float[] m = magReading(yaw, pitch, hardIron, scale, bh, bv);
                f.observe(m[0], m[1], m[2]);
            }
            check("T2 calibrated after diverse samples", f.calibrated());
            check("T2 sample count tracked", f.samples() == 1500);
        }

        // Calibrate a fresh fuser with a full 3D attitude sweep returning to yaw=0.
        java.util.function.Consumer<Cv10KitMagYawFuser> sweep = f -> {
            for (int i = 0; i < 1500; i++) {
                double yaw = 2 * Math.PI * i / 1500.0;
                double pitch = 0.6 * Math.sin(2 * 2 * Math.PI * i / 1500.0);
                float[] m = magReading(yaw, pitch, hardIron, scale, bh, bv);
                f.observe(m[0], m[1], m[2]);
            }
        };

        // --- T3: yaw drift is pulled back toward the latched heading ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            // Latch reference at yaw=0 / level (pitch=0).
            float[] m0 = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            float[] q0 = yawQuat(0.0);
            f.correction(q0[0],q0[1],q0[2],q0[3], m0[0],m0[1],m0[2], 0,0,0);

            // The controller's estimated yaw has drifted +0.20 rad, but the physical compass
            // still reads the true (unchanged) heading. Feeding the drifted quaternion must
            // produce a bounded, nonzero correction back toward the reference.
            double drifted = 0.20;
            float[] qd = yawQuat(drifted);
            float[] md = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            float rate = f.correction(qd[0],qd[1],qd[2],qd[3], md[0],md[1],md[2], 0,0,0);
            check("T3 correction nonzero under drift", Math.abs(rate) > 1e-4f);
            check("T3 correction capped", Math.abs(rate) <= 0.25f + 1e-6f);
        }

        // --- T4: adaptive gain — correction stays ON during motion, cuts only when violent ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            // Latch the reference first at rest.
            float[] m0 = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            float[] q0 = yawQuat(0.0);
            f.correction(q0[0],q0[1],q0[2],q0[3], m0[0],m0[1],m0[2], 0,0,0);
            float[] q = yawQuat(0.1);
            float[] m = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            // 0.8 rad/s used to be hard-gated off (the drift bug); it must now still correct.
            float movingRate = f.correction(q[0],q[1],q[2],q[3], m[0],m[1],m[2], 0.8f,0f,0f);
            check("T4 correction ACTIVE during normal motion", Math.abs(movingRate) > 1e-4f);
            // Still gain must be >= motion gain (adaptive schedule).
            float stillRate = f.correction(q[0],q[1],q[2],q[3], m[0],m[1],m[2], 0f,0f,0f);
            check("T4 still gain >= motion gain", Math.abs(stillRate) >= Math.abs(movingRate) - 1e-6f);
            // Violent rotation (>3 rad/s) must still cut off to protect AHRS.
            check("T4 violent rotation cuts correction",
                    f.correction(q[0],q[1],q[2],q[3], m[0],m[1],m[2], 4.0f,0f,0f) == 0f);
        }

        // --- T5: magnetic anomaly (huge magnitude) rejected ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            float[] q = yawQuat(0.1);
            // A near-magnet: field magnitude 5x baseline.
            float[] m = magReading(0.0, 0.0, hardIron, scale, bh * 5, bv * 5);
            check("T5 anomaly rejected",
                    f.correction(q[0],q[1],q[2],q[3], m[0],m[1],m[2], 0,0,0) == 0f);
        }

        // --- T6: bad inputs (NaN quaternion, NaN mag) never produce correction ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            float[] q = yawQuat(0.1);
            float[] m = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            check("T6 NaN quaternion safe",
                    f.correction(Float.NaN,q[1],q[2],q[3], m[0],m[1],m[2], 0,0,0) == 0f);
            check("T6 NaN mag safe",
                    f.correction(q[0],q[1],q[2],q[3], Float.NaN,m[1],m[2], 0,0,0) == 0f);
            f.observe(Float.NaN, 1f, 2f);
            check("T6 observe ignores NaN", f.samples() == 1500);
        }

        // --- T7: reset clears calibration ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            f.reset();
            check("T7 reset clears calibrated", !f.calibrated());
            check("T7 reset clears samples", f.samples() == 0);
        }

        // --- T8: no attitude diversity -> never calibrates (a still compass can't define scale) ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            float[] m = magReading(0.0, hardIron, scale, field);
            for (int i = 0; i < 2000; i++) f.observe(m[0], m[1], m[2]);
            check("T8 no diversity stays uncalibrated", !f.calibrated());
        }

        // --- T9: closed loop — repeated correction converges yaw back toward the reference ---
        // This validates the sign convention numerically, not just "nonzero rate".
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            // Latch at true heading 0.
            float[] m0 = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            float[] q0 = yawQuat(0.0);
            f.correction(q0[0],q0[1],q0[2],q0[3], m0[0],m0[1],m0[2], 0,0,0);

            // Simulate an estimate drifted +0.30 rad while true heading stays 0. Apply the
            // correction rate as a world-Y rotation of the quaternion each 10 ms step.
            double estYaw = 0.30;
            double after1s = 0;
            for (int step = 0; step < 600; step++) {
                float[] qe = yawQuat(estYaw);
                // Physical compass still points at true heading 0 -> reading is magReading(0).
                float[] me = magReading(0.0, 0.0, hardIron, scale, bh, bv);
                float rate = f.correction(qe[0],qe[1],qe[2],qe[3], me[0],me[1],me[2], 0,0,0);
                estYaw += rate * 0.010; // integrate correction at 100 Hz
                if (step == 100) after1s = estYaw;
            }
            // Monotonic convergence (not divergence/oscillation) proves the sign and loop are
            // correct. The reference is now FIXED (no self-absorption), so drift is fully
            // pulled back rather than being adopted as a new heading.
            check("T9 closed loop converges toward zero (sign correct)", Math.abs(estYaw) < 0.06);
            check("T9 convergence is monotonic", after1s < 0.30 && estYaw < after1s);
        }

        // --- T10: exact integration path used by Cv10KitTrackingService (dtNs->s + quatMul left) ---
        // Guards against the easy unit error (ns->s must be 1e-9, not 1e-6) and against applying
        // the world-Y delta on the wrong side of the quaternion.
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            float[] m0 = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            float[] q0 = yawQuat(0.0);
            f.correction(q0[0],q0[1],q0[2],q0[3], m0[0],m0[1],m0[2], 0,0,0);

            // Track a full quaternion (not just a scalar yaw), applying corrections exactly as
            // the service does: dq = (0,sin(a/2),0,cos(a/2)), q = quatMul(dq, q), a=rate*dtNs*1e-9.
            float[] q = yawQuat(0.30);
            long dtNs = 10_000_000L; // 10 ms at 100 Hz
            for (int step = 0; step < 600; step++) {
                float[] me = magReading(0.0, 0.0, hardIron, scale, bh, bv);
                float rate = f.correction(q[0],q[1],q[2],q[3], me[0],me[1],me[2], 0,0,0);
                float a = rate * dtNs * 1e-9f;
                float[] dq = {0f, (float)Math.sin(a*0.5f), 0f, (float)Math.cos(a*0.5f)};
                q = quatMul(dq, q);
                float n = (float)Math.sqrt(q[0]*q[0]+q[1]*q[1]+q[2]*q[2]+q[3]*q[3]);
                q = new float[]{q[0]/n,q[1]/n,q[2]/n,q[3]/n};
            }
            // Recover the yaw of the converged quaternion; must end near true heading 0.
            double finalYaw = 2 * Math.atan2(q[1], q[3]);
            check("T10 service-path converges (unit + side correct)", Math.abs(finalYaw) < 0.06);
        }

        // --- T11-T13: full 3x3 soft-iron with cross-axis shear (tilted ellipsoid) ---
        // A diagonal per-axis fit cannot undo a tilted ellipsoid; the full covariance-based
        // Cholesky whitening can. These tests prove the cross-axis terms are actually handled.
        {
            double[] sb = {410.0, -260.0, 730.0};          // hard iron, unknown to fuser
            double[] shear = new double[] {                 // full soft-iron matrix M (row-major)
                    1.00,  0.35, -0.10,
                   -0.18,  1.00,  0.24,
                    0.12, -0.20,  0.95
            };
            // Sweep all three attitude DOFs so the field covers the whole ellipsoid; otherwise
            // a rank-deficient sample set biases Σ and the whitened length varies with direction.
            java.util.function.Consumer<Cv10KitMagYawFuser> shearSweep = f -> {
                for (int i = 0; i < 2400; i++) {
                    double yaw = 2*Math.PI*i/2400.0;
                    double pitch = 0.6*Math.sin(3*2*Math.PI*i/2400.0);
                    double roll = 0.5*Math.sin(2*2*Math.PI*i/2400.0);
                    float[] m = magReadingShear(yaw, pitch, roll, sb, shear, bh, bv);
                    f.observe(m[0], m[1], m[2]);
                }
            };

            // T11: a sheared ellipsoid still calibrates, and the FULL matrix path is selected.
            {
                Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
                shearSweep.accept(f);
                check("T11 sheared ellipsoid calibrated", f.calibrated());
                check("T11 full 3x3 ellipsoid selected", f.fullEllipsoid());
            }

            // T12: closed-loop yaw converges back to the latched heading under cross-axis shear.
            {
                Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
                shearSweep.accept(f);
                float[] m0 = magReadingShear(0.0, 0.0, sb, shear, bh, bv);
                float[] q0 = yawQuat(0.0);
                f.correction(q0[0],q0[1],q0[2],q0[3], m0[0],m0[1],m0[2], 0,0,0);

                double estYaw = 0.30;
                for (int step = 0; step < 800; step++) {
                    float[] qe = yawQuat(estYaw);
                    float[] me = magReadingShear(0.0, 0.0, sb, shear, bh, bv);
                    float rate = f.correction(qe[0],qe[1],qe[2],qe[3], me[0],me[1],me[2], 0,0,0);
                    estYaw += rate * 0.010;
                }
                check("T12 sheared closed loop converges", Math.abs(estYaw) < 0.08);
            }

            // T13: converge from several different pitch offsets — the cross-axis coupling means
            // a diagonal fit would leave a pitch-dependent heading bias; full fit removes it.
            {
                boolean allConverge = true;
                double[] pitches = {-0.5, -0.2, 0.0, 0.3, 0.55};
                for (double pitch : pitches) {
                    Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
                    shearSweep.accept(f);
                    // Latch AND run at the same non-zero pitch.
                    float[] m0 = magReadingShear(0.0, pitch, sb, shear, bh, bv);
                    float[] q0 = yawQuat(0.0);
                    // Feed a few samples at this pitch so fieldLenCal baseline matches.
                    f.correction(q0[0],q0[1],q0[2],q0[3], m0[0],m0[1],m0[2], 0,0,0);
                    double estYaw = 0.25;
                    for (int step = 0; step < 800; step++) {
                        float[] qe = yawQuat(estYaw);
                        float[] me = magReadingShear(0.0, pitch, sb, shear, bh, bv);
                        float rate = f.correction(qe[0],qe[1],qe[2],qe[3], me[0],me[1],me[2], 0,0,0);
                        estYaw += rate * 0.010;
                    }
                    if (!(Math.abs(estYaw) < 0.09)) {
                        allConverge = false;
                        System.out.println("    pitch=" + pitch + " estYaw=" + String.format("%.4f", estYaw));
                    }
                }
                check("T13 converges across pitches (no cross-axis bias)", allConverge);
            }
        }

        // --- T14: convergence while the hand is MOVING (the real "keeps drifting" symptom) ---
        // Gyro bias leaves a residual ~0.01 rad/s. In play the hand never holds still, so an
        // adaptive correction must still bleed it off. This is the regression test for the old
        // still-only gate that made the feature a no-op during gameplay.
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            // Latch at rest.
            float[] m0 = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            f.correction(0f,0f,0f,1f, m0[0],m0[1],m0[2], 0,0,0);

            // Each 10 ms step: gyro integrates a residual +0.008 rad/s drift, while the compass
            // reads the UNCHANGED true heading (magReading(0)). The hand is "moving" (gyroMag
            // ~0.5 rad/s) so only the adaptive floor gain applies. Yaw must stay bounded.
            double estYaw = 0.0;
            final double residualBias = 0.008; // rad/s that bias learning failed to remove
            final double motionGyro = 0.5;     // rad/s — well above the old 0.05 still threshold
            final double dt = 0.010;
            for (int step = 0; step < 900; step++) { // 9 s
                float[] qe = yawQuat(estYaw);
                float[] me = magReading(0.0, 0.0, hardIron, scale, bh, bv);
                float rate = f.correction(qe[0],qe[1],qe[2],qe[3], me[0],me[1],me[2],
                        (float) motionGyro, 0f, 0f);
                estYaw += (residualBias + rate) * dt;
            }
            // Without adaptive correction: 0.008*9 = 0.072 rad unbounded. With it: near zero.
            check("T14 drift bounded during motion (adaptive gain)", Math.abs(estYaw) < 0.04);
        }

        // --- T15: latched reference does NOT self-absorb into the drifting reading ---
        // The old ref += 0.001*(h-ref) fold-in let drift become the new north. Verify that after
        // many corrections under a constant drift, a fresh reading at the TRUE heading still
        // yields a correction of the SAME sign/magnitude (reference stayed put).
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            float[] m0 = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            f.correction(0f,0f,0f,1f, m0[0],m0[1],m0[2], 0,0,0);
            // Drive several corrections at a drifted attitude.
            float[] qd = yawQuat(0.20);
            float[] md = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            float first = 0f, last = 0f;
            for (int step = 0; step < 200; step++) {
                last = f.correction(qd[0],qd[1],qd[2],qd[3], md[0],md[1],md[2], 0,0,0);
                if (step == 0) first = last;
            }
            // With a FIXED reference the correction is stable; with the old self-absorbing
            // reference it would decay toward zero as ref chased the drifted reading.
            check("T15 reference stable across repeated corrections",
                    Math.abs(last) > Math.abs(first) * 0.9f);
        }

        // --- T16: static drift still converges fully (no self-absorption leaves no residual) ---
        {
            Cv10KitMagYawFuser f = new Cv10KitMagYawFuser(600, 0.05f, 0.25f, 0.70f, 1.30f);
            sweep.accept(f);
            float[] m0 = magReading(0.0, 0.0, hardIron, scale, bh, bv);
            f.correction(0f,0f,0f,1f, m0[0],m0[1],m0[2], 0,0,0);
            double estYaw = 0.25;
            for (int step = 0; step < 600; step++) {
                float[] qe = yawQuat(estYaw);
                float[] me = magReading(0.0, 0.0, hardIron, scale, bh, bv);
                float rate = f.correction(qe[0],qe[1],qe[2],qe[3], me[0],me[1],me[2], 0,0,0);
                estYaw += rate * 0.010;
            }
            // Fixed reference pulls all the way back; old self-absorbing ref left a residual.
            check("T16 static drift converges with no residual", Math.abs(estYaw) < 0.03);
        }

        System.out.println("=== " + passed + " passed, " + failed + " failed ===");
        if (failed > 0) System.exit(1);
    }
}
