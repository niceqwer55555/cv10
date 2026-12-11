// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * Applies the OEM per-device IMU calibration to the raw gyro/accel words in the Java
 * (Mahony) orientation path, matching what the stock SDK modules already do internally.
 *
 * <p>The CV10 HID exposes the exact same calibration the PC driver reads from its XML —
 * {@code Cv10KitCalibration.ImuCalibration} parses gyroBias/Scale/Misalignment and
 * accelBias/Scale/Misalignment. {@code Cv10KitSlamParameters}/{@code Cv10KitHandParameters}
 * already feed those numbers to the stock {@code libarvr_slam.so}/{@code libVR6Dof.so}, but
 * the Java fallback orientation integrator historically consumed the raw HID values. On
 * non-NPU hosts (where the hand SDK returns state 255) that fallback is the primary source,
 * so an uncalibrated gyro bias integrates into a visible yaw drift.
 *
 * <p>Compensation model (identical to the stock wrapper's effect):
 * {@code compensated = M * raw - bias}, where {@code M} is the upper-triangular
 * scale+misalignment matrix built exactly as in {@code Cv10KitSlamParameters.scaleMatrix}.
 * The stock wrapper submits {@code transformedBias = -M^-1 * bias} and internally computes
 * {@code M*raw + transformedBias}, which is algebraically {@code M*raw - bias}; computing it
 * directly here avoids a redundant matrix inversion.
 *
 * <p>The small gyro-to-accel rotation in the calibration is intentionally omitted: it is a
 * near-identity quaternion (~0.002 rad on the stock kit), is used only by the head SLAM path,
 * and mixing it into the Mahony accel/gyro pair (which share one body frame there) would add
 * a frame inconsistency far larger than its ~0.2% magnitude.
 *
 * <p>Pure Java, no Android dependency, so it is JVM-self-testable. Invalid/singular
 * calibration degrades to identity (pass-through) rather than corrupting the pose.
 */
final class Cv10KitImuCalibrator {
    // Row-major 3x3 matrices and the bias subtracted after applying them.
    private final double[] gyroM, gyroB, accelM, accelB;
    private final boolean valid;

    /** Identity calibrator: pass-through, used until a real HID calibration is available. */
    Cv10KitImuCalibrator() {
        gyroM = identity();
        gyroB = new double[3];
        accelM = identity();
        accelB = new double[3];
        valid = true;
    }

    Cv10KitImuCalibrator(double[] gyroScale, double[] gyroMis, double[] gyroBias,
                         double[] accelScale, double[] accelMis, double[] accelBias) {
        boolean ok = gyroScale != null && gyroMis != null && gyroBias != null
                && accelScale != null && accelMis != null && accelBias != null
                && gyroScale.length == 3 && gyroMis.length == 3 && gyroBias.length == 3
                && accelScale.length == 3 && accelMis.length == 3 && accelBias.length == 3;
        gyroM = ok ? scaleMatrix(gyroScale, gyroMis) : identity();
        accelM = ok ? scaleMatrix(accelScale, accelMis) : identity();
        gyroB = ok ? transformedBias(gyroM, gyroBias) : new double[3];
        accelB = ok ? transformedBias(accelM, accelBias) : new double[3];
        valid = ok && finite(gyroM) && finite(accelM) && finite(gyroB) && finite(accelB)
                && gyroM[0] != 0 && gyroM[4] != 0 && gyroM[8] != 0
                && accelM[0] != 0 && accelM[4] != 0 && accelM[8] != 0;
    }

    boolean valid() { return valid; }

    /** Apply gyro calibration, returning {x, y, z} in rad/s. */
    float[] gyro(float gx, float gy, float gz) {
        return apply(gyroM, gyroB, gx, gy, gz);
    }

    /** Apply accelerometer calibration, returning {x, y, z} in m/s^2. */
    float[] accel(float ax, float ay, float az) {
        return apply(accelM, accelB, ax, ay, az);
    }

    private static float[] apply(double[] m, double[] b, float x, float y, float z) {
        if (!valid(x) || !valid(y) || !valid(z)) return new float[] {x, y, z};
        // M is upper triangular: [s0, s0*m0, s0*m1; 0, s1, s1*m2; 0, 0, s2].
        double cx = m[0] * x + m[1] * y + m[2] * z + b[0];
        double cy = m[4] * y + m[5] * z + b[1];
        double cz = m[8] * z + b[2];
        if (!Double.isFinite(cx) || !Double.isFinite(cy) || !Double.isFinite(cz))
            return new float[] {x, y, z};
        return new float[] {(float) cx, (float) cy, (float) cz};
    }

    /** The exact matrix from Cv10KitSlamParameters — kept in sync on purpose. */
    private static double[] scaleMatrix(double[] scale, double[] misalign) {
        return new double[] {
                scale[0], scale[0] * misalign[0], scale[0] * misalign[1],
                0, scale[1], scale[1] * misalign[2],
                0, 0, scale[2]
        };
    }

    /** -M^-1 * bias, identical to Cv10KitSlamParameters.transformedBias. */
    private static double[] transformedBias(double[] m, double[] bias) {
        double z = -bias[2] / m[8];
        double y = (-bias[1] - m[5] * z) / m[4];
        double x = (-bias[0] - m[1] * y - m[2] * z) / m[0];
        return new double[] {x, y, z};
    }

    private static double[] identity() {
        return new double[] {1, 0, 0, 0, 1, 0, 0, 0, 1};
    }

    private static boolean finite(double[] a) {
        for (double v : a) if (!Double.isFinite(v)) return false;
        return true;
    }

    private static boolean valid(float v) { return Float.isFinite(v); }
}
