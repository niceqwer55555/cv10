// SPDX-License-GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * DIAGNOSTIC (not a regression test): quantifies why 6DoF controller translation feels slow,
 * and verifies the A/B/C fix drives lag down. Drives the REAL Cv10KitVioFusion at runtime timing
 * (optical ~15fps/66ms, IMU 125Hz/8ms).
 *
 * Hand moves at a constant 0.5 m/s; the optical target is ground truth. We measure how far
 * the published VIO position lags the true hand. Scenarios:
 *   A) jump guard skip -> clamp (bounded absorption instead of dead-stop)
 *   B) measNoiseBase 0.02 -> 0.006 (stronger optical pull)
 *   C) finite-difference optical velocity injection + ZUPT skip while fresh
 */
public final class TrackingLatencySelfTest {
    static final double IMU_DT = 0.008, OPT_DT = 0.066, SPEED = 0.5;
    static int passed = 0, failed = 0;
    static void check(String n, boolean ok) {
        System.out.printf("  [%s] %s%n", ok ? "PASS" : "FAIL", n);
        if (ok) passed++; else failed++;
    }

    /**
     * Runtime-faithful VIO drive.
     * @param jumpGuard true = skip update when jump>=0.15; false = clamp-to-0.15 (fix A)
     * @param measNoise optical measurement noise (fix B)
     * @param velocityInject true = feed finite-difference optical velocity (fix C)
     * @param optEveryN optical update cadence in IMU ticks
     */
    static double[] runVio(boolean jumpGuard, double measNoise, int optEveryN,
                           boolean velocityInject) {
        Cv10KitVioFusion vio = new Cv10KitVioFusion();
        vio.setMeasurementNoise(measNoise);
        vio.initialize(0, 0, 0);
        long t = 0;
        double maxLag = 0, sum = 0, n = 0;
        double prevOptX = 0; long prevOptTick = -1;
        for (int i = 0; i < (int)(3.0 / IMU_DT); i++) {
            t += (long)(IMU_DT * 1e9);
            double trueX = SPEED * i * IMU_DT;
            vio.predict(t, 0, 0, 0); // constant-speed hand -> accel ~0 -> ZUPT damps velocity
            if (i % optEveryN == 0) {
                double jump = Math.abs(trueX - vio.position()[0]);
                double vz = 0;
                if (velocityInject && prevOptTick >= 0) {
                    double dtOpt = (i - prevOptTick) * IMU_DT;
                    vz = (trueX - prevOptX) / dtOpt;
                }
                if (velocityInject) {
                    // Fix A is independent: when jumpGuard=true the old code skipped; otherwise
                    // clamp the target to a 0.15 m step and always feed the filter.
                    double ux = jumpGuard && jump >= 0.15 ? vio.position()[0] : trueX;
                    if (!jumpGuard && jump >= 0.15) {
                        double s = 0.15 / jump;
                        ux = vio.position()[0] + (trueX - vio.position()[0]) * s;
                    }
                    vio.updateWithVelocity(ux, 0, 0, 0.9, vz, 0, 0, t);
                } else {
                    if (!jumpGuard || jump < 0.15) vio.update(trueX, 0, 0, 0.9);
                }
                prevOptX = trueX; prevOptTick = i;
            }
            if (i * IMU_DT > 0.5) {
                double lag = trueX - vio.position()[0];
                if (lag > maxLag) maxLag = lag;
                sum += lag; n++;
            }
        }
        return new double[]{maxLag, sum / n};
    }

    public static void main(String[] args) {
        int optN = Math.round((float)(OPT_DT / IMU_DT));
        System.out.println("=== 6DoF translation latency, hand speed=0.50 m/s ===");
        System.out.println("    optical ~15fps (66ms), IMU 125Hz (8ms)\n");

        double[] runtime  = runVio(true,  0.02,  optN, false); // original runtime
        double[] noGuard  = runVio(false, 0.02,  optN, false); // A only
        double[] lowR     = runVio(false, 0.006, optN, false); // A + B
        double[] fullABC  = runVio(false, 0.006, optN, true);  // A + B + C
        double[] fastOpt  = runVio(false, 0.02,  1,    false);

        double holdMax = 0, holdSum = 0, holdN = 0;
        for (int i = 0; i < (int)(3.0/IMU_DT); i++) {
            double trueX = SPEED * i * IMU_DT;
            double fixX  = SPEED * (i / optN) * optN * IMU_DT;
            double lag = trueX - fixX;
            if (i * IMU_DT > 0.5) { if (lag > holdMax) holdMax = lag; holdSum += lag; holdN++; }
        }

        System.out.printf("1 CURRENT runtime (skip guard, R=0.02, no vel):  avg lag=%.3f m  max=%.3f m%n",
                runtime[1], runtime[0]);
        System.out.printf("2 A clamp guard             (R=0.02, no vel):  avg lag=%.3f m  max=%.3f m%n",
                noGuard[1], noGuard[0]);
        System.out.printf("3 A+B clamp + low R         (R=0.006, no vel):  avg lag=%.3f m  max=%.3f m%n",
                lowR[1], lowR[0]);
        System.out.printf("4 A+B+C full fix            (R=0.006, +vel):    avg lag=%.3f m  max=%.3f m%n",
                fullABC[1], fullABC[0]);
        System.out.printf("5 optical at 125Hz          (R=0.02, no vel):  avg lag=%.3f m  max=%.3f m%n",
                fastOpt[1], fastOpt[0]);
        System.out.printf("6 direct optical hold (no VIO, 15fps):          avg lag=%.3f m  max=%.3f m%n",
                holdSum/holdN, holdMax);

        System.out.println("\n=== Root-cause verification (all should PASS) ===");
        check("R1 jump guard deadlock adds >50% lag",        runtime[1] > noGuard[1] * 1.5);
        check("R2 jump guard causes a big stall (max>0.5m)", runtime[0] > 0.5);
        check("R3 lower meas noise reduces lag",             lowR[1] < noGuard[1] * 0.95);
        check("R4 velocity injection cuts lag >40%",          fullABC[1] < runtime[1] * 0.60);
        check("R5 full fix avg lag < 12 cm",                 fullABC[1] < 0.12);
        check("R6 full fix is stable (max lag < 0.30m)",     fullABC[0] < 0.30);

        System.out.printf("\nRESULT: passed=%d failed=%d%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
