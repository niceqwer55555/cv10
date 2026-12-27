// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Settings for the built-in "Phone Cast" (手机投屏) spatial screen, merged from PULSAR's
 * MediaProjection giant-screen window and SpatialWindow placement model.
 *
 * <p>The phone screen is captured with {@code MediaProjection} into an OES external texture and
 * rendered as a curved spatial window in the OpenXR 3D Home process. These parameters describe
 * the window placement and input behavior, kept in the runtime-private preferences so both the
 * phone settings UI and the cast activity agree.
 */
public final class Cv10PhoneCastSettings {
    private static final String PREFS = "cv10_phone_cast";

    private static final String KEY_WIDTH = "width_m";
    private static final String KEY_DISTANCE = "distance_m";
    private static final String KEY_CURVATURE = "curvature";
    private static final String KEY_PITCH = "pitch_deg";
    private static final String KEY_SWAP_EYES = "swap_eyes";
    private static final String KEY_STEREO_MODE = "stereo_mode";

    /** PULSAR StereoMode values, kept in sync with the native phone-cast renderer. */
    public static final int STEREO_2D = 0;
    public static final int STEREO_HALF_SBS = 1;
    public static final int STEREO_FULL_SBS = 2;
    public static final int STEREO_HALF_OU = 3;
    public static final int STEREO_FULL_OU = 4;

    public static final float DEFAULT_WIDTH = 2.6f;
    public static final float DEFAULT_DISTANCE = 2.4f;
    public static final float DEFAULT_CURVATURE = 0.35f;
    public static final float DEFAULT_PITCH = 0.0f;

    private static final float MIN_WIDTH = 0.85f;
    private static final float MAX_WIDTH = 12.0f;
    private static final float MIN_DISTANCE = 1.2f;
    private static final float MAX_DISTANCE = 10.0f;

    private Cv10PhoneCastSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    /** Physical window width in meters (PULSAR SpatialWindow.width). */
    public static float width(Context context) {
        return clamp(prefs(context).getFloat(KEY_WIDTH, DEFAULT_WIDTH), MIN_WIDTH, MAX_WIDTH);
    }

    public static void setWidth(Context context, float width) {
        prefs(context).edit().putFloat(KEY_WIDTH, clamp(width, MIN_WIDTH, MAX_WIDTH)).commit();
    }

    /** Distance from the viewer in meters (PULSAR SpatialWindow.distance). */
    public static float distance(Context context) {
        return clamp(prefs(context).getFloat(KEY_DISTANCE, DEFAULT_DISTANCE), MIN_DISTANCE, MAX_DISTANCE);
    }

    public static void setDistance(Context context, float distance) {
        prefs(context).edit().putFloat(KEY_DISTANCE, clamp(distance, MIN_DISTANCE, MAX_DISTANCE)).commit();
    }

    /** Cylindrical wrap factor 0..1 (PULSAR SpatialWindow.curvature). */
    public static float curvature(Context context) {
        return clamp(prefs(context).getFloat(KEY_CURVATURE, DEFAULT_CURVATURE), 0.0f, 1.0f);
    }

    public static void setCurvature(Context context, float curvature) {
        prefs(context).edit().putFloat(KEY_CURVATURE, clamp(curvature, 0.0f, 1.0f)).commit();
    }

    /** Vertical elevation in degrees, e.g. +60 for lie-down ceiling mode. */
    public static float pitch(Context context) {
        return clamp(prefs(context).getFloat(KEY_PITCH, DEFAULT_PITCH), -75.0f, 75.0f);
    }

    public static void setPitch(Context context, float pitch) {
        prefs(context).edit().putFloat(KEY_PITCH, clamp(pitch, -75.0f, 75.0f)).commit();
    }

    /**
     * Window stabilization / follow mode, driven entirely by CV10's unified 6DoF scheme
     * (PULSAR space hover / gimbal follow / absolute 0DoF lock). Kept as a boolean compatibility
     * view: gimbal follow and 0DoF lock both anchor the window to the head.
     */
    public static boolean followHead(Context context) {
        return lockMode(context) != Cv10TrackingSchemeSettings.LOCK_SPACE;
    }

    public static void setFollowHead(Context context, boolean followHead) {
        setLockMode(context, followHead ? Cv10TrackingSchemeSettings.LOCK_GIMBAL
                                        : Cv10TrackingSchemeSettings.LOCK_SPACE);
    }

    /** PULSAR three-step cinema lock mode, from the active 6DoF scheme. */
    public static int lockMode(Context context) {
        return Cv10TrackingSchemeSettings.lockMode(context);
    }

    public static void setLockMode(Context context, int mode) {
        Cv10TrackingSchemeSettings.setLockMode(context, mode);
    }

    /** Swap left/right eyes for SBS/OU stereoscopic content. */
    public static boolean swapEyes(Context context) {
        return prefs(context).getBoolean(KEY_SWAP_EYES, false);
    }

    public static void setSwapEyes(Context context, boolean swapEyes) {
        prefs(context).edit().putBoolean(KEY_SWAP_EYES, swapEyes).commit();
    }

    /** Inject taps into the captured phone screen, controlled by CV10's unified control settings. */
    public static boolean clickEnabled(Context context) {
        return Cv10CastControlSettings.castClickEnabled(context);
    }

    public static void setClickEnabled(Context context, boolean enabled) {
        Cv10CastControlSettings.setCastClickEnabled(context, enabled);
    }

    /** Stereo layout of the captured screen (2D by default). */
    public static int stereoMode(Context context) {
        return clampStereo(prefs(context).getInt(KEY_STEREO_MODE, STEREO_2D));
    }

    public static void setStereoMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_STEREO_MODE, clampStereo(mode)).commit();
    }

    public static int clampStereo(int mode) {
        return mode >= STEREO_2D && mode <= STEREO_FULL_OU ? mode : STEREO_2D;
    }

    public static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
