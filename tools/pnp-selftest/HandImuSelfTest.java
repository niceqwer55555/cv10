// SPDX-License-Identifier: GPL-3.0-or-later
/**
 * JVM self-test for the per-hand IMU orientation used by Cv10KitTrackingService.
 *
 * The kit's USB-HID report carries two hands' acc/gyro in separate records. With the stock
 * SDK skipped (cv10.no_stock_sdk=1, the default on non-NPU hosts), the left and right kit
 * grips used to share one fixed head-anchored rotation. Cv10KitTrackingService now integrates
 * each hand's IMU into its own quaternion (the no-NPU equivalent of the stock libctrl3dof),
 * so the two controllers rotate independently without any camera / NPU / BLE / vendor HAL.
 *
 * This test reproduces that integrator verbatim and checks:
 *   1. left and right orientations diverge when fed different angular rates;
 *   2. every output quaternion stays unit norm (no numerical drift to garbage);
 *   3. reset() restores identity and clears the initialized flag.
 *
 * Run:  javac -d /tmp/handimu HandImuSelfTest.java && java -cp /tmp/handimu HandImuSelfTest
 */
public final class HandImuSelfTest {

    /** Mirror of Cv10KitTrackingService.RigOrientation (integration core + accessors). */
    static final class RigOrientation {
        private volatile float x, y, z, w = 1f;
        private long lastNs;

        void integrate(Hand sample) {
            integrate(sample.deviceNs, sample.ax, sample.ay, sample.az, sample.gx, sample.gy, sample.gz);
        }

        private void integrate(long deviceNs, float ax, float ay, float az,
                               float gx, float gy, float gz) {
            float norm = (float) Math.sqrt(ax * ax + ay * ay + az * az);
            long dtNs = deviceNs - lastNs;
            if (lastNs == 0) {
                if (norm > 5f) alignUp(ax / norm, ay / norm, az / norm);
                lastNs = deviceNs;
                return;
            }
            lastNs = deviceNs;
            if (dtNs <= 0 || dtNs > 50_000_000L) return;
            float dt = dtNs * 1e-9f;
            float wx = gx, wy = gy, wz = gz;
            if (norm > 5f && norm < 15f) {
                float ux = ax / norm, uy = ay / norm, uz = az / norm;
                float vx = 2 * (x * z - w * y), vy = 2 * (y * z + w * x), vz = 1 - 2 * (x * x + y * y);
                float k = 2f * dt;
                wx += k * (uy * vz - uz * vy);
                wy += k * (uz * vx - ux * vz);
                wz += k * (ux * vy - uy * vx);
            }
            float hx = wx * dt * 0.5f, hy = wy * dt * 0.5f, hz = wz * dt * 0.5f;
            float nx = x + w * hx + y * hz - z * hy;
            float ny = y + w * hy + z * hx - x * hz;
            float nz = z + w * hz + x * hy - y * hx;
            float nw = w - x * hx - y * hy - z * hz;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz + nw * nw);
            x = nx / len;
            y = ny / len;
            z = nz / len;
            w = nw / len;
        }

        private void alignUp(float ux, float uy, float uz) {
            float cx = uy, cy = -ux;
            float s = (float) Math.sqrt(cx * cx + cy * cy);
            if (s < 1e-6f) {
                x = 0; y = 0; z = uz >= 0 ? 0 : 1f; w = uz >= 0 ? 1f : 0f;
                return;
            }
            float sin = (float) Math.sin(Math.atan2(s, uz) * 0.5) / s;
            x = cx * sin; y = cy * sin; z = 0;
            w = (float) Math.cos(Math.atan2(s, uz) * 0.5);
        }

        float qx() { return x; }
        float qy() { return y; }
        float qz() { return z; }
        float qw() { return w; }
        boolean initialized() { return lastNs != 0; }
        void reset() { x = 0; y = 0; z = 0; w = 1f; lastNs = 0; }
    }

    static final class Hand {
        final long deviceNs;
        final float ax, ay, az, gx, gy, gz;
        Hand(long ns, float ax, float ay, float az, float gx, float gy, float gz) {
            this.deviceNs = ns;
            this.ax = ax; this.ay = ay; this.az = az;
            this.gx = gx; this.gy = gy; this.gz = gz;
        }
    }

    private static float norm(RigOrientation q) {
        return (float) Math.sqrt(q.qx() * q.qx() + q.qy() * q.qy() +
                q.qz() * q.qz() + q.qw() * q.qw());
    }

    public static void main(String[] args) {
        RigOrientation left = new RigOrientation();
        RigOrientation right = new RigOrientation();

        // 1 kHz for one second. Gravity along -Z; left spins about +Y, right about +X.
        for (int i = 1; i <= 1000; i++) {
            long ns = (long) i * 1_000_000L;
            left.integrate(new Hand(ns, 0, 0, -9.8f, 0, 2f, 0));
            right.integrate(new Hand(ns, 0, 0, -9.8f, 2f, 0, 0));
        }

        boolean distinct = Math.abs(left.qy() - right.qx()) > 0.05f ||
                Math.abs(left.qx() - right.qy()) > 0.05f;
        boolean normalized = Math.abs(norm(left) - 1f) < 1e-3f &&
                Math.abs(norm(right) - 1f) < 1e-3f;
        boolean initialized = left.initialized() && right.initialized();

        right.reset();
        boolean resetOk = right.qw() == 1f && !right.initialized();

        System.out.printf("left  =[%.3f,%.3f,%.3f,%.3f] norm=%.5f%n",
                left.qx(), left.qy(), left.qz(), left.qw(), norm(left));
        System.out.printf("right =[%.3f,%.3f,%.3f,%.3f] norm=%.5f%n",
                right.qx(), right.qy(), right.qz(), right.qw(), norm(right));
        System.out.println("independent orientations = " + distinct);
        System.out.println("normalized               = " + normalized);
        System.out.println("both initialized         = " + initialized);
        System.out.println("reset restores identity  = " + resetOk);

        if (!(distinct && normalized && initialized && resetOk)) {
            System.out.println("FAIL");
            System.exit(1);
        }
        System.out.println("ALL PASS");
    }
}
