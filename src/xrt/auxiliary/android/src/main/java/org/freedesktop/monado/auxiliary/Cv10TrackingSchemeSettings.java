// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Selectable 6DoF tracking schemes, inspired by PULSAR's dual 6DoF controller route and its
 * three-step cinema stabilization modes.
 *
 * <p>The Official scheme is the default: head SLAM 6DoF plus 3DoF simulated-arm controllers.
 * On the CV10 kit the controller optical PnP / AIdetect solution frequently fails, so the
 * dual-6DoF-controller PULSAR route produces continuous optical failures and hand poses stuck
 * in IMU-only fallback; the Official route keeps head SLAM while driving the hands from stable
 * 3DoF arm simulation, which is the most stable configuration measured on device. The PULSAR
 * variants remain selectable and add the optical-loss drift guard plus the spatial window
 * stabilization modes ("space hover", "gimbal follow", "absolute 0DoF lock"). All schemes map
 * to the merged head/hand switches used by the kit page and the launcher role dialog, so every
 * entry point stays in sync.
 */
public final class Cv10TrackingSchemeSettings {
    /** PULSAR-style 6DoF: head SLAM + dual 6DoF controllers + optical-loss drift guard. */
    public static final int SCHEME_PULSAR = 0;

    /** Official CV10 head 6DoF with 3DoF simulated-arm controllers. */
    public static final int SCHEME_OFFICIAL = 1;

    /** Pure 3DoF: no SLAM and no camera processing. */
    public static final int SCHEME_3DOF = 2;

    /** PULSAR 6DoF with gimbal-smoothed cinema window (anti-motion-sickness follow). */
    public static final int SCHEME_PULSAR_GIMBAL = 3;

    /** PULSAR 6DoF with an absolute 0DoF locked cinema window (zero pixel jitter). */
    public static final int SCHEME_PULSAR_LOCKED = 4;

    /**
     * PULSAR's own calibration chain: helmet.bin / optical.bin derived from the kit's
     * HID 129/131/130 reports plus the vendor VrConfiguration and LED templates, feeding
     * the dual 6DoF controller route.
     */
    public static final int SCHEME_PULSAR_KIT = 5;

    public static final int DEFAULT_SCHEME = SCHEME_OFFICIAL;

    /** PULSAR cinema lock modes (mirror {@code VrEngineNative.LOCK_*}). */
    public static final int LOCK_SPACE = 0;        // 3DoF space hover, nailed to the world
    public static final int LOCK_GIMBAL = 1;       // slow gimbal follow (horizon stable)
    public static final int LOCK_FIXED_0DOF = 2;   // absolute 0DoF lock, rigid to head pose

    private static final String PREFS = "cv10_tracking_scheme";
    private static final String KEY_LOCK_MODE = "cinema_lock_mode";
    private static final String KEY_PULSAR_KIT = "pulsar_kit_calibration";

    private Cv10TrackingSchemeSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    /** PULSAR cinema stabilization mode, shared by the phone cast and 3D launcher windows. */
    public static int lockMode(Context context) {
        return clampLock(prefs(context).getInt(KEY_LOCK_MODE, LOCK_SPACE));
    }

    public static void setLockMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_LOCK_MODE, clampLock(mode)).commit();
    }

    public static int clampLock(int mode) {
        return mode >= LOCK_SPACE && mode <= LOCK_FIXED_0DOF ? mode : LOCK_SPACE;
    }

    /** The active scheme, derived from the merged head/hand switches plus the lock mode. */
    public static int scheme(Context context) {
        if (pulsarKitSelected(context)
                && Cv10ControllerRoles.trackingRoute(context) == Cv10ControllerRoles.ROUTE_HAND_6DOF) {
            return SCHEME_PULSAR_KIT;
        }
        switch (Cv10ControllerRoles.trackingRoute(context)) {
            case Cv10ControllerRoles.ROUTE_HAND_3DOF:
                return SCHEME_OFFICIAL;
            case Cv10ControllerRoles.ROUTE_PURE_3DOF:
                return SCHEME_3DOF;
            default:
                switch (lockMode(context)) {
                    case LOCK_GIMBAL:
                        return SCHEME_PULSAR_GIMBAL;
                    case LOCK_FIXED_0DOF:
                        return SCHEME_PULSAR_LOCKED;
                    default:
                        return SCHEME_PULSAR;
                }
        }
    }

    /** Whether the sixth scheme's PULSAR calibration chain is selected. */
    public static boolean pulsarKitSelected(Context context) {
        return context != null && prefs(context).getBoolean(KEY_PULSAR_KIT, false);
    }

    /** Whether the active scheme should produce helmet.bin / optical.bin. */
    public static boolean pulsarKitCalibration(Context context) {
        return scheme(context) == SCHEME_PULSAR_KIT;
    }

    /** Apply a scheme and keep the merged switches (and legacy route) in step. */
    public static void setScheme(Context context, int scheme) {
        prefs(context).edit().putBoolean(KEY_PULSAR_KIT, scheme == SCHEME_PULSAR_KIT).commit();
        switch (scheme) {
            case SCHEME_PULSAR_KIT:
                setLockMode(context, LOCK_SPACE);
                Cv10ControllerRoles.setTrackingRoute(context, Cv10ControllerRoles.ROUTE_HAND_6DOF);
                break;
            case SCHEME_PULSAR_GIMBAL:
                setLockMode(context, LOCK_GIMBAL);
                Cv10ControllerRoles.setTrackingRoute(context, Cv10ControllerRoles.ROUTE_HAND_6DOF);
                break;
            case SCHEME_PULSAR_LOCKED:
                setLockMode(context, LOCK_FIXED_0DOF);
                Cv10ControllerRoles.setTrackingRoute(context, Cv10ControllerRoles.ROUTE_HAND_6DOF);
                break;
            case SCHEME_OFFICIAL:
            case SCHEME_3DOF:
                setLockMode(context, LOCK_SPACE);
                Cv10ControllerRoles.setTrackingRoute(context, routeFor(scheme));
                break;
            default:
                setLockMode(context, LOCK_SPACE);
                Cv10ControllerRoles.setTrackingRoute(context, Cv10ControllerRoles.ROUTE_HAND_6DOF);
                break;
        }
    }

    /** The merged tracking route a scheme selects. */
    public static int routeFor(int scheme) {
        switch (scheme) {
            case SCHEME_OFFICIAL:
                return Cv10ControllerRoles.ROUTE_HAND_3DOF;
            case SCHEME_3DOF:
                return Cv10ControllerRoles.ROUTE_PURE_3DOF;
            default:
                return Cv10ControllerRoles.ROUTE_HAND_6DOF;
        }
    }

    /** Optical-loss drift guard is active on the 6DoF schemes, PULSAR first and foremost. */
    public static boolean driftGuardEnabled(Context context) {
        return scheme(context) != SCHEME_3DOF;
    }
}
