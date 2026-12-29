#!/usr/bin/env bash
# 回归测试：手机投屏切到手机桌面（后台/Home）不退出，仅显式停止才退出。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
MANIFEST="$ROOT/src/xrt/targets/openxr_android/src/main/AndroidManifest.xml"
ACTIVITY="$ROOT/src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime/Cv10PhoneCastActivity.kt"
SERVICE="$ROOT/src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime/Cv10PhoneCastProjectionService.java"
ZH="$ROOT/src/xrt/targets/openxr_android/src/main/res/values-zh/cv10_phone_cast.xml"
EN="$ROOT/src/xrt/targets/openxr_android/src/main/res/values/cv10_phone_cast.xml"

pass=0
fail=0
check() {
    local name="$1"; shift
    if "$@" >/dev/null 2>&1; then
        echo "  PASS  $name"
        pass=$((pass + 1))
    else
        echo "  FAIL  $name"
        fail=$((fail + 1))
    fi
}

# 1. 无障碍服务必须与投屏 Activity 同进程，否则 :phoneCast 里 getInstance() 恒为 null，
#    切到桌面后无法点击/系统手势。
check "无障碍服务与投屏同进程(:phoneCast)" \
    bash -c "awk '/Cv10PhoneCastAccessibilityService/{found=1} found&&/android:process=\":phoneCast\"/{ok=1} found&&/<\/service>/{exit} END{exit !ok}' '$MANIFEST'"
# 2. 投屏 Activity 复用实例，避免重复启动叠加会话。
check "投屏 Activity 为 singleTop" \
    grep -q 'Cv10PhoneCastActivity' "$MANIFEST"
check "投屏 Activity 声明 singleTop" \
    bash -c "awk '/Cv10PhoneCastActivity/{found=1} found&&/launchMode=\"singleTop\"/{ok=1} found&&/>/{if(ok)exit; exit} END{exit !ok}' '$MANIFEST'"
# 3. 提供"切到桌面但投屏继续"的入口。
check "切到手机桌面按钮存在" grep -q 'cv10_phone_cast_go_home' "$ACTIVITY"
check "按钮调用 moveTaskToBack" grep -q 'moveTaskToBack(true)' "$ACTIVITY"
# 4. 仅用户主动退出（finishing）或未投屏时才在 onDestroy 停止。
check "onDestroy 仅在 finishing 或未投屏时停止" \
    grep -q 'if (isFinishing || !casting)' "$ACTIVITY"
# 5. 投屏中后台保持屏幕旋转监听（桌面旋转仍 resize VirtualDisplay）。
check "投屏中保留 DisplayListener" \
    grep -q 'if (!casting) unregisterDisplayListener()' "$ACTIVITY"
# 6. 通知可回到投屏面板（不停止投屏），另带显式停止按钮。
check "通知带返回投屏面板的 contentIntent" \
    grep -q 'Cv10PhoneCastActivity.class' "$SERVICE"
check "通知带显式停止 action" \
    grep -q 'ACTION_STOP' "$SERVICE"
# 7. 单实例复用 onNewIntent。
check "Activity 实现 onNewIntent" grep -q 'override fun onNewIntent' "$ACTIVITY"
# 8. 中英文字符串都存在。
check "中文字符串存在" grep -q 'name="cv10_phone_cast_go_home"' "$ZH"
check "英文字符串存在" grep -q 'name="cv10_phone_cast_go_home"' "$EN"

echo "结果: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
