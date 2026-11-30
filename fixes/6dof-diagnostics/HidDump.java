// Dump raw HID reports from the 6DoF locator to logcat. Injected into CV10.
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.util.Log;
import java.util.Locale;

public final class HidDump {
    private static final String TAG = "HidDump";
    private static final int VID = 0x12d1, PID = 0x3a09;

    public static void start(final Context context) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    runDump(context.getApplicationContext());
                } catch (Throwable t) {
                    Log.e(TAG, "dump crashed", t);
                }
            }
        }, "HID-Dump").start();
    }

    private static void runDump(Context context) {
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) { Log.i(TAG, "no UsbManager"); return; }
        UsbDevice kit = null;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (d.getVendorId() == VID && d.getProductId() == PID) { kit = d; break; }
        }
        if (kit == null) { Log.i(TAG, "kit not found"); return; }
        if (!usb.hasPermission(kit)) {
            Log.i(TAG, "no permission - requesting");
            try {
                android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(context, 0,
                        new android.content.Intent("org.freedesktop.monado.openxr_runtime.HID_DUMP_PERM")
                                .setPackage(context.getPackageName()),
                        android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
                usb.requestPermission(kit, pi);
            } catch (Throwable t) { Log.i(TAG, "req perm failed: " + t); }
            return;
        }
        Object hid;
        java.lang.reflect.Method openM, readM, closeM;
        try {
            Class<?> cls = Class.forName("org.freedesktop.monado.openxr_runtime.Cv10KitHid");
            openM = cls.getDeclaredMethod("open", UsbManager.class, UsbDevice.class);
            openM.setAccessible(true);
            readM = cls.getDeclaredMethod("read", int.class);
            readM.setAccessible(true);
            closeM = cls.getDeclaredMethod("close");
            closeM.setAccessible(true);
            hid = openM.invoke(null, usb, kit);
        } catch (Exception e) {
            Log.i(TAG, "open via reflection failed: " + e);
            return;
        }
        if (hid == null) { Log.i(TAG, "open failed"); return; }
        try {
            Log.i(TAG, "=== HID DUMP START ===");
            for (int n = 0; n < 40; n++) {
                byte[] r = (byte[]) readM.invoke(hid, 300);
                if (r == null) { Log.i(TAG, "report " + n + ": null"); continue; }
                StringBuilder s = new StringBuilder();
                for (byte b : r) s.append(String.format(Locale.ROOT, "%02x ", b & 0xff));
                int len = r.length;
                // report[0x2d] = selector, report[0x30] = command/marker
                String sel = len > 0x2d ? String.format("%02x", r[0x2d] & 0xff) : "--";
                String cmd = len > 0x30 ? String.format("%02x", r[0x30] & 0xff) : "--";
                Log.i(TAG, "R" + n + " len=" + len + " sel=" + sel + " cmd=" + cmd + " :: " + s.toString());
            }
            Log.i(TAG, "=== HID DUMP END ===");
        } catch (Exception e) {
            Log.e(TAG, "read failed", e);
        } finally {
            try { closeM.invoke(hid); } catch (Exception ignored) {}
        }
    }
}
