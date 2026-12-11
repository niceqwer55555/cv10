# cv10-offload-host

Wireless 6DoF offload for the CV10 kit: the phone captures the raw controller IMU + stereo
frames and the PC runs the OEM hand algorithm, so the phone only has to decode ALVR video.

The algorithm now runs **inside** `alvr_server_core` (`alvr/server_core/cv10_host/`, compiled
on Windows by `build.rs`); `cv10-offload-host.exe` is only a standalone diagnostic tool and is
not needed for normal play.

```
   CV10 glasses ──USB──> phone (Monado CV10 + ALVR client)
                              │  raw IMU (UDP) + stereo + head pose (TCP, Wi-Fi)
                              ▼
                      alvr_server_core (vrserver.exe, in-process)
                              │  HandlerDLL.dll  → grip poses (no loopback hop)
                              ▼
                      SteamVR
```

Head tracking stays on the phone (its SLAM is already fast); only the controller pipeline is
offloaded. The phone keeps sending its own controller poses and they are used as a fallback
whenever the PC is not producing poses.

Mode behaviour: as soon as `debug.cv10.offload.host` points at a PC, the ALVR controller poses
come from the PC algorithm in both 6DoF and 3DoF sessions; the phone's own hand algorithm is no
longer used for ALVR. Head tracking is untouched.

## Status

| Part | State |
|---|---|
| Wire protocol + grip math | 16 assertions (`make test`) |
| UDP/TCP transport (HELLO, IMU, 614476-byte frame) | real-socket loopback test (`make test`) |
| ALVR `server_core` in-process host (`cv10_host/` + `build.rs`) | MinGW compile + `cargo check` |
| ALVR pose override (`cv10_offload.rs`) | `cargo check` + 3 parser unit tests pass |
| Standalone `cv10-offload-host.exe` | optional diagnostic tool, still supported |
| Android capture + hooks | `javac` type-checks against the real report parser |
| On-device end-to-end | not run here (needs the glasses and a Windows PC) |

The host calls the same OEM interface the in-tree probes already validated
(`controller/probe-slam-head.py`, `controller/probe/HeadSlamAbi.cpp`).

## Test without the glasses

`tools/phone_sim.py` speaks the same protocol as the phone, so you can validate the host's
sockets, config handshake and frame path on Windows before touching the headset:

```bat
python tools\phone_sim.py --host 127.0.0.1 --config hand-config.bin --frames 10
```

Synthetic images cannot produce real hand poses (the module reports state 255 and the host
publishes `valid=0`, which ALVR ignores), but `imu +.../s frames +.../s` and the
`frame channel connected` log prove the transport works.

## 1. OEM binaries (already bundled)

`vendor/win64/` ships the complete set, so no extraction step is required:

| File | Role |
|---|---|
| `HandlerDLL.dll` | entry point, exports `GetVR6DofInterface` |
| `VR6DOF.dll`, `arvr_slam.dll`, `Ceres.dll`, `HiORBLib.dll` | 6DoF pipeline |
| `opencv_world452.dll` | image processing used by the pipeline |
| `Hmd.dll`, `ControllerStatus.dll`, `driver_huaweiVR.dll`, `XmlRead.exe` | companion modules from the same folder |
| `vrglass-handler*.xml`, `data/` | runtime configuration/workspace |
| `msvcp140*.dll`, `vcruntime140*.dll`, `concrt140.dll` | Microsoft VC++ runtime needed by the above |

Verify the folder at any time; it fails with the exact missing name:

```bat
python tools\check_vendor.py vendor\win64
:: [ok] vendor\win64: 19 binaries, all non-system imports resolved
```

`vendor/win64/NOTICE.txt` records the origin and license of the Huawei files. To refresh them
from a newer assistant build instead, keep using `copy-vendor.ps1`:

```powershell
pwsh tools/cv10-offload-host/copy-vendor.ps1 `
     -Installer C:\path\to\HwPCVRAssistant_11.0.0.105.exe `
     -OutDir    C:\cv10-offload
```

## 2. Build

Visual Studio (x64 Native Tools prompt):

```bat
build-msvc.bat
```

or cross-compile from Linux:

```bash
make windows        # produces build/cv10-offload-host.exe
```

Copy `cv10-offload-host.exe` into the folder from step 1.

## 3. Build ALVR with the embedded algorithm

The source package already contains the integration: the C++ bridge in
`alvr/server_core/cv10_host/`, `alvr/server_core/build.rs` and the pose override in
`alvr/server_core/src/cv10_offload.rs` (plus one call in `tracking_loop`), so no patch is
applied:

```bash
cd alvr-hw
cargo build --release --offline
```

On Windows the build compiles `HandlerDLL` wrapper into `alvr_server_core`; on other platforms
the override compiles to a no-op. Nothing runs unless `ALVR_CV10_OFFLOAD=1` is set.

## 4. Run

1. Start the ALVR dashboard with the offload receiver enabled (the dashboard and its SteamVR
   server inherit the environment variable). `HandlerDLL.dll` is looked up next to the driver
   (`<driver>/vendor/win64`), then next to the streamer folder, so the bundled layout works
   without extra configuration:

   ```bat
   set ALVR_CV10_OFFLOAD=1
   rem optional overrides:
   rem set ALVR_CV10_OFFLOAD_PORT=41940
   rem set ALVR_CV10_OFFLOAD_DIR=C:\path\to\vendor\win64
   alvr_dashboard.exe
   ```

   The first connection receives the 7224-byte per-device hand configuration from the phone
   and caches it as `vendor\win64\hand-config.bin`; later sessions start immediately.

2. On the phone, point the streamer at the PC and restart the CV10 tracking service
   (the properties are read when the worker starts):

   ```bash
   adb shell setprop debug.cv10.offload.host 192.168.1.50
   adb shell setprop debug.cv10.offload.port 41940   # optional
   adb shell setprop debug.cv10.offload.hands 1      # 0 disables
   adb shell am force-stop org.freedesktop.monado.openxr_runtime
   ```

3. Connect the ALVR client on the phone as usual. Controller poses in SteamVR now come from
   the PC; the server log shows `CV10 offload: OEM hand module loaded`, `phone connected` and
   `frame channel connected`. `adb logcat -s CV10_OFFLOAD` shows the upload counters.

### Optional: run the standalone host

`cv10-offload-host.exe` still exists for bring-up without ALVR (it publishes on loopback UDP
41942). Do **not** run it at the same time as the in-process receiver: both would bind 41940.

```bat
set ALVR_CV10_OFFLOAD_PORT=41942
cv10-offload-host.exe --save-config
```

## Validate the OEM module alone

The host can drive the OEM module with synthetic frames to prove the DLL folder is complete:

```bat
cv10-offload-host.exe --dir C:\cv10-offload --config hand-config.bin --selftest
```

Expected: `selftest: poll=1 left(...) right(...)`. Use any 7224-byte config, for example the
one saved from the phone, or export one with
`python controller/probe-slam-head.py --controllers --export-config`.

## Troubleshooting

| Symptom | Check |
|---|---|
| server log: `cannot load HandlerDLL.dll from any of ...` | `ALVR_CV10_OFFLOAD_DIR` must point at the folder containing HandlerDLL.dll and its DLL dependencies |
| server log only shows `phone connected`, no `OEM hand module ready` | phone property host is wrong, TCP 41941 blocked, or the CV10 service was not restarted |
| `hand module: ... (status N)` | the hand config did not come from the same SDK version; delete `hand-config.bin` and reconnect |
| Android logs show `imu/s` but poses stay grey | head-pose blob or frame timestamps are inconsistent; check `CV10_OFFLOAD` logcat for dropped frames |
| Controllers jitter or lag | keep the phone on 5 GHz, check `drop` counters; stereo is ~9.2 MB/s |
| Controllers stay grey | make sure `ALVR_CV10_OFFLOAD` was set in the environment that launched the dashboard |
| Port already in use | stop `cv10-offload-host.exe`; only one receiver may bind 41940/41941 |

## Known limitations

- The protocol is unauthenticated plaintext on the LAN. Use a trusted network or a dedicated
  access point; do not expose these ports to the internet.
- The phone still runs head SLAM and uploads ~9.2 MB/s of camera data. Wi-Fi 5 is the minimum;
  Wi-Fi 6 is recommended.
- The vendor DLLs are 64-bit and Windows-only, so this host cannot run on Linux.
- Buttons and sticks are untouched: they still travel through the normal OpenXR/ALVR path.
