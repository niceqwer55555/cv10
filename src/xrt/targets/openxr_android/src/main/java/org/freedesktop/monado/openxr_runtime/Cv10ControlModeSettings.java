// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;

import org.freedesktop.monado.auxiliary.Cv10CastControlSettings;

/**
 * Native-facing view of the unified CV10 control settings. The master switch is OFF by default
 * so the existing phone / CF20 / 6DoF controller behavior stays untouched unless opted in.
 *
 * <p>All values live in {@link Cv10CastControlSettings} so the 3D launcher, the phone cast and
 * the phone settings UI share one source of truth across processes.
 */
final class Cv10ControlModeSettings {
    /** Keep in sync with the native cv10_spatial_launcher.cpp control mode enum. */
    static final int CONTROL_DEFAULT = 0;
    static final int CONTROL_GAZE = 1;

    private Cv10ControlModeSettings() {}

    static boolean isEnabled(Context context) {
        return Cv10CastControlSettings.isEnabled(context);
    }

    /** Selected alternative mode; only meaningful when {@link #isEnabled(Context)} is true. */
    static int mode(Context context) {
        return Cv10CastControlSettings.mode(context);
    }

    /** Mode handed to the native launcher: DEFAULT whenever the master switch is off. */
    static int effectiveMode(Context context) {
        return Cv10CastControlSettings.launcherControlMode(context);
    }

    static void setEnabled(Context context, boolean enabled) {
        Cv10CastControlSettings.setEnabled(context, enabled);
    }

    static void setMode(Context context, int mode) {
        Cv10CastControlSettings.setMode(context, mode);
    }

    static int clamp(int mode) {
        return Cv10CastControlSettings.clamp(mode);
    }
}
