#!/usr/bin/env bash
# 自包含回归测试：验证注视/手势控制总开关默认关闭，以及 6DoF 多套方案默认 Official
# （最稳定的官方头显 SLAM + 3DoF 模拟臂）、可来回切换且与既有 head/hand 开关保持同步。
# 不需要 Android SDK，仅需 JDK。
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
    "$WORK/src/org/freedesktop/monado/auxiliary" \
    "$WORK/src/org/freedesktop/monado/openxr_runtime" \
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
            pending.clear();
            return true;
        }
        public void apply() { commit(); }
    }
}
JAVA

cat > "$WORK/src/org/freedesktop/monado/openxr_runtime/ControlModeRegression.java" <<'JAVA'
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import org.freedesktop.monado.auxiliary.Cv10CastControlSettings;
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles;
import org.freedesktop.monado.auxiliary.Cv10TrackingSchemeSettings;

/** 验证控制模式开关与 6DoF 方案预设，不依赖 Android 运行时。 */
public final class ControlModeRegression {
    static int pass, fail;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("PASS  " + name); }
        else { fail++; System.out.println("FAIL  " + name); }
    }

    public static void main(String[] args) {
        Context ctx = new Context();

        check("注视点击强制开关默认关闭（默认手柄）", !Cv10ControlModeSettings.isEnabled(ctx));
        check("默认生效模式为自动（手柄优先，无手柄回退注视）",
              Cv10ControlModeSettings.effectiveMode(ctx) == Cv10ControlModeSettings.CONTROL_DEFAULT);
        check("默认原生控制模式为自动",
              Cv10CastControlSettings.launcherControlMode(ctx) == Cv10CastControlSettings.MODE_DEFAULT);

        Cv10ControlModeSettings.setEnabled(ctx, true);
        check("开启后选中注视点击",
              Cv10ControlModeSettings.mode(ctx) == Cv10ControlModeSettings.CONTROL_GAZE);
        check("开启后生效模式为注视点击",
              Cv10ControlModeSettings.effectiveMode(ctx) == Cv10ControlModeSettings.CONTROL_GAZE);

        check("手势操作是独立选项且默认关闭", !Cv10CastControlSettings.gestureOptionEnabled(ctx));
        Cv10CastControlSettings.setGestureOptionEnabled(ctx, true);
        check("手势选项可开启且不影响互斥控制模式",
              Cv10CastControlSettings.gestureOptionEnabled(ctx) &&
              Cv10ControlModeSettings.effectiveMode(ctx) == Cv10ControlModeSettings.CONTROL_GAZE);

        Cv10ControlModeSettings.setEnabled(ctx, false);
        check("关闭强制注视后回到自动（手柄优先）",
              Cv10ControlModeSettings.effectiveMode(ctx) == Cv10ControlModeSettings.CONTROL_DEFAULT);
        check("手势选项开关独立保留", Cv10CastControlSettings.gestureOptionEnabled(ctx));

        check("6DoF 方案默认 Official（最稳定）",
              Cv10TrackingSchemeSettings.scheme(ctx) == Cv10TrackingSchemeSettings.SCHEME_OFFICIAL &&
              Cv10TrackingSchemeSettings.DEFAULT_SCHEME == Cv10TrackingSchemeSettings.SCHEME_OFFICIAL);
        check("Official 方案默认开启头显 6DoF + 3DoF 模拟臂",
              Cv10ControllerRoles.trackingRoute(ctx) == Cv10ControllerRoles.ROUTE_HAND_3DOF &&
              Cv10ControllerRoles.headSixDofEnabled(ctx) &&
              !Cv10ControllerRoles.kitHandSixDofEnabled(ctx));
        check("Official 方案仍启用光学丢失防漂移",
              Cv10TrackingSchemeSettings.driftGuardEnabled(ctx));

        Cv10TrackingSchemeSettings.setScheme(ctx, Cv10TrackingSchemeSettings.SCHEME_PULSAR);
        check("可切换 PULSAR 双手柄 6DoF",
              Cv10ControllerRoles.trackingRoute(ctx) == Cv10ControllerRoles.ROUTE_HAND_6DOF);

        Cv10TrackingSchemeSettings.setScheme(ctx, Cv10TrackingSchemeSettings.SCHEME_3DOF);
        check("可切换纯 3DoF",
              Cv10ControllerRoles.trackingRoute(ctx) == Cv10ControllerRoles.ROUTE_PURE_3DOF);
        check("纯 3DoF 无光学漂移防护",
              !Cv10TrackingSchemeSettings.driftGuardEnabled(ctx));

        Cv10ControllerRoles.setKitHandSixDofEnabled(ctx, true);
        Cv10ControllerRoles.setHeadSixDofEnabled(ctx, true);
        check("旧的头显/手柄 6DoF 开关会同步到 PULSAR 方案",
              Cv10TrackingSchemeSettings.scheme(ctx) == Cv10TrackingSchemeSettings.SCHEME_PULSAR);

        System.out.println("\n结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

javac -d "$WORK/classes" \
    "$WORK/android/content/Context.java" \
    "$WORK/android/content/SharedPreferences.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerRoles.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10TrackingSchemeSettings.java" \
    "$ROOT/src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10CastControlSettings.java" \
    "$ROOT/src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime/Cv10ControlModeSettings.java" \
    "$WORK/src/org/freedesktop/monado/openxr_runtime/ControlModeRegression.java"
echo "=== 运行控制模式与 6DoF 方案回归测试 ==="
java -cp "$WORK/classes" org.freedesktop.monado.openxr_runtime.ControlModeRegression

echo "=== 运行注视停留与面板求交回归测试 ==="
g++ -std=c++17 -Wall -Wextra \
    -I "$ROOT/src/external/openxr_includes" \
    -I "$ROOT/src/xrt/targets/openxr_android/src/main/cpp" \
    "$HERE/dwell_test.cpp" -o "$WORK/dwell_test"
"$WORK/dwell_test"
