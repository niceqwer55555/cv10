// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.os.SystemClock;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * Injects taps and swipes normalized to the real phone screen, ported from PULSAR's
 * {@code VrAccessibilityService}. Used by the built-in Phone Cast (手机投屏) window so a
 * controller or head-gaze pointer can operate the projected phone screen in VR.
 */
public final class Cv10PhoneCastAccessibilityService extends AccessibilityService {
    private static volatile Cv10PhoneCastAccessibilityService instance;
    private static volatile long lastSyntheticGestureUntilUptimeMs = 0L;

    public static Cv10PhoneCastAccessibilityService getInstance() {
        return instance;
    }

    /** True while a gesture injected by this service may still be reaching the phone. */
    public static boolean isSyntheticGestureActive() {
        return SystemClock.uptimeMillis() <= lastSyntheticGestureUntilUptimeMs;
    }

    private static void markSyntheticGesture(long durationMs) {
        long until = SystemClock.uptimeMillis() + Math.max(450L, durationMs + 350L);
        if (until > lastSyntheticGestureUntilUptimeMs) {
            lastSyntheticGestureUntilUptimeMs = until;
        }
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}

    /**
     * Query the live rotated physical dimensions of Display 0 via DisplayManager, matching
     * PULSAR's VrAccessibilityService and the MediaProjection capture dimensions across
     * portrait/landscape rotations on both Huawei and non-Huawei phones.
     */
    private int[] realScreenSize() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (display != null) {
            Point size = new Point();
            display.getRealSize(size);
            if (size.x > 0 && size.y > 0) return new int[] {size.x, size.y};
        }
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm != null) {
            Display fallback = wm.getDefaultDisplay();
            Point size = new Point();
            fallback.getRealSize(size);
            if (size.x > 0 && size.y > 0) return new int[] {size.x, size.y};
        }
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        return new int[] {Math.max(1, metrics.widthPixels), Math.max(1, metrics.heightPixels)};
    }

    /** Tap at normalized (u, v) coordinates of the real phone screen. */
    public boolean tapNormalized(float u, float v) {
        int[] sz = realScreenSize();
        float x = Math.max(1f, Math.min(sz[0] - 2f, clamp01(u) * sz[0]));
        float y = Math.max(1f, Math.min(sz[1] - 2f, clamp01(v) * sz[1]));
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 45))
                .build();
        boolean ok = dispatchGesture(gesture, null, null);
        if (ok) markSyntheticGesture(45L);
        return ok;
    }

    /** Swipe from normalized (u0, v0) to (u1, v1) over durationMs. */
    public boolean swipeNormalized(float u0, float v0, float u1, float v1, long durationMs) {
        int[] sz = realScreenSize();
        float x0 = Math.max(1f, Math.min(sz[0] - 2f, clamp01(u0) * sz[0]));
        float y0 = Math.max(1f, Math.min(sz[1] - 2f, clamp01(v0) * sz[1]));
        float x1 = Math.max(1f, Math.min(sz[0] - 2f, clamp01(u1) * sz[0]));
        float y1 = Math.max(1f, Math.min(sz[1] - 2f, clamp01(v1) * sz[1]));
        Path path = new Path();
        path.moveTo(x0, y0);
        path.lineTo(x1, y1);
        long duration = Math.max(60L, durationMs);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                .build();
        boolean ok = dispatchGesture(gesture, null, null);
        if (ok) markSyntheticGesture(duration);
        return ok;
    }

    public boolean actionBack() {
        return performGlobalAction(GLOBAL_ACTION_BACK);
    }

    public boolean actionHome() {
        return performGlobalAction(GLOBAL_ACTION_HOME);
    }

    public boolean actionRecents() {
        return performGlobalAction(GLOBAL_ACTION_RECENTS);
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }
}
