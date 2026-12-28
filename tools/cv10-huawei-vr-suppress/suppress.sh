#!/usr/bin/env bash
# Suppress the stock Huawei VR framework so CV10/Monado can own the glasses.
#
# Root cause: on Huawei stock ROMs (e.g. NOH-AN00 / Android 12) the moment the
# CV10 glasses are plugged in, com.huawei.vrservice/.UsbReceiver and
# com.huawei.vrhandle's USB_DEVICE_ATTACHED receivers fire first, register
# vr_system, pop the VR prepare prompt, and grab the USB HID/UVC interfaces
# plus the external display — starving cv10's Cv10KitUsbReceiver and OpenXR
# runtime. There is no root on these devices, so suppressing those packages at
# the user level (pm disable-user, reversible) is the only clean fix.
#
# IMPORTANT — system cold-start gate (HwVrServiceManagerImpl):
#   ro.vr.mode=true devices gate EVERY Activity cold start on the Huawei VR
#   client service (com.huawei.vrservice/.VRService, uid 1000) being alive
#   while glasses are attached (sys.glass.state=1). If vrservice is disabled,
#   cold starts fail with "client service is not alive"; if vrservice is alive
#   but the target app lacks Huawei VR metadata, they fail with
#   "no vr app metadata". The gate only affects COLD starts, never kills
#   already-running processes. Therefore:
#     * KEEP com.huawei.vrservice ENABLED (it does NOT grab USB/display).
#     * Disable only the 4 packages that actually take over the glasses.
#     * START cv10 BEFORE plugging in the glasses (glasses unplugged ->
#       sys.glass.state=0 -> no gate), then plug in; cv10 stays resident and
#       owns USB + OpenXR runtime exclusively.
#   The USB device permission dialog pops on the glasses display (display 9,
#   3200x1600); confirm it via:
#     input -d 9 keyevent 23; input -d 9 keyevent 61; input -d 9 keyevent 61; input -d 9 keyevent 66
#   (or tap the "确定" button in the dialog frame).
#
# Usage:
#   ./suppress.sh <device-serial> [cv10-apk]
# Example:
#   ./suppress.sh 192.168.43.10:5555 apk/Monado-CV10-0.1.4-rc.23-official-default-arm64.apk
#
# To restore the stock Huawei VR framework, run ./restore.sh <device-serial>.
set -euo pipefail

ADB="${ADB:-D:/Tools/AndroidSDK/platform-tools/adb.exe}"
DEV="${1:?usage: suppress.sh <device-serial> [cv10-apk]}"
APK="${2:-}"

# Packages that auto-take-over the glasses on USB attach.
# com.huawei.vrservice is intentionally NOT disabled: it is the system VR
# client service required by HwVrServiceManagerImpl to allow cold starts.
# com.huawei.android.extdisplay is also NOT disabled: it exposes the glasses
# as an external display for cv10's presentation output.
PKGS=(
    com.huawei.vrhandle
    com.huawei.vrlauncherx
    com.huawei.hvrsdkserverapp
    com.huawei.vrvirtualscreen
)

echo "== device: $DEV =="
"$ADB" -s "$DEV" get-state

echo "== stop stock Huawei VR processes =="
for p in "${PKGS[@]}"; do
    "$ADB" -s "$DEV" shell "am force-stop $p" 2>/dev/null || true
done

echo "== disable Huawei VR auto-takeover (reversible) =="
for p in "${PKGS[@]}"; do
    "$ADB" -s "$DEV" shell "pm disable-user --user 0 $p"
done

if [ -n "$APK" ]; then
    echo "== install cv10: $APK =="
    "$ADB" -s "$DEV" install -r "$APK"
fi

echo "== grant runtime permissions =="
"$ADB" -s "$DEV" shell \
    "pm grant org.cv10.monado.out_of_process android.permission.CAMERA; \
     pm grant org.cv10.monado.out_of_process android.permission.RECORD_AUDIO"

echo "== verify =="
echo "-- disabled Huawei VR packages --"
"$ADB" -s "$DEV" shell "pm list packages -d | grep -E 'vrservice|vrhandle|vrlauncherx|hvrsdkserverapp|vrvirtualscreen'"
echo "-- OpenXR runtime service --"
"$ADB" -s "$DEV" shell "cmd package query-services --brief -a org.khronos.openxr.OpenXRRuntimeService"
echo "-- remaining Huawei VR processes (vrservice + extdisplay expected) --"
"$ADB" -s "$DEV" shell "ps -A | grep -iE 'vrhandle|vrservice|hvrsdk|vrlauncher|vrvirtual|extdisplay' || true"
echo "== NOTE: start cv10 BEFORE plugging in glasses; then confirm USB permission dialog on glasses display =="
echo "done."
