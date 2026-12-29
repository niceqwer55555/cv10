// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Unified control settings for CV10, merging the built-in "Phone Cast" (手机投屏) pointer
 * controls with the 3D launcher.
 *
 * <p>Controller clicks and head-gaze dwell clicks are strictly mutually exclusive: by default
 * the physical controller is authoritative, and when no tracked controller is available the
 * runtime falls back to head-gaze dwell taps automatically. Turning on the gaze switch forces
 * head-gaze dwell and disables controller clicks. Gesture operation is an independent optional
 * toggle (off by default), not a competing exclusive mode.
 *
 * <p>Preferences use {@link Context#MODE_MULTI_PROCESS} and {@code commit()} because the 3D
 * launcher ({@code :spatialLauncher}) and phone cast ({@code :phoneCast}) run in separate
 * processes from the phone settings UI.
 */
public final class Cv10CastControlSettings {
    /** Shared with the legacy {@code cv10_control_mode} preferences for a smooth migration. */
    private static final String PREFS = "cv10_control_mode";
    private static final String KEY_ENABLED = "alt_control_enabled";
    private static final String KEY_MODE = "alt_control_mode";
    private static final String KEY_GESTURE_OPTION = "gesture_option_enabled";
    private static final String KEY_CAST_CLICK = "cast_click_enabled";

    /** Auto: controller first, head-gaze dwell fallback when no controller is tracked. */
    public static final int MODE_DEFAULT = 0;
    /** Force head-gaze dwell clicks (controller clicks disabled). */
    public static final int MODE_GAZE = 1;

    /**
     * Gesture shortcuts follow PULSAR 72a400c: index finger aims, thumb+middle pinch clicks /
     * drags / long-presses, thumb+index short pinch (<650 ms) goes back, and holding thumb+index
     * for 2 s recenters. Releasing between 650 ms and 2 s cancels without clicking.
     */
    public static final int GESTURE_MAPPING_V2 = 2;
    public static final long GESTURE_BACK_MAX_MS = 650L;
    public static final long GESTURE_RECENTER_HOLD_MS = 2000L;
    /** PULSAR VrHostService.MAX_SCREEN_DISTANCE after the 72a400c giant-screen range update. */
    public static final float MAX_SCREEN_DISTANCE = 132f;

    private Cv10CastControlSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    /** Whether head-gaze dwell is forced; OFF by default so the controller stays authoritative. */
    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit();
    }

    /** Selected control mode; meaningful only when {@link #isEnabled(Context)} is true. */
    public static int mode(Context context) {
        return clamp(prefs(context).getInt(KEY_MODE, MODE_GAZE));
    }

    public static void setMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_MODE, clamp(mode)).commit();
    }

    /**
     * Effective mode handed to the native launcher / phone-cast renderer:
     * {@link #MODE_DEFAULT} (auto: controller first, gaze fallback) or {@link #MODE_GAZE}.
     */
    public static int effectiveMode(Context context) {
        return isEnabled(context) ? mode(context) : MODE_DEFAULT;
    }

    /** Native control mode enum: 0=AUTO (controller-first with gaze fallback), 1=GAZE only. */
    public static int launcherControlMode(Context context) {
        return effectiveMode(context);
    }

    /** Gesture operation as an independent optional toggle, OFF by default. */
    public static boolean gestureOptionEnabled(Context context) {
        return prefs(context).getBoolean(KEY_GESTURE_OPTION, false);
    }

    public static void setGestureOptionEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_GESTURE_OPTION, enabled).commit();
    }

    /** Whether the phone cast window injects taps into the projected phone screen. */
    public static boolean castClickEnabled(Context context) {
        return prefs(context).getBoolean(KEY_CAST_CLICK, true);
    }

    public static void setCastClickEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_CAST_CLICK, enabled).commit();
    }

    /** The phone cast window stabilization mode, taken from the active 6DoF scheme. */
    public static int castLockMode(Context context) {
        return Cv10TrackingSchemeSettings.lockMode(context);
    }

    /** Active bare-hand gesture mapping version: {@link #GESTURE_MAPPING_V2} (PULSAR 72a400c). */
    public static int gestureMapping(Context context) {
        return GESTURE_MAPPING_V2;
    }

    /** Short thumb+index pinch threshold for Back in milliseconds. */
    public static long gestureBackMaxMs(Context context) {
        return GESTURE_BACK_MAX_MS;
    }

    /** Hold duration for thumb+index Recenter in milliseconds. */
    public static long gestureRecenterHoldMs(Context context) {
        return GESTURE_RECENTER_HOLD_MS;
    }

    public static int clamp(int mode) {
        return mode >= MODE_DEFAULT && mode <= MODE_GAZE ? mode : MODE_GAZE;
    }
}
