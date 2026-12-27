// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * Huawei phone startup guide state, ported from PULSAR's {@code DeviceCompat} and
 * {@code HomePrefs} huawei-guide helpers.
 *
 * <p>When a Huawei phone is plugged straight into VR Glass CV10, the system automatically
 * outputs its own desktop to the glasses; putting the glasses on before Phone Cast is
 * running can hide the CV10 spatial window. The guide walks the user through
 * disconnect → open app → start cast → reconnect glasses.
 *
 * <p>Pure functions take manufacturer/brand/flags as arguments so the decision logic can be
 * unit-tested without an Android runtime.
 */
public final class Cv10HuaweiGuide {
    private static final String PREFS = "cv10_huawei_guide";
    private static final String KEY_DISMISSED = "huawei_guide_dismissed";
    private static final String KEY_CASTING = "huawei_guide_casting";

    private Cv10HuaweiGuide() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    /** Whether the current device is a Huawei or Honor phone (EMUI / HarmonyOS / MagicOS). */
    public static boolean isHuaweiDevice() {
        return Cv10PhoneCastDeviceSettings.isHuaweiBrand(Build.MANUFACTURER, Build.BRAND);
    }

    public static boolean isHuaweiDevice(String manufacturer, String brand) {
        return Cv10PhoneCastDeviceSettings.isHuaweiBrand(manufacturer, brand);
    }

    /** Human-readable manufacturer + model, matching PULSAR's {@code DeviceCompat.deviceLabel}. */
    public static String deviceLabel() {
        return deviceLabel(Build.MANUFACTURER, Build.MODEL);
    }

    public static String deviceLabel(String manufacturer, String model) {
        String m = manufacturer == null ? "" : manufacturer.trim();
        String deviceModel = model == null ? "" : model.trim();
        if (m.isEmpty()) return deviceModel;
        if (deviceModel.isEmpty()) return m;
        if (deviceModel.toUpperCase(java.util.Locale.ROOT).startsWith(m.toUpperCase(java.util.Locale.ROOT))) {
            return deviceModel;
        }
        return m + " " + deviceModel;
    }

    public static boolean isGuideDismissed(Context context) {
        return prefs(context).getBoolean(KEY_DISMISSED, false);
    }

    public static void setGuideDismissed(Context context, boolean dismissed) {
        prefs(context).edit().putBoolean(KEY_DISMISSED, dismissed).apply();
    }

    /** Cross-process flag set by the phone-cast activity while a cast session is active. */
    public static boolean isCasting(Context context) {
        return prefs(context).getBoolean(KEY_CASTING, false);
    }

    public static void setCasting(Context context, boolean casting) {
        prefs(context).edit().putBoolean(KEY_CASTING, casting).apply();
    }

    /**
     * Pure launch decision: show only on Huawei/Honor devices, when the guide has not been
     * dismissed and Phone Cast is not already running.
     */
    public static boolean shouldShowOnLaunch(
            String manufacturer, String brand, boolean dismissed, boolean casting) {
        return isHuaweiDevice(manufacturer, brand) && !dismissed && !casting;
    }
}
