#!/usr/bin/env bash
# 自包含回归测试：验证华为手机 / 非华为手机投屏适配（参考 PULSAR）的设备识别、
# 采集规格、16:9 去黑边 UV 裁剪、立体模式分眼点击回传与设置持久化。
# 不需要 Android SDK，仅需 JDK。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

if ! command -v javac >/dev/null 2>&1; then
    echo "需要 JDK（javac 未在 PATH 中）" >&2
    exit 2
fi

mkdir -p "$WORK/android/content" \
    "$WORK/src/org/freedesktop/monado/auxiliary" \
    "$WORK/classes"

cat > "$WORK/android/content/Context.java" <<'JAVA'
package android.content;
public class Context {
    public static final int MODE_PRIVATE = 0;
    public static final int MODE_MULTI_PROCESS = 2;
    private final java.util.Map<String, SharedPreferences> prefs = new java.util.HashMap<>();
    public Context getApplicationContext() { return this; }
    public SharedPreferences getSharedPreferences(String name, int mode) {
        return prefs.computeIfAbsent(name, k -> new SharedPreferences());
    }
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
    public float getFloat(String key, float def) {
        Object v = data.get(key);
        return v instanceof Float ? (Float) v : def;
    }
    public boolean contains(String key) { return data.containsKey(key); }
    public Editor edit() { return new Editor(this); }
    public static class Editor {
        private final SharedPreferences prefs;
        private final Map<String, Object> pending = new HashMap<>();
        Editor(SharedPreferences prefs) { this.prefs = prefs; }
        public Editor putBoolean(String key, boolean value) { pending.put(key, value); return this; }
        public Editor putInt(String key, int value) { pending.put(key, value); return this; }
        public Editor putFloat(String key, float value) { pending.put(key, value); return this; }
        public Editor remove(String key) { pending.put(key, null); return this; }
        public boolean commit() {
            for (Map.Entry<String, Object> e : pending.entrySet()) {
                if (e.getValue() == null) prefs.data.remove(e.getKey());
                else prefs.data.put(e.getKey(), e.getValue());
            }
            pending.clear();
            return true;
        }
        public void apply() { commit(); }
    }
}
JAVA

cat > "$WORK/src/org/freedesktop/monado/auxiliary/DeviceAdaptationRegression.java" <<'JAVA'
package org.freedesktop.monado.auxiliary;

import android.content.Context;

/** 验证华为 / 非华为手机投屏适配，不依赖 Android 运行时。 */
public final class DeviceAdaptationRegression {
    static int pass, fail;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("PASS  " + name); }
        else { fail++; System.out.println("FAIL  " + name); }
    }
    static boolean near(float a, float b) { return Math.abs(a - b) < 0.01f; }

    public static void main(String[] args) {
        Context ctx = new Context();

        // 1. Brand detection
        check("识别 HUAWEI 厂商", Cv10PhoneCastDeviceSettings.isHuaweiBrand("HUAWEI", "HUAWEI"));
        check("识别 HONOR 品牌", Cv10PhoneCastDeviceSettings.isHuaweiBrand("HONOR", "HONOR"));
        check("识别非华为厂商 (Lenovo)", !Cv10PhoneCastDeviceSettings.isHuaweiBrand("Lenovo", "Y700"));
        check("空厂商字符串不误判", !Cv10PhoneCastDeviceSettings.isHuaweiBrand(null, null));

        // 2. AUTO resolution
        check("默认自动识别模式",
              Cv10PhoneCastDeviceSettings.mode(ctx) == Cv10PhoneCastDeviceSettings.MODE_AUTO);
        check("自动识别华为手机",
              Cv10PhoneCastDeviceSettings.resolvedMode(
                  Cv10PhoneCastDeviceSettings.MODE_AUTO, "HUAWEI", "HUAWEI")
                  == Cv10PhoneCastDeviceSettings.MODE_HUAWEI);
        check("自动识别联想 Y700 为非华为",
              Cv10PhoneCastDeviceSettings.resolvedMode(
                  Cv10PhoneCastDeviceSettings.MODE_AUTO, "Lenovo", "Y700")
                  == Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI);
        check("手动覆盖为华为模式",
              Cv10PhoneCastDeviceSettings.resolvedMode(
                  Cv10PhoneCastDeviceSettings.MODE_HUAWEI, "Lenovo", "Y700")
                  == Cv10PhoneCastDeviceSettings.MODE_HUAWEI);
        check("手动覆盖为非华为模式",
              Cv10PhoneCastDeviceSettings.resolvedMode(
                  Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI, "HUAWEI", "HUAWEI")
                  == Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI);
        check("非法模式钳制为自动",
              Cv10PhoneCastDeviceSettings.clampMode(99) == Cv10PhoneCastDeviceSettings.MODE_AUTO);

        // 3. Capture spec (PULSAR 1:1 native up to 3200 for non-Huawei / 2560 for Huawei)
        int[] y700 = Cv10PhoneCastDeviceSettings.computeCaptureSpec(
            3040, 1920, 320, Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI);
        check("Y700 3040px 保持 1:1 原生采集", y700[0] == 3040 && y700[1] == 1920 && y700[2] == 320);
        int[] tallNonHuawei = Cv10PhoneCastDeviceSettings.computeCaptureSpec(
            1440, 3200, 480, Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI);
        check("非华为超 3200px 缩放到 3200 上限", tallNonHuawei[1] == 3200);
        int[] huawei = Cv10PhoneCastDeviceSettings.computeCaptureSpec(
            2772, 1344, 560, Cv10PhoneCastDeviceSettings.MODE_HUAWEI);
        check("华为手机缩放到 2560px 上限", huawei[0] == 2560);
        check("华为采集宽 4 像素对齐", (huawei[0] & 3) == 0);
        check("华为采集高 4 像素对齐", (huawei[1] & 3) == 0);
        int[] small = Cv10PhoneCastDeviceSettings.computeCaptureSpec(
            1080, 1920, 480, Cv10PhoneCastDeviceSettings.MODE_HUAWEI);
        check("低于上限时保持原始分辨率", small[0] == 1080 && small[1] == 1920);

        // 4. 16:9 crop default
        check("非华为默认开启 16:9 去黑边",
              Cv10PhoneCastDeviceSettings.defaultCrop169(Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI));
        check("华为默认关闭 16:9 去黑边",
              !Cv10PhoneCastDeviceSettings.defaultCrop169(Cv10PhoneCastDeviceSettings.MODE_HUAWEI));
        check("设置初始跟随设备",
              Cv10PhoneCastDeviceSettings.crop169Setting(ctx)
                  == Cv10PhoneCastDeviceSettings.CROP_FOLLOW_DEVICE);
        Cv10PhoneCastDeviceSettings.setMode(ctx, Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI);
        check("非华为模式下跟随设备为开启去黑边",
              Cv10PhoneCastDeviceSettings.crop169(ctx, "Lenovo", "Y700"));
        Cv10PhoneCastDeviceSettings.setCrop169Setting(ctx, 0);
        check("可手动关闭去黑边",
              !Cv10PhoneCastDeviceSettings.crop169(ctx, "Lenovo", "Y700"));
        Cv10PhoneCastDeviceSettings.setCrop169Setting(ctx, 1);
        check("可手动开启去黑边",
              Cv10PhoneCastDeviceSettings.crop169(ctx, "HUAWEI", "HUAWEI"));
        Cv10PhoneCastDeviceSettings.setCrop169Setting(ctx, Cv10PhoneCastDeviceSettings.CROP_FOLLOW_DEVICE);

        // 5. sourceRect (PULSAR crop169)
        float[] rect2d = Cv10PhoneCastDeviceSettings.sourceRect(
            20f / 9f, Cv10PhoneCastSettings.STEREO_2D, true, Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI);
        check("2D 原画不裁剪", near(rect2d[0], 0) && near(rect2d[1], 0)
                            && near(rect2d[2], 1) && near(rect2d[3], 1));
        check("2D 宽高比保持原始", near(rect2d[4], 20f / 9f));
        float[] rect3d = Cv10PhoneCastDeviceSettings.sourceRect(
            20f / 9f, Cv10PhoneCastSettings.STEREO_HALF_SBS, true, false,
            Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI);
        check("20:9 手机 3D 裁剪到 16:9", near(rect3d[4], 16f / 9f));
        check("3D 分屏选择左眼半幅", near(rect3d[0], 0) && near(rect3d[2], 0.5f));
        check("3D 裁剪垂直居中", near(rect3d[1], (1f - rect3d[3]) * 0.5f));
        float[] rectNoCrop = Cv10PhoneCastDeviceSettings.sourceRect(
            20f / 9f, Cv10PhoneCastSettings.STEREO_HALF_SBS, false, false,
            Cv10PhoneCastDeviceSettings.MODE_HUAWEI);
        check("关闭去黑边时 3D 仅分眼不裁剪", near(rectNoCrop[2], 0.5f) && near(rectNoCrop[3], 1f));
        float[] rectFullSbs = Cv10PhoneCastDeviceSettings.sourceRect(
            32f / 9f, Cv10PhoneCastSettings.STEREO_FULL_SBS, false, false,
            Cv10PhoneCastDeviceSettings.MODE_NON_HUAWEI);
        check("全宽 SBS 32:9 左半幅不裁切", near(rectFullSbs[2], 0.5f) && near(rectFullSbs[3], 1f));
        float[] rectSwap = Cv10PhoneCastDeviceSettings.sourceRect(
            20f / 9f, Cv10PhoneCastSettings.STEREO_HALF_SBS, false, true,
            Cv10PhoneCastDeviceSettings.MODE_HUAWEI);
        check("交换左右眼选中右半幅", near(rectSwap[0], 0.5f) && near(rectSwap[2], 0.5f));

        // 6. Tap UV mapping (eye split + crop folded into sourceRect)
        float[] center = Cv10PhoneCastDeviceSettings.mapWindowUv(0.5f, 0.5f, rect3d);
        check("裁剪后点击中心仍映射裁剪区中心",
              near(center[0], rect3d[0] + 0.5f * rect3d[2]) &&
              near(center[1], rect3d[1] + 0.5f * rect3d[3]));
        float[] leftEdge = Cv10PhoneCastDeviceSettings.mapWindowUv(0f, 0.5f, rect3d);
        check("裁剪后点击左边缘映射裁剪起点", near(leftEdge[0], rect3d[0]));
        float[] sbsLeft = Cv10PhoneCastDeviceSettings.mapWindowUv(
            0.5f, 0.5f, rectNoCrop);
        check("左右分屏左眼点击落左半画面中点", near(sbsLeft[0], 0.25f));
        float[] sbsSwapped = Cv10PhoneCastDeviceSettings.mapWindowUv(
            0.5f, 0.5f, rectSwap);
        check("交换左右眼后点击映射翻转到右半画面", near(sbsSwapped[0], 0.75f));
        float[] ouRect = Cv10PhoneCastDeviceSettings.sourceRect(
            20f / 9f, Cv10PhoneCastSettings.STEREO_HALF_OU, false, false,
            Cv10PhoneCastDeviceSettings.MODE_HUAWEI);
        float[] ouTop = Cv10PhoneCastDeviceSettings.mapWindowUv(0.5f, 0.5f, ouRect);
        check("上下分屏点击落上半画面中点", near(ouTop[1], 0.25f));

        // 7. activeSourceRect follows settings
        Cv10PhoneCastSettings.setStereoMode(ctx, Cv10PhoneCastSettings.STEREO_HALF_SBS);
        float[] active = Cv10PhoneCastDeviceSettings.activeSourceRect(
            ctx, 1080, 2400, "Lenovo", "Y700");
        check("activeSourceRect 应用非华为 20:9 裁剪", near(active[4], 16f / 9f));

        System.out.println("\n结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

echo "=== 编译华为/非华为手机投屏适配回归测试 ==="
javac -d "$WORK/classes" \
    "$WORK/android/content/Context.java" \
    "$WORK/android/content/SharedPreferences.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10TrackingSchemeSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10CastControlSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerRoles.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastDeviceSettings.java" \
    "$WORK/src/org/freedesktop/monado/auxiliary/DeviceAdaptationRegression.java"
echo "=== 运行华为/非华为手机投屏适配回归测试 ==="
java -cp "$WORK/classes" org.freedesktop.monado.auxiliary.DeviceAdaptationRegression
