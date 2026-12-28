#!/usr/bin/env bash
# Restore the stock Huawei VR framework suppressed by suppress.sh.
#
# Usage:
#   ./restore.sh <device-serial>
set -euo pipefail

ADB="${ADB:-D:/Tools/AndroidSDK/platform-tools/adb.exe}"
DEV="${1:?usage: restore.sh <device-serial>}"

PKGS=(
    com.huawei.vrservice
    com.huawei.vrhandle
    com.huawei.vrlauncherx
    com.huawei.hvrsdkserverapp
    com.huawei.vrvirtualscreen
)

echo "== restoring Huawei VR packages on $DEV =="
for p in "${PKGS[@]}"; do
    "$ADB" -s "$DEV" shell "pm enable $p"
done

echo "== remaining disabled (should not contain Huawei VR) =="
"$ADB" -s "$DEV" shell "pm list packages -d | grep -iE 'vrservice|vrhandle|vrlauncherx|hvrsdk|vrvirtual' || true"
echo "done."
