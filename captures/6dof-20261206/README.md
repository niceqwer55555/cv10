# CV10 6DoF physical capture — 2026-12-06

Device: OnePlus 7T HD1900 (Android 11), HUAWEI VR Glass CV10 locator + 6DoF kit with two
controllers, original cable. All captures are from this phone.

Runtime: `org.cv10.monado.out_of_process.launcher_preview` **0.1.4-rc.108** (versionCode 211)
for the HID dump; the frame captures are from rc.100 / rc.102 (see below).
rc.108 APK SHA-256: `CE8C9F14D09847BB84CBD599470E393B75F85C9BD8BA41F4469BD96B66125DAA`
(size 31,796,248 bytes).

## Contents

| Path | Description |
| --- | --- |
| `frames/cam_<N>.y8` | camera0 raw Y8 frame, 640x480, 307,200 bytes, row-major |
| `frames/cam1_<N>.y8` | camera1 raw Y8 frame, same format, same frame number |
| `hid/hid_1796546211158.txt` | every raw 128-byte locator/hand HID report, ~500 Hz for ~12 s |
| `logs/live_rc106.txt` | 20 s stationary tracking log (rc.106), left optical pose stable, std=0 |
| `logs/live_rc107.txt` | rc.107 log with both rings only partially in view (7-spot arc), no optical fix |
| `motion/` | 72 s motion capture: raw HID + 69 stereo Y8 pairs (rotations, left/right, up/down, forward/back) |
| `motion3/` | right-hand ring-facing capture: 140 s HID + 72 stereo Y8 pairs (left/right, up/down) |
| `motion4/` | right-hand ring-facing forward/back push-pull: 96 s HID + 534 stereo Y8 pairs (~10 Hz) |
| `calibration.txt` | camera intrinsics, Tbc and stereo relative pose |
| `SHA256SUMS.txt` | SHA-256 of every file in this directory |

Frame sequences:

* `4830..5280` — 16 stereo pairs, every 30th detected frame (~0.67 s at ~45 fps), captured
  with runtime rc.100. Both controller LED rings are visible; the left ring is face-on and the
  right ring is edge-on/partial.
* `22020..22110` — 4 stereo pairs from runtime rc.102, same format.
* `motion4/frames` — 534 stereo pairs, frame numbers `1900..4297` (plus one late `6987`),
  every 3rd dump of a ~53 s window, right ring face-on with forward/back push-pull motion.

HID dump format: one line per report:

```
<arrival_ns> <length> <hex bytes>
```

The report layout is parsed by `Cv10KitReport.head()` / `Cv10KitReport.hand()` in the main
repository (`src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime/Cv10KitReport.java`).
It contains the locator IMU and both controllers' IMU halves at 500 Hz.

## Calibration

`calibration.txt` is copied verbatim from the runtime's `CV10_CALIB` log. Intrinsics are in
pixels `[fx, fy, cx, cy]`; Tbc and the stereo relative pose are `[qx, qy, qz, qw, tx, ty, tz]`
in metres.

## Known properties of this capture

* The factory 16-LED rig radius is 0.0485 m (`vrglass-handler.xml`); the runtime default
  `debug.cv10.ring_radius` is 0.049.
* The locator alternates short (LED) and long (room) exposures. Only the short-exposure Y8
  frames are useful for the LED rings.
* A tilted ring projects as an ellipse. Its visible LEDs are the near-side ones, so a circle
  fit's radius underestimates the true diameter: the same right ring was fitted at 34 px
  (0.33 m) and 68 px (0.17 m) in different frames.
* The absolute pipeline now locks the ring depth on the first validated fix; sparse fixes
  must not re-seed it (world z is negative, so the depth guard must use `|z|`).
