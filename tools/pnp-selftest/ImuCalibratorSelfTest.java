package org.freedesktop.monado.openxr_runtime;

/**
 * JVM self-test for the OEM IMU calibration compensation.
 * Verifies the compensation math matches the stock SDK formula and that bad input is safe.
 */
public class ImuCalibratorSelfTest {
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    static boolean close(float[] a, double x, double y, double z, double eps) {
        return Math.abs(a[0] - x) < eps && Math.abs(a[1] - y) < eps && Math.abs(a[2] - z) < eps;
    }

    /** Stock SDK bias transform: b' = -M^-1 * bias, where M is the upper-triangular scale matrix. */
    static double[] sdkTransformedBias(double[] scale, double[] mis, double[] bias) {
        double m0 = scale[0], m1 = scale[0] * mis[0], m2 = scale[0] * mis[1];
        double m4 = scale[1], m5 = scale[1] * mis[2], m8 = scale[2];
        double z = -bias[2] / m8;
        double y = (-bias[1] - m5 * z) / m4;
        double x = (-bias[0] - m1 * y - m2 * z) / m0;
        return new double[] {x, y, z};
    }

    public static void main(String[] args) {
        double[] one = {1, 1, 1}, zero = {0, 0, 0};

        // T1: identity calibration -> pass-through.
        {
            Cv10KitImuCalibrator c = new Cv10KitImuCalibrator(one, zero, zero, one, zero, zero);
            check("T1 identity gyro", close(c.gyro(0.1f, -0.2f, 0.3f), 0.1, -0.2, 0.3, 1e-6));
            check("T1 identity accel", close(c.accel(1f, 9.8f, -2f), 1, 9.8, -2, 1e-5));
            check("T1 valid", c.valid());
        }

        // T2: pure bias -> comp = raw - bias.
        {
            double[] gb = {0.003, -0.008, 0.006};
            Cv10KitImuCalibrator c = new Cv10KitImuCalibrator(one, zero, gb, one, zero, zero);
            check("T2 gyro bias removed", close(c.gyro(0.1f, 0.2f, 0.3f),
                    0.1 - 0.003, 0.2 + 0.008, 0.3 - 0.006, 1e-6));
        }

        // T3: pure scale -> comp = scale * raw.
        {
            double[] gs = {1.01, 0.99, 1.02};
            Cv10KitImuCalibrator c = new Cv10KitImuCalibrator(gs, zero, zero, one, zero, zero);
            check("T3 gyro scale applied", close(c.gyro(1f, 1f, 1f), 1.01, 0.99, 1.02, 1e-6));
        }

        // T4: misalignment upper-triangular structure.
        {
            double[] s = {1, 1, 1};
            double[] mis = {0.01, 0.02, 0.03};
            Cv10KitImuCalibrator c = new Cv10KitImuCalibrator(s, mis, zero, s, zero, zero);
            // x' = x + 0.01y + 0.02z ; y' = y + 0.03z ; z' = z
            check("T4 misalign matrix", close(c.gyro(1f, 2f, 3f),
                    1 + 0.02 + 0.06, 2 + 0.09, 3, 1e-6));
        }

        // T5: equivalence with the stock SDK formula M*raw + (-M^-1*bias) == M*raw - bias.
        {
            double[] s = {1.0112, 0.9966, 0.9969};
            double[] mis = {-0.00046, -0.00740, -0.00941};
            double[] b = {-0.00329, -0.00878, 0.00596};
            Cv10KitImuCalibrator c = new Cv10KitImuCalibrator(s, mis, b, one, zero, zero);
            float rawx = 0.12f, rawy = -0.07f, rawz = 0.05f;
            float[] direct = c.gyro(rawx, rawy, rawz);
            // SDK path: transformedBias in bias domain, then SDK computes M*raw + b'.
            double[] bt = sdkTransformedBias(s, mis, b);
            double m0 = s[0], m1 = s[0] * mis[0], m2 = s[0] * mis[1];
            double m4 = s[1], m5 = s[1] * mis[2], m8 = s[2];
            double sx = m0 * rawx + m1 * rawy + m2 * rawz + bt[0];
            double sy = m4 * rawy + m5 * rawz + bt[1];
            double sz = m8 * rawz + bt[2];
            check("T5 SDK formula equivalence", close(direct, sx, sy, sz, 1e-5));
        }

        // T6: real stock kit numbers from vrglass-handler.xml produce sane magnitudes.
        {
            double[] gs = {1.011238626, 0.9966098798, 0.9969219605};
            double[] gm = {-0.0004616316574, -0.007395517189, -0.009409443077};
            double[] gb = {-0.003289935425, -0.008782483092, 0.005958275333};
            double[] as = {0.9995668223, 1.002730865, 1.003577983};
            double[] am = {-0.0002505130934, 0.002513620247, -5.446963597e-05};
            double[] ab = {-0.2380455645, 0.03808864914, -0.0717991335};
            Cv10KitImuCalibrator c = new Cv10KitImuCalibrator(gs, gm, gb, as, am, ab);
            float[] atRest = c.accel(0f, 9.8f, 0f);
            // Zero-rate, gravity-aligned reading should stay near 1g after calibration.
            check("T6 real xml gyro valid", c.valid());
            check("T6 real xml accel near 1g", Math.abs(Math.sqrt(
                    atRest[0]*atRest[0] + atRest[1]*atRest[1] + atRest[2]*atRest[2]) - 9.8) < 0.35);
        }

        // T7: NaN/Inf raw input is passed through unchanged (integrate guards on finite).
        {
            Cv10KitImuCalibrator c = new Cv10KitImuCalibrator(one, zero, zero, one, zero, zero);
            float[] r = c.gyro(Float.NaN, 0.2f, 0.3f);
            check("T7 NaN raw passed through", Float.isNaN(r[0]));
        }

        // T8: invalid calibration (null / singular) degrades to identity, never corrupts.
        {
            Cv10KitImuCalibrator c1 = new Cv10KitImuCalibrator(null, null, null, null, null, null);
            check("T8 null calib invalid", !c1.valid());
            check("T8 null calib passthrough", close(c1.gyro(0.1f, 0.2f, 0.3f), 0.1, 0.2, 0.3, 1e-6));
            double[] sing = {0, 1, 1};
            Cv10KitImuCalibrator c2 = new Cv10KitImuCalibrator(sing, zero, zero, one, zero, zero);
            check("T8 singular rejected", !c2.valid());
        }

        System.out.println("=== " + passed + " passed, " + failed + " failed ===");
        if (failed != 0) System.exit(1);
    }
}
