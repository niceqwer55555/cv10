// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Phone-cast extras ported from PULSAR's {@code VrHostService} / {@code HomePrefs} that are
 * specific to projecting a phone screen, and therefore not duplicated in CV10's main settings:
 *
 * <ul>
 *   <li>Theater mode: one-tap wide/near giant-screen preset (PULSAR {@code phoneTheaterMode}).</li>
 *   <li>Ultra-dim power saving: near-black overlay on the phone display while casting, with
 *       physical touch auto-dismiss (PULSAR {@code setPhoneScreenDim}).</li>
 *   <li>Auto stereo detection from the projected display name (PULSAR
 *       {@code applyAutoDetectedStereo}).</li>
 *   <li>System gesture routing (back / home / recents / swipe) for the injected phone control.</li>
 * </ul>
 *
 * <p>Kept in runtime-private preferences with {@code MODE_MULTI_PROCESS} + {@code commit()} so
 * the phone settings UI and {@code :phoneCast} process agree.
 */
public final class Cv10PhoneCastExtras {
    private static final String PREFS = "cv10_phone_cast";
    private static final String KEY_THEATER = "theater_mode";
    private static final String KEY_DIM = "ultra_dim";
    private static final String KEY_AUTO_STEREO = "auto_stereo";

    /** PULSAR phoneTheaterMode: wider/closer giant screen when enabled. */
    public static final float THEATER_WIDTH_M = 3.4f;
    public static final float THEATER_DISTANCE_M = 2.0f;
    public static final float NORMAL_WIDTH_M = Cv10PhoneCastSettings.DEFAULT_WIDTH;
    public static final float NORMAL_DISTANCE_M = Cv10PhoneCastSettings.DEFAULT_DISTANCE;

    private Cv10PhoneCastExtras() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static boolean theaterMode(Context context) {
        return prefs(context).getBoolean(KEY_THEATER, false);
    }

    public static void setTheaterMode(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_THEATER, enabled).commit();
    }

    /** Effective window width/distance for the active theater mode. */
    public static float effectiveWidth(Context context) {
        return theaterMode(context) ? THEATER_WIDTH_M : Cv10PhoneCastSettings.width(context);
    }

    public static float effectiveDistance(Context context) {
        return theaterMode(context) ? THEATER_DISTANCE_M : Cv10PhoneCastSettings.distance(context);
    }

    public static boolean ultraDim(Context context) {
        return prefs(context).getBoolean(KEY_DIM, false);
    }

    public static void setUltraDim(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_DIM, enabled).commit();
    }

    public static boolean autoStereo(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_STEREO, true);
    }

    public static void setAutoStereo(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_AUTO_STEREO, enabled).commit();
    }

    /**
     * Guess the stereo layout from a displayed name, ported from PULSAR
     * {@code VrHostService.applyAutoDetectedStereo}. Returns a {@code Cv10PhoneCastSettings}
     * stereo mode, or {@code -1} when the name gives no hint.
     */
    public static int detectStereoFromName(String name) {
        if (name == null || name.isEmpty()) return -1;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        boolean full = lower.contains("full") || lower.contains("全宽") || lower.contains("全高");
        // Explicit directional hints win over the generic "3D" marker (e.g. "上下 3D" is OU).
        boolean ou = lower.contains("上下") || lower.contains("ou") || lower.contains("tb")
                || lower.contains("top") || lower.contains("bottom") || lower.contains("vert");
        boolean sbs = lower.contains("左右") || lower.contains("sbs") || lower.contains("lr")
                || lower.contains("side") || lower.contains("3d") || lower.contains("horiz");
        if (ou && !sbs) return full ? Cv10PhoneCastSettings.STEREO_FULL_OU
                                    : Cv10PhoneCastSettings.STEREO_HALF_OU;
        if (sbs && !ou) return full ? Cv10PhoneCastSettings.STEREO_FULL_SBS
                                    : Cv10PhoneCastSettings.STEREO_HALF_SBS;
        if (lower.contains("上下")) return full ? Cv10PhoneCastSettings.STEREO_FULL_OU
                                                : Cv10PhoneCastSettings.STEREO_HALF_OU;
        if (lower.contains("左右")) return full ? Cv10PhoneCastSettings.STEREO_FULL_SBS
                                                : Cv10PhoneCastSettings.STEREO_HALF_SBS;
        return -1;
    }
}
