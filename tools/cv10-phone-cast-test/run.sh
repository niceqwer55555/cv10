#!/usr/bin/env bash
# 自包含回归测试：验证手机投屏（PULSAR 合并）窗口参数默认值、范围钳制与立体模式。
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
    public String getString(String key, String def) {
        Object v = data.get(key);
        return v instanceof String ? (String) v : def;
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

cat > "$WORK/src/org/freedesktop/monado/auxiliary/PhoneCastRegression.java" <<'JAVA'
package org.freedesktop.monado.auxiliary;

import android.content.Context;

/** 验证手机投屏窗口参数，不依赖 Android 运行时。 */
public final class PhoneCastRegression {
    static int pass, fail;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("PASS  " + name); }
        else { fail++; System.out.println("FAIL  " + name); }
    }

    public static void main(String[] args) {
        Context ctx = new Context();

        check("默认宽度为 PULSAR 2.6m", Cv10PhoneCastSettings.width(ctx) == 2.6f);
        check("默认距离为 PULSAR 2.4m", Cv10PhoneCastSettings.distance(ctx) == 2.4f);
        check("默认曲率为 PULSAR 0.35", Cv10PhoneCastSettings.curvature(ctx) == 0.35f);
        check("默认仰角为 0", Cv10PhoneCastSettings.pitch(ctx) == 0.0f);
        check("默认不跟随头部", !Cv10PhoneCastSettings.followHead(ctx));
        check("默认不交换左右眼", !Cv10PhoneCastSettings.swapEyes(ctx));
        check("默认开启屏幕点击", Cv10PhoneCastSettings.clickEnabled(ctx));
        check("默认 2D 立体模式", Cv10PhoneCastSettings.stereoMode(ctx) == Cv10PhoneCastSettings.STEREO_2D);

        Cv10PhoneCastSettings.setWidth(ctx, 100f);
        check("宽度上限钳制到 12m", Cv10PhoneCastSettings.width(ctx) == 12.0f);
        Cv10PhoneCastSettings.setWidth(ctx, 0.1f);
        check("宽度下限钳制到 0.85m", Cv10PhoneCastSettings.width(ctx) == 0.85f);
        Cv10PhoneCastSettings.setWidth(ctx, 3.5f);
        check("可设置中间宽度", Cv10PhoneCastSettings.width(ctx) == 3.5f);

        Cv10PhoneCastSettings.setDistance(ctx, 0.2f);
        check("距离下限钳制到 1.2m", Cv10PhoneCastSettings.distance(ctx) == 1.2f);
        Cv10PhoneCastSettings.setDistance(ctx, 50f);
        check("距离上限钳制到 10m", Cv10PhoneCastSettings.distance(ctx) == 10.0f);

        Cv10PhoneCastSettings.setCurvature(ctx, -1f);
        check("曲率下限钳制到 0", Cv10PhoneCastSettings.curvature(ctx) == 0.0f);
        Cv10PhoneCastSettings.setCurvature(ctx, 5f);
        check("曲率上限钳制到 1", Cv10PhoneCastSettings.curvature(ctx) == 1.0f);

        Cv10PhoneCastSettings.setPitch(ctx, 60f);
        check("可设置躺看天花板仰角", Cv10PhoneCastSettings.pitch(ctx) == 60.0f);
        Cv10PhoneCastSettings.setPitch(ctx, -200f);
        check("仰角下限钳制到 -75", Cv10PhoneCastSettings.pitch(ctx) == -75.0f);

        Cv10PhoneCastSettings.setFollowHead(ctx, true);
        check("可开启跟随头部", Cv10PhoneCastSettings.followHead(ctx));
        Cv10PhoneCastSettings.setSwapEyes(ctx, true);
        check("可交换左右眼", Cv10PhoneCastSettings.swapEyes(ctx));
        Cv10PhoneCastSettings.setClickEnabled(ctx, false);
        check("可关闭屏幕点击", !Cv10PhoneCastSettings.clickEnabled(ctx));

        Cv10PhoneCastSettings.setStereoMode(ctx, Cv10PhoneCastSettings.STEREO_HALF_SBS);
        check("可切换半宽左右 3D", Cv10PhoneCastSettings.stereoMode(ctx) == 1);
        Cv10PhoneCastSettings.setStereoMode(ctx, 99);
        check("非法立体模式回退 2D", Cv10PhoneCastSettings.stereoMode(ctx) == 0);

        System.out.println("\n结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

echo "=== 编译手机投屏设置回归测试 ==="
javac -d "$WORK/classes" \
    "$WORK/android/content/Context.java" \
    "$WORK/android/content/SharedPreferences.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerRoles.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10TrackingSchemeSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10CastControlSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastSettings.java" \
    "$WORK/src/org/freedesktop/monado/auxiliary/PhoneCastRegression.java"

echo "=== 运行手机投屏设置回归测试 ==="
java -cp "$WORK/classes" org.freedesktop.monado.auxiliary.PhoneCastRegression
