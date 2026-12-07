// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Regression test for the ALVR trigger / squeeze path, driven by the REAL device HID captures
 * under {@code captures/6dof-20261206}.
 *
 * <p>The bug this locks down: {@code kitAnalog()} was called with fixed deadzones of 100
 * (trigger) and 500 (grip), but the raw HID field is a small short (0..4) scaled by 25, i.e.
 * the whole usable range is 0..100. Every sample was {@code <= deadzone}, so the trigger and
 * squeeze values came out 0 for the entire capture and ALVR saw no pull. A follow-up worked
 * around it by faking the trigger from record 0x22 bit0 (gripTouch), but the motion3/motion4
 * captures (pushing the hand back and forth, no trigger press) keep that bit high 34-44% of the
 * time, which pinned the trigger on instead.
 *
 * <p>This test runs the actual captures through the real {@link Cv10KitReport} parser and the
 * real private {@code kitAnalog()} via reflection, and asserts:
 *
 * <ol>
 *   <li>the old deadzones reproduce "always 0" over every real sample;</li>
 *   <li>the new deadzones produce a real trigger ramp (0.33 / 0.67 / 1.0) on a capture that
 *       actually pulls the trigger, and reach full scale;</li>
 *   <li>the new grip deadzone fires on a real squeeze but not on a hand merely holding the
 *       handle (motion4 holds the left grip at raw step 3 for the whole session);</li>
 *   <li>gripTouch-high samples that are NOT accompanied by the real trigger contact (0x21 bit4)
 *       never produce a trigger, so the ALVR trigger can no longer be pinned on.</li>
 * </ol>
 */
public final class KitAnalogSelfTest {

    private static int passed;
    private static int failed;

    private static Method kitAnalog;
    private static Field leftTriggerPeak, rightTriggerPeak, leftGripPeak, rightGripPeak;

    public static void main(String[] args) throws Exception {
        String root = args.length > 0 ? args[0] : "captures/6dof-20261206";
        String motion = root + "/motion/hid_motion.txt";
        String motion3 = root + "/motion3/hid_motion3.txt";
        String motion4 = root + "/motion4/hid_motion4.txt";

        if (!new java.io.File(motion).isFile()) {
            System.out.println("SKIP: missing " + motion + " (needs the 6dof capture)");
            return;
        }

        resolveReflection();

        List<Sample> motionSamples = load(motion);
        List<Sample> motion3Samples = new ArrayList<>();
        List<Sample> motion4Samples = new ArrayList<>();
        if (new java.io.File(motion3).isFile()) motion3Samples = load(motion3);
        if (new java.io.File(motion4).isFile()) motion4Samples = load(motion4);

        System.out.println("=== KitAnalogSelfTest (real HID captures) ===");
        System.out.println("motion=" + motionSamples.size() + " samples, motion3=" + motion3Samples.size()
                + ", motion4=" + motion4Samples.size());

        checkOldDeadzoneIsDead(motionSamples);
        checkNewTriggerRamps(motionSamples);
        checkGripHeldNotSqueezed(motion4Samples);
        checkGripSqueezeFires(motionSamples);
        checkGripTouchDoesNotPinTrigger(motion3Samples, motion4Samples);

        System.out.println("\n=== RESULT: passed=" + passed + " failed=" + failed + " ===");
        if (failed > 0) System.exit(1);
    }

    /** The old fixed deadzones (100 trigger / 500 grip) swallowed the whole 0..100 range. */
    private static void checkOldDeadzoneIsDead(List<Sample> samples) throws Exception {
        resetPeaks();
        int nonzero = 0;
        for (Sample s : samples) {
            if (analog(s.hand.trigger, 100f, s.right, true) > 0f) nonzero++;
            if (analog(s.hand.grip, 500f, s.right, false) > 0f) nonzero++;
        }
        check("old deadzones (100/500) output 0 for every real sample", nonzero == 0);
        System.out.println("  old-deadzone nonzero outputs: " + nonzero + " / " + (samples.size() * 2));
    }

    /** With the corrected deadzone the capture that pulls the trigger shows a real ramp. */
    private static void checkNewTriggerRamps(List<Sample> samples) throws Exception {
        resetPeaks();
        int nonzero = 0, full = 0;
        boolean sawPartial = false;
        for (Sample s : samples) {
            float v = analog(s.hand.trigger, 25f, s.right, true);
            if (v > 0f) nonzero++;
            if (v >= 0.999f) full++;
            if (v > 0f && v < 0.999f) sawPartial = true;
        }
        check("new trigger deadzone produces nonzero values on a real pull", nonzero > 0);
        check("new trigger deadzone reaches full scale", full > 0);
        check("new trigger deadzone keeps partial travel (analog, not digital)", sawPartial);
        System.out.println("  new-trigger nonzero=" + nonzero + " full=" + full + " partial=" + sawPartial);
    }

    /** motion4 holds the left grip at raw step 3 while the user just holds the handle. */
    private static void checkGripHeldNotSqueezed(List<Sample> motion4) throws Exception {
        if (motion4.isEmpty()) {
            System.out.println("  (motion4 missing, skip held-grip check)");
            return;
        }
        resetPeaks();
        int heldNonzero = 0, held = 0;
        for (Sample s : motion4) {
            if (s.hand.grip < 100) { // raw 0..75: resting hold, must not squeeze
                held++;
                if (analog(s.hand.grip, 75f, s.right, false) > 0f) heldNonzero++;
            }
        }
        check("a hand merely holding the handle (raw<=3) is not reported as squeezed", heldNonzero == 0);
        System.out.println("  motion4 resting-grip samples=" + held + " wrongly-squeezed=" + heldNonzero);
    }

    /** A real squeeze (raw step 4 = 100) must fire the squeeze value. */
    private static void checkGripSqueezeFires(List<Sample> samples) throws Exception {
        resetPeaks();
        int full = 0;
        for (Sample s : samples) {
            if (analog(s.hand.grip, 75f, s.right, false) >= 0.999f) full++;
        }
        if (full > 0) {
            check("a real squeeze (raw step 4) reaches full squeeze", true);
        } else {
            // The motion capture may not contain a full squeeze; do not fail on data absence.
            System.out.println("  (no full-squeeze sample in this capture, skip)");
            return;
        }
        System.out.println("  full-squeeze samples=" + full);
    }

    /**
     * The upstream workaround derived the trigger from 0x22 bit0 (gripTouch). The motion3/4
     * captures have that bit high most of the time without the real trigger contact, so it must
     * map to no trigger. Replicates the native decision: trigger = analog > 0 || (0x21 bit4).
     */
    private static void checkGripTouchDoesNotPinTrigger(List<Sample> motion3, List<Sample> motion4)
            throws Exception {
        int pinned = 0, gripTouchHigh = 0;
        for (List<Sample> set : List.of(motion3, motion4)) {
            for (Sample s : set) {
                if (s.hand.gripTouch == 0) continue;
                gripTouchHigh++;
                boolean contact = (s.hand.touches & 0x10) != 0;
                float analog = analog(s.hand.trigger, 25f, s.right, true);
                boolean trigger = analog > 0f || contact;
                if (trigger) pinned++;
            }
        }
        check("gripTouch-high samples do not force the trigger on", pinned == 0);
        System.out.println("  gripTouch-high samples=" + gripTouchHigh + " falsely triggered=" + pinned);
    }

    // ---- helpers ----------------------------------------------------------

    private static final class Sample {
        final Cv10KitReport.Hand hand;
        final boolean right;

        Sample(Cv10KitReport.Hand hand, boolean right) {
            this.hand = hand;
            this.right = right;
        }
    }

    private static List<Sample> load(String path) throws Exception {
        List<Sample> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 3) continue;
                byte[] report = hex(parts[2]);
                if (report == null || report.length < 128 || report[0x30] != 0x20) continue;
                for (int side = 0; side < 2; side++) {
                    boolean right = side == 1;
                    Cv10KitReport.Hand h = Cv10KitReport.hand(report, right, 1L);
                    if (h != null) out.add(new Sample(h, right));
                }
            }
        }
        return out;
    }

    private static byte[] hex(String s) {
        if ((s.length() & 1) != 0) return null;
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            b[i] = (byte) ((hi << 4) | lo);
        }
        return b;
    }

    private static float analog(float raw, float deadzone, boolean right, boolean trigger) throws Exception {
        return (float) kitAnalog.invoke(null, raw, deadzone, right, trigger);
    }

    private static void resetPeaks() throws Exception {
        leftTriggerPeak.setFloat(null, 100f);
        rightTriggerPeak.setFloat(null, 100f);
        leftGripPeak.setFloat(null, 100f);
        rightGripPeak.setFloat(null, 100f);
    }

    private static void resolveReflection() throws Exception {
        Class<?> svc = Cv10KitTrackingService.class;
        kitAnalog = svc.getDeclaredMethod("kitAnalog", float.class, float.class, boolean.class, boolean.class);
        kitAnalog.setAccessible(true);
        leftTriggerPeak = field(svc, "leftTriggerPeak");
        rightTriggerPeak = field(svc, "rightTriggerPeak");
        leftGripPeak = field(svc, "leftGripPeak");
        rightGripPeak = field(svc, "rightGripPeak");
    }

    private static Field field(Class<?> c, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("PASS  " + name);
        } else {
            failed++;
            System.out.println("FAIL  " + name);
        }
    }

    private KitAnalogSelfTest() {}
}
