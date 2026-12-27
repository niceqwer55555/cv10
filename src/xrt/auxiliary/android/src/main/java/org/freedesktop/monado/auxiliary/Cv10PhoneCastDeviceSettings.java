// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * Huawei / non-Huawei phone source adaptation for the built-in "Phone Cast" (手机投屏),
 * ported from PULSAR's {@code VrHostService} and {@code VrAccessibilityService}.
 *
 * <p>CV10 is natively paired with Huawei phones, while PULSAR enables the same glasses on
 * non-Huawei phones and tablets (e.g. Lenovo Y700). The two families differ in capture
 * resolution, black-bar cropping, and rotated physical screen coordinates used to inject taps.
 * This class keeps those decisions in one cross-process settings store so the phone settings UI,
 * the cast activity, the accessibility service and the OpenXR spatial launcher all agree.
 *
 * <p>Pure functions take the manufacturer/brand strings and source dimensions as parameters so
 * they can be unit-tested without an Android runtime.
 */
public final class Cv10PhoneCastDeviceSettings {
    /** Shared with {@link Cv10PhoneCastSettings} so both processes see the same values. */
    private static final String PREFS = "cv10_phone_cast";
    private static final String KEY_DEVICE_MODE = "device_mode";
    private static final String KEY_CROP_169 = "crop_169";

    /** Detect the host from Build.MANUFACTURER / Build.BRAND. */
    public static final int MODE_AUTO = 0;
    /** Huawei / Honor phone: native CV10 pairing, high-DPI screen. */
    public static final int MODE_HUAWEI = 1;
    /** Non-Huawei phone or tablet: PULSAR route (Y700 / 20:9 phones). */
    public static final int MODE_NON_HUAWEI = 2;

    /** -1 follows the resolved device mode; 0/1 force the 16:9 black-bar crop off/on. */
    public static final int CROP_FOLLOW_DEVICE = -1;

    /** PULSAR keeps 1:1 native pixels up to 3200px (Y700's 3040px panel). */
    public static final int MAX_EDGE_NON_HUAWEI = 3200;
    /** Huawei phones run very high DPI; cap at 2560px to bound the OES capture texture. */
    public static final int MAX_EDGE_HUAWEI = 2560;

    private Cv10PhoneCastDeviceSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static int clampMode(int mode) {
        return mode >= MODE_AUTO && mode <= MODE_NON_HUAWEI ? mode : MODE_AUTO;
    }

    /** Whether a manufacturer/brand string identifies a Huawei or Honor device. */
    public static boolean isHuaweiBrand(String manufacturer, String brand) {
        return mentionsHuawei(manufacturer) || mentionsHuawei(brand);
    }

    private static boolean mentionsHuawei(String value) {
        if (value == null) return false;
        String upper = value.toUpperCase(Locale.US);
        return upper.contains("HUAWEI") || upper.contains("HONOR");
    }

    /** Resolve AUTO to one concrete device profile using the ro hardware strings. */
    public static int resolvedMode(int mode, String manufacturer, String brand) {
        int selected = clampMode(mode);
        if (selected == MODE_AUTO) {
            return isHuaweiBrand(manufacturer, brand) ? MODE_HUAWEI : MODE_NON_HUAWEI;
        }
        return selected;
    }

    /** PULSAR strips Y700 16:10 / 20:9 black bars by default; Huawei uses full-panel capture. */
    public static boolean defaultCrop169(int resolvedMode) {
        return resolvedMode == MODE_NON_HUAWEI;
    }

    /**
     * Compute the MediaProjection VirtualDisplay capture spec, mirroring PULSAR's
     * {@code computeTargetPhoneCaptureSpec}. Dimensions are 4-aligned and preserve 1:1 native
     * pixels below the device-specific max edge to avoid non-integer scaling blur.
     *
     * @return int[]{width, height, dpi}
     */
    public static int[] computeCaptureSpec(int srcW, int srcH, int srcDpi, int resolvedMode) {
        int w = Math.max(1, srcW);
        int h = Math.max(1, srcH);
        int dpi = Math.max(160, srcDpi);
        int maxEdge = resolvedMode == MODE_HUAWEI ? MAX_EDGE_HUAWEI : MAX_EDGE_NON_HUAWEI;
        int longest = Math.max(w, h);
        float scale = longest > maxEdge ? (float) maxEdge / longest : 1.0f;
        int outW = Math.max(480, (Math.round(w * scale) + 2) & ~3);
        int outH = Math.max(480, (Math.round(h * scale) + 2) & ~3);
        int outDpi = Math.max(160, Math.round(dpi * scale));
        return new int[] {outW, outH, outDpi};
    }

    /**
     * Return the UV crop rect and display aspect for a stereo or 16:9-cropped projection,
     * ported from PULSAR {@code VrHostService.updateWindows}. Because the CV10 phone-cast window
     * is a single composition-layer quad shared by both eyes, the selected eye half is folded
     * into the same source rect; {@link #mapWindowUv} therefore only needs to apply this rect.
     *
     * @return float[]{offX, offY, scaleX, scaleY, aspect}
     */
    public static float[] sourceRect(float rawAspect, int stereoMode, boolean crop169,
                                     boolean swapEyes, int resolvedMode) {
        float offX = 0f, offY = 0f, scaleX = 1f, scaleY = 1f;
        float eyeAspect = rawAspect;
        // 1) Select one eye's half of the frame for SBS / OU layouts.
        switch (stereoMode) {
            case Cv10PhoneCastSettings.STEREO_HALF_SBS:
            case Cv10PhoneCastSettings.STEREO_FULL_SBS:
                scaleX = 0.5f;
                offX = swapEyes ? 0.5f : 0f;
                eyeAspect = rawAspect * 0.5f;
                break;
            case Cv10PhoneCastSettings.STEREO_HALF_OU:
            case Cv10PhoneCastSettings.STEREO_FULL_OU:
                scaleY = 0.5f;
                offY = swapEyes ? 0.5f : 0f;
                eyeAspect = rawAspect * 2.0f;
                break;
            default:
                break;
        }
        // 2) Apply PULSAR's 16:9 black-bar crop on top of the selected eye half.
        float aspect = eyeAspect;
        if (stereoMode != Cv10PhoneCastSettings.STEREO_2D && crop169) {
            float target = 16f / 9f;
            if (eyeAspect > target + 0.01f) {
                float sub = target / eyeAspect;
                offX += scaleX * (1f - sub) * 0.5f;
                scaleX *= sub;
            } else if (eyeAspect < target - 0.01f) {
                float sub = eyeAspect / target;
                offY += scaleY * (1f - sub) * 0.5f;
                scaleY *= sub;
            }
            aspect = 16f / 9f;
        }
        return new float[] {offX, offY, scaleX, scaleY, aspect};
    }

    /** Backward-compatible overload using the default (left/top) eye. */
    public static float[] sourceRect(float rawAspect, int stereoMode, boolean crop169, int resolvedMode) {
        return sourceRect(rawAspect, stereoMode, crop169, false, resolvedMode);
    }

    /** Map a normalized window hit (u, v) back to the captured phone screen UV (PULSAR mapPhoneWindowUv). */
    public static float[] mapTapUv(float u, float v, float offX, float offY, float scaleX, float scaleY) {
        return new float[] {
                clamp01(offX + clamp01(u) * scaleX),
                clamp01(offY + clamp01(v) * scaleY),
        };
    }

    /**
     * Map a normalized window hit back to the captured phone screen UV using the active source
     * rect (ported from PULSAR {@code VrHostService.mapPhoneWindowUv}); the eye split and 16:9
     * crop are already folded into {@code rect} by {@link #sourceRect}.
     *
     * @param rect float[]{offX, offY, scaleX, scaleY, aspect}
     */
    public static float[] mapWindowUv(float u, float v, float[] rect) {
        if (rect != null && rect.length >= 4) {
            return mapTapUv(u, v, rect[0], rect[1], rect[2], rect[3]);
        }
        return new float[] {clamp01(u), clamp01(v)};
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    /** Raw user selection (MODE_AUTO by default). */
    public static int mode(Context context) {
        return clampMode(prefs(context).getInt(KEY_DEVICE_MODE, MODE_AUTO));
    }

    public static void setMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_DEVICE_MODE, clampMode(mode)).commit();
    }

    /** Resolved concrete profile given the local hardware strings. */
    public static int resolvedMode(Context context, String manufacturer, String brand) {
        return resolvedMode(mode(context), manufacturer, brand);
    }

    /** CROP_FOLLOW_DEVICE, 0 or 1. */
    public static int crop169Setting(Context context) {
        int value = prefs(context).getInt(KEY_CROP_169, CROP_FOLLOW_DEVICE);
        return value >= 0 && value <= 1 ? value : CROP_FOLLOW_DEVICE;
    }

    public static void setCrop169Setting(Context context, int setting) {
        int value = setting >= 0 && setting <= 1 ? setting : CROP_FOLLOW_DEVICE;
        prefs(context).edit().putInt(KEY_CROP_169, value).commit();
    }

    /** Effective 16:9 crop switch: falls back to the resolved device profile when auto. */
    public static boolean crop169(Context context, String manufacturer, String brand) {
        int setting = crop169Setting(context);
        return setting == CROP_FOLLOW_DEVICE
                ? defaultCrop169(resolvedMode(context, manufacturer, brand))
                : setting == 1;
    }

    /** Raw capture dimensions + computed source rect, convenient for the renderer state. */
    public static float[] activeSourceRect(Context context, int captureWidth, int captureHeight,
                                           String manufacturer, String brand) {
        int resolved = resolvedMode(context, manufacturer, brand);
        float rawAspect = (float) Math.max(1, captureWidth) / Math.max(1, captureHeight);
        return sourceRect(rawAspect, Cv10PhoneCastSettings.stereoMode(context),
                crop169(context, manufacturer, brand), Cv10PhoneCastSettings.swapEyes(context), resolved);
    }
}
