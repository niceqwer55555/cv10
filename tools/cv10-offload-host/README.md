# cv10-offload-host

Wireless 6DoF offload for the CV10 kit: the phone captures the raw controller IMU + stereo
frames and the PC runs the OEM hand algorithm, so the phone only has to decode ALVR video.

```
   CV10 glasses ──USB──> phone (Monado CV10 + ALVR client)
                              │  raw IMU (UDP) + stereo + head pose (TCP, Wi-Fi)
                              ▼
                      cv10-offload-host.exe (Windows x64)
                              │  HandlerDLL.dll  → grip poses (loopback UDP)
                              ▼
                      alvr_server_core (alvr-hw, with override) ──> SteamVR
```

Head tracking stays on the phone (its SLAM is already fast); only the controller pipeline is
offloaded. The phone keeps sending its own controller poses and they are used as a fallback
whenever the PC is not publishing.

Mode behaviour: the stream only starts in a **6DoF session** (head SLAM established) and when
`debug.cv10.offload.host` points at a PC. A **3DoF session keeps the original phone pipeline**
and never opens the sockets, so nothing changes for 3DoF users.

## Status

| Part | State |
|---|---|
| Wire protocol + grip math | 16 assertions (`make test`) |
| UDP/TCP transport (HELLO, IMU, 614476-byte frame) | real-socket loopback test (`make test`) |
| Windows host (winsock, frames, DLL ABI, publishing) | compiles with MinGW and MSVC |
| ALVR `server_core` override | `cargo check` + 3 parser unit tests pass |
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

## 3. Build ALVR with the override

The source package already contains the override (`alvr/server_core/src/cv10_offload.rs` plus
one call in `tracking_loop`), so no patch is applied:

```bash
cd alvr-hw
cargo build --release --offline
```

It does nothing unless `ALVR_CV10_OFFLOAD=1` is set.

## 4. Run

1. Start the ALVR dashboard with the offload receiver enabled (the dashboard and its SteamVR
   server inherit the environment variable):

   ```bat
   set ALVR_CV10_OFFLOAD=1
   set ALVR_CV10_OFFLOAD_PORT=41942
   alvr_dashboard.exe
   ```

2. Start the host (it prints when the phone connects and when the hand module is ready).
   With the bundled layout, `--dir` can be omitted: the host looks for
   `vendor\win64\HandlerDLL.dll` next to the exe first.

   ```bat
   cv10-offload-host.exe --save-config
   ```

   Wait for `hand module ready`. The first run gets the 7224-byte per-device hand
   configuration from the phone and caches `hand-config.bin`; later runs start immediately.

3. On the phone, point the streamer at the PC and restart the CV10 tracking service
   (the properties are read when the worker starts):

   ```bash
   adb shell setprop debug.cv10.offload.host 192.168.1.50
   adb shell setprop debug.cv10.offload.port 41940   # optional
   adb shell setprop debug.cv10.offload.hands 1      # 0 disables
   adb shell am force-stop org.freedesktop.monado.openxr_runtime
   ```

4. Connect the ALVR client on the phone as usual. Controller poses in SteamVR now come from
   the PC; `adb logcat -s CV10_OFFLOAD` shows the upload counters.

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
| `LoadLibrary(HandlerDLL.dll) failed` | `--dir` must point at the folder containing HandlerDLL.dll and its DLL dependencies |
| `waiting for hand config from the phone...` | phone property host is wrong, TCP 41941 blocked, or the CV10 service was not restarted |
| `hand module: ... (status N)` | the hand config did not come from the same SDK version; re-save it from the phone |
| Host shows `imu/s` but `poses 0/s` | head-pose blob or frame timestamps are inconsistent; check `CV10_OFFLOAD` logcat for dropped frames |
| Controllers jitter or lag | keep the phone on 5 GHz, check `drop` counters; stereo is ~9.2 MB/s |
| Controllers stay grey | make sure `ALVR_CV10_OFFLOAD` was set in the environment that launched the dashboard, and that the host prints poses |

## Known limitations

- The protocol is unauthenticated plaintext on the LAN. Use a trusted network or a dedicated
  access point; do not expose these ports to the internet.
- The phone still runs head SLAM and uploads ~9.2 MB/s of camera data. Wi-Fi 5 is the minimum;
  Wi-Fi 6 is recommended.
- The vendor DLLs are 64-bit and Windows-only, so this host cannot run on Linux.
- Buttons and sticks are untouched: they still travel through the normal OpenXR/ALVR path.
