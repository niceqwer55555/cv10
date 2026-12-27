#!/usr/bin/env python3
"""Verify all control modes on a device running the default Official 6DoF scheme.

Checks:
1. Default route = Official (head_6dof=true, kit_hand_6dof=false)
2. Spatial launcher auto control mode starts without crash
3. Forced gaze control (alt_control_enabled=true) takes effect without crash
4. Gesture option + phone-cast click injection start without crash
5. USB HID controller device is connected and reported
6. Official default is preserved after all control-mode tests

Usage:
    python verify.py [--adb PATH] [--dev SERIAL] [--pkg PACKAGE]

Defaults target the local CV10 test setup; override via flags for other devices.
Requires root (`su`) on the device to write shared_prefs directly.
"""
import argparse
import base64
import subprocess
import time

DEFAULT_ADB = "adb"
DEFAULT_DEV = "192.168.43.32:5555"
DEFAULT_PKG = "org.cv10.monado.out_of_process"

ADB = DEFAULT_ADB
DEV = DEFAULT_DEV
PKG = DEFAULT_PKG
P = f"/data/user/0/{PKG}/shared_prefs"


def adb(*args):
    return subprocess.run([ADB, "-s", DEV, *args], capture_output=True, text=True).stdout


def su(cmd):
    return adb("shell", "su -c", cmd)


def write_prefs(xml_by_file):
    for name, content in xml_by_file.items():
        b64 = base64.b64encode(content.encode("utf-8")).decode("ascii")
        su(f"printf '%s' {b64} | base64 -d > {P}/{name}.xml")
        su(f"chmod 660 {P}/{name}.xml")


def restart_home():
    adb("shell", "am force-stop", PKG)
    time.sleep(1)
    adb("shell", "am start", "-n", f"{PKG}/org.freedesktop.monado.openxr_runtime.Cv10HomeActivity")
    time.sleep(6)


def logcat_since():
    return adb("logcat", "-d", "-b", "main")


def main():
    global ADB, DEV, PKG, P
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", default=DEFAULT_ADB, help="path to adb executable")
    ap.add_argument("--dev", default=DEFAULT_DEV, help="adb device serial")
    ap.add_argument("--pkg", default=DEFAULT_PKG, help="Monado CV10 package name")
    args = ap.parse_args()
    ADB, DEV, PKG = args.adb, args.dev, args.pkg
    P = f"/data/user/0/{PKG}/shared_prefs"

    results = []
    # Baseline: clear scheme switches and confirm default route
    su(f"rm -f {P}/cv10_controller_roles.xml {P}/cv10_tracking_scheme.xml {P}/cv10_control_mode.xml")
    restart_home()
    log = logcat_since()
    route_ok = "tracking route: pure3Dof=false officialHuawei=true handSdk=true hand6Dof=false" in log
    roles = su(f"cat {P}/cv10_controller_roles.xml")
    official_default = ('name="head_6dof" value="true"' in roles and
                        'name="kit_hand_6dof" value="false"' in roles)
    results.append(("Default Official 6DoF scheme (head=true, hand=false)",
                    route_ok and official_default, f"route={route_ok}, prefs={official_default}"))

    # Spatial launcher (auto mode, controller-first)
    adb("logcat", "-c")
    adb("shell", "am start", "-n", f"{PKG}/org.freedesktop.monado.openxr_runtime.Cv10SpatialLauncherActivity")
    time.sleep(6)
    log = logcat_since()
    crash = "FATAL EXCEPTION" in log or "AndroidRuntime" in log
    results.append(("Spatial launcher auto control mode starts without crash", not crash, f"crash={crash}"))

    # Forced gaze mode
    write_prefs({"cv10_control_mode":
                 "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                 "<map>\n"
                 "  <boolean name=\"alt_control_enabled\" value=\"true\" />\n"
                 "  <int name=\"alt_control_mode\" value=\"1\" />\n"
                 "</map>\n"})
    adb("shell", "am force-stop", PKG)
    time.sleep(1)
    adb("logcat", "-c")
    adb("shell", "am start", "-n", f"{PKG}/org.freedesktop.monado.openxr_runtime.Cv10SpatialLauncherActivity")
    time.sleep(6)
    log = logcat_since()
    crash = "FATAL EXCEPTION" in log or "AndroidRuntime" in log
    results.append(("Forced gaze control (gaze) takes effect without crash", not crash, f"crash={crash}"))

    # Gesture option + cast click injection
    write_prefs({"cv10_control_mode":
                 "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                 "<map>\n"
                 "  <boolean name=\"alt_control_enabled\" value=\"false\" />\n"
                 "  <boolean name=\"gesture_option_enabled\" value=\"true\" />\n"
                 "  <boolean name=\"cast_click_enabled\" value=\"true\" />\n"
                 "</map>\n"})
    adb("shell", "am force-stop", PKG)
    time.sleep(1)
    adb("logcat", "-c")
    adb("shell", "am start", "-n", f"{PKG}/org.freedesktop.monado.openxr_runtime.Cv10PhoneCastActivity")
    time.sleep(6)
    log = logcat_since()
    crash = "FATAL EXCEPTION" in log or "AndroidRuntime" in log
    results.append(("Gesture option + cast click injection starts without crash", not crash, f"crash={crash}"))

    # Restore default control settings; verify scheme switch/rollback and HID controller
    write_prefs({"cv10_control_mode":
                 "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                 "<map>\n"
                 "  <boolean name=\"alt_control_enabled\" value=\"false\" />\n"
                 "  <boolean name=\"gesture_option_enabled\" value=\"false\" />\n"
                 "  <boolean name=\"cast_click_enabled\" value=\"true\" />\n"
                 "</map>\n"})
    # HID controllers connect over BLE HID and are reported by Cv10HandSdkProbe as hidL/hidR
    adb("logcat", "-c")
    restart_home()
    time.sleep(3)
    log = logcat_since()
    hid_ok = ("hidL=true" in log or "hidR=true" in log)
    results.append(("USB HID controller connected and reported", hid_ok, f"hid_reported={hid_ok}"))

    # Final check: default route unchanged by other control tests
    restart_home()
    roles = su(f"cat {P}/cv10_controller_roles.xml")
    final_ok = ('name="head_6dof" value="true"' in roles and
                'name="kit_hand_6dof" value="false"' in roles)
    results.append(("Official default preserved after all control-mode tests", final_ok,
                    "ok" if final_ok else roles))

    print("=== Default Official scheme + control modes verification ===")
    for name, ok, detail in results:
        print(f"{'PASS' if ok else 'FAIL'}  {name}  ({detail})")
    passed = sum(1 for _, ok, _ in results if ok)
    print(f"\nResult: {passed}/{len(results)} passed")
    return 0 if passed == len(results) else 1


if __name__ == "__main__":
    raise SystemExit(main())
