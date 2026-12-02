// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import org.tensorflow.lite.Interpreter;

/**
 * Optional, DIAGNOSTIC-only LED-blob detector for the locator camera.
 *
 * <p>This class deliberately does NOT participate in hand pose. The stock libVR6Dof.so discards
 * its own AI detection result, and hand pose comes from BlobDetection + PnP. This detector only
 * answers one question that helps diagnosis: does the camera actually see any bright LED spots?
 * If it reports zero blobs while the controller is on, the problem is optical (LED not lit / not
 * in the camera's field of view / exposure), not pose solving. If it reports blobs but the hand is
 * still grey, the problem is downstream (IMU / PnP / HiAI-side filter).
 *
 * <p>Everything is best-effort: if TensorFlow Lite is unavailable, the model asset is missing, or
 * inference throws, the detector becomes a no-op and logging stops. Tracking never depends on it.
 *
 * <p>Input: one 640x480 Y8 camera plane (unsigned bytes), downscaled 4x by a 4x4 MAX pool to
 * 160x120 (max preserves small bright LEDs; average would wash them out), normalized to [0,1].
 * Output: 40x30 heatmap; 3x3 non-max suppression yields blob centers.
 *
 * <p>The v2 model fuses two scales internally (shallow stride-4 + deep stride-8 FPN, mirroring
 * the OEM SDmmm1 detector), but keeps the same 1x120x160x1 -> 1x30x40x1 tensor spec. The
 * post-processing below is unchanged single-heatmap 3x3 NMS.
 */
final class Cv10KitBlobDetector implements AutoCloseable {
    private static final String TAG = "CV10_BLOB_DETECT";
    private static final String ASSET = "cv10-kit-sdk/blob_detector.tflite";

    private static final int SRC_W = 640;
    private static final int SRC_H = 480;
    private static final int POOL = 4;
    private static final int IN_W = SRC_W / POOL; // 160
    private static final int IN_H = SRC_H / POOL; // 120
    private static final int OUT_W = 40;
    private static final int OUT_H = 30;

    static final class Blob {
        final float confidence;
        final int x; // heatmap cell x
        final int y; // heatmap cell y

        Blob(float confidence, int x, int y) {
            this.confidence = confidence;
            this.x = x;
            this.y = y;
        }

        int sourceX() {
            return x * (SRC_W / OUT_W) + SRC_W / OUT_W / 2;
        }

        int sourceY() {
            return y * (SRC_H / OUT_H) + SRC_H / OUT_H / 2;
        }
    }

    private Interpreter interpreter;
    // Model spec is 1x120x160x1 -> 1x30x40x1 (NHWC). TFLite's Java bindings require
    // both input and output buffers to match that rank; flat arrays fail CONV_2D with
    // "input->dims->size != 4" and Object[] wrappers fail DataType resolution.
    private final float[][][][] input = new float[1][IN_H][IN_W][1];
    private final float[][][][] output = new float[1][OUT_H][OUT_W][1];
    private final float[] heat = new float[OUT_H * OUT_W];
    private long framesRun;
    private long blobsSeen;
    private long lastLogNs;

    private Cv10KitBlobDetector() {}

    /** Returns null when detection cannot be set up; callers must treat null as "unavailable". */
    static Cv10KitBlobDetector create(Context context) {
        Cv10KitBlobDetector detector = new Cv10KitBlobDetector();
        try {
            detector.interpreter = new Interpreter(loadModel(context));
            return detector;
        } catch (Throwable failure) {
            Log.w(TAG, "blob detector unavailable: " + failure);
            detector.close();
            return null;
        }
    }

    private static MappedByteBuffer loadModel(Context context) throws IOException {
        try (InputStream in = context.getAssets().open(ASSET)) {
            java.io.File tmp = java.io.File.createTempFile("cv10_blob", ".tflite");
            tmp.deleteOnExit();
            try (FileChannel out = new java.io.FileOutputStream(tmp).getChannel()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(ByteBuffer.wrap(buf, 0, n));
            }
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(tmp, "r")) {
                return raf.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, raf.length());
            }
        }
    }

    boolean isAvailable() {
        return interpreter != null;
    }

    /**
     * Detect bright blobs in one camera plane. Best-effort; never throws.
     *
     * @param y8 unsigned grayscale plane, at least SRC_W*SRC_H bytes (640x480)
     * @param threshold confidence threshold in [0,1]
     * @return detected blobs (possibly empty), or null when unavailable/failed
     */
    synchronized List<Blob> detect(byte[] y8, float threshold) {
        if (interpreter == null || y8 == null || y8.length < SRC_W * SRC_H) return null;
        try {
            // 4x4 MAX pool + normalize. Reading as unsigned via & 0xff.
            for (int by = 0; by < IN_H; by++) {
                int row = by * POOL * SRC_W;
                for (int bx = 0; bx < IN_W; bx++) {
                    int col = bx * POOL;
                    int m = 0;
                    for (int dy = 0; dy < POOL; dy++) {
                        int base = row + dy * SRC_W + col;
                        for (int dx = 0; dx < POOL; dx++) {
                            int v = y8[base + dx] & 0xff;
                            if (v > m) m = v;
                        }
                    }
                    input[0][by][bx][0] = m / 255.0f;
                }
            }
            interpreter.run(input, output);
            framesRun++;
            for (int y = 0; y < OUT_H; y++) {
                for (int x = 0; x < OUT_W; x++) heat[y * OUT_W + x] = output[0][y][x][0];
            }
            List<Blob> peaks = nms(heat, threshold);
            blobsSeen += peaks.size();
            return peaks;
        } catch (Throwable failure) {
            Log.w(TAG, "inference failed: " + failure);
            return null;
        }
    }

    /** 3x3 non-max suppression on the heatmap. */
    private static List<Blob> nms(float[] heat, float threshold) {
        boolean[] isPeak = new boolean[heat.length];
        for (int y = 0; y < OUT_H; y++) {
            for (int x = 0; x < OUT_W; x++) {
                float v = heat[y * OUT_W + x];
                if (v < threshold) continue;
                boolean peak = true;
                for (int dy = -1; dy <= 1 && peak; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int ny = y + dy, nx = x + dx;
                        if (ny < 0 || ny >= OUT_H || nx < 0 || nx >= OUT_W) continue;
                        if (heat[ny * OUT_W + nx] > v) {
                            peak = false;
                            break;
                        }
                    }
                }
                isPeak[y * OUT_W + x] = peak;
            }
        }
        List<Blob> peaks = new ArrayList<>();
        for (int y = 0; y < OUT_H; y++) {
            for (int x = 0; x < OUT_W; x++) {
                int i = y * OUT_W + x;
                if (isPeak[i]) peaks.add(new Blob(heat[i], x, y));
            }
        }
        return peaks;
    }

    /** Periodic summary log; called by the tracking loop with the current frame index. */
    void maybeLog(long frameNumber, long nowNs) {
        if (lastLogNs == 0 || nowNs - lastLogNs > 2_000_000_000L) {
            lastLogNs = nowNs;
            Log.i(TAG, "frames=" + framesRun + " totalBlobs=" + blobsSeen
                    + " lastFrame=" + frameNumber + " (diagnostic only; not fed to pose)");
        }
    }

    @Override
    public void close() {
        if (interpreter != null) {
            try {
                interpreter.close();
            } catch (Throwable ignored) {
            }
            interpreter = null;
        }
    }
}
