// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * Pure controller-combination decision, shared by the native prober (through
 * {@link Cv10ControllerConfig#controllerLayout}) and the no-device self-test.
 * No Android dependency here so it can be compiled and tested on the host.
 */
final class Cv10ControllerLayout {
    /** User-selectable modes. Values are stable: they are persisted as an int. */
    static final int MODE_AUTO = 0;         // Prefer kit, fall back to phone (+ CF20) if unavailable.
    static final int MODE_KIT_BOTH = 1;     // Left + right 6DoF kit hands.
    static final int MODE_KIT_ONE_PHONE = 2; // One kit hand (right) + phone (left).
    static final int MODE_PHONE_CF20 = 3;   // Phone (left) + CF20 (right), 3DoF.

    /** Concrete device layouts returned to the native prober. Keep in sync with android_prober.c. */
    static final int LAYOUT_KIT_PAIR = 0;      // two 6DoF kit controllers
    static final int LAYOUT_KIT_ONE_PHONE = 1; // right kit + left phone
    static final int LAYOUT_PHONE_CF20 = 2;    // left phone + right CF20 (+ phone buttons)

    private Cv10ControllerLayout() {}

    /**
     * Fallback decision.
     *
     * @param mode       requested mode (one of MODE_*)
     * @param kitCapable whether the 6DoF locator kit is usable this session
     * @return one of the LAYOUT_* constants
     */
    static int resolve(int mode, boolean kitCapable) {
        switch (mode) {
            case MODE_KIT_BOTH:
                // Explicit kit-pair request, but never strand the user with no hands.
                return kitCapable ? LAYOUT_KIT_PAIR : LAYOUT_PHONE_CF20;
            case MODE_KIT_ONE_PHONE:
                return kitCapable ? LAYOUT_KIT_ONE_PHONE : LAYOUT_PHONE_CF20;
            case MODE_PHONE_CF20:
                return LAYOUT_PHONE_CF20;
            case MODE_AUTO:
            default:
                // Auto: prefer a full kit pair; otherwise degrade to phone + CF20.
                return kitCapable ? LAYOUT_KIT_PAIR : LAYOUT_PHONE_CF20;
        }
    }

    static boolean validMode(int mode) {
        return mode >= MODE_AUTO && mode <= MODE_PHONE_CF20;
    }

    static String label(int mode) {
        switch (mode) {
            case MODE_KIT_BOTH: return "左右 6DoF 手柄 · Kit pair";
            case MODE_KIT_ONE_PHONE: return "6DoF 单手 + 手机 · Kit + phone";
            case MODE_PHONE_CF20: return "手机 + 3DoF 手柄 · Phone + CF20";
            case MODE_AUTO:
            default: return "自动（6DoF 优先，失败回退）· Auto";
        }
    }
}
