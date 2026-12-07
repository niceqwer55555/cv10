// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Controller-combination decision self-test (no device / no Android SDK required).
 *
 * <p>Exercises the exact pure function {@link Cv10ControllerLayout#resolve} that the
 * native prober calls through JNI. Verifies all four user modes under both kit
 * capabilities, the auto-fallback chain, mode validation, and that the layout
 * constants match the native android_prober.c / cv10_device.h definitions.
 *
 * <p>Run:
 * <pre>
 * javac -d /tmp/combo \
 *   src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime/Cv10ControllerLayout.java \
 *   tools/pnp-selftest/ControllerCombinationSelfTest.java
 * java -cp /tmp/combo org.freedesktop.monado.openxr_runtime.ControllerCombinationSelfTest
 * </pre>
 */
public final class ControllerCombinationSelfTest {
    private static int passed = 0, failed = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("  PASS  " + name);
        } else {
            failed++;
            System.out.println("  FAIL  " + name + " :: " + detail);
        }
    }

    private static void eq(String name, int actual, int expected) {
        check(name, actual == expected, "expected " + expected + ", got " + actual);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== CV10 controller combination self-test ===");

        System.out.println("\n[default is ALWAYS kit pair when kit is capable — mode is a fallback policy]");
        eq("AUTO + kit -> kit pair",
                Cv10ControllerLayout.resolve(Cv10ControllerLayout.MODE_AUTO, true),
                Cv10ControllerLayout.LAYOUT_KIT_PAIR);
        eq("KIT_BOTH + kit -> kit pair",
                Cv10ControllerLayout.resolve(Cv10ControllerLayout.MODE_KIT_BOTH, true),
                Cv10ControllerLayout.LAYOUT_KIT_PAIR);
        eq("KIT_ONE_PHONE + kit -> kit pair (NOT kit+phone)",
                Cv10ControllerLayout.resolve(Cv10ControllerLayout.MODE_KIT_ONE_PHONE, true),
                Cv10ControllerLayout.LAYOUT_KIT_PAIR);
        eq("PHONE_CF20 + kit -> kit pair (mode no longer forces 3DoF)",
                Cv10ControllerLayout.resolve(Cv10ControllerLayout.MODE_PHONE_CF20, true),
                Cv10ControllerLayout.LAYOUT_KIT_PAIR);

        System.out.println("\n[startup: kit unavailable -> phone+CF20 for every mode]");
        eq("AUTO + no kit -> phone+CF20",
                Cv10ControllerLayout.resolve(Cv10ControllerLayout.MODE_AUTO, false),
                Cv10ControllerLayout.LAYOUT_PHONE_CF20);
        eq("KIT_BOTH + no kit -> phone+CF20",
                Cv10ControllerLayout.resolve(Cv10ControllerLayout.MODE_KIT_BOTH, false),
                Cv10ControllerLayout.LAYOUT_PHONE_CF20);
        eq("KIT_ONE_PHONE + no kit -> phone+CF20",
                Cv10ControllerLayout.resolve(Cv10ControllerLayout.MODE_KIT_ONE_PHONE, false),
                Cv10ControllerLayout.LAYOUT_PHONE_CF20);
        eq("PHONE_CF20 + no kit -> phone+CF20",
                Cv10ControllerLayout.resolve(Cv10ControllerLayout.MODE_PHONE_CF20, false),
                Cv10ControllerLayout.LAYOUT_PHONE_CF20);

        System.out.println("\n[runtime fallback policy when a kit hand goes offline]");
        eq("AUTO offline -> phone+CF20",
                Cv10ControllerLayout.runtimeFallback(Cv10ControllerLayout.MODE_AUTO),
                Cv10ControllerLayout.LAYOUT_PHONE_CF20);
        eq("PHONE_CF20 offline -> phone+CF20",
                Cv10ControllerLayout.runtimeFallback(Cv10ControllerLayout.MODE_PHONE_CF20),
                Cv10ControllerLayout.LAYOUT_PHONE_CF20);
        eq("KIT_ONE_PHONE offline -> kit+phone (keep surviving kit hand)",
                Cv10ControllerLayout.runtimeFallback(Cv10ControllerLayout.MODE_KIT_ONE_PHONE),
                Cv10ControllerLayout.LAYOUT_KIT_ONE_PHONE);
        eq("KIT_BOTH offline -> phone+CF20 (no 6DoF-only fallback possible)",
                Cv10ControllerLayout.runtimeFallback(Cv10ControllerLayout.MODE_KIT_BOTH),
                Cv10ControllerLayout.LAYOUT_PHONE_CF20);

        System.out.println("\n[input validation]");
        check("invalid negative mode falls back to AUTO",
                Cv10ControllerLayout.resolve(-7, true) == Cv10ControllerLayout.LAYOUT_KIT_PAIR,
                "resolve(-7,true) must use default AUTO branch");
        check("invalid high mode falls back to AUTO",
                Cv10ControllerLayout.resolve(99, true) == Cv10ControllerLayout.LAYOUT_KIT_PAIR,
                "resolve(99,true) must use default AUTO branch");
        check("validMode accepts 0..3",
                Cv10ControllerLayout.validMode(0) && Cv10ControllerLayout.validMode(1) &&
                Cv10ControllerLayout.validMode(2) && Cv10ControllerLayout.validMode(3), "0..3 must be valid");
        check("validMode rejects out-of-range",
                !Cv10ControllerLayout.validMode(-1) && !Cv10ControllerLayout.validMode(4), "-1/4 must be invalid");
        check("all four modes have distinct labels",
                !Cv10ControllerLayout.label(0).equals(Cv10ControllerLayout.label(1)) &&
                !Cv10ControllerLayout.label(1).equals(Cv10ControllerLayout.label(2)) &&
                !Cv10ControllerLayout.label(2).equals(Cv10ControllerLayout.label(3)), "labels must be distinct");

        System.out.println("\n[native/Java constant parity]");
        String prober = read("src/xrt/drivers/android/android_prober.c");
        String header = read("src/xrt/drivers/android/cv10_device.h");
        check("prober calls cv10_controller_layout(kit_capable)",
                prober.contains("cv10_controller_layout(kit_capable)"), "android_prober.c bridge missing");
        check("prober handles all three layouts",
                prober.contains("CV10_LAYOUT_KIT_PAIR") && prober.contains("CV10_LAYOUT_KIT_ONE_PHONE") &&
                prober.contains("CV10_LAYOUT_PHONE_CF20"), "prober layout branches missing");
        check("prober has runtime fallback when kit hand creation fails",
                prober.contains("falling back to phone + CF20"), "no runtime kit fallback");
        check("JNI signature matches (Context,Z)I",
                header.contains("cv10_controller_layout") &&
                read("src/xrt/drivers/android/cv10_device.c").contains("(Landroid/content/Context;Z)I"),
                "JNI method id/signature mismatch");
        check("layout constant values match native (0/1/2)",
                Cv10ControllerLayout.LAYOUT_KIT_PAIR == 0 &&
                Cv10ControllerLayout.LAYOUT_KIT_ONE_PHONE == 1 &&
                Cv10ControllerLayout.LAYOUT_PHONE_CF20 == 2 &&
                header.contains("#define CV10_LAYOUT_KIT_PAIR 0") &&
                header.contains("#define CV10_LAYOUT_KIT_ONE_PHONE 1") &&
                header.contains("#define CV10_LAYOUT_PHONE_CF20 2"), "layout constants diverged");
        check("config class delegates to pure resolve()",
                read("src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime/Cv10ControllerConfig.java")
                        .contains("Cv10ControllerLayout.resolve(mode(context), kitCapable)"),
                "JNI bridge must call shared resolve()");

        System.out.println("\n=== summary ===");
        System.out.println("passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.out.println("FAILED: controller combination decision is inconsistent.");
            System.exit(1);
        }
        System.out.println("ALL PASS: four controller modes + auto-fallback are wired end to end.");
    }

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(path)), "UTF-8");
    }
}
