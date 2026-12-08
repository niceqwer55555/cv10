// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * Physics-driven reproducer + fix verifier for "controller drifts as soon as the camera/SLAM pose
 * kicks in". Pure JVM, no Android/native deps; drives the exact {@link Cv10KitOpticalAnchor} code.
 *
 * <p>Simulation model: a world-still hand at P_hand, a head that yaws and whose SLAM position
 * drifts. The camera observes camP(t) = R(Q(t))^-1 * (P_hand - P_head(t)). The old pnpToHmd path
 * published worldHand = P_head("now") + R(Q("now")) * camP(t_exposure). When the head rotates or
 * SLAM drifts between exposure and "now", the controller slides. The fix rotates by the exposure
 * pose and never adds the drifting head position, so the hand stays latched to the grip.
 */
public final class OpticalDriftSelfTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  PASS " + name); }
        else { failed++; System.out.println("  FAIL " + name); }
    }
    static void near(String name, double got, double want, double tol) {
        check(name + " (got=" + String.format("%.4f", got) + " want=" + String.format("%.4f", want) + ")",
                Math.abs(got - want) <= tol);
    }
    static float[] yawQ(double rad) {
        return new float[]{0f, (float)Math.sin(rad*0.5), 0f, (float)Math.cos(rad*0.5)};
    }
    static float[] qinv(float[] q) { return new float[]{-q[0],-q[1],-q[2],q[3]}; }
    static double dist(float[] a, float[] b) {
        double d=0; for(int i=0;i<3;i++){double x=a[i]-b[i];d+=x*x;} return Math.sqrt(d);
    }
    // camera observation of a world-fixed point from a head at (P_head, Q)
    static float[] observeCam(float[] P_hand, float[] P_head, float[] Q) {
        float[] rel = new float[]{P_hand[0]-P_head[0], P_hand[1]-P_head[1], P_hand[2]-P_head[2]};
        return Cv10KitOpticalAnchor.rotate(qinv(Q), rel);
    }

    public static void main(String[] args) {
        System.out.println("[OpticalDriftSelfTest — exposure-pose anchoring, SLAM drift immunity]");

        float[] P_hand = new float[]{0.30f, 1.30f, -0.50f}; // world-still controller
        float[] grip   = new float[]{-0.20f, 1.38f, -0.45f};
        double yawRate = 0.6;   // rad/s head yaw
        double dt = 0.02;       // 50 fps optical fixes
        double solveLag = 0.06; // 60 ms exposure->solve
        double driftRate = 0.02;// m/s SLAM position drift once the camera kicks in

        // ---- T1: reproduce old bug — "now" pose + SLAM position make a still hand slide. ----
        float[] P_head0 = new float[]{0f, 1.6f, 0f};
        float[] qExp0 = yawQ(0.0);
        float[] camP = observeCam(P_hand, P_head0, qExp0);       // exposure-time observation
        float[] oldFirst = null;
        double oldDrift = 0;
        for (int i=1;i<=120;i++) {
            double t = i*dt;
            float[] qNow = yawQ(yawRate*t);                       // head yawed during the lag
            float[] headNow = new float[]{(float)(driftRate*t), 1.6f, 0f}; // SLAM position drifted
            // old pnpToHmd: rotate camP by CURRENT pose, add CURRENT head position
            float[] worldNow = new float[]{
                headNow[0], headNow[1], headNow[2]};
            float[] rot = Cv10KitOpticalAnchor.rotate(qNow, camP);
            worldNow[0]+=rot[0]; worldNow[1]+=rot[1]; worldNow[2]+=rot[2];
            if (oldFirst==null) oldFirst = worldNow.clone();
            oldDrift = Math.max(oldDrift, dist(oldFirst, worldNow));
        }
        System.out.printf("  [bug] old path drift over 2.4s = %.1f cm%n", oldDrift*100);
        check("T1 old 'now'+SLAM path drifts > 10 cm", oldDrift > 0.10);

        // ---- T2: fix — exposure pose, no SLAM position: world-relative hand stays constant. ----
        // The head only YAWS in reality (P_head_true fixed). SLAM's reported position drifts
        // (false estimate) — that false value only entered the OLD path. The camera observation
        // itself depends on the TRUE head pose, so camP is computed from P_head_true.
        float[] P_head_true = new float[]{0f, 1.6f, 0f};
        Cv10KitOpticalAnchor anchor = new Cv10KitOpticalAnchor();
        anchor.setGrip(grip);
        anchor.observe(observeCam(P_hand, P_head_true, qExp0), qExp0); // latch at first exposure
        float[] base = anchor.target().clone();
        near("T2a first target == grip", dist(base, grip), 0.0, 1e-6);
        double newDrift = 0;
        for (int i=1;i<=120;i++) {
            double t = i*dt;
            float[] qExp = yawQ(yawRate*t);
            // camera sees the hand from the TRUE (non-translating) head; only yaw changes camP
            float[] camPt = observeCam(P_hand, P_head_true, qExp);
            // feed exposure pose (not "now"); anchor never adds the drifting SLAM position
            anchor.observe(camPt, qExp);
            newDrift = Math.max(newDrift, dist(base, anchor.target()));
        }
        System.out.printf("  [fix] anchored drift over 2.4s = %.3f cm%n", newDrift*100);
        check("T2b exposure-anchored drift < 1 cm", newDrift < 0.01);

        // ---- T3: real hand motion still tracked (hand moves 8 cm in world, head still). ----
        Cv10KitOpticalAnchor a3 = new Cv10KitOpticalAnchor();
        a3.setGrip(grip);
        float[] q0 = yawQ(0.0), h0 = new float[]{0f,1.6f,0f};
        a3.observe(observeCam(P_hand, h0, q0), q0);
        float[] P_hand2 = new float[]{P_hand[0]+0.08f, P_hand[1], P_hand[2]};
        a3.observe(observeCam(P_hand2, h0, q0), q0);
        // world-rel delta = Q*camP = P_hand - P_head, so target moved by exactly the hand delta
        near("T3 hand +8cm x tracked", a3.target()[0]-grip[0], 0.08, 1e-5);

        // ---- T4: optical teleport rejected. ----
        Cv10KitOpticalAnchor a4 = new Cv10KitOpticalAnchor();
        a4.setGrip(grip);
        float[] before = a4.observe(observeCam(P_hand, h0, q0), q0).clone();
        float[] jumpCam = new float[]{camP[0]+3f, camP[1], camP[2]};
        float[] after = a4.observe(jumpCam, q0);
        near("T4 teleport rejected", dist(before, after), 0.0, 1e-6);

        // ---- T5: depth remap stays in plausible grip range. ----
        float[] nearPt = Cv10KitOpticalAnchor.cameraPointFromPnp(new double[]{0.0,0.0,-0.02});
        float[] farPt  = Cv10KitOpticalAnchor.cameraPointFromPnp(new double[]{0.0,0.0,-2.0});
        check("T5a tiny depth remapped up to min grip", Math.abs(nearPt[2]) >= 0.22 - 1e-6);
        check("T5b huge depth clamped to max grip", Math.abs(farPt[2]) <= 0.55 + 1e-6);

        // ---- T6: reset clears the latch. ----
        a4.reset();
        check("T6 reset clears latch", !a4.isLatched());

        System.out.printf("%nTOTAL passed=%d failed=%d%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
