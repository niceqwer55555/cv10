#!/usr/bin/env bash
# 自包含回归测试：验证 PostureFusion 在光学丢失后不再跟随漂移的 3DoF IMU，
# 且光学恢复后能正常重锁。不需要 Android SDK，仅需 JDK（javac/java）。
# 原理：用 android.util.Log 桩替换 Android 依赖，编译真正的 PostureFusion.java，
# 再用一个包内测试类驱动状态机。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="$ROOT/src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime/PostureFusion.java"
HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

if ! command -v javac >/dev/null 2>&1; then
    echo "需要 JDK（javac 未在 PATH 中）" >&2
    exit 2
fi

mkdir -p "$WORK/android/util" "$WORK/src/org/freedesktop/monado/openxr_runtime" "$WORK/classes"
cat > "$WORK/android/util/Log.java" <<'JAVA'
package android.util;
public final class Log {
    public static int i(String t, String m) { return 0; }
    public static int d(String t, String m) { return 0; }
    public static int w(String t, String m) { return 0; }
    public static int e(String t, String m) { return 0; }
}
JAVA

cat > "$WORK/src/org/freedesktop/monado/openxr_runtime/PostureFusionRegression.java" <<'JAVA'
package org.freedesktop.monado.openxr_runtime;

/** 验证光学丢失防漂移修复，不依赖 Android 运行时。 */
public final class PostureFusionRegression {
    static double[] yaw(double d) { double h = Math.toRadians(d) / 2; return new double[]{0, Math.sin(h), 0, Math.cos(h)}; }
    static double[] mul(double[] a, double[] b) {
        double ax=a[0],ay=a[1],az=a[2],aw=a[3],bx=b[0],by=b[1],bz=b[2],bw=b[3];
        return new double[]{aw*bx+ax*bw+ay*bz-az*by, aw*by-ax*bz+ay*bw+az*bx,
                            aw*bz+ax*by-ay*bx+az*bw, aw*bw-ax*bx-ay*by-az*bz};
    }
    static double ang(double[] a, double[] b) {
        double d = Math.min(1, Math.abs(a[0]*b[0]+a[1]*b[1]+a[2]*b[2]+a[3]*b[3]));
        return 2 * Math.acos(d) * 180 / Math.PI;
    }
    static int pass, fail;
    static void check(String n, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("PASS  " + n + "  " + detail); }
        else { fail++; System.out.println("FAIL  " + n + "  " + detail); }
    }

    public static void main(String[] args) {
        PostureFusion f = new PostureFusion();
        long t = 1_000_000_000L;
        double[] opt = yaw(10), imu = yaw(0);
        // 光学锁定
        for (int i = 0; i < 6; i++) { f.fusion(1, imu, opt, 100, true, false, t); t += 14_000_000L; }
        double[] locked = f.fusion(1, imu, opt, 100, true, false, t); t += 14_000_000L;
        check("光学锁定", ang(locked, opt) < 2, "偏差=" + String.format("%.2f", ang(locked,opt)) + "deg");

        // 光学丢失 3 秒，IMU yaw 以真实速率缓慢漂移（0.15°/帧）
        double[] last = locked;
        for (int i = 0; i < 220; i++) { imu = mul(imu, yaw(0.15)); last = f.fusion(1, imu, null, 0, false, false, t); t += 14_000_000L; }
        check("光学丢失后冻结不漂移", ang(last, opt) < 15,
              "与最后光学姿态偏差=" + String.format("%.1f", ang(last,opt)) + "deg（无修复会持续增大）");

        // 冻结期间连续帧稳定
        double[] p = f.fusion(1, mul(imu, yaw(1)), null, 0, false, false, t); t += 14_000_000L;
        double[] c = f.fusion(1, mul(imu, yaw(2)), null, 0, false, false, t); t += 14_000_000L;
        check("冻结期间输出稳定", ang(p, c) < 0.5, "相邻帧偏差=" + String.format("%.3f", ang(p,c)) + "deg");

        // 光学恢复后重锁
        double[] newOpt = yaw(30), r = null;
        for (int i = 0; i < 60; i++) { imu = mul(imu, yaw(0.15)); r = f.fusion(1, imu, newOpt, 200, true, false, t); t += 14_000_000L; }
        check("光学恢复后重锁", ang(r, newOpt) < 5, "偏差=" + String.format("%.2f", ang(r,newOpt)) + "deg");

        System.out.println("\n结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

javac -d "$WORK/classes" "$WORK/android/util/Log.java" "$SRC" \
    "$WORK/src/org/freedesktop/monado/openxr_runtime/PostureFusionRegression.java"
echo "=== 运行 PostureFusion 回归测试 ==="
java -cp "$WORK/classes" org.freedesktop.monado.openxr_runtime.PostureFusionRegression
