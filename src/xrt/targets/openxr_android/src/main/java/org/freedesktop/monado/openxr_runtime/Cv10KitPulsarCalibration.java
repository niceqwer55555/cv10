// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PULSAR calibration chain for the sixth 6DoF scheme.
 *
 * <p>The Par-CG012 locator answers the same HID reports as CV10's native calibration
 * ({@code 0x81} locator, {@code 0x83} left hand, {@code 0x82} right hand; command
 * {@code 0x2a} = identity hash, {@code 0x29} = chunked payload). PULSAR reassembles those
 * reports and, on top of the vendor {@code sample-mode2.bin} VrConfiguration template and
 * {@code controller-led.bin} LED template, derives two checksummed files in the app's
 * external files directory:
 *
 * <ul>
 *   <li>{@code helmet.bin} (0x27e0 bytes) — full headset configuration</li>
 *   <li>{@code optical.bin} (1072 bytes) — stereo geometry plus 768 bytes of LED positions</li>
 *   <li>{@code calibration.sha256} — 32-byte kit identity + 32-byte file-pair digest</li>
 * </ul>
 *
 * <p>This class reuses {@link Cv10KitHid} for the USB transport and returns the raw
 * SaveHelmet/SaveHand payloads alongside the PULSAR files, so the native CV10 SLAM and
 * hand-pose paths consume exactly the same HID reading without format guesswork.
 */
final class Cv10KitPulsarCalibration {
    static final int HELMET_SIZE = 0x27e0;
    static final int OPTICAL_SIZE = 1072;
    static final int LED_TEMPLATE_SIZE = 768;
    static final String HELMET_FILE = "helmet.bin";
    static final String OPTICAL_FILE = "optical.bin";
    static final String STAMP_FILE = "calibration.sha256";
    static final String TEMPLATE_FILE = "sample-mode2.bin";
    static final String LED_FILE = "controller-led.bin";
    private static final int[] IDS = {129, 131, 130};

    interface Reports {
        byte[] query(int id, int seq) throws Exception;
    }

    private Cv10KitPulsarCalibration() {}

    static File directory(Context context) {
        return context.getExternalFilesDir(null);
    }

    static File templateDirectory(Context context) {
        return new File(context.getFilesDir(), "pulsar-calibration");
    }

    static boolean hasTemplates(Context context) {
        File dir = templateDirectory(context);
        byte[] template = readIfPresent(new File(dir, TEMPLATE_FILE), HELMET_SIZE);
        byte[] leds = readIfPresent(new File(dir, LED_FILE), LED_TEMPLATE_SIZE);
        return template != null && leds != null && validTemplate(template);
    }

    static byte[] template(Context context) throws IOException {
        byte[] value = readIfPresent(new File(templateDirectory(context), TEMPLATE_FILE), HELMET_SIZE);
        if (value == null || !validTemplate(value)) {
            throw new IOException("PULSAR 头显标定模板 sample-mode2.bin 缺失或无效");
        }
        return value;
    }

    static byte[] leds(Context context) throws IOException {
        byte[] value = readIfPresent(new File(templateDirectory(context), LED_FILE), LED_TEMPLATE_SIZE);
        if (value == null) throw new IOException("PULSAR LED 模板 controller-led.bin 缺失");
        return value;
    }

    static void importTemplate(Context context, Uri source, String filename) throws IOException {
        if (!TEMPLATE_FILE.equals(filename) && !LED_FILE.equals(filename)) {
            throw new IOException("仅支持 " + TEMPLATE_FILE + " 与 " + LED_FILE);
        }
        int expected = TEMPLATE_FILE.equals(filename) ? HELMET_SIZE : LED_TEMPLATE_SIZE;
        byte[] bytes;
        try (InputStream input = context.getContentResolver().openInputStream(source)) {
            if (input == null) throw new IOException("无法读取所选模板");
            bytes = readExact(input, expected);
        }
        if (TEMPLATE_FILE.equals(filename) && !validTemplate(bytes)) {
            throw new IOException("头显标定模板格式不符（需要 0x27e0 字节、mode 2）");
        }
        File dir = templateDirectory(context);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建模板目录");
        publish(new File(dir, filename), bytes);
        // Replacing the template invalidates the previously derived kit identity.
        File external = directory(context);
        if (external != null) {
            new File(external, STAMP_FILE).delete();
        }
    }

    static boolean calibrated(Context context) {
        File dir = directory(context);
        return dir != null && new File(dir, HELMET_FILE).isFile()
                && new File(dir, OPTICAL_FILE).isFile()
                && new File(dir, STAMP_FILE).isFile();
    }

    /** Sends the PULSAR/Huawei HID calibration query over the already-open locator interface. */
    static byte[] query(Cv10KitHid hid, int id, int seq) throws Exception {
        byte[] command = new byte[64];
        command[0] = 2;
        command[1] = (byte) id;
        command[2] = (byte) 0x80;
        command[4] = 2;
        command[5] = (byte) (seq == 0 ? 0x2a : 0x29);
        command[6] = (byte) seq;
        byte[] raw = new byte[128];
        for (int attempt = 1; attempt <= 3; attempt++) {
            hid.write(command);
            long start = System.nanoTime();
            while (System.nanoTime() - start < 30_000_000L) {
                byte[] report = hid.read(1000);
                if (report == null || report.length < 128) continue;
                System.arraycopy(report, 0, raw, 0, 128);
                if ((raw[0x2d] & 0xff) != (command[1] & 0xff)
                        || (raw[0x30] & 0xff) != (command[5] & 0xff)) continue;
                if (seq > 0 && (raw[0x32] & 0xff) != seq) continue;
                return raw;
            }
        }
        throw new IOException("PULSAR 标定应答超时 id=" + id + " seq=" + seq);
    }

    static Reports reports(Cv10KitHid hid) {
        return (id, seq) -> query(hid, id, seq);
    }

    /**
     * Reads one device's raw SaveHelmet/SaveHand payload, verifying the identity before and
     * after reassembly. The result is directly readable by {@link Cv10KitCalibration}.
     */
    static byte[] readPayload(Reports reports, int id, byte[] expected) throws Exception {
        byte[] before = identity(reports, id);
        if (expected != null && !Arrays.equals(expected, before)) {
            throw new IOException("套件标定已变化 id=" + id);
        }
        PayloadAssembler cal = new PayloadAssembler(id);
        for (int seq = 1; ; seq++) {
            byte[] row = reports.query(id, seq);
            cal.add(row);
            if (seq == (row[0x31] & 0xff)) break;
        }
        byte[] payload = cal.finish();
        if (!Arrays.equals(before, identity(reports, id))) {
            throw new IOException("读取期间套件标定变化 id=" + id);
        }
        return payload;
    }

    /**
     * Ensures the three PULSAR calibration files are present and consistent with the attached
     * kit, returning the raw payloads for the current CV10 SLAM/hand paths.
     */
    static Map<Integer, byte[]> ensure(File dir, Reports reports, byte[] template, byte[] leds)
            throws Exception {
        if (dir == null) throw new IOException("应用目录不可用");
        byte[][] ids = new byte[IDS.length][];
        MessageDigest key = MessageDigest.getInstance("SHA-256");
        for (int i = 0; i < IDS.length; i++) {
            ids[i] = identity(reports, IDS[i]);
            key.update(ids[i]);
        }
        key.update(template);
        byte[] kit = key.digest(leds);
        File helmet = new File(dir, HELMET_FILE);
        File optical = new File(dir, OPTICAL_FILE);
        File stamp = new File(dir, STAMP_FILE);
        Map<Integer, byte[]> payloads = new LinkedHashMap<>();
        if (stamp.isFile() && helmet.isFile() && optical.isFile()) {
            byte[] saved = Files.readAllBytes(stamp.toPath());
            if (saved.length != 64) throw new IOException("套件标定记录长度错误");
            if (Arrays.equals(kit, Arrays.copyOf(saved, 32))) {
                if (helmet.length() != HELMET_SIZE || optical.length() != OPTICAL_SIZE) {
                    throw new IOException("套件标定文件长度错误");
                }
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(Files.readAllBytes(helmet.toPath()));
                if (!Arrays.equals(digest.digest(Files.readAllBytes(optical.toPath())),
                        Arrays.copyOfRange(saved, 32, 64))) {
                    throw new IOException("套件标定文件校验失败");
                }
                // Cached files match this kit: one read per device supplies the live payloads.
                for (int id : IDS) {
                    payloads.put(id, readPayload(reports, id, ids[indexOf(id)]));
                }
                return payloads;
            }
        }

        byte[][] first = new byte[IDS.length][];
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < IDS.length; i++) {
                byte[] data = readPayload(reports, IDS[i], ids[i]);
                if (pass == 0) {
                    first[i] = data;
                    payloads.put(IDS[i], data);
                } else if (!Arrays.equals(first[i], data)) {
                    throw new IOException("两次标定读取不一致 id=" + IDS[i]);
                }
            }
        }
        KitConfig cfg = new KitConfig(first[0], template, leds);
        byte[] record = Arrays.copyOf(kit, 64);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(cfg.helmet);
        System.arraycopy(digest.digest(cfg.optical), 0, record, 32, 32);
        // Commit the identity only after both files; a partial update cannot pass the pair check.
        publish(helmet, cfg.helmet);
        publish(optical, cfg.optical);
        publish(stamp, record);
        return payloads;
    }

    private static int indexOf(int id) {
        for (int i = 0; i < IDS.length; i++) {
            if (IDS[i] == id) return i;
        }
        throw new IllegalArgumentException("未知标定设备 id=" + id);
    }

    private static byte[] identity(Reports reports, int id) throws Exception {
        byte[] row = reports.query(id, 0);
        if (row.length != 128 || (row[0x2c] & 0xff) != 0x80 || row[0x2f] != 34 || row[0x31] != 1) {
            throw new IOException("套件标定摘要无效 id=" + id);
        }
        PayloadAssembler probe = new PayloadAssembler(id);
        return probe.hash(row);
    }

    private static boolean validTemplate(byte[] template) {
        return template.length == HELMET_SIZE
                && template[0x728] == 2 && template[0x848] == 1 && template[0x849] == 1;
    }

    private static byte[] readIfPresent(File file, int expected) {
        if (!file.isFile() || file.length() != expected) return null;
        try {
            return readExact(new FileInputStream(file), expected);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static byte[] readExact(InputStream input, int expected) throws IOException {
        byte[] out = new byte[expected];
        int used = 0;
        while (used < expected) {
            int n = input.read(out, used, expected - used);
            if (n <= 0) throw new IOException("标定文件长度不足");
            used += n;
        }
        return out;
    }

    private static void publish(File file, byte[] bytes) throws IOException {
        if (file.length() == bytes.length
                && Arrays.equals(Files.readAllBytes(file.toPath()), bytes)) return;
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    /** Reassembles HID calibration chunks independently of USB packet boundaries. */
    private static final class PayloadAssembler {
        private final int id;
        private int next = 1, total;
        private final ByteArrayOutputStream parts = new ByteArrayOutputStream();

        PayloadAssembler(int id) {
            if (id != 0x81 && id != 0x83 && id != 0x82) {
                throw new IllegalArgumentException("未知标定设备");
            }
            this.id = id;
        }

        private int check(byte[] r, int command) {
            if (r.length < 0x31 || (r[0x2d] & 0xff) != id || (r[0x30] & 0xff) != command) {
                throw new IllegalArgumentException("标定设备或命令不匹配");
            }
            int len = r[0x2f] & 0xff;
            if (len == 0 || 0x31 + len > r.length) {
                throw new IllegalArgumentException("标定长度错误");
            }
            return len;
        }

        byte[] hash(byte[] r) {
            int len = check(r, 0x2a);
            return Arrays.copyOfRange(r, 0x31, 0x31 + len);
        }

        void add(byte[] r) {
            int len = check(r, 0x29);
            if (len < 4 || (r[0x2c] & 0xff) != 0x80) {
                throw new IllegalArgumentException("标定包头错误");
            }
            int count = r[0x31] & 0xff, seq = r[0x32] & 0xff;
            if (seq != next || seq > count || (next > 1 && count != total)) {
                throw new IllegalArgumentException("标定包序号或总数错误");
            }
            total = count;
            parts.write(r, 0x33, len - 3);
            next++;
        }

        byte[] finish() {
            if (total == 0 || next != total + 1) {
                throw new IllegalStateException("标定分包不完整");
            }
            return parts.toByteArray();
        }
    }

    /** Selected .82 fields in the reassembled SaveHelmet/SaveHand payload. */
    private static final class CalibrationData {
        static final class Camera {
            final double[] intrinsics, distortion, transform0, transform1;
            final double delay;

            Camera(ByteBuffer b, int base) {
                if (b.getInt(base + 1) != 640 || b.getInt(base + 5) != 480) {
                    throw new IllegalArgumentException("标定分辨率与 640×480 不符");
                }
                delay = b.getDouble(base + 30);
                if (!Double.isFinite(delay)) throw new IllegalArgumentException("相机时间偏移无效");
                intrinsics = vector(b, base + 38, 4);
                distortion = vector(b, base + 72, 8);
                transform0 = vector(b, base + 156, 7);
                transform1 = vector(b, base + 212, 7);
            }
        }

        private static double[] vector(ByteBuffer b, int offset, int count) {
            double[] result = new double[count];
            for (int i = 0; i < count; i++) {
                result[i] = b.getDouble(offset + i * 8);
                if (!Double.isFinite(result[i])) {
                    throw new IllegalArgumentException("非有限标定值 @" + (offset + i * 8));
                }
            }
            return result;
        }

        final Camera[] cameras;
        final double[] imuValues;
        final float rate0, rate1;

        CalibrationData(int id, byte[] payload) {
            if (id != 0x81 && id != 0x82 && id != 0x83) {
                throw new IllegalArgumentException("未知设备");
            }
            int imu = id == 0x81 ? 0x2a0 : 0x240;
            if (payload.length < imu + 10 + 26 * 8) {
                throw new IllegalArgumentException("标定数据不足 " + payload.length);
            }
            ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
            if (id == 0x81) {
                cameras = new Camera[] {new Camera(b, 0x40), new Camera(b, 0x170)};
            } else {
                cameras = null;
            }
            rate0 = b.getFloat(imu + 1);
            rate1 = b.getFloat(imu + 5);
            if (!Float.isFinite(rate0) || !Float.isFinite(rate1)) {
                throw new IllegalArgumentException("IMU 频率无效");
            }
            imuValues = vector(b, imu + 10, 26);
        }
    }

    /** .82 SaveHelmet -> VrConfiguration and optical geometry synthesis. */
    private static final class KitConfig {
        final byte[] helmet;
        final byte[] optical = new byte[OPTICAL_SIZE];

        private static double[] rotation(double[] q, int offset) throws IOException {
            double x = q[offset], y = q[offset + 1], z = q[offset + 2], w = q[offset + 3];
            double xx = x * x, yy = y * y, zz = z * z, ww = w * w;
            if (!(Math.abs(Math.sqrt(xx + yy + zz + ww) - 1) <= 0.001)) {
                throw new IOException("标定旋转四元数无效");
            }
            return new double[] {
                    ww + xx - yy - zz, 2 * (x * y - z * w), 2 * (x * z + y * w),
                    2 * (x * y + z * w), ww - xx + yy - zz, 2 * (y * z - x * w),
                    2 * (x * z - y * w), 2 * (y * z + x * w), ww - xx - yy + zz};
        }

        private static float checked(double x) throws IOException {
            float f = (float) x;
            if (!Float.isFinite(f)) throw new IOException("标定数值无效");
            return f;
        }

        private static void imu(ByteBuffer out, double[] v, int i) throws IOException {
            double a = v[i + 3], b = v[i + 4], c = v[i + 5];
            double d = v[i + 6], e = v[i + 7], f = v[i + 8];
            double[] m = {a, a * d, a * e, 0, b, b * f, 0, 0, c};
            if (i == 9) {
                double[] r = rotation(v, 18);
                for (int row = 0; row < 3; row++) {
                    for (int col = 0; col < 3; col++) {
                        out.putFloat(checked(r[row] * m[col] + r[3 + row] * m[3 + col]
                                + r[6 + row] * m[6 + col]));
                    }
                }
            } else {
                for (double value : m) out.putFloat(checked(value));
            }
            double z = -v[i + 2] / c;
            double y = -v[i + 1] / b - f * z;
            double x = -v[i] / a - d * y - e * z;
            out.putFloat(checked(x)).putFloat(checked(y)).putFloat(checked(z));
        }

        KitConfig(byte[] payload, byte[] template, byte[] leds) throws IOException {
            if (!validTemplate(template) || leds.length != LED_TEMPLATE_SIZE) {
                throw new IOException("原厂标定模板错误");
            }
            CalibrationData data = new CalibrationData(129, payload);
            helmet = template.clone();
            ByteBuffer raw = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer cfg = ByteBuffer.wrap(helmet).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer geo = ByteBuffer.wrap(optical).order(ByteOrder.LITTLE_ENDIAN);
            for (int eye = 0; eye < 2; eye++) {
                int src = 64 + 304 * eye, base = 0x10 + 0x130 * eye;
                CalibrationData.Camera cam = data.cameras[eye];
                if (raw.get(src) != eye || raw.get(src + 71) != 2) {
                    throw new IOException("相机编号或畸变模型错误");
                }
                float fps = raw.getFloat(src + 9);
                if (!(fps > 0 && fps == (int) fps)) throw new IOException("相机帧率无效");
                cfg.putFloat(base + 0x14, fps);
                for (int j = 0; j < 4; j++) {
                    cfg.putDouble(base + 0x18 + 8 * j, checked(raw.getFloat(src + 140 + 4 * j)));
                }
                cfg.position(base + 0x40);
                for (double v : cam.intrinsics) {
                    cfg.putDouble(v);
                    geo.putDouble(v);
                }
                cfg.putInt(raw.get(src + 70) & 0xff).putInt(raw.get(src + 71) & 0xff);
                for (int j : new int[] {0, 1, 2, 5, 6, 7, 3, 4}) cfg.putDouble(cam.distortion[j]);
                for (double v : cam.distortion) geo.putDouble(v);
                for (double v : cam.transform0) geo.putDouble(v);
                double[] r = rotation(cam.transform0, 0);
                rotation(cam.transform1, 0);
                for (int j = 0; j < 3; j++) {
                    for (int k = 0; k < 3; k++) cfg.putDouble(r[3 * j + k]);
                    cfg.putDouble(cam.transform0[4 + j]);
                }
                double readout = raw.getDouble(src + 14);
                if (!Double.isFinite(readout)) throw new IOException("相机读出时间无效");
                cfg.putDouble(base + 0x128, readout);
            }
            geo.put(leds);
            System.arraycopy(helmet, 0x10, helmet, 0x20b8, 0x260);
            double shift = raw.getDouble(64 + 22);
            if (!Double.isFinite(shift)) throw new IOException("相机时间偏移无效");
            cfg.putDouble(0x4e8, data.cameras[0].delay).putDouble(0x4f0, shift);
            cfg.position(0x578);
            cfg.putInt(raw.get(681) & 0xff);
            imu(cfg, data.imuValues, 9);
            imu(cfg, data.imuValues, 0);
            cfg.position(0x5e0);
            for (int j : new int[] {22, 24, 23, 25}) cfg.putDouble(data.imuValues[j]);
            System.arraycopy(helmet, 0x4d0, helmet, 0x2358, 0x130);
            if (data.rate0 <= 0 || data.rate1 <= 0) throw new IOException("头显 IMU 频率无效");
            cfg.putFloat(0x2364, data.rate1).putFloat(0x2368, data.rate0);
        }
    }
}
