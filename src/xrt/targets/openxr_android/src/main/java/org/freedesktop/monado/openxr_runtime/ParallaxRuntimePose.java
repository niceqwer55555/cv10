package org.freedesktop.monado.openxr_runtime;

/** Re-bases the factory HMD transform at the visual reference frame and maps locator time to runtime time. */
final class ParallaxRuntimePose {
    static final float DEFAULT_EYE_HEIGHT_M = 1.50f;
    private static final long STALE_NS = 250_000_000L;
    private static final Cv10KitReport.HmdPose REFERENCE =
            Cv10KitReport.HeadPose.hmdFromLocator(0, 0, 0, 0, 0, 0, 1);
    private static final GyroPose.Rotation REFERENCE_INVERSE =
            new GyroPose.Rotation(REFERENCE.qx, REFERENCE.qy, REFERENCE.qz, REFERENCE.qw).normalized().inverse();

    private record TimedPose(long time, double x, double y, double z, GyroPose.Rotation rotation) {}

    private long lastDeviceTime;
    private volatile long hostOffset;
    private volatile TimedPose latest;
    private volatile PlaneCalibration.Floor floor;

    boolean floorActive() { return floor != null; }

    void clearFloor() { floor = null; }

    PlaneCalibration.Floor floorAt(PlaneCalibration.Result result, long now) {
        TimedPose pose = latest;
        if (!optical || !fresh(pose,now) || !Double.isFinite(result.eyeHeight())) return null;
        return PlaneCalibration.Floor.at(new StereoHands.Vec(pose.x,pose.y,pose.z),
                pose.rotation,result.up(),result.eyeHeight());
    }

    void applyFloor(PlaneCalibration.Floor reference) { floor = reference; }
    private final float eyeHeight;
    private final boolean optical;

    ParallaxRuntimePose(float eyeHeight, boolean optical) {
        this.optical = optical;
        this.eyeHeight = eyeHeight >= 0.50f && eyeHeight <= 2.50f ? eyeHeight : DEFAULT_EYE_HEIGHT_M;
    }

    // Called from the HID reader. The lower envelope limits forward skew from USB scheduling delays.
    void observe(long deviceTime, long arrival) {
        long observedOffset = arrival - deviceTime;
        if (lastDeviceTime == 0 || deviceTime <= lastDeviceTime || deviceTime - lastDeviceTime > STALE_NS) {
            latest = null;
            floor = null;
            hostOffset = observedOffset;
        } else {
            hostOffset = Math.min(observedOffset, hostOffset + (deviceTime - lastDeviceTime) / 1000);
        }
        lastDeviceTime = deviceTime;
    }

    void publish(GyroPose.Sample sample) {
        if (sample == null) {
            latest = null;
            return;
        }
        long time = sample.time() + hostOffset;
        TimedPose previous = latest;
        if (lastDeviceTime == 0 || previous != null && time <= previous.time()) return;
        var locator = sample.locator();
        var q = locator.rotation();
        GyroPose.Rotation rotated, translated;
        if (optical) {
            // Same worn locator axes as the LED reconstruction. Relative poses need a basis
            // change on both sides. Rotate the lever arm about the locator IMU first.
            var eye = new GyroPose.Rotation(0, -0.021, 0.055, 0);
            var lever = q.multiply(eye).multiply(q.inverse());
            translated = new GyroPose.Rotation(locator.y() + lever.y() - eye.y(),
                    -locator.x() - lever.x(), locator.z() + lever.z() - eye.z(), 0);
            rotated = new GyroPose.Rotation(q.y(), -q.x(), q.z(), q.w()).normalized();
        } else {
            var factory = Cv10KitReport.HeadPose.hmdFromLocator(
                    (float) locator.x(), (float) locator.y(), (float) locator.z(),
                    (float) q.x(), (float) q.y(), (float) q.z(), (float) q.w());
            var displaced = new GyroPose.Rotation(factory.x - REFERENCE.x, factory.y - REFERENCE.y,
                    factory.z - REFERENCE.z, 0);
            translated = REFERENCE_INVERSE.multiply(displaced).multiply(REFERENCE_INVERSE.inverse());
            rotated = REFERENCE_INVERSE.multiply(
                    new GyroPose.Rotation(factory.qx, factory.qy, factory.qz, factory.qw)).normalized();
        }
        // The CV10 driver uses floor-relative positions, with no additional tracking-origin lift.
        double x = translated.x(), y = eyeHeight + translated.y(), z = translated.z();
        if (previous != null && time - previous.time() < 120_000_000L) {
            double dx = x - previous.x(), dy = y - previous.y(), dz = z - previous.z();
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            // Smooth small jumps while giving a larger correction less damping during translation.
            double movement = Math.max(0, Math.min(1, (distance - 0.008) / 0.022));
            double tauNs = (90 - 62 * movement) * 1e6;
            double weight = -Math.expm1(-(time - previous.time()) / tauNs);
            x = previous.x() + weight * dx;
            y = previous.y() + weight * dy;
            z = previous.z() + weight * dz;
        }
        latest = new TimedPose(time, x, y, z, rotated);
    }

    long read(float[] output, long now) {
        TimedPose pose = latest;
        if (!fresh(pose, now)) return 0;
        PlaneCalibration.Floor reference = floor;
        var position = new StereoHands.Vec(pose.x,pose.y,pose.z);
        var rotation = pose.rotation;
        if (reference != null) {
            position = reference.position(position);
            rotation = reference.level().multiply(rotation).normalized();
        }
        output[0] = (float) position.x();
        output[1] = (float) position.y();
        output[2] = (float) position.z();
        output[3] = (float) rotation.x();
        output[4] = (float) rotation.y();
        output[5] = (float) rotation.z();
        output[6] = (float) rotation.w();
        return pose.time();
    }

    boolean ready(long now) { return fresh(latest, now); }

    long exposureTime(long deviceNs) {
        long offset = hostOffset;
        return offset == 0 ? 0 : deviceNs + offset;
    }

    float eyeHeight() { return eyeHeight; }

    private static boolean fresh(TimedPose pose, long now) {
        return pose != null && now >= pose.time() && now - pose.time() <= STALE_NS;
    }
}
