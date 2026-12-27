#!/usr/bin/env bash
# 自包含回归测试：验证 PULSAR「华为机型使用指南」的设备识别、启动提示判定、
# 不再提示与跨进程投屏状态持久化。不需要 Android SDK，仅需 JDK。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

if ! command -v javac >/dev/null 2>&1; then
    echo "需要 JDK（javac 未在 PATH 中）" >&2
    exit 2
fi

mkdir -p "$WORK/android/content" \
    "$WORK/android/os" \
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

cat > "$WORK/android/os/Build.java" <<'JAVA'
package android.os;
public class Build {
    public static String MANUFACTURER = "HUAWEI";
    public static String BRAND = "HUAWEI";
    public static String MODEL = "ALN-AL00";
}
JAVA

cat > "$WORK/src/org/freedesktop/monado/auxiliary/HuaweiGuideRegression.java" <<'JAVA'
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.os.Build;

/** 验证华为机型使用指南（参考 PULSAR DeviceCompat / HomePrefs / showHuaweiGuideDialog）。 */
public final class HuaweiGuideRegression {
    static int pass, fail;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("PASS  " + name); }
        else { fail++; System.out.println("FAIL  " + name); }
    }

    public static void main(String[] args) {
        Context ctx = new Context();

        // 1. 设备识别（与 PULSAR DeviceCompat 一致，HUAWEI / HONOR）
        check("识别 HUAWEI 厂商", Cv10HuaweiGuide.isHuaweiDevice("HUAWEI", "HUAWEI"));
        check("识别 HONOR 品牌", Cv10HuaweiGuide.isHuaweiDevice("HONOR", "HONOR"));
        check("识别小写 huawei", Cv10HuaweiGuide.isHuaweiDevice("huawei", "mate 60"));
        check("识别厂商含 HUAWEI 的品牌", Cv10HuaweiGuide.isHuaweiDevice("HUAWEI", "ALN-AL00"));
        check("非华为厂商 (Lenovo) 不弹指南", !Cv10HuaweiGuide.isHuaweiDevice("Lenovo", "Y700"));
        check("非华为厂商 (Xiaomi) 不弹指南", !Cv10HuaweiGuide.isHuaweiDevice("Xiaomi", "14"));
        check("空厂商不误判", !Cv10HuaweiGuide.isHuaweiDevice(null, null));
        Build.MANUFACTURER = "HUAWEI"; Build.BRAND = "HUAWEI"; Build.MODEL = "ALN-AL00";
        check("Build 读取为华为设备", Cv10HuaweiGuide.isHuaweiDevice());
        check("Build 设备标签含型号", "HUAWEI ALN-AL00".equals(Cv10HuaweiGuide.deviceLabel()));

        // 2. 设备标签（PULSAR DeviceCompat.deviceLabel）
        check("型号已含厂商名时不重复", "HUAWEI Mate 60".equals(
              Cv10HuaweiGuide.deviceLabel("HUAWEI", "HUAWEI Mate 60")));
        check("型号不含厂商名时拼接", "HUAWEI P60".equals(
              Cv10HuaweiGuide.deviceLabel("HUAWEI", "P60")));
        check("仅厂商时返回厂商", "HUAWEI".equals(
              Cv10HuaweiGuide.deviceLabel("HUAWEI", "")));
        check("仅型号时返回型号", "Mate 60".equals(
              Cv10HuaweiGuide.deviceLabel("", "Mate 60")));
        check("空字符串返回空标签", "".equals(Cv10HuaweiGuide.deviceLabel(null, null)));

        // 3. 启动提示判定（PULSAR MainActivity.onCreate 条件）
        check("华为首次启动弹出指南", Cv10HuaweiGuide.shouldShowOnLaunch(
              "HUAWEI", "HUAWEI", false, false));
        check("荣耀首次启动弹出指南", Cv10HuaweiGuide.shouldShowOnLaunch(
              "HONOR", "HONOR", false, false));
        check("非华为设备不弹出", !Cv10HuaweiGuide.shouldShowOnLaunch(
              "Lenovo", "Y700", false, false));
        check("已勾选不再提示时不弹出", !Cv10HuaweiGuide.shouldShowOnLaunch(
              "HUAWEI", "HUAWEI", true, false));
        check("投屏进行中不弹出", !Cv10HuaweiGuide.shouldShowOnLaunch(
              "HUAWEI", "HUAWEI", false, true));
        check("非华为且已投屏不弹出", !Cv10HuaweiGuide.shouldShowOnLaunch(
              "Lenovo", "Y700", true, true));

        // 4. 持久化（PULSAR HomePrefs.isHuaweiGuideDismissed + 跨进程投屏标志）
        check("默认未关闭指南提示", !Cv10HuaweiGuide.isGuideDismissed(ctx));
        check("默认未在投屏", !Cv10HuaweiGuide.isCasting(ctx));
        Cv10HuaweiGuide.setGuideDismissed(ctx, true);
        check("勾选不再提示后持久化", Cv10HuaweiGuide.isGuideDismissed(ctx));
        check("不再提示后启动判定为 false", !Cv10HuaweiGuide.shouldShowOnLaunch(
              "HUAWEI", "HUAWEI", Cv10HuaweiGuide.isGuideDismissed(ctx), false));
        Cv10HuaweiGuide.setGuideDismissed(ctx, false);
        check("可恢复指南提示", !Cv10HuaweiGuide.isGuideDismissed(ctx));
        Cv10HuaweiGuide.setCasting(ctx, true);
        check("投屏标志持久化", Cv10HuaweiGuide.isCasting(ctx));
        check("投屏中启动判定为 false", !Cv10HuaweiGuide.shouldShowOnLaunch(
              "HUAWEI", "HUAWEI", Cv10HuaweiGuide.isGuideDismissed(ctx),
              Cv10HuaweiGuide.isCasting(ctx)));
        Cv10HuaweiGuide.setCasting(ctx, false);
        check("投屏停止后可再次提示", Cv10HuaweiGuide.shouldShowOnLaunch(
              "HUAWEI", "HUAWEI", Cv10HuaweiGuide.isGuideDismissed(ctx),
              Cv10HuaweiGuide.isCasting(ctx)));

        System.out.println("\nRESULT  " + pass + "/" + (pass + fail) + " 通过");
        if (fail > 0) System.exit(1);
    }
}
JAVA

javac -d "$WORK/classes" \
    $(find "$WORK/android" -name '*.java') \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10TrackingSchemeSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10CastControlSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerRoles.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10PhoneCastDeviceSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10HuaweiGuide.java" \
    "$WORK/src/org/freedesktop/monado/auxiliary/HuaweiGuideRegression.java"

java -cp "$WORK/classes" org.freedesktop.monado.auxiliary.HuaweiGuideRegression
