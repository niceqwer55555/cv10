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
 * <p>The gyro-to-accel axis-misalignment quaternion is folded into the accel matrix exactly
 * as the stock wrapper does: {@code accelToGyro = inverseRotation(gyroToAccel)} is left-
 * multiplied onto the accel scale/misalign matrix before it is handed to the SDK. Bringing the
 * accelerometer into the gyroscope's frame removes the residual cross-axis tilt between the two
 * sensors (the stock kit's {@code gyroToAccel} is a near-identity ~0.002 rad quaternion, but the
 * full matrix is applied so this path stays byte-for-byte aligned with {@code Cv10KitSlamParameters}).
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

    /** Without gyroToAccel: legacy 6-arg path, no axis-misalignment rotation. */
    Cv10KitImuCalibrator(double[] gyroScale, double[] gyroMis, double[] gyroBias,
                         double[] accelScale, double[] accelMis, double[] accelBias) {
        this(gyroScale, gyroMis, gyroBias, accelScale, accelMis, accelBias, null);
    }

    /** With gyroToAccel (x,y,z,w quaternion): folds accelToGyro into the accel matrix. */
    Cv10KitImuCalibrator(double[] gyroScale, double[] gyroMis, double[] gyroBias,
                         double[] accelScale, double[] accelMis, double[] accelBias,
                         double[] gyroToAccel) {
        boolean ok = gyroScale != null && gyroMis != null && gyroBias != null
                && accelScale != null && accelMis != null && accelBias != null
                && gyroScale.length == 3 && gyroMis.length == 3 && gyroBias.length == 3
                && accelScale.length == 3 && accelMis.length == 3 && accelBias.length == 3;
        gyroM = ok ? scaleMatrix(gyroScale, gyroMis) : identity();
        double[] accelScaleM = ok ? scaleMatrix(accelScale, accelMis) : identity();
        gyroB = ok ? transformedBias(gyroM, gyroBias) : new double[3];
        // Match Cv10KitSlamParameters: transformedBias is derived from the pure scale matrix,
        // then accelToGyro is left-multiplied onto the matrix only (the SDK applies the same
        // accelToGyro * accel matrix with the scale-derived transformed bias).
        accelB = ok ? transformedBias(accelScaleM, accelBias) : new double[3];
        double[] rot = inverseRotation(gyroToAccel);
        accelM = rot != null ? multiply(rot, accelScaleM) : accelScaleM;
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
        // Full row-major 3x3 multiply. Pure scale/misalign matrices are upper triangular
        // (m[3]=m[6]=m[7]=0) so this is identical to the old shortcut for those; folding in
        // gyroToAccel makes the accel matrix general, which needs all nine entries.
        double cx = m[0] * x + m[1] * y + m[2] * z + b[0];
        double cy = m[3] * x + m[4] * y + m[5] * z + b[1];
        double cz = m[6] * x + m[7] * y + m[8] * z + b[2];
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

    /** accelToGyro = inverse(gyroToAccel) as a row-major 3x3 matrix; null if unusable. */
    private static double[] inverseRotation(double[] q) {
        if (q == null || q.length != 4) return null;
        double norm = q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3];
        if (!Double.isFinite(norm) || norm == 0) return null;
        return rotation(new double[] {-q[0]/norm, -q[1]/norm, -q[2]/norm, q[3]/norm});
    }

    /** Quaternion (x,y,z,w) to row-major 3x3 rotation, identical to the stock wrapper. */
    private static double[] rotation(double[] q) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        return new double[] {
                w*w + x*x - y*y - z*z, 2*(x*y - w*z), 2*(x*z + w*y),
                2*(x*y + w*z), w*w - x*x + y*y - z*z, 2*(y*z - w*x),
                2*(x*z - w*y), 2*(y*z + w*x), w*w - x*x - y*y + z*z
        };
    }

    /** Row-major 3x3 multiply: left * right. */
    private static double[] multiply(double[] left, double[] right) {
        double[] p = new double[9];
        for (int r = 0; r < 3; r++)
            for (int c = 0; c < 3; c++)
                for (int k = 0; k < 3; k++) p[r*3 + c] += left[r*3 + k] * right[k*3 + c];
        return p;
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
