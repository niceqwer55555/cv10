#!/usr/bin/env bash
# 自包含回归测试：验证 PULSAR 手机投屏附加功能（投屏巨幕、极暗省电、自动识别立体、
# 系统手势）的设置持久化与纯逻辑，不依赖 Android SDK，仅需 JDK。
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

cp "$ROOT/tools/cv10-phone-cast-device-test/run.sh" /dev/null 2>/dev/null || true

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

cat > "$WORK/src/org/freedesktop/monado/auxiliary/CastExtrasRegression.java" <<'JAVA'
package org.freedesktop.monado.auxiliary;

import android.content.Context;

/** 验证 PULSAR 投屏附加功能（巨幕 / 极暗 / 自动识别立体）。 */
public final class CastExtrasRegression {
    static int pass, fail;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("PASS  " + name); }
        else { fail++; System.out.println("FAIL  " + name); }
    }

    public static void main(String[] args) {
        Context ctx = new Context();

        check("巨幕模式默认关闭", !Cv10PhoneCastExtras.theaterMode(ctx));
        check("默认宽度为常规窗口", Cv10PhoneCastExtras.effectiveWidth(ctx)
              == Cv10PhoneCastSettings.DEFAULT_WIDTH);
        check("默认距离为常规距离", Cv10PhoneCastExtras.effectiveDistance(ctx)
              == Cv10PhoneCastSettings.DEFAULT_DISTANCE);

        Cv10PhoneCastExtras.setTheaterMode(ctx, true);
        check("巨幕模式开启后持久化", Cv10PhoneCastExtras.theaterMode(ctx));
        check("巨幕模式使用更宽窗口", Cv10PhoneCastExtras.effectiveWidth(ctx)
              == Cv10PhoneCastExtras.THEATER_WIDTH_M);
        check("巨幕模式使用更近距离", Cv10PhoneCastExtras.effectiveDistance(ctx)
              == Cv10PhoneCastExtras.THEATER_DISTANCE_M);
        check("巨幕宽度大于常规", Cv10PhoneCastExtras.THEATER_WIDTH_M > Cv10PhoneCastSettings.DEFAULT_WIDTH);
        check("巨幕距离小于常规", Cv10PhoneCastExtras.THEATER_DISTANCE_M < Cv10PhoneCastSettings.DEFAULT_DISTANCE);

        Cv10PhoneCastExtras.setTheaterMode(ctx, false);
        check("巨幕可关闭并回到常规", !Cv10PhoneCastExtras.theaterMode(ctx) &&
              Cv10PhoneCastExtras.effectiveWidth(ctx) == Cv10PhoneCastSettings.DEFAULT_WIDTH);

        check("极暗省电默认关闭", !Cv10PhoneCastExtras.ultraDim(ctx));
        Cv10PhoneCastExtras.setUltraDim(ctx, true);
        check("极暗省电可持久化", Cv10PhoneCastExtras.ultraDim(ctx));
        Cv10PhoneCastExtras.setUltraDim(ctx, false);
        check("极暗省电可关闭", !Cv10PhoneCastExtras.ultraDim(ctx));

        check("自动识别立体默认开启", Cv10PhoneCastExtras.autoStereo(ctx));
        Cv10PhoneCastExtras.setAutoStereo(ctx, false);
        check("自动识别立体可关闭", !Cv10PhoneCastExtras.autoStereo(ctx));

        check("空名称不识别立体", Cv10PhoneCastExtras.detectStereoFromName(null) == -1 &&
              Cv10PhoneCastExtras.detectStereoFromName("") == -1);
        check("普通名称不识别立体", Cv10PhoneCastExtras.detectStereoFromName("Cv10PhoneCast") == -1);
        check("SBS 名称识别左右半宽",
              Cv10PhoneCastExtras.detectStereoFromName("Video SBS 3D")
              == Cv10PhoneCastSettings.STEREO_HALF_SBS);
        check("Full SBS 名称识别左右全宽",
              Cv10PhoneCastExtras.detectStereoFromName("Movie FULL-SBS")
              == Cv10PhoneCastSettings.STEREO_FULL_SBS);
        check("OU 名称识别上下半高",
              Cv10PhoneCastExtras.detectStereoFromName("Clip OU")
              == Cv10PhoneCastSettings.STEREO_HALF_OU);
        check("Full OU 名称识别上下全高",
              Cv10PhoneCastExtras.detectStereoFromName("Film full top-bottom")
              == Cv10PhoneCastSettings.STEREO_FULL_OU);
        check("中文左右名称识别左右半宽",
              Cv10PhoneCastExtras.detectStereoFromName("左右 3D 视频")
              == Cv10PhoneCastSettings.STEREO_HALF_SBS);
        check("中文上下名称识别上下半高",
              Cv10PhoneCastExtras.detectStereoFromName("上下 3D 视频")
              == Cv10PhoneCastSettings.STEREO_HALF_OU);

        System.out.println("\n结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

echo "=== 编译 PULSAR 投屏附加功能回归测试 ==="
javac -d "$WORK/classes" \
    "$WORK/android/content/Context.java" \
    "$WORK/android/content/SharedPreferences.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastExtras.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10TrackingSchemeSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10CastControlSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerRoles.java" \
    "$WORK/src/org/freedesktop/monado/auxiliary/CastExtrasRegression.java"
echo "=== 运行 PULSAR 投屏附加功能回归测试 ==="
java -cp "$WORK/classes" org.freedesktop.monado.auxiliary.CastExtrasRegression
