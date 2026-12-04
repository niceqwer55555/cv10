// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * JVM self-test for the two new modules that back the four-anchor plan:
 *   Cv10KitHandClassifier — vision-based LEFT/RIGHT classification of LED blob clusters.
 *   Cv10KitVioFusion      — IMU-predict / optical-correct VIO filter replacing the hard splice.
 *
 * No Android runtime and no device required. Run with plain javac/java (see README).
 */
public final class VioFusionSelfTest {
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        System.out.printf("  [%s] %s%n", ok ? "PASS" : "FAIL", name);
        if (ok) passed++; else failed++;
    }
    static void near(String name, double got, double want, double tol) {
        check(name + " (got=" + String.format("%.4f", got) + " want=" + String.format("%.4f", want)
                + " tol=" + tol + ")", Math.abs(got - want) <= tol && !Double.isNaN(got));
    }

    // ---------------- classifier tests ----------------
    static void testClassifier() {
        System.out.println("\n[Cv10KitHandClassifier — visual left/right]");
        Cv10KitHandClassifier clf = new Cv10KitHandClassifier();
        Cv10KitHandClassifier.Feature rightFeature =
                Cv10KitHandClassifier.feature(520, 240, 640, 0.5f, 14.0f, 1.2f, 9);
        Cv10KitHandClassifier.Feature leftFeature =
                Cv10KitHandClassifier.feature(120, 240, 640, 0.5f, 1.1f, 13.0f, 9);

        Cv10KitHandClassifier.Result r = clf.classify(rightFeature);
        check("right rig fits better => RIGHT", r.hand == Cv10KitHandClassifier.Hand.RIGHT);
        check("right classification is confident (>0.7)", r.confidence > 0.7f);

        Cv10KitHandClassifier.Result l = clf.classify(leftFeature);
        check("left rig fits better => LEFT", l.hand == Cv10KitHandClassifier.Hand.LEFT);
        check("left classification is confident (>0.7)", l.confidence > 0.7f);

        // Position-only tie-break when rig residuals are equal: right half => RIGHT.
        Cv10KitHandClassifier.Feature tieRight =
                Cv10KitHandClassifier.feature(560, 240, 640, 0, 5.0f, 5.0f, 8);
        Cv10KitHandClassifier.Feature tieLeft =
                Cv10KitHandClassifier.feature(80, 240, 640, 0, 5.0f, 5.0f, 8);
        check("rig tie + right image half => RIGHT",
                clf.classify(tieRight).hand == Cv10KitHandClassifier.Hand.RIGHT);
        check("rig tie + left image half => LEFT",
                clf.classify(tieLeft).hand == Cv10KitHandClassifier.Hand.LEFT);

        // Too few blobs => UNKNOWN (never a confident guess).
        Cv10KitHandClassifier.Feature few =
                Cv10KitHandClassifier.feature(300, 240, 640, 0, 1f, 20f, 2);
        check("too-few-blobs => UNKNOWN",
                clf.classify(few).hand == Cv10KitHandClassifier.Hand.UNKNOWN);

        // Custom threshold still yields valid result.
        clf.setDecisionThreshold(0.3f);
        check("threshold change still returns LEFT/RIGHT/UNKNOWN (non-null)", clf.classify(rightFeature) != null);
        clf.setDecisionThreshold(0.5f);

        // Pluggable model: always RIGHT regardless of geometry.
        clf.setModel(new Cv10KitHandClassifier.Model() {
            public float scoreRight(Cv10KitHandClassifier.Feature f) { return 0.9f; }
            public String name() { return "stub-right"; }
        });
        check("injected model drives decision",
                clf.classify(leftFeature).hand == Cv10KitHandClassifier.Hand.RIGHT);
        clf.setModel(new Cv10KitHandClassifier.GeometricModel());

        // Split helper routes indices.
        Cv10KitHandClassifier.Split split = clf.split(java.util.Arrays.asList(
                clf.classify(rightFeature), clf.classify(leftFeature)));
        check("split.left size == 1", split.left.size() == 1);
        check("split.right size == 1", split.right.size() == 1);
    }

    // ---------------- VIO fusion tests ----------------
    static void testVioFusion() {
        System.out.println("\n[Cv10KitVioFusion — IMU predict / optical correct]");
        Cv10KitVioFusion vio = new Cv10KitVioFusion();
        check("uninitialized before seed", !vio.isInitialized());

        // T1: seed at origin, no motion, repeated optical updates at same spot => stays put.
        vio.initialize(0, 0, 0);
        check("initialized after seed", vio.isInitialized());
        for (int i = 1; i <= 60; i++) {
            vio.predict(i * 20_000_000L, 0, 0, 0); // 20 ms steps, zero accel
            vio.update(0.0, 0.0, 0.0, 1.0);
        }
        double[] p = vio.position();
        near("static target x stays 0", p[0], 0.0, 1e-3);
        near("static target y stays 0", p[1], 0.0, 1e-3);
        near("static target z stays 0", p[2], 0.0, 1e-3);

        // T2: optical target moves; filter converges toward it.
        vio.reset();
        vio.initialize(0, 0, 0);
        double targetX = 0.30;
        for (int i = 1; i <= 100; i++) {
            vio.predict(i * 20_000_000L, 0, 0, 0);
            vio.update(targetX, 0, 0, 1.0);
        }
        p = vio.position();
        near("converges to moving optical target x", p[0], targetX, 0.02);

        // T3: between optical updates, IMU accel integrates into velocity/position.
        vio.reset();
        vio.initialize(0, 0, 0);
        // First predict establishes the time baseline (no integration); then 10 prediction
        // steps of 20 ms => a = 1 m/s^2 along +x integrated over 0.2 s, no optical updates.
        long t0 = 1_000_000L; // monotonic clock (System.nanoTime is never 0 in practice)
        vio.predict(t0, 0, 0, 0);
        for (int i = 1; i <= 10; i++) vio.predict(t0 + i * 20_000_000L, 1.0, 0, 0);
        p = vio.position();
        double v = vio.velocity()[0];
        // x = 0.5*a*t^2 = 0.5*1*(0.2)^2 = 0.02 m ; v = a*t = 0.2 m/s
        near("IMU dead-reckoning position x after 0.2s", p[0], 0.02, 5e-3);
        near("IMU dead-reckoning velocity x after 0.2s", v, 0.2, 5e-3);

        // T4: low-quality optical update nudges but does not yank.
        vio.reset();
        vio.initialize(0, 0, 0);
        vio.update(1.0, 0, 0, 0.1); // huge jump but quality 0.1
        p = vio.position();
        check("low-quality update damped (x < 0.5)", p[0] < 0.5 && p[0] > 0.0);

        // T5: bad inputs rejected, no NaN poisoning.
        vio.reset();
        vio.initialize(0.5, 0, 0);
        boolean accepted = vio.update(Double.NaN, 0, 0, 1.0);
        check("NaN measurement rejected", !accepted);
        vio.predict(20_000_000L, Double.NaN, 0, 0);
        p = vio.position();
        check("NaN accel does not poison state", Double.isFinite(p[0]) && Double.isFinite(p[1]));

        // T6: clock jump (dt > 100 ms) ignored, state intact.
        double before = vio.position()[0];
        vio.predict(20_000_000L + 500_000_000L, 5, 0, 0);
        near("clock jump ignored", vio.position()[0], before, 1e-9);

        // T7: reset clears initialization.
        vio.reset();
        check("reset clears initialized", !vio.isInitialized());

        // T8: pure IMU dead-reckoning with NO optical fix, stationary hand with small accel
        // noise must NOT creep. Without ZUPT the noise integrates into velocity then position,
        // and the controller visibly drifts away when held still.
        Cv10KitVioFusion drift = new Cv10KitVioFusion();
        drift.initialize(0, 0, 0);
        for (int i = 1; i <= 300; i++) { // 6 s at 20 ms
            drift.predict(i * 20_000_000L, 0.05f, -0.04f, 0.03f); // sub-threshold noise
        }
        double[] dp = drift.position();
        double driftMag = Math.sqrt(dp[0]*dp[0] + dp[1]*dp[1] + dp[2]*dp[2]);
        System.out.printf("  [T8] 6s stationary drift = %.4f m%n", driftMag);
        check("ZUPT keeps stationary drift < 2 cm", driftMag < 0.02);
    }

    public static void main(String[] args) {
        testClassifier();
        testVioFusion();
        System.out.printf("%n== TOTAL: %d passed, %d failed ==%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
