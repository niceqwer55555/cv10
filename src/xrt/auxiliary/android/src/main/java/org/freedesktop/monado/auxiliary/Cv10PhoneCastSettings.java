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

    /**
     * PULSAR 72a400c separates display settings by scene (cast flat / VR vs cinema flat / VR) so
     * opening a remembered movie never overwrites the phone cast window defaults. CV10 keeps the
     * same isolation between flat 2D cast and stereoscopic cast; cinema settings already live in
     * {@link Cv10PhoneCastMediaSettings}.
     */
    private static final String GROUP_FLAT = "flat.";
    private static final String GROUP_STEREO = "stereo.";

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
    /** PULSAR 72a400c raised the giant-screen range; CV10 keeps a practical spatial cap. */
    public static final float MAX_WIDTH = 16.0f;
    private static final float MIN_DISTANCE = 1.2f;
    public static final float MAX_DISTANCE = 12.0f;

    private Cv10PhoneCastSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    private static String group(int stereoMode) {
        return stereoMode == STEREO_2D ? GROUP_FLAT : GROUP_STEREO;
    }

    private static float storedFloat(SharedPreferences p, String key, String legacyKey, float def) {
        if (p.contains(key)) return p.getFloat(key, def);
        return p.contains(legacyKey) ? p.getFloat(legacyKey, def) : def;
    }

    private static boolean storedBoolean(SharedPreferences p, String key, String legacyKey, boolean def) {
        if (p.contains(key)) return p.getBoolean(key, def);
        return p.contains(legacyKey) ? p.getBoolean(legacyKey, def) : def;
    }

    /** Physical window width in meters (PULSAR SpatialWindow.width), per display group. */
    public static float width(Context context) {
        return widthFor(context, stereoMode(context));
    }

    public static void setWidth(Context context, float width) {
        setWidthFor(context, stereoMode(context), width);
    }

    public static float widthFor(Context context, int stereoMode) {
        SharedPreferences p = prefs(context);
        return clamp(storedFloat(p, group(stereoMode) + KEY_WIDTH, KEY_WIDTH, DEFAULT_WIDTH),
                     MIN_WIDTH, MAX_WIDTH);
    }

    public static void setWidthFor(Context context, int stereoMode, float width) {
        prefs(context).edit().putFloat(group(stereoMode) + KEY_WIDTH,
                clamp(width, MIN_WIDTH, MAX_WIDTH)).commit();
    }

    /** Distance from the viewer in meters (PULSAR SpatialWindow.distance), per display group. */
    public static float distance(Context context) {
        return distanceFor(context, stereoMode(context));
    }

    public static void setDistance(Context context, float distance) {
        setDistanceFor(context, stereoMode(context), distance);
    }

    public static float distanceFor(Context context, int stereoMode) {
        SharedPreferences p = prefs(context);
        return clamp(storedFloat(p, group(stereoMode) + KEY_DISTANCE, KEY_DISTANCE, DEFAULT_DISTANCE),
                     MIN_DISTANCE, MAX_DISTANCE);
    }

    public static void setDistanceFor(Context context, int stereoMode, float distance) {
        prefs(context).edit().putFloat(group(stereoMode) + KEY_DISTANCE,
                clamp(distance, MIN_DISTANCE, MAX_DISTANCE)).commit();
    }

    /** Cylindrical wrap factor 0..1 (PULSAR SpatialWindow.curvature), per display group. */
    public static float curvature(Context context) {
        return curvatureFor(context, stereoMode(context));
    }

    public static void setCurvature(Context context, float curvature) {
        setCurvatureFor(context, stereoMode(context), curvature);
    }

    public static float curvatureFor(Context context, int stereoMode) {
        SharedPreferences p = prefs(context);
        return clamp(storedFloat(p, group(stereoMode) + KEY_CURVATURE, KEY_CURVATURE, DEFAULT_CURVATURE),
                     0.0f, 1.0f);
    }

    public static void setCurvatureFor(Context context, int stereoMode, float curvature) {
        prefs(context).edit().putFloat(group(stereoMode) + KEY_CURVATURE,
                clamp(curvature, 0.0f, 1.0f)).commit();
    }

    /** Vertical elevation in degrees, e.g. +60 for lie-down ceiling mode, per display group. */
    public static float pitch(Context context) {
        return pitchFor(context, stereoMode(context));
    }

    public static void setPitch(Context context, float pitch) {
        setPitchFor(context, stereoMode(context), pitch);
    }

    public static float pitchFor(Context context, int stereoMode) {
        SharedPreferences p = prefs(context);
        return clamp(storedFloat(p, group(stereoMode) + KEY_PITCH, KEY_PITCH, DEFAULT_PITCH),
                     -75.0f, 75.0f);
    }

    public static void setPitchFor(Context context, int stereoMode, float pitch) {
        prefs(context).edit().putFloat(group(stereoMode) + KEY_PITCH,
                clamp(pitch, -75.0f, 75.0f)).commit();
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

    /** Swap left/right eyes for SBS/OU stereoscopic content, per display group. */
    public static boolean swapEyes(Context context) {
        return swapEyesFor(context, stereoMode(context));
    }

    public static void setSwapEyes(Context context, boolean swapEyes) {
        setSwapEyesFor(context, stereoMode(context), swapEyes);
    }

    public static boolean swapEyesFor(Context context, int stereoMode) {
        return storedBoolean(prefs(context), group(stereoMode) + KEY_SWAP_EYES, KEY_SWAP_EYES, false);
    }

    public static void setSwapEyesFor(Context context, int stereoMode, boolean swapEyes) {
        prefs(context).edit().putBoolean(group(stereoMode) + KEY_SWAP_EYES, swapEyes).commit();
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
