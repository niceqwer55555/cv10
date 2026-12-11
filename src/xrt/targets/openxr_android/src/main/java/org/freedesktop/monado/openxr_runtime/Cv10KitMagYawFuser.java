package org.freedesktop.monado.openxr_runtime;

/**
 * Self-calibrating magnetometer yaw fusion for the CV10 controller, modelled on the OEM
 * {@code libVR6Dof.so!ARVR_CONTROLLER::ComplementaryFilter::GpeAhrs} / "PoseWithMagCalibration"
 * path. Pure Java, no Android/native dependency, driven by {@code MagYawSelfTest} on the JVM.
 *
 * <h2>Why this exists</h2>
 * The controller's 6-axis IMU integrates gyro rate for yaw. After bias learning a small residual
 * rate (~0.005 rad/s, see Cv10KitTrackingService's "18 deg/min of yaw drift" comment) integrates
 * into a steadily rotating controller. Pitch/roll are corrected by the accelerometer, but yaw has
 * no absolute reference without a magnetometer. The OEM PC library fixes exactly this with a
 * geomagnetic AHRS ({@code GpeAhrs}) fed by the compass sample that the HID also carries
 * ({@code magn:x,y,z,magAccuracy} in {@code Hmd.dll}).
 *
 * <h2>Why self-calibration (no hard-coded scale)</h2>
 * The CV10 HID exposes the magnetometer as three UNSIGNED 16-bit words at report offsets
 * 0x11/0x13/0x15 with no documented sign or scale. Rather than guess those numbers, this class
 * calibrates them ONLINE from raw words: over a long sliding window it tracks the per-axis min and
 * max. For a compass rotating through all attitudes, the axis extrema bound the ellipse, so
 * {@code center = (max+min)/2} is the hard-iron offset and {@code radius = (max-min)/2} is the
 * soft-iron scale. This removes both the sign ambiguity (the world-frame fit picks it up) and the
 * unknown scale — the two reasons the raw words were previously left unused.
 *
 * <h2>What it does NOT do</h2>
 * It never writes absolute yaw from a single magnetic reading (indoor magnetic anomalies would
 * snap the controller). It only applies a SMALL corrective rate toward the geomagnetic heading,
 * and only while the hand is still and the field is sane. Disabling it (default) leaves the
 * existing gyro-only yaw untouched, so this is an additive, switchable fix.
 */
public final class Cv10KitMagYawFuser {

    /** Number of samples before the hard/soft-iron estimate is considered usable. */
    private final int warmupSamples;

    /** Fastest rate (rad/s) at which the magnetic correction is trusted as motion-free. */
    private final float stillGyroRad;

    /** Maximum correction rate (rad/s) applied per second — deliberately tiny to avoid snapping. */
    private final float maxCorrectionRadPerSec;

    /**
     * Sign of the world-frame yaw correction. -1 (default) drives an estimated yaw that drifted
     * +delta back toward zero; +1 flips it. Exposed because it depends on the quaternion
     * multiplication convention of the caller (the OEM code has the same convention caveat),
     * and a wrong sign can be fixed on device with one property, no rebuild.
     */
    private volatile float sign = -1f;

    /** Acceptable field-magnitude window, relative to the running median length (0.7..1.3). */
    private final float magLo, magHi;

    // Per-axis running extrema for hard/soft-iron self calibration (raw unsigned words).
    private float minX = Float.POSITIVE_INFINITY, maxX = Float.NEGATIVE_INFINITY;
    private float minY = Float.POSITIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
    private float minZ = Float.POSITIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
    private int samples;

    /** Smoothed field length, for anomaly rejection (raw words, pre-calibration). */
    private float fieldLen = Float.NaN;

    /** Smoothed hard-iron-corrected field length, for anomaly rejection once calibrated. */
    private float fieldLenCal = Float.NaN;

    /** Whether calibration has collected enough spread to be trusted. */
    private boolean calibrated;

    public Cv10KitMagYawFuser() {
        this(600, 0.05f, 0.25f, 0.70f, 1.30f);
    }

    public Cv10KitMagYawFuser(int warmupSamples, float stillGyroRad,
                              float maxCorrectionRadPerSec, float magLo, float magHi) {
        this.warmupSamples = warmupSamples;
        this.stillGyroRad = stillGyroRad;
        this.maxCorrectionRadPerSec = maxCorrectionRadPerSec;
        this.magLo = magLo;
        this.magHi = magHi;
    }

    /**
     * Feed one magnetometer sample (raw words) to update the online hard/soft-iron estimate.
     * Call this on EVERY sample, moving or not — the extrema need attitude diversity to converge,
     * and a moving hand supplies that diversity.
     *
     * @param mx,my,mz raw unsigned magnetometer words from Cv10KitReport.Hand
     */
    public void observe(float mx, float my, float mz) {
        if (!Float.isFinite(mx) || !Float.isFinite(my) || !Float.isFinite(mz)) return;
        if (mx < minX) minX = mx;
        if (mx > maxX) maxX = mx;
        if (my < minY) minY = my;
        if (my > maxY) maxY = my;
        if (mz < minZ) minZ = mz;
        if (mz > maxZ) maxZ = mz;
        samples++;

        float len = (float) Math.sqrt((double) mx * mx + my * my + mz * mz);
        if (Float.isFinite(len)) {
            fieldLen = Float.isNaN(fieldLen) ? len : fieldLen + 0.01f * (len - fieldLen);
        }

        // Calibration is usable once we have enough samples AND the field shows real spread.
        // A hand that yaws in place varies only the two horizontal body axes; the vertical axis
        // stays constant, so requiring all three to vary would never calibrate a level compass.
        // Require at least two axes with >10% of the largest spread — enough to define the
        // hard-iron centre / soft-iron radii, while a stationary or zero field still fails.
        if (samples >= warmupSamples) {
            float sx = maxX - minX, sy = maxY - minY, sz = maxZ - minZ;
            float floor = Math.max(sx, Math.max(sy, sz)) * 0.10f;
            int varied = (sx > floor ? 1 : 0) + (sy > floor ? 1 : 0) + (sz > floor ? 1 : 0);
            calibrated = varied >= 2;
        }

        // Track the hard-iron-corrected field length once calibrated. This — not the raw word
        // length (which is dominated by the ~32768 unsigned offset) — is what detects a nearby
        // magnet: only the deviation from the centre carries magnetic magnitude information.
        if (calibrated) {
            float cx = 0.5f * (minX + maxX), cy = 0.5f * (minY + maxY), cz = 0.5f * (minZ + maxZ);
            float rx = 0.5f * (maxX - minX), ry = 0.5f * (maxY - minY), rz = 0.5f * (maxZ - minZ);
            if (rx > 1e-3f && ry > 1e-3f && rz > 1e-3f) {
                // Soft-iron-normalized magnitude — same units correction() uses for blen.
                float bx = (mx - cx) / rx, by = (my - cy) / ry, bz = (mz - cz) / rz;
                float l = (float) Math.sqrt((double) bx * bx + by * by + bz * bz);
                fieldLenCal = Float.isNaN(fieldLenCal) ? l : fieldLenCal + 0.01f * (l - fieldLenCal);
            }
        }
    }

    /**
     * Compute a small yaw-correction rate (rad/s, world frame) that pulls the integrated yaw
     * toward geomagnetic north. Returns 0 unless the hand is still, calibration is valid and the
     * field magnitude is sane. The caller integrates this rate alongside the gyro (deadbanded)
     * rate; because it is capped and gated, it removes slow drift without visible snapping.
     *
     * <p>Frame convention matches Cv10KitTrackingService: the published quaternion maps body to
     * world with world +Y up, and "yaw" is rotation about world +Y. Gravity-free magnetic north
     * is derived from the horizontal projection of the calibrated field.</p>
     *
     * @param qx,qy,qz,qw current body->world orientation (x,y,z,w)
     * @param mx,my,mz    raw magnetometer words at this instant
     * @param gx,gy,gz    body-frame gyro rate (rad/s), for the stillness gate
     * @return world-frame yaw correction rate (rad/s), nonzero only when safe to apply
     */
    public float correction(float qx, float qy, float qz, float qw,
                            float mx, float my, float mz,
                            float gx, float gy, float gz) {
        if (!calibrated) return 0f;
        if (!Float.isFinite(qx) || !Float.isFinite(qy) || !Float.isFinite(qz) || !Float.isFinite(qw))
            return 0f;
        if (!Float.isFinite(mx) || !Float.isFinite(my) || !Float.isFinite(mz)) return 0f;
        if (!Float.isFinite(gx) || !Float.isFinite(gy) || !Float.isFinite(gz)) return 0f;

        // Stillness gate: only correct yaw when the hand is essentially motionless. A moving
        // hand has linear acceleration whose magnetic reading is still fine, but a fast wrist
        // rotation makes AHRS fusion unreliable and the user would feel any pull.
        float gyroMag = (float) Math.sqrt((double) gx * gx + gy * gy + gz * gz);
        if (gyroMag > stillGyroRad) return 0f;

        // Hard-iron removal + soft-iron normalization to a unit sphere in raw space.
        float cx = 0.5f * (minX + maxX), cy = 0.5f * (minY + maxY), cz = 0.5f * (minZ + maxZ);
        float rx = 0.5f * (maxX - minX), ry = 0.5f * (maxY - minY), rz = 0.5f * (maxZ - minZ);
        if (rx < 1e-3f || ry < 1e-3f || rz < 1e-3f) return 0f;

        // Field sanity: reject local magnetic anomalies (motors, magnets) whose magnitude
        // departs strongly from the learned baseline. Compare hard-iron-CORRECTED lengths —
        // the raw word length is dominated by the unsigned ~32768 offset and cannot detect a
        // nearby magnet. Use the same soft-iron-normalized magnitude the heading uses.
        float bx = (mx - cx) / rx, by = (my - cy) / ry, bz = (mz - cz) / rz;
        float blen = (float) Math.sqrt((double) bx * bx + by * by + bz * bz);
        if (!Float.isFinite(fieldLenCal) || fieldLenCal <= 1e-3f) return 0f;
        if (blen < fieldLenCal * magLo || blen > fieldLenCal * magHi) return 0f;

        // Rotate the calibrated field into the WORLD frame using the current attitude.
        float[] world = rotateByQuat(qx, qy, qz, qw, bx, by, bz);
        // Horizontal (world X/Z) projection: magnetic north direction in the ground plane.
        float hx = world[0], hz = world[2];
        float hmag = (float) Math.sqrt((double) hx * hx + hz * hz);
        if (hmag < 0.15f) return 0f; // near vertical field -> heading ill-conditioned (high latitude)
        hx /= hmag; hz /= hmag;

        // The horizontal field should be a FIXED world direction when the controller is still.
        // Its X component encodes the heading error relative to the latched reference. We latch
        // the first valid horizontal heading as the reference and drive the difference to zero.
        if (Float.isNaN(refHx)) {
            refHx = hx; refHz = hz;
            return 0f;
        }
        // Signed angle from reference (hx,hz) to current (hx,hz) about world +Y.
        // cross_y = ref_z*cur_x - ref_x*cur_z ; dot = ref·cur (both unit in XZ).
        float crossY = refHz * hx - refHx * hz;
        float dot = refHx * hx + refHz * hz;
        float err = (float) Math.atan2(crossY, dot); // (-pi, pi]

        // err is the field's rotation about world +Y from the latched reference. If the
        // controller's estimated yaw drifted +delta while the physical heading held, the field
        // appears rotated +delta (R_est = Ry(delta)*R_true), so the correction must be -delta.
        // sign (-1 by default) applies that; a wrong convention is fixed on device via setprop.
        // The reference is slowly re-centered so genuine geographic change is tracked without
        // the fusion chasing its own correction.
        float rate = clamp(sign * err * 0.5f, -maxCorrectionRadPerSec, maxCorrectionRadPerSec);
        refHx += 0.001f * (hx - refHx);
        refHz += 0.001f * (hz - refHz);
        float rn = (float) Math.sqrt((double) refHx * refHx + refHz * refHz);
        if (rn > 1e-6f) { refHx /= rn; refHz /= rn; }
        return rate;
    }

    /** Latched horizontal magnetic reference (world X/Z), NaN until first valid reading. */
    private float refHx = Float.NaN, refHz = Float.NaN;

    /** Rotate a body-frame vector into the world frame by quaternion q (body->world). */
    private static float[] rotateByQuat(float qx, float qy, float qz, float qw,
                                        float vx, float vy, float vz) {
        // t = 2 * (q_vec x v); v' = v + q_w*t + (q_vec x t)
        float tx = 2f * (qy * vz - qz * vy);
        float ty = 2f * (qz * vx - qx * vz);
        float tz = 2f * (qx * vy - qy * vx);
        return new float[] {
                vx + qw * tx + (qy * tz - qz * ty),
                vy + qw * ty + (qz * tx - qx * tz),
                vz + qw * tz + (qx * ty - qy * tx)
        };
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public boolean calibrated() { return calibrated; }
    public int samples() { return samples; }
    public void setSign(float s) { this.sign = s >= 0f ? 1f : -1f; }
    public float sign() { return sign; }

    /** Reset calibration and latched reference (call on recenter / session restart). */
    public void reset() {
        minX = minY = minZ = Float.POSITIVE_INFINITY;
        maxX = maxY = maxZ = Float.NEGATIVE_INFINITY;
        samples = 0;
        fieldLen = Float.NaN;
        calibrated = false;
        refHx = Float.NaN; refHz = Float.NaN;
    }
}
