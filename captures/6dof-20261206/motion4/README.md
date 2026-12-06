# Motion capture 4 — right-hand ring forward/back — 2026-12-06

Runtime rc.108 (`0.1.4-rc.108`, versionCode 211), 3D launcher active. The user held the
right controller with the LED ring face toward the glasses and performed forward/back
push-pull motions (several cycles, 2 s pauses between them).

## Contents

| Path | Description |
| --- | --- |
| `hid_motion4.txt` | raw 128-byte HID reports, 21.5 MB, 77,938 reports, ~96.1 s at ~811 Hz |
| `frames/cam_<N>.y8` | camera0 raw Y8 |
| `frames/cam1_<N>.y8` | camera1 raw Y8, same frame number |

Frames are every 3rd dumped frame of the last 1600 dumped LED frames: 534 stereo pairs,
frame numbers `1900..4297` (plus one late `6987`), about 10 Hz over a ~53 s window
(frame number / 45 fps). The window covers the whole push-pull sequence.

The phone kept the full every-frame dump (2,865 pairs) in the app files; this directory
archives every third pair, which is dense enough to resolve each 2-4 s push-pull cycle.

## Stereo depth validation (offline)

`Cv10KitStereoPnp.solveGeometric` with both cameras' raw spots and the factory 16-LED rig
(`FACTORY_LEFT_RIG`) solves the hand translation without a rotation prior. Keeping samples
with >= 4 triangulated inliers and a shape RMS <= 0.08 m leaves 220 / 534 frames. The
triangulated depth follows the physical motion smoothly (camera0 z, metres):

| Window (frame / 45 fps) | Depth trend |
| --- | --- |
| 43.3 - 44.0 s | 0.32 -> 0.74 (moving away) |
| 46 - 52 s | 0.33 - 0.40 |
| 56.0 - 57.1 s | 0.39 -> 0.25 |
| 64.0 - 64.8 s | 0.24 -> 0.18 |
| 67.5 - 68.5 s | 0.29 -> 0.17 |
| 73.9 - 74.1 s | 0.37 -> 0.47 |
| 82 - 94 s | ~0.60 - 0.64 (held far) |
| 94.4 - 95.5 s | 0.48 -> 0.17 |

Range over the good samples is 0.17 - 0.74 m. This confirms that the forward/back motion
is present in the stereo frames and recoverable from true disparity, unlike the monocular
ring-size depth that rc.108 locks on the first fix.

## Limits

* Production rc.108 still fits LED rings mainly in camera0 and locks depth on the first
  fix. In this pose camera1 sees the ring clearly, while camera0 often has only 4-7 spots
  and few valid ring fits; the offline z trajectory above uses both cameras' blobs.
* Depth is the camera0-frame z; world z is negative forward in the runtime.
* The scene contains the other controller and room reflections, so a handful of stereo
  solves lock onto the wrong spots (visible as high `rms` in the diagnostic); the
  low-RMS samples form the smooth trajectory above.
