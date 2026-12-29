// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Content-source and optical-enhancement settings for CV10's built-in "手机投屏" (Phone Cast).
 *
 * <p>PULSAR-Home exposes four independent content subsystems that all feed the same spatial
 * window: phone screen capture ({@link #SOURCE_PHONE}), local cinema playback
 * ({@link #SOURCE_CINEMA}), LAN / cloud / network stream playback ({@link #SOURCE_NETWORK}),
 * and low-latency PC desktop streaming ({@link #SOURCE_PC_DESKTOP}). CV10 renders every source
 * through its existing OES external-texture curved giant-screen pipeline, so this class only
 * stores the selected source, its stereo layout and the PULSAR optical enhancements
 * (FSR 1.0 sharpness, local AI super-resolution, 2D-to-3D depth) shared across sources.
 *
 * <p>Preferences use {@code MODE_MULTI_PROCESS} + {@code commit()} so the phone settings UI and
 * the {@code :phoneCast} process agree.
 */
public final class Cv10PhoneCastMediaSettings {
    private static final String PREFS = "cv10_phone_cast";

    private static final String KEY_SOURCE = "media_source";
    private static final String KEY_SHARPNESS = "fsr_sharpness";
    private static final String KEY_LOCAL_SR = "local_sr";
    private static final String KEY_DEPTH_MODE = "depth_mode";
    private static final String KEY_AI_SR = "ai_sr";
    private static final String KEY_SUBPIXEL_DIR = "subpixel_dir";
    private static final String KEY_DEPTH_INTERP = "depth_interp";
    private static final String KEY_COLOR_PRESET = "color_preset";
    private static final String KEY_CINEMA_STEREO = "cinema_stereo";
    private static final String KEY_PC_HOST = "pc_host";
    private static final String KEY_PC_PORT = "pc_port";

    /** Phone screen capture via MediaProjection + VirtualDisplay (the original CV10 cast). */
    public static final int SOURCE_PHONE = 0;
    /** Local cinema playback via CinemaPlayer (MediaPlayer / optional libmpv). */
    public static final int SOURCE_CINEMA = 1;
    /** LAN (SMB/WebDAV/DLNA/FTP) or cloud-drive / network URL playback via CinemaPlayer. */
    public static final int SOURCE_NETWORK = 2;
    /** Low-latency H.264 PC desktop stream via PcDesktopClient. */
    public static final int SOURCE_PC_DESKTOP = 3;

    /** 2D-to-3D depth off. */
    public static final int DEPTH_OFF = 0;
    /** Lightweight GLES parallax depth (no external model; works on any device). */
    public static final int DEPTH_GLES = 1;
    /** MNN ZipDepth model when depth_compat.mnn is bundled, else DEPTH_GLES fallback. */
    public static final int DEPTH_MNN = 2;

    /** PULSAR depth interpolation modes, kept in sync with dev.pulsar.home.VrEngineNative. */
    public static final int DEPTH_INTERP_OFF    = 0;
    public static final int DEPTH_INTERP_MOTION = 1;
    public static final int DEPTH_INTERP_EDGE   = 2;
    public static final int DEPTH_INTERP_BLEND  = 3;

    /** PULSAR color presets, kept in sync with dev.pulsar.home.VrEngineNative. */
    public static final int COLOR_ORIGINAL      = 0;
    public static final int COLOR_WARM          = 1;
    public static final int COLOR_COOL          = 2;
    public static final int COLOR_CUSTOM        = 3;

    /** Native stereo layout constants, kept in sync with dev.pulsar.home.VrEngineNative. */
    public static final int STEREO_2D = 0;
    public static final int STEREO_HALF_SBS = 1;
    public static final int STEREO_FULL_SBS = 2;
    public static final int STEREO_HALF_OU = 3;
    public static final int STEREO_FULL_OU = 4;

    public static final float DEFAULT_SHARPNESS = 0.0f;
    public static final int DEFAULT_PC_PORT = 39231;

    private Cv10PhoneCastMediaSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static int clampSource(int source) {
        return source >= SOURCE_PHONE && source <= SOURCE_PC_DESKTOP ? source : SOURCE_PHONE;
    }

    public static int clampDepthMode(int mode) {
        return mode >= DEPTH_OFF && mode <= DEPTH_MNN ? mode : DEPTH_OFF;
    }

    public static int clampStereoMode(int mode) {
        return mode >= STEREO_2D && mode <= STEREO_FULL_OU ? mode : STEREO_2D;
    }

    public static int source(Context context) {
        return clampSource(prefs(context).getInt(KEY_SOURCE, SOURCE_PHONE));
    }

    public static void setSource(Context context, int source) {
        prefs(context).edit().putInt(KEY_SOURCE, clampSource(source)).commit();
    }

    /** FSR 1.0 RCAS sharpness in 0..100 (0 = off). */
    public static float sharpness(Context context) {
        return clampSharpness(prefs(context).getFloat(KEY_SHARPNESS, DEFAULT_SHARPNESS));
    }

    public static void setSharpness(Context context, float sharpness) {
        prefs(context).edit().putFloat(KEY_SHARPNESS, clampSharpness(sharpness)).commit();
    }

    public static float clampSharpness(float value) {
        if (Float.isNaN(value)) return DEFAULT_SHARPNESS;
        return Math.max(0.0f, Math.min(100.0f, value));
    }

    /** PULSAR local AI super-resolution (24-ReLU luma network), off by default. */
    public static boolean localSr(Context context) {
        return prefs(context).getBoolean(KEY_LOCAL_SR, false);
    }

    public static void setLocalSr(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_LOCAL_SR, enabled).commit();
    }

    /** 2D-to-3D depth mode (PULSAR ZipDepth / screen_depth), off by default. */
    public static int depthMode(Context context) {
        return clampDepthMode(prefs(context).getInt(KEY_DEPTH_MODE, DEPTH_OFF));
    }

    public static void setDepthMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_DEPTH_MODE, clampDepthMode(mode)).commit();
    }

    /**
     * AI super-resolution (PULSAR FSRCNNX 8-0-4-1 when weights are available, with a
     * model-free multi-scale detail enhancement fallback), off by default.
     */
    public static boolean aiSr(Context context) {
        return prefs(context).getBoolean(KEY_AI_SR, false);
    }

    public static void setAiSr(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_AI_SR, enabled).commit();
    }

    /** PULSAR 72a400c static subpixel: 0 off, +/-1 X, +/-2 Y, 3 CV10 split-eye (L -X, R +X). */
    public static final int SUBPIXEL_CV10_EYES = 3;

    /** Subpixel direction hint for super-resolution: 0 off, +/-1 X, +/-2 Y, 3 CV10 split-eye. */
    public static int subpixelDirection(Context context) {
        return clampSubpixelDirection(prefs(context).getInt(KEY_SUBPIXEL_DIR, 0));
    }

    public static void setSubpixelDirection(Context context, int direction) {
        prefs(context).edit().putInt(KEY_SUBPIXEL_DIR, clampSubpixelDirection(direction)).commit();
    }

    public static int clampSubpixelDirection(int direction) {
        return direction >= -2 && direction <= SUBPIXEL_CV10_EYES ? direction : 0;
    }

    /** Depth interpolation mode (PULSAR DEPTH_INTERP_*), off by default. */
    public static int depthInterp(Context context) {
        return clampDepthInterp(prefs(context).getInt(KEY_DEPTH_INTERP, DEPTH_INTERP_OFF));
    }

    public static void setDepthInterp(Context context, int mode) {
        prefs(context).edit().putInt(KEY_DEPTH_INTERP, clampDepthInterp(mode)).commit();
    }

    public static int clampDepthInterp(int mode) {
        return mode >= DEPTH_INTERP_OFF && mode <= DEPTH_INTERP_BLEND ? mode : DEPTH_INTERP_OFF;
    }

    /** Color preset (PULSAR COLOR_*), original by default. */
    public static int colorPreset(Context context) {
        return clampColorPreset(prefs(context).getInt(KEY_COLOR_PRESET, COLOR_ORIGINAL));
    }

    public static void setColorPreset(Context context, int preset) {
        prefs(context).edit().putInt(KEY_COLOR_PRESET, clampColorPreset(preset)).commit();
    }

    public static int clampColorPreset(int preset) {
        return preset >= COLOR_ORIGINAL && preset <= COLOR_CUSTOM ? preset : COLOR_ORIGINAL;
    }

    /** Stereo layout used by cinema / network video sources. */
    public static int cinemaStereoMode(Context context) {
        return clampStereoMode(prefs(context).getInt(KEY_CINEMA_STEREO, STEREO_2D));
    }

    public static void setCinemaStereoMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_CINEMA_STEREO, clampStereoMode(mode)).commit();
    }

    public static String pcHost(Context context) {
        return prefs(context).getString(KEY_PC_HOST, "");
    }

    public static void setPcHost(Context context, String host) {
        prefs(context).edit().putString(KEY_PC_HOST, host == null ? "" : host.trim()).commit();
    }

    public static int pcPort(Context context) {
        return clampPort(prefs(context).getInt(KEY_PC_PORT, DEFAULT_PC_PORT));
    }

    public static void setPcPort(Context context, int port) {
        prefs(context).edit().putInt(KEY_PC_PORT, clampPort(port)).commit();
    }

    public static int clampPort(int port) {
        return port >= 1 && port <= 65535 ? port : DEFAULT_PC_PORT;
    }

    /**
     * Map a PULSAR stereo layout to the native source UV crop rect
     * {@code [offX, offY, scaleX, scaleY, displayAspect]} for a given frame aspect.
     *
     * <p>For SBS the frame is split into left/right halves and the quad shows the left eye
     * half stretched to the full screen (swapEyes selects the right eye); for OU the frame is
     * split top/bottom. Full-aspect variants use the same 0.5 crop as half variants for the
     * single-quad CV10 window; the display aspect reflects the per-eye aspect ratio.
     */
    public static float[] stereoSourceRect(int stereoMode, float frameAspect, boolean swapEyes) {
        float aspect = frameAspect > 0.0f ? frameAspect : 16.0f / 9.0f;
        switch (clampStereoMode(stereoMode)) {
            case STEREO_HALF_SBS:
            case STEREO_FULL_SBS:
                // Each eye occupies half the width; per-eye aspect = (w/2)/h = aspect/2.
                return new float[]{swapEyes ? 0.5f : 0.0f, 0.0f, 0.5f, 1.0f, aspect * 0.5f};
            case STEREO_HALF_OU:
            case STEREO_FULL_OU:
                // Each eye occupies half the height; per-eye aspect = w/(h/2) = aspect*2.
                return new float[]{0.0f, swapEyes ? 0.5f : 0.0f, 1.0f, 0.5f, aspect * 2.0f};
            default:
                return new float[]{0.0f, 0.0f, 1.0f, 1.0f, aspect};
        }
    }
}
