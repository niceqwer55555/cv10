#!/usr/bin/env bash
# 自包含回归测试：验证第六套 6DoF 方案（PULSAR 原厂标定）可选择、可持久化，
# 以及 HID 129/131/130 标定报告合成 helmet.bin / optical.bin / calibration.sha256 的
# 完整流程（两次读取一致、SHA-256 校验、缓存命中与篡改检测）。仅需要 JDK。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

if ! command -v javac >/dev/null 2>&1; then
    echo "需要 JDK（javac 未在 PATH 中）" >&2
    exit 2
fi

mkdir -p "$WORK/android/content" \
    "$WORK/android/net" \
    "$WORK/src/org/freedesktop/monado/openxr_runtime" \
    "$WORK/classes"

cat > "$WORK/android/content/Context.java" <<'JAVA'
package android.content;
import java.io.File;
public class Context {
    public static final int MODE_PRIVATE = 0;
    public static final int MODE_MULTI_PROCESS = 2;
    private final java.util.Map<String, SharedPreferences> prefs = new java.util.HashMap<>();
    public Context getApplicationContext() { return this; }
    public SharedPreferences getSharedPreferences(String name, int mode) {
        return prefs.computeIfAbsent(name, k -> new SharedPreferences());
    }
    public File getFilesDir() { return new File(System.getProperty("java.io.tmpdir"), "cv10-pulsar-files"); }
    public File getExternalFilesDir(String type) { return new File(System.getProperty("java.io.tmpdir"), "cv10-pulsar-ext"); }
    public ContentResolver getContentResolver() { return new ContentResolver(); }
}
JAVA

cat > "$WORK/android/content/ContentResolver.java" <<'JAVA'
package android.content;
import android.net.Uri;
import java.io.InputStream;
public class ContentResolver {
    public InputStream openInputStream(Uri uri) { return null; }
}
JAVA

cat > "$WORK/android/content/SharedPreferences.java" <<'JAVA'
package android.content;
import java.util.HashMap;
import java.util.Map;
public class SharedPreferences {
    private final Map<String, Object> data = new HashMap<>();
    public boolean getBoolean(String key, boolean def) {
        Object v = data.get(key);
        return v instanceof Boolean ? (Boolean) v : def;
    }
    public int getInt(String key, int def) {
        Object v = data.get(key);
        return v instanceof Integer ? (Integer) v : def;
    }
    public boolean contains(String key) { return data.containsKey(key); }
    public Editor edit() { return new Editor(this); }
    public static class Editor {
        private final SharedPreferences prefs;
        private final Map<String, Object> pending = new HashMap<>();
        Editor(SharedPreferences prefs) { this.prefs = prefs; }
        public Editor putBoolean(String key, boolean value) { pending.put(key, value); return this; }
        public Editor putInt(String key, int value) { pending.put(key, value); return this; }
        public Editor remove(String key) { pending.put(key, null); return this; }
        public boolean commit() {
            for (Map.Entry<String, Object> e : pending.entrySet()) {
                if (e.getValue() == null) prefs.data.remove(e.getKey());
                else prefs.data.put(e.getKey(), e.getValue());
            }
            return true;
        }
        public void apply() { commit(); }
    }
}
JAVA

cat > "$WORK/android/net/Uri.java" <<'JAVA'
package android.net;
public class Uri {}
JAVA

cat > "$WORK/src/org/freedesktop/monado/openxr_runtime/Cv10KitHid.java" <<'JAVA'
package org.freedesktop.monado.openxr_runtime;
import java.io.IOException;
/** Minimal compile stub for the USB HID transport. */
final class Cv10KitHid {
    void write(byte[] report) throws IOException {}
    byte[] read(int timeoutMs) throws IOException { return null; }
}
JAVA

cat > "$WORK/src/org/freedesktop/monado/openxr_runtime/PulsarKitRegression.java" <<'JAVA'
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Map;
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles;
import org.freedesktop.monado.auxiliary.Cv10TrackingSchemeSettings;

public final class PulsarKitRegression {
    private static int pass, fail;

    private static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  [PASS] " + name); }
        else { fail++; System.out.println("  [FAIL] " + name); }
    }

    private static byte[] hashReport(int id) {
        byte[] r = new byte[128];
        r[0x2c] = (byte) 0x80;
        r[0x2d] = (byte) id;
        r[0x2f] = 34;
        r[0x30] = 0x2a;
        r[0x31] = 1;
        r[0x32] = (byte) id; // kit identity tag
        return r;
    }

    private static byte[][] chunkReports(int id, byte[] payload) {
        final int max = 72;
        int count = Math.max(1, (payload.length + max - 1) / max);
        byte[][] out = new byte[count][];
        for (int i = 0; i < count; i++) {
            int off = i * max, len = Math.min(max, payload.length - off);
            byte[] r = new byte[128];
            r[0x2c] = (byte) 0x80;
            r[0x2d] = (byte) id;
            r[0x2f] = (byte) (len + 3);
            r[0x30] = 0x29;
            r[0x31] = (byte) count;
            r[0x32] = (byte) (i + 1);
            System.arraycopy(payload, off, r, 0x33, len);
            out[i] = r;
        }
        return out;
    }

    private static void putCamera(ByteBuffer b, int base, int eye) {
        b.putInt(base + 1, 640);
        b.putInt(base + 5, 480);
        b.putDouble(base + 30, 0.0012); // camera delay
        for (int i = 0; i < 4; i++) b.putDouble(base + 38 + i * 8, 280.0 + i * 3);
        for (int i = 0; i < 8; i++) b.putDouble(base + 72 + i * 8, i == 0 ? -0.02 : 0.001);
        b.putDouble(base + 156, 0).putDouble(base + 164, 0).putDouble(base + 172, 0)
                .putDouble(base + 180, 1); // unit quaternion
        b.putDouble(base + 188, eye * 0.06).putDouble(base + 196, 0).putDouble(base + 204, 0);
        b.putDouble(base + 212, 0).putDouble(base + 220, 0).putDouble(base + 228, 0)
                .putDouble(base + 236, 1);
        b.putDouble(base + 244, 0).putDouble(base + 252, 0).putDouble(base + 260, 0);
    }

    private static byte[] helmetPayload() {
        ByteBuffer b = ByteBuffer.allocate(0x500).order(ByteOrder.LITTLE_ENDIAN);
        putCamera(b, 0x40, 0);
        putCamera(b, 0x170, 1);
        for (int eye = 0; eye < 2; eye++) {
            int src = 64 + 304 * eye;
            b.put(src, (byte) eye);
            b.putFloat(src + 9, 30f);
            b.putDouble(src + 14, 0.0001);
            b.putDouble(src + 22, 0.00002);
            b.put(src + 70, (byte) 0);
            b.put(src + 71, (byte) 2);
            for (int j = 0; j < 4; j++) b.putFloat(src + 140 + 4 * j, 0.5f + j);
        }
        b.put(681, (byte) 1);
        b.putFloat(0x2a1, 1000f).putFloat(0x2a5, 500f);
        for (int i = 0; i < 26; i++) {
            double v = (i == 3 || i == 4 || i == 5 || i == 12 || i == 13 || i == 14 || i == 21) ? 1.0 : 0.0;
            b.putDouble(0x2aa + i * 8, v); // gyro/accel scales and unit quaternion qw
        }
        return b.array();
    }

    private static byte[] handPayload() {
        ByteBuffer b = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN);
        b.putFloat(0x241, 1000f).putFloat(0x245, 500f);
        for (int i = 0; i < 26; i++) b.putDouble(0x24a + i * 8, i == 0 || i == 3 || i == 6 ? 1.0 : 0.0);
        return b.array();
    }

    private static Cv10KitPulsarCalibration.Reports reports(
            Map<Integer, byte[]> payloads, int[] corruptOnRead) {
        return (id, seq) -> {
            if (seq == 0) return hashReport(id);
            byte[][] chunks = chunkReports(id, payloads.get(id));
            if (seq > chunks.length) throw new IOException("unexpected seq " + seq);
            if (corruptOnRead[0] > 0 && id == 129 && seq == 1 && --corruptOnRead[0] == 0) {
                byte[] corrupt = chunks[0].clone();
                corrupt[0x33] ^= 1;
                return corrupt;
            }
            return chunks[seq - 1];
        };
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== 第六套 6DoF 方案与 PULSAR 标定回归测试 ===");
        Context ctx = new Context();
        check("默认方案仍为 Official",
                Cv10TrackingSchemeSettings.scheme(ctx) == Cv10TrackingSchemeSettings.SCHEME_OFFICIAL);
        check("第六套方案常量为 5", Cv10TrackingSchemeSettings.SCHEME_PULSAR_KIT == 5);

        Cv10TrackingSchemeSettings.setScheme(ctx, Cv10TrackingSchemeSettings.SCHEME_PULSAR_KIT);
        check("可切换第六套方案",
                Cv10TrackingSchemeSettings.scheme(ctx) == Cv10TrackingSchemeSettings.SCHEME_PULSAR_KIT);
        check("第六套方案启用 PULSAR 标定链路",
                Cv10TrackingSchemeSettings.pulsarKitCalibration(ctx));
        check("第六套方案使用双手柄 6DoF 路线",
                Cv10ControllerRoles.trackingRoute(ctx) == Cv10ControllerRoles.ROUTE_HAND_6DOF);

        Cv10TrackingSchemeSettings.setScheme(ctx, Cv10TrackingSchemeSettings.SCHEME_OFFICIAL);
        check("可从第六套切回默认 Official",
                Cv10TrackingSchemeSettings.scheme(ctx) == Cv10TrackingSchemeSettings.SCHEME_OFFICIAL
                        && !Cv10TrackingSchemeSettings.pulsarKitCalibration(ctx));

        byte[] template = new byte[Cv10KitPulsarCalibration.HELMET_SIZE];
        template[0x728] = 2; template[0x848] = 1; template[0x849] = 1;
        byte[] leds = new byte[Cv10KitPulsarCalibration.LED_TEMPLATE_SIZE];
        for (int i = 0; i < leds.length; i++) leds[i] = (byte) (i & 0x7f);

        File dir = new File(System.getProperty("java.io.tmpdir"), "cv10-pulsar-cal-out");
        deleteRecursively(dir);
        if (!dir.mkdirs()) throw new IOException("cannot create " + dir);

        Map<Integer, byte[]> payloads = new java.util.LinkedHashMap<>();
        payloads.put(129, helmetPayload());
        payloads.put(131, handPayload());
        payloads.put(130, handPayload());

        Map<Integer, byte[]> assembled = Cv10KitPulsarCalibration.ensure(
                dir, reports(payloads, new int[] {0}), template, leds);
        check("返回三组设备原始标定", assembled.size() == 3
                && Arrays.equals(assembled.get(129), payloads.get(129)));
        File helmet = new File(dir, Cv10KitPulsarCalibration.HELMET_FILE);
        File optical = new File(dir, Cv10KitPulsarCalibration.OPTICAL_FILE);
        File stamp = new File(dir, Cv10KitPulsarCalibration.STAMP_FILE);
        check("helmet.bin 长度 0x27e0", helmet.length() == Cv10KitPulsarCalibration.HELMET_SIZE);
        check("optical.bin 长度 1072", optical.length() == Cv10KitPulsarCalibration.OPTICAL_SIZE);
        check("calibration.sha256 长度 64", stamp.length() == 64);
        byte[] opticalBytes = Files.readAllBytes(optical.toPath());
        check("optical.bin 尾部含 768 字节 LED 模板",
                Arrays.equals(Arrays.copyOfRange(opticalBytes, 1072 - 768, 1072), leds));
        byte[] helmetBytes = Files.readAllBytes(helmet.toPath());
        check("helmet.bin 写入头显帧率 30",
                ByteBuffer.wrap(helmetBytes).order(ByteOrder.LITTLE_ENDIAN).getFloat(0x10 + 0x14) == 30f);

        Map<Integer, byte[]> cached = Cv10KitPulsarCalibration.ensure(
                dir, reports(payloads, new int[] {0}), template, leds);
        check("缓存命中仍返回原始标定", cached.size() == 3
                && Arrays.equals(cached.get(131), payloads.get(131)));

        Files.write(helmet.toPath(), new byte[Cv10KitPulsarCalibration.HELMET_SIZE]);
        boolean detected = false;
        try {
            Cv10KitPulsarCalibration.ensure(dir, reports(payloads, new int[] {0}), template, leds);
        } catch (IOException expected) {
            detected = true;
        }
        check("篡改 helmet.bin 被 SHA-256 校验拒绝", detected);

        deleteRecursively(dir);
        dir.mkdirs();
        boolean mismatch = false;
        try {
            Cv10KitPulsarCalibration.ensure(
                    dir, reports(payloads, new int[] {2}), template, leds);
        } catch (IOException expected) {
            System.out.println("  [INFO] mismatch exception: " + expected.getMessage());
            mismatch = expected.getMessage().contains("两次标定读取不一致");
        }
        check("两次 HID 读取不一致被拒绝", mismatch);

        System.out.println("\n结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void deleteRecursively(File file) {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }
}
JAVA

javac -d "$WORK/classes" \
    "$WORK/android/content/Context.java" \
    "$WORK/android/content/ContentResolver.java" \
    "$WORK/android/content/SharedPreferences.java" \
    "$WORK/android/net/Uri.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerRoles.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10TrackingSchemeSettings.java" \
    "$ROOT/src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime/Cv10KitPulsarCalibration.java" \
    "$WORK/src/org/freedesktop/monado/openxr_runtime/Cv10KitHid.java" \
    "$WORK/src/org/freedesktop/monado/openxr_runtime/PulsarKitRegression.java"

echo "=== 运行第六套方案与 PULSAR 标定回归测试 ==="
java -cp "$WORK/classes" org.freedesktop.monado.openxr_runtime.PulsarKitRegression
