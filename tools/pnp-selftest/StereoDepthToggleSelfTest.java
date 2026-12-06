package org.freedesktop.monado.openxr_runtime;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Regression test for the rc.109 "stereo depth on by default" contract.
 *
 * <p>rc.109 (upstream d1abd5f) changed the Tunables default to {@code stereoDepth = true} and
 * its comment says {@code debug.cv10.stereo_depth=0 restores the old monocular lock}. That means:
 *   - with the property UNSET (the normal device state) stereo depth must be ON;
 *   - only an explicit {@code =0} may turn it off.
 *
 * <p>The shipped loadTunables() used {@code "1".equals(systemProperty(...))}, which is false when
 * the property is unset (systemProperty returns "") — so the tracking loop's once-per-second
 * reload silently turned stereo depth OFF again and forward/back motion was never followed.
 *
 * <p>In this JVM there is no android.os.SystemProperties and no /system/bin/getprop, so
 * systemProperty() returns "" — exactly the "property unset" device case. We assert that
 * loadTunables() keeps stereoDepth ON under that condition.
 */
public final class StereoDepthToggleSelfTest {

    private static int passed = 0, failed = 0;

    private static void check(String name, boolean ok) {
        System.out.printf("  %-58s %s%n", name, ok ? "PASS" : "FAIL");
        if (ok) passed++; else failed++;
    }

    private static Object newTunables() throws Exception {
        Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService$Tunables");
        java.lang.reflect.Constructor<?> c = cls.getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    private static boolean stereoDepthOf(Object tunables) throws Exception {
        Field f = tunables.getClass().getDeclaredField("stereoDepth");
        f.setAccessible(true);
        return f.getBoolean(tunables);
    }

    private static Object callLoadTunables() throws Exception {
        Class<?> svc = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitTrackingService");
        Method m = svc.getDeclaredMethod("loadTunables");
        m.setAccessible(true);
        return m.invoke(null);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== StereoDepthToggleSelfTest (rc.109 default-on contract) ===");

        Object def = newTunables();
        check("Tunables default stereoDepth == true", stereoDepthOf(def));

        Object loaded = callLoadTunables();
        check("loadTunables() with property unset keeps stereoDepth true", stereoDepthOf(loaded));

        System.out.printf("%n=== RESULT: passed=%d failed=%d ===%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
