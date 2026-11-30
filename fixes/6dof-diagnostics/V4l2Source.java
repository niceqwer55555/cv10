// V4L2 frame source for Cv10KitTrackingService. Replaces Camera2 on devices
// where the kit's UVC camera is not exposed via Camera2 HAL.
package org.freedesktop.monado.openxr_runtime;

import android.util.Log;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

public final class V4l2Source {
    private static final String TAG = "V4l2Source";
    private static Object service;
    private static AtomicReference<Object> stereoRef;

    static {
        System.loadLibrary("v4l2jni");
    }

    public static native int nativeStart(V4l2Source callback);
    public static native void nativeStop();

    // Called from native reader thread with a full 1280x481 Y8 frame (incl metadata row).
    public void onFrame(byte[] data) {
        try {
            ByteBuffer buf = ByteBuffer.wrap(data);
            // Reflect into package-private Cv10KitReport.stereo(ByteBuffer,int,int).
            Class<?> report = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitReport");
            java.lang.reflect.Method stereo = report.getDeclaredMethod("stereo", ByteBuffer.class, int.class, int.class);
            stereo.setAccessible(true);
            Object frame = stereo.invoke(null, buf, 1280, 1);
            if (frame != null && stereoRef != null) stereoRef.set(frame);
        } catch (Throwable t) {
            Log.e(TAG, "onFrame failed: " + t);
        }
    }

    public static int start(Object trackingService) {
        try {
            service = trackingService;
            Field f = trackingService.getClass().getDeclaredField("stereo");
            f.setAccessible(true);
            stereoRef = (AtomicReference<Object>) f.get(trackingService);
            int rc = nativeStart(new V4l2Source());
            Log.i(TAG, "nativeStart rc=" + rc + " stereoRef=" + (stereoRef != null));
            return rc;
        } catch (Throwable t) {
            Log.e(TAG, "start failed: " + t);
            return -99;
        }
    }

    public static void stop() {
        nativeStop();
        stereoRef = null;
        service = null;
    }
}
