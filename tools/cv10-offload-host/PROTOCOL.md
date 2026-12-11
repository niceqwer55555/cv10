# CV10 wireless 6DoF offload — protocol v1

The phone captures, the PC computes. The phone forwards exactly the inputs the stock
`libVR6Dof` / `HandlerDLL.dll` module consumes, so the PC reproduces the same hand session
with the PC version of the OEM module.

## Ports

| Direction | Transport | Port | Contents |
|---|---|---|---|
| phone → PC | UDP | 41940 (configurable) | HELLO, controller IMU |
| phone → PC | TCP | 41941 (= UDP + 1) | hand config, stereo frames |
| host → ALVR | UDP loopback | 41942 | grip poses for `alvr_server_core` |

The UDP stream is lossy on purpose (fresh IMU wins over old IMU). Frames are TCP so a
reassembled stereo pair is never half-received.

All integers are little-endian. Version is `1`; bump it on any layout change.

## UDP

Header (16 bytes):

| Offset | Type | Field |
|---|---|---|
| 0 | u32 | magic `0x4F364356` (`"VC6O"`) |
| 4 | u8 | version |
| 5 | u8 | type (`1` HELLO, `3` HAND_IMU, `4` BYE, `5` CLOCK) |
| 6 | u16 | payload length |
| 8 | u32 | session id (random per streamer) |
| 12 | u32 | sequence (currently 0) |

`HAND_IMU` payload (40 bytes), one record per HID sample (~400–800 Hz per hand):

| Offset | Type | Field |
|---|---|---|
| 0 | u8 | 0 = left, 1 = right |
| 1 | u8[3] | reserved |
| 4 | u64 | kit device timestamp (ns) |
| 12 | f32×3 | accelerometer x, y, z |
| 24 | f32×3 | gyroscope x, y, z |
| 36 | u32 | reserved |

These are the same numbers passed to `Cv10KitHands.nativeImu()` (already scaled by the kit
report parser); the PC feeds them unchanged to `fmt:imu@org:controller`.

`CLOCK` payload (8 bytes), sent twice per second:

| Offset | Type | Field |
|---|---|---|
| 0 | i64 | `System.nanoTime() - kit device timestamp` (ns) |

The kit IMU and camera timestamps come from the glasses clock, not from the phone's monotonic
clock. `alvr_server_core` adds this offset before extrapolating a hand pose onto ALVR's tracking
timeline; without a `CLOCK` message the pose is published unchanged.

## TCP

Message header (12 bytes):

| Offset | Type | Field |
|---|---|---|
| 0 | u32 | magic |
| 4 | u8 | version |
| 5 | u8 | type (`1` CONFIG, `2` FRAME, `3` BYE) |
| 6 | u16 | reserved |
| 8 | u32 | payload length |

`CONFIG` (7224 bytes) is the per-device hand configuration produced by
`Cv10KitHandParameters.encode(...)` — the same blob the phone would hand to the local SDK.
It already contains the unit's camera intrinsics and LED rig calibration, so the PC uses the
unit's real calibration instead of the factory XML.

`FRAME` carries one synchronized stereo pair:

| Offset | Type | Field |
|---|---|---|
| 0 | u64 | kit device timestamp (ns) |
| 8 | u32 | frame number |
| 12 | u32 | exposure (µs) |
| 16 | u8 | 1 when this is a short/LED (a) frame |
| 17 | u8[3] | reserved |
| 20 | u8[0x38] | head pose record fed to the hand module |
| 76 | u8[307200] | camera 0, 640×480 Y8 |
| 307276 | u8[307200] | camera 1, 640×480 Y8 |

Total payload: **614476 bytes**. At 640×480 and 15 fps this is ~9.2 MB/s (~74 Mbit/s) of
Wi-Fi traffic on top of the ALVR video stream.

The `0x38` head-pose blob is byte-for-byte the buffer the phone would pass to
`nativeStereo(...)`: either the SLAM pose (`slam.readPose`) or the locator-IMU fallback
(`Cv10KitHands.headPose`). The PC never has to reinterpret it.

## Host → ALVR (loopback)

The host publishes the final **grip** poses at up to 200 Hz; `alvr_server_core` replaces the
controller motions coming from the phone with these.

| Offset | Type | Field |
|---|---|---|
| 0 | u32 | magic `0x4C56434F` (`"OCVL"`) |
| 4 | u8 | version |
| 5 | u8 | count (2) |
| 6 | u8[2] | reserved |
| 8 | — | 2 × 40-byte hand record |

Hand record:

| Offset | Type | Field |
|---|---|---|
| 0 | u8 | 0 = left, 1 = right |
| 1 | u8 | valid (0 when the module reports state 255) |
| 2 | u16 | reserved |
| 4 | u64 | pose timestamp (kit ns) |
| 12 | f32×3 | grip position, metres |
| 24 | f32×4 | grip orientation qx, qy, qz, qw |

Records with `valid = 0` are ignored server-side, so an untracked hand keeps the pose the
phone sent.

## Coordinate system and the grip transform

The OEM module reports the **LED-ring origin** in the same local space as the head pose it
was fed (Y up, −Z forward, metres). SteamVR/OpenXR controllers need the **grip** inside the
handle, so the host applies the same component offset the phone's native layer applies
(`kit_apply_component` in `cv10_controller.c`):

```
grip_position = ring_position + R(ring_orientation) * (∓0.007, -0.00182941, 0.1019482)
grip_rotation = ring_orientation * quat(axis=+X, angle=0.3595380 rad)
```

`x` is `+0.007` for the left hand and `-0.007` for the right. The published pose is therefore
already what ALVR should put on the SteamVR controller; the ALVR patch does no further
transform.

## Why this reproduces the phone result

`Cv10KitRawStreamer` forwards:

1. the controller IMU samples the SDK would receive (`nativeImu`),
2. the stereo pair and the head-pose record the SDK would receive (`nativeStereo`),
3. the exact 7224-byte configuration the SDK would receive (`HandSession::parameters`).

The PC host feeds the same three inputs into the same module (`HandlerDLL.dll`,
`GetVR6DofInterface`) using the ABI already proven by `controller/probe-slam-head.py` and
`controller/probe/HeadSlamAbi.cpp`, then applies only the grip offset that the phone applies
afterwards anyway.
