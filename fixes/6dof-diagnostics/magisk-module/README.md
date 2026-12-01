# CV10 Kit V4L2 access (Magisk module)

Required only on phones whose Camera HAL does not expose the Huawei 6DoF locator's
UVC stereo camera to Camera2 (OnePlus 7T / LineageOS). The CV10 runtime then reads
the `uvcvideo` capture node directly, but an untrusted Android app may not open a
`video_device` node:

- SELinux: `avc: denied { read write } ... tcontext=u:object_r:video_device:s0`
- DAC: the node is created as `system:camera 0660`, and the app is not in the camera group.

## What this module does

- `sepolicy.rule` grants `untrusted_app` read/write/open/ioctl on `video_device:chr_file`.
- `service.sh` keeps the locator's capture node world-readable/writable across USB
  re-enumeration (it matches the node by its sysfs card name, not by `/dev/video3`).

The runtime itself discovers the node with `VIDIOC_QUERYCAP` (card name
`6DoF Gaming Kit Par-CG012`), so no device number is hard-coded.

## Install

Push this directory to `/data/adb/modules/cv10kit_v4l2/` on the rooted phone and reboot:

```sh
adb push magisk-module /data/local/tmp/cv10kit_v4l2
adb shell su -c 'mkdir -p /data/adb/modules && cp -r /data/local/tmp/cv10kit_v4l2 /data/adb/modules/cv10kit_v4l2 && chmod 755 /data/adb/modules/cv10kit_v4l2/service.sh'
adb reboot
```

Verify after reboot:

```sh
adb shell su -c 'getenforce'                       # Enforcing is fine
adb shell su -c 'ls -l /dev/video*'                # the kit node should be 0666
```

Then start `START OPENXR 6DOF KIT` in the app. With `setenforce 0` the module is
not needed, but leaving a phone permanently permissive is not recommended.
