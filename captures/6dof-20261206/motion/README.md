# Motion capture — 2026-12-06

Runtime: rc.108 (`0.1.4-rc.108`, versionCode 211), 3D launcher active.
Both controllers powered and held in front of the locator; the user performed the motion
sequence below with 2 s pauses between segments.

## Contents

| Path | Description |
| --- | --- |
| `hid_motion.txt` | raw 128-byte HID reports for 72.1 s at ~814 Hz (locator + both hands) |
| `frames/cam_<N>.y8` | camera0 raw Y8 |
| `frames/cam1_<N>.y8` | camera1 raw Y8, same frame number |

Frames are every 3rd dumped frame (~0.9 s apart), 69 stereo pairs, frame numbers
`30980..34100`. The HID dump is the complete stream for the same time window.

## Motion coverage

HID integrated rotation over the 72 s (hand frame, degrees):

| Hand | x | y | z |
| --- | --- | --- | --- |
| Left | 695 | 66 | 546 |
| Right | 557 | -136 | -434 |

Both hands exercise all three rotation axes (yaw/pitch/roll), with x/z dominant.

Optical replay of the 69 camera0 frames through the production absolute pipeline:

* Left hand: x range **0.212 m**, y range **0.303 m** — left/right and up/down translation
  is visible in the published pose. z is locked at -0.290 m by design (monocular depth lock).
* Right hand: the ring was mostly edge-on/partial in these frames, so the optical pipeline
  did not acquire a translation; its HID rotation is valid.
* Forward/back motion is present in the raw frames as a change of the ring's apparent size,
  but the current monocular depth lock holds z, so the published position does not follow it.
  This is the data needed for a future stereo/PnP depth source.

## Notes

* HID layout: see `Cv10KitReport.head()` / `hand()` in the main repository. Each line is
  `<arrival_ns> <length> <hex>`.
* The controller's LED ring is the physical 16-LED ring; `ring_radius` is 0.049 m.
* The locator alternates short (LED) and long (room) exposure frames; only short-exposure
  frames are useful for the rings.
