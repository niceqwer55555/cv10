#!/usr/bin/env bash
# 自包含回归测试：验证 PULSAR 四类内容源（手机画面/影院/局域网云盘/PC桌面）与光学增强
# （FSR 锐度、局部 AI 超分、2D 转 3D 深度）以及立体 UV 映射的纯逻辑，仅需 JDK。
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
        Object v = data.get(key); return v instanceof Boolean ? (Boolean) v : def;
    }
    public int getInt(String key, int def) {
        Object v = data.get(key); return v instanceof Integer ? (Integer) v : def;
    }
    public float getFloat(String key, float def) {
        Object v = data.get(key); return v instanceof Float ? (Float) v : def;
    }
    public String getString(String key, String def) {
        Object v = data.get(key); return v instanceof String ? (String) v : def;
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
        public Editor putString(String key, String value) { pending.put(key, value); return this; }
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

cat > "$WORK/src/org/freedesktop/monado/auxiliary/MediaRegression.java" <<'JAVA'
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import java.util.Arrays;

/** 验证四类内容源、光学增强与立体 UV 映射。 */
public final class MediaRegression {
    static int pass, fail;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("PASS  " + name); }
        else { fail++; System.out.println("FAIL  " + name); }
    }
    static boolean near(float a, float b) { return Math.abs(a - b) < 1e-4f; }

    public static void main(String[] args) {
        Context ctx = new Context();

        // 内容源
        check("默认内容源为手机画面", Cv10PhoneCastMediaSettings.source(ctx)
              == Cv10PhoneCastMediaSettings.SOURCE_PHONE);
        for (int s = 0; s <= 3; s++) {
            Cv10PhoneCastMediaSettings.setSource(ctx, s);
            check("内容源 " + s + " 持久化", Cv10PhoneCastMediaSettings.source(ctx) == s);
        }
        check("内容源越界钳制到手机画面", Cv10PhoneCastMediaSettings.clampSource(99)
              == Cv10PhoneCastMediaSettings.SOURCE_PHONE);
        check("内容源负值钳制", Cv10PhoneCastMediaSettings.clampSource(-3)
              == Cv10PhoneCastMediaSettings.SOURCE_PHONE);

        // FSR 锐度
        check("FSR 锐度默认 0", Cv10PhoneCastMediaSettings.sharpness(ctx) == 0f);
        Cv10PhoneCastMediaSettings.setSharpness(ctx, 65f);
        check("FSR 锐度可设置", near(Cv10PhoneCastMediaSettings.sharpness(ctx), 65f));
        Cv10PhoneCastMediaSettings.setSharpness(ctx, 200f);
        check("FSR 锐度上限 100", near(Cv10PhoneCastMediaSettings.sharpness(ctx), 100f));
        Cv10PhoneCastMediaSettings.setSharpness(ctx, -10f);
        check("FSR 锐度下限 0", near(Cv10PhoneCastMediaSettings.sharpness(ctx), 0f));
        check("FSR 锐度 NaN 安全", near(Cv10PhoneCastMediaSettings.clampSharpness(Float.NaN), 0f));

        // 局部 AI 超分
        check("局部超分默认关闭", !Cv10PhoneCastMediaSettings.localSr(ctx));
        Cv10PhoneCastMediaSettings.setLocalSr(ctx, true);
        check("局部超分可开启", Cv10PhoneCastMediaSettings.localSr(ctx));

        // 2D 转 3D 深度
        check("深度默认关闭", Cv10PhoneCastMediaSettings.depthMode(ctx)
              == Cv10PhoneCastMediaSettings.DEPTH_OFF);
        for (int d = 0; d <= 2; d++) {
            Cv10PhoneCastMediaSettings.setDepthMode(ctx, d);
            check("深度档位 " + d + " 持久化", Cv10PhoneCastMediaSettings.depthMode(ctx) == d);
        }
        check("深度越界钳制", Cv10PhoneCastMediaSettings.clampDepthMode(7)
              == Cv10PhoneCastMediaSettings.DEPTH_OFF);

        // PULSAR 最新画质增强（AI 超分 / 子像素方向 / 深度插值 / 色彩预设）
        check("AI 超分默认关闭", !Cv10PhoneCastMediaSettings.aiSr(ctx));
        Cv10PhoneCastMediaSettings.setAiSr(ctx, true);
        check("AI 超分可开启", Cv10PhoneCastMediaSettings.aiSr(ctx));
        Cv10PhoneCastMediaSettings.setAiSr(ctx, false);
        check("AI 超分可关闭", !Cv10PhoneCastMediaSettings.aiSr(ctx));

        check("子像素方向默认 0", Cv10PhoneCastMediaSettings.subpixelDirection(ctx) == 0);
        for (int d : new int[]{-2, -1, 1, 2}) {
            Cv10PhoneCastMediaSettings.setSubpixelDirection(ctx, d);
            check("子像素方向 " + d + " 持久化", Cv10PhoneCastMediaSettings.subpixelDirection(ctx) == d);
        }
        check("子像素方向越界钳制", Cv10PhoneCastMediaSettings.clampSubpixelDirection(9) == 0);
        Cv10PhoneCastMediaSettings.setSubpixelDirection(ctx,
            Cv10PhoneCastMediaSettings.SUBPIXEL_CV10_EYES);
        check("CV10 分眼子像素(3)持久化",
            Cv10PhoneCastMediaSettings.subpixelDirection(ctx) == 3);
        check("CV10 分眼钳制上限", Cv10PhoneCastMediaSettings.clampSubpixelDirection(4) == 0);

        // PULSAR 72a400c 显示参数分组记忆（平面 / 立体互不覆盖）
        Cv10PhoneCastSettings.setStereoMode(ctx, Cv10PhoneCastSettings.STEREO_2D);
        Cv10PhoneCastSettings.setWidth(ctx, 3.2f);
        Cv10PhoneCastSettings.setDistance(ctx, 3.0f);
        Cv10PhoneCastSettings.setCurvature(ctx, 0.55f);
        Cv10PhoneCastSettings.setPitch(ctx, 12f);
        Cv10PhoneCastSettings.setSwapEyes(ctx, false);
        Cv10PhoneCastSettings.setStereoMode(ctx, Cv10PhoneCastSettings.STEREO_HALF_SBS);
        check("立体组默认不受平面组影响", near(Cv10PhoneCastSettings.width(ctx),
            Cv10PhoneCastSettings.DEFAULT_WIDTH));
        Cv10PhoneCastSettings.setWidth(ctx, 5.0f);
        Cv10PhoneCastSettings.setDistance(ctx, 4.0f);
        Cv10PhoneCastSettings.setSwapEyes(ctx, true);
        Cv10PhoneCastSettings.setStereoMode(ctx, Cv10PhoneCastSettings.STEREO_2D);
        check("平面组宽度保持", near(Cv10PhoneCastSettings.width(ctx), 3.2f));
        check("平面组距离保持", near(Cv10PhoneCastSettings.distance(ctx), 3.0f));
        check("平面组曲率保持", near(Cv10PhoneCastSettings.curvature(ctx), 0.55f));
        check("平面组仰角保持", near(Cv10PhoneCastSettings.pitch(ctx), 12f));
        check("平面组交换左右眼保持", !Cv10PhoneCastSettings.swapEyes(ctx));
        Cv10PhoneCastSettings.setStereoMode(ctx, Cv10PhoneCastSettings.STEREO_HALF_SBS);
        check("立体组宽度保持", near(Cv10PhoneCastSettings.width(ctx), 5.0f));
        check("立体组距离保持", near(Cv10PhoneCastSettings.distance(ctx), 4.0f));
        check("立体组交换左右眼保持", Cv10PhoneCastSettings.swapEyes(ctx));
        check("投屏宽度上限已扩展", near(Cv10PhoneCastSettings.clamp(
            Cv10PhoneCastSettings.MAX_WIDTH, 0.85f, Cv10PhoneCastSettings.MAX_WIDTH), 16f));

        // PULSAR 72a400c 手势与手柄操作语义
        check("手势映射版本 V2", Cv10CastControlSettings.gestureMapping(ctx)
              == Cv10CastControlSettings.GESTURE_MAPPING_V2);
        check("食指短捏返回阈值 650ms", Cv10CastControlSettings.gestureBackMaxMs(ctx) == 650L);
        check("食指捏住回正阈值 2000ms",
              Cv10CastControlSettings.gestureRecenterHoldMs(ctx) == 2000L);
        check("手柄屏幕距离上限 132m",
              near(Cv10CastControlSettings.MAX_SCREEN_DISTANCE, 132f));

        check("深度插值默认关", Cv10PhoneCastMediaSettings.depthInterp(ctx)
              == Cv10PhoneCastMediaSettings.DEPTH_INTERP_OFF);
        for (int m = 1; m <= 3; m++) {
            Cv10PhoneCastMediaSettings.setDepthInterp(ctx, m);
            check("深度插值模式 " + m + " 持久化", Cv10PhoneCastMediaSettings.depthInterp(ctx) == m);
        }
        check("深度插值越界钳制", Cv10PhoneCastMediaSettings.clampDepthInterp(8)
              == Cv10PhoneCastMediaSettings.DEPTH_INTERP_OFF);

        check("色彩预设默认原色", Cv10PhoneCastMediaSettings.colorPreset(ctx)
              == Cv10PhoneCastMediaSettings.COLOR_ORIGINAL);
        for (int p = 1; p <= 3; p++) {
            Cv10PhoneCastMediaSettings.setColorPreset(ctx, p);
            check("色彩预设 " + p + " 持久化", Cv10PhoneCastMediaSettings.colorPreset(ctx) == p);
        }
        check("色彩预设越界钳制", Cv10PhoneCastMediaSettings.clampColorPreset(9)
              == Cv10PhoneCastMediaSettings.COLOR_ORIGINAL);

        // 影院立体模式
        check("影院立体默认 2D", Cv10PhoneCastMediaSettings.cinemaStereoMode(ctx)
              == Cv10PhoneCastMediaSettings.STEREO_2D);
        Cv10PhoneCastMediaSettings.setCinemaStereoMode(ctx, Cv10PhoneCastMediaSettings.STEREO_HALF_SBS);
        check("影院立体可设置", Cv10PhoneCastMediaSettings.cinemaStereoMode(ctx)
              == Cv10PhoneCastMediaSettings.STEREO_HALF_SBS);
        check("影院立体越界钳制", Cv10PhoneCastMediaSettings.clampStereoMode(99)
              == Cv10PhoneCastMediaSettings.STEREO_2D);

        // PC 桌面地址与端口
        check("PC 主机默认空", Cv10PhoneCastMediaSettings.pcHost(ctx).isEmpty());
        Cv10PhoneCastMediaSettings.setPcHost(ctx, " 192.168.1.9 ");
        check("PC 主机去空格持久化", "192.168.1.9".equals(Cv10PhoneCastMediaSettings.pcHost(ctx)));
        check("PC 端口默认", Cv10PhoneCastMediaSettings.pcPort(ctx)
              == Cv10PhoneCastMediaSettings.DEFAULT_PC_PORT);
        Cv10PhoneCastMediaSettings.setPcPort(ctx, 39231);
        check("PC 端口可设置", Cv10PhoneCastMediaSettings.pcPort(ctx) == 39231);
        check("PC 端口越界钳制", Cv10PhoneCastMediaSettings.clampPort(99999)
              == Cv10PhoneCastMediaSettings.DEFAULT_PC_PORT);

        // 立体 UV 映射
        float[] flat = Cv10PhoneCastMediaSettings.stereoSourceRect(
            Cv10PhoneCastMediaSettings.STEREO_2D, 16f / 9f, false);
        check("2D 完整 UV", near(flat[0], 0) && near(flat[1], 0) &&
              near(flat[2], 1) && near(flat[3], 1) && near(flat[4], 16f / 9f));

        float[] sbsL = Cv10PhoneCastMediaSettings.stereoSourceRect(
            Cv10PhoneCastMediaSettings.STEREO_HALF_SBS, 16f / 9f, false);
        check("SBS 左眼 UV", near(sbsL[0], 0) && near(sbsL[2], 0.5f) &&
              near(sbsL[3], 1) && near(sbsL[4], 8f / 9f));

        float[] sbsR = Cv10PhoneCastMediaSettings.stereoSourceRect(
            Cv10PhoneCastMediaSettings.STEREO_FULL_SBS, 16f / 9f, true);
        check("SBS 右眼 UV（交换）", near(sbsR[0], 0.5f) && near(sbsR[2], 0.5f));

        float[] ouT = Cv10PhoneCastMediaSettings.stereoSourceRect(
            Cv10PhoneCastMediaSettings.STEREO_HALF_OU, 16f / 9f, false);
        check("OU 上半 UV", near(ouT[1], 0) && near(ouT[3], 0.5f) &&
              near(ouT[4], 32f / 9f));

        float[] ouB = Cv10PhoneCastMediaSettings.stereoSourceRect(
            Cv10PhoneCastMediaSettings.STEREO_FULL_OU, 16f / 9f, true);
        check("OU 下半 UV（交换）", near(ouB[1], 0.5f) && near(ouB[3], 0.5f));

        float[] badAspect = Cv10PhoneCastMediaSettings.stereoSourceRect(
            Cv10PhoneCastMediaSettings.STEREO_2D, 0f, false);
        check("非法宽高比兜底", near(badAspect[4], 16f / 9f));

        System.out.println("结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

echo "=== 编译 PULSAR 内容源与光学增强回归测试 ==="
javac -d "$WORK/classes" \
    "$WORK/android/content/Context.java" \
    "$WORK/android/content/SharedPreferences.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastMediaSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10TrackingSchemeSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10CastControlSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerRoles.java" \
    "$WORK/src/org/freedesktop/monado/auxiliary/MediaRegression.java"
echo "=== 运行 PULSAR 内容源与光学增强回归测试 ==="
java -cp "$WORK/classes" org.freedesktop.monado.auxiliary.MediaRegression
