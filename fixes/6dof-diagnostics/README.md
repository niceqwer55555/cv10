# 6DoF 手柄在 OnePlus7T 上无法用于 ALVR 的诊断记录

设备:`192.168.43.50:5555`,OnePlus7T / HD1900 / Android 11 / Magisk root。
套件:`12D1:3A09` 6DoF Gaming Kit Par-CG012(Omnivision OV580)。

## 结论

ALVR 侧问题已修复(`../alvr-manifest/`),ALVR 能正常加载 CV10 runtime。
但 **6DoF 手柄位姿在这台设备上无法打通**,阻塞点分布在硬件抽象层和原厂协议层,
不是 CV10 app 的解析偏移bug。以下记录证据链,供后续在 Fold7 等已验证设备上复现/移植。

## 证据链

### 1. 手柄物理连接正常
- USB Host 枚举到套件 `12D1:3A09`,接口 0/1/2。
- 应用「READ KIT CALIBRATION」成功读出左右手柄校准:
  - `left: 812 bytes · 16 LEDs · camera-to-IMU -32ms · gyro/accel 100 Hz`
  - `right: 812 bytes · 16 LEDs · gyro/accel 250 Hz`
- 证明手柄与 dongle 的无线链路通、配对正常。

### 2. 手柄会响应请求,但没有实时位姿报告
- 用注入的 `HidDump.java`(反射调用 `Cv10KitHid.open()/read()`)抓 40 份原始报告,
  经 logcat 直接输出十六进制(不再靠截图 OCR),得到决定性证据:
  - **R0: `sel=0x82`(RIGHT 手柄), `cmd=0x29`(CHUNK 校准响应)**,
    且 `report[0x31..]` 有非零数据;
  - R1..R39: 全部 `sel=0x81`(LOCATOR), `cmd=0x20`(实时数据)。
- 这修正了早先"手柄完全无报告"的判断:手柄**确实在向 HID 端点发报告**,
  但只在被请求(校准交换)时出现,不会主动连续上报实时位姿。
- 因此 `Cv10KitReport.hand()`(要求 `report[0x30]==0x20` 且 `clockTicks!=0`)
  永远拿不到手柄的实时记录 —— 校准报告的命令码是 0x29,不是 0x20。
- 结论:手柄链路是通的(能响应 0x2a/0x29 请求),缺的是"启动手柄实时流"的激活步骤
  (原厂 `libWalleDev.so` 有 `activeDev(DEVICE_TYPE)`/`ioActiveDev`,但具体命令码未确定)。

### 3. 6DoF 位姿依赖相机帧(PnP),不是纯 IMU
- `libVR6Dof.so`(从 APK assets 提取)字符串与符号显示:
  `pnpPose`、`BlobDetection::GetHandPosValid`、`AIDetection`、`SlamOutputPose`、OpenCV `cv::Mat`。
- 手柄位姿靠相机拍到 LED 光点做 PnP 解算,纯 IMU 出不来 6DoF 位姿。

### 4. OnePlus7T 的 Camera2 HAL 不暴露套件 UVC 相机
- 内核有 `/dev/video3`(套件插入时创建)。
- 但 `dumpsys media.camera`:6 个相机全是 Back/Front 内置,无 `LENS_FACING_EXTERNAL`;
  camera provider HAL `legacy/0 (v3.4)` 没有为套件 ADD device。
- `Cv10KitCamera.find()` 要求 `LENS_FACING_EXTERNAL` + 唯一的 1280×481 Y8 流 → 找不到。
- 启动「START OPENXR 6DOF KIT」直接失败 `Unsupported SLAM camera model`。

### 5. V4L2 直读双目帧可行(关键突破)
- 设备有 Magisk root。用 NDK clang 编译 `v4l2probe.c`,root 运行读 `/dev/video3`:
  ```
  cap: driver=uvcvideo card=6DoF Gaming Kit Par-CG012 ver=4.14
  supported formats: YUYV, size 640x481
  S_FMT: w=640 h=481 pixfmt=YUYV size=615680
  STREAMON ok
  frame 0..4 bytesused=615680  (615680 = 1280*481, 与 Cv10KitReport.FRAME_WIDTH/HEIGHT 完全吻合)
  ```
- 数据分布正常(暗光下灰度 2-5,右半部分 0),是真实传感器数据。
- **但 V4L2 帧尾部全零,没有 metadata**。CV10 的 `Cv10KitReport.frame()` 从帧尾读
  `deviceNs/frameNumber/exposureUs/frameMarker`;Camera2 路径由 HAL 提供这些,
  V4L2 路径需要另想办法从 HID 报告对齐/注入。

### 6. USB bulk 直读 UVC 失败
- 尝试用 `UsbDeviceConnection` 直接走 UVC 协议(绕过 Camera2):
  描述符 243 字节读全,`VS_FORMAT_FRAME_BASED` format=1 YUY2,frame=1 640×481,
  `SET_PROBE/GET_PROBE/SET_COMMIT` 全部成功(bFormatIndex=1,bFrameIndex=1,
  dwFrameInterval=0x965),claim VC iface 0 + VS iface 1 成功,
  但 EP 0x81 `bulkTransfer` 恒返回 0/-1。
- 内核日志显示 uvcvideo 对 interface 0 的占用会干扰 EP0 控制传输;
  解绑后 PROBE/COMMIT 更完整,但 bulk 仍无数据。
- 推测该设备的 UVC 流需要 vendor-specific entity 初始化(内核日志:
  `Entity type for entity 6DoF Gaming Kit Par-CG012 was not initialized!`),
  直接 usbfs 访问缺少这一步,只有内核 uvcvideo 驱动能正确启动流。

## 后续可行路径

1. **换已验证设备(Fold7 SM-F9660)**:README/history 中有套件实测记录,
   Camera2 能识别套件外显,6DoF 位姿链路有基础。这是最低成本路径。
2. **在 CV10 runtime 里加 V4L2 帧源**:需要 native 层改动
   (JNI 读 `/dev/video3` + 从 HID 报告注入 metadata + 对齐逻辑),
   并要求 app 有 camera 组权限或 root。当前环境无 cmake/gradle/Eigen,
   native 重建链不完整。
3. **刷带外接 UVC 支持的 camera HAL**:刷机级,不可逆。

## 诊断工具

- `v4l2probe.c`:NDK clang 交叉编译,root 运行,枚举/设置格式/mmap 读帧。
  ```
  aarch64-linux-android21-clang -o v4l2probe v4l2probe.c
  adb push v4l2probe /data/local/tmp/
  adb shell su -c '/data/local/tmp/v4l2probe /dev/video3'
  ```
- `UvcProbe.java`:注入 CV10 app 的 USB UVC 协议诊断(需 apktool 重打包)。

## 已恢复现场

诊断结束后已恢复:uvcvideo 重新绑定 `/dev/video3` 恢复,CV10 恢复原版 APK,
ALVR 保持修复版(可用)。
