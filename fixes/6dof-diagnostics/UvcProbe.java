// Diagnostic: verify Android UsbManager can stream the 6DoF kit's UVC interface directly,
// bypassing Camera2 HAL. Injected into the CV10 runtime for on-device probing.
package org.freedesktop.monado.openxr_runtime;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.hardware.usb.UsbRequest;
import android.content.Context;
import android.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.TimeoutException;

public final class UvcProbe {
    private static final String TAG = "UvcProbe";
    private static final int VID = 0x12d1;
    private static final int PID = 0x3a09;

    // UVC class requests (USB_VIDEO_CLASS)
    private static final int UVC_SET_CUR = 0x01;
    private static final int UVC_GET_CUR = 0x81;
    private static final int UVC_GET_LEN = 0x85;
    private static final int UVC_GET_INFO = 0x86;
    private static final int VS_PROBE_CONTROL = 1;
    private static final int VS_COMMIT_CONTROL = 2;

    // Standard USB requests
    private static final int REQ_SET_INTERFACE = 0x0b;
    private static final int REQ_GET_DESCRIPTOR = 0x06;
    private static final int DESC_CONFIGURATION = 2;
    private static final int BM_REQUEST_IN = 0x80;
    private static final int BM_REQUEST_CLASS = 0x20;
    private static final int BM_RECIPIENT_INTERFACE = 0x01;
    private static final int BM_RECIPIENT_DEVICE = 0x00;

    /** Non-blocking entry point for injection into Activity.onCreate. */
    public static void start(final Context context) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String result = probe(context.getApplicationContext());
                    Log.i(TAG, "=== UVC PROBE START ===");
                    Log.i(TAG, result);
                    Log.i(TAG, "=== UVC PROBE END ===");
                } catch (Throwable t) {
                    Log.e(TAG, "probe crashed", t);
                }
            }
        }, "UVC-Probe").start();
    }

    public static String probe(Context context) {
        StringBuilder out = new StringBuilder();
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) return "no UsbManager";
        UsbDevice kit = null;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (d.getVendorId() == VID && d.getProductId() == PID) { kit = d; break; }
        }
        if (kit == null) return "kit device not found";
        out.append("device ").append(kit.getDeviceName()).append(" ifaces=").append(kit.getInterfaceCount()).append('\n');
        if (!usb.hasPermission(kit)) {
            out.append("no USB permission - requesting now, please restart app to retry\n");
            try {
                android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(context, 0,
                        new android.content.Intent("org.freedesktop.monado.openxr_runtime.UVC_PROBE_PERMISSION")
                                .setPackage(context.getPackageName()),
                        android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
                usb.requestPermission(kit, pi);
            } catch (Throwable t) {
                out.append("requestPermission failed: ").append(t);
            }
            return out.toString();
        }

        UsbDeviceConnection conn = usb.openDevice(kit);
        if (conn == null) return out.append("openDevice failed").toString();
        UsbInterface vs = null;
        try {
            // Dump configuration descriptor (total length from first 4 bytes, then full).
            byte[] head = new byte[9];
            int n = conn.controlTransfer(BM_REQUEST_IN, REQ_GET_DESCRIPTOR,
                    (DESC_CONFIGURATION << 8) | 0, 0, head, head.length, 500);
            out.append("config descriptor header: ").append(n).append(" bytes\n");
            if (n >= 4) {
                int total = (head[3] & 0xff) << 8 | (head[2] & 0xff);
                byte[] full = new byte[total];
                int got = conn.controlTransfer(BM_REQUEST_IN, REQ_GET_DESCRIPTOR,
                        (DESC_CONFIGURATION << 8) | 0, 0, full, full.length, 1000);
                out.append("config descriptor full: requested=").append(total).append(" got=").append(got).append('\n');
                if (got > 0) {
                    // Parse VideoStreaming interface descriptors: find GUID_FORMAT / frame descriptors.
                    parseVideoDescriptor(full, got, out);
                    out.append("FULL CONFIG DESCRIPTOR:\n").append(hex(full, 0, got)).append('\n');
                }
            }

            for (int i = 0; i < kit.getInterfaceCount(); i++) {
                UsbInterface iface = kit.getInterface(i);
                out.append("iface ").append(i).append(" class=").append(iface.getInterfaceClass())
                   .append(" sub=").append(iface.getInterfaceSubclass())
                   .append(" eps=").append(iface.getEndpointCount()).append('\n');
                if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO
                        && iface.getInterfaceSubclass() == 2) vs = iface;
            }
            if (vs == null) return out.append("no VideoStreaming interface").toString();

            // Claim VideoControl interface 0 first (kernel usbfs requires it for EP0 control transfers).
            UsbInterface vc = null;
            for (int i = 0; i < kit.getInterfaceCount(); i++) {
                UsbInterface iface = kit.getInterface(i);
                if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO
                        && iface.getInterfaceSubclass() == 1) vc = iface;
            }
            if (vc != null) {
                boolean vcClaim = conn.claimInterface(vc, true);
                out.append("claim VC iface 0 = ").append(vcClaim).append('\n');
            } else out.append("no VC interface found\n");

            out.append("claim VS iface id=").append(vs.getId()).append(" ...\n");
            boolean claimed = conn.claimInterface(vs, true);
            out.append("claim result=").append(claimed).append('\n');
            if (!claimed) return out.toString();

            // UVC probe/commit control: 26-byte VS_PROBE_COMMIT structure.
            byte[] control = new byte[26];
            // uvc_probe_commit_control: bmHint[0..1], bFormatIndex[2], bFrameIndex[3]
            control[2] = 0x01; // bFormatIndex = 1 (YUY2 640x481)
            control[3] = 0x01; // bFrameIndex = 1
            // dwDefaultFrameInterval from VS_FRAME_FRAME_BASED descriptor: 0x965 = 2405 (24.05 ms ~ 41.6 fps)
            control[4] = 0x65; control[5] = 0x09; control[6] = 0x00; control[7] = 0x00;
            int reqType = BM_REQUEST_CLASS | BM_RECIPIENT_INTERFACE;
            int wIndex = vs.getId(); // entity 0 << 8 | interface
            int setProbe = conn.controlTransfer(reqType, UVC_SET_CUR, VS_PROBE_CONTROL << 8, wIndex,
                    control, control.length, 1000);
            out.append("SET_PROBE(VS iface) = ").append(setProbe).append('\n');
            int getProbe = conn.controlTransfer(reqType | BM_REQUEST_IN, UVC_GET_CUR, VS_PROBE_CONTROL << 8, wIndex,
                    control, control.length, 1000);
            out.append("GET_PROBE(VS iface) = ").append(getProbe).append(" data=").append(hex(control)).append('\n');

            // Try control interface (id 0) too, which is where UVC entity 0 lives on some devices.
            int setProbe0 = conn.controlTransfer(reqType, UVC_SET_CUR, VS_PROBE_CONTROL << 8, 0,
                    control, control.length, 1000);
            out.append("SET_PROBE(iface0) = ").append(setProbe0).append('\n');
            int getProbe0 = conn.controlTransfer(reqType | BM_REQUEST_IN, UVC_GET_CUR, VS_PROBE_CONTROL << 8, 0,
                    control, control.length, 1000);
            out.append("GET_PROBE(iface0) = ").append(getProbe0).append(" data=").append(hex(control)).append('\n');

            int setCommit = conn.controlTransfer(reqType, UVC_SET_CUR, VS_COMMIT_CONTROL << 8, wIndex,
                    control, control.length, 1000);
            out.append("SET_COMMIT(VS iface) = ").append(setCommit).append('\n');

            // Bulk-only UVC stream: alternate setting 0 carries data. Commit alone should start it.
            int setIf = conn.controlTransfer(BM_RECIPIENT_INTERFACE, REQ_SET_INTERFACE, 0, vs.getId(),
                    null, 0, 1000);
            out.append("SET_INTERFACE(alt=0) = ").append(setIf).append('\n');

            // Read a few bulk packets from EP 0x81.
            UsbEndpoint bulk = null;
            for (int i = 0; i < vs.getEndpointCount(); i++) {
                UsbEndpoint ep = vs.getEndpoint(i);
                out.append("EP addr=").append(String.format("0x%02x", ep.getAddress()))
                   .append(" type=").append(ep.getType()).append(" max=").append(ep.getMaxPacketSize()).append('\n');
                if (ep.getDirection() == UsbConstants.USB_DIR_IN
                        && ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) bulk = ep;
            }
            if (bulk == null) return out.append("no bulk IN endpoint").toString();

            // Standard USB CLEAR_FEATURE(HALT) on the bulk IN endpoint.
            int ch = conn.controlTransfer(0x02, 0x01, 0x00, bulk.getAddress(), null, 0, 1000);
            out.append("clearHalt(CLEAR_FEATURE) = ").append(ch).append('\n');

            // Synchronous bulkTransfer (avoids UsbRequest async queue pitfalls).
            byte[] data = new byte[16384];
            int total = 0;
            for (int i = 0; i < 12; i++) {
                int len = conn.bulkTransfer(bulk, data, data.length, 500);
                if (len <= 0) { out.append("bulkTransfer @").append(i).append(" = ").append(len).append('\n'); continue; }
                total += len;
                if (i < 3) out.append("bulk ").append(i).append(" len=").append(len)
                        .append(" first=").append(hex(data, 0, Math.min(16, len))).append('\n');
            }
            out.append("bulk total bytes=").append(total).append('\n');
        } finally {
            try { conn.releaseInterface(vs); } catch (Exception ignored) {}
            conn.close();
        }
        return out.toString();
    }

    private static void parseVideoDescriptor(byte[] buf, int len, StringBuilder out) {
        int i = 0;
        int formatCount = 0, frameCount = 0;
        while (i + 2 <= len) {
            int bLength = buf[i] & 0xff;
            if (bLength < 2) break;
            int bDescriptorType = buf[i + 1] & 0xff;
            // CS_INTERFACE = 0x24 within Video class
            if (bDescriptorType == 0x24 && i + 3 <= len) {
                int bDescriptorSubtype = buf[i + 2] & 0xff;
                if (bDescriptorSubtype == 0x06 && i + 8 <= len) { // VS_FORMAT_UNCOMPRESSED
                    int fmt = buf[i + 3] & 0xff;
                    int w = (buf[i + 6] & 0xff) | 0; // placeholder, real fields differ
                    out.append("VS_FORMAT_UNCOMPRESSED index=").append(fmt).append('\n');
                    formatCount++;
                } else if (bDescriptorSubtype == 0x07 && i + 12 <= len) { // VS_FRAME_UNCOMPRESSED
                    int w = (buf[i + 5] & 0xff) | ((buf[i + 6] & 0xff) << 8);
                    int h = (buf[i + 7] & 0xff) | ((buf[i + 8] & 0xff) << 8);
                    out.append("VS_FRAME_UNCOMPRESSED ").append(w).append('x').append(h).append('\n');
                    frameCount++;
                }
            }
            i += bLength;
        }
        out.append("descriptor summary: formats=").append(formatCount).append(" frames=").append(frameCount).append('\n');
    }

    private static String hex(byte[] b) {
        return hex(b, 0, b.length);
    }

    private static String hex(byte[] b, int from, int to) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < to; i++) s.append(String.format("%02x ", b[i] & 0xff));
        return s.toString();
    }
}
