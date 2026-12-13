# CV10 Parallax 双目 6DoF 移植说明

把 [6dof-hw](https://github.com/niceqwer55555/6dof-hw) 在 Lenovo Y700 + CV10 原厂定位模组上验证过的视差 6DoF 算法移植进本仓库的 Monado OpenXR runtime。目标：让头显在真机上输出真实平移（原厂 `Cv10KitSlam.readPose()` 在该组合上恒返回 -1，导致头显固定在地面原点），并保留手柄的 IMU/光学定位与输入。

## 移植内容

### Java 算法层（新增 13 个类）
- 头显视觉里程计：`StereoOdometry`（SIFT/CLAHE/RANSAC/PnP/关键帧）、`GyroPose`、`GyroTrace`、`ParallaxRuntimePose`、`PlaneCalibration`、`ParallaxVisualProbe`
- 手柄：`StereoHands`（LED 灯环双目三角化）、`OpticalHands`（最新帧滤波）、`HandPointer`（独立的stick回正 IMU 指向）、`HandHeight`
- 采集/组帧：`LocatorVideo`（USB Bulk UVC 长/短曝光双目流）、`FrameAssembly`

### 接入层（修改）
- `build.gradle`：新增 `org.opencv:opencv:4.12.0` 依赖（算法使用 OpenCV 的 SIFT/CLAHE/PnP）
- `Cv10KitReport`：新增 `trackingFrame()`（导航元数据帧标记的长曝光帧）
- `Cv10KitHandParameters`：全零 LED 位置回退到出厂模板（Y700 实机 EEPROM 的 16 颗 LED 全零）
- `Cv10KitTrackingService`：
  - `readPose()` 优先消费 `ParallaxRuntimePose`（视差 SLAM），无 parallax 时回退原厂链路
  - `runParallax()` 独立分支：独占定位器 USB UVC + HID，跑 `ParallaxVisualProbe.runRuntime`
  - `readHand()` 在 parallax 模式下用 `HandPointer` 朝向 + `OpticalHands` 灯环位置；沿用 cv10 现有 16-float native 布局
  - `fallbackEyeHeight()` / `kitConnected()` / `handsRequested()` 适配 parallax
  - 开关：`debug.cv10.parallax=0` 可关闭（默认开启）
- `Cv10KitActivity`：新增「启用 Parallax 双目 6DoF」两个入口（3DoF 手柄指向 / 双手柄光学实验）与手柄高度校准面板
- native `cv10_device.c/.h`：手工应用 Y700 的 head-fallback 补丁——视觉参考短暂丢失时保留最后光学位置并用 IMU 旋转对齐，避免头显掉到原点导致世界"下沉/绿屏"

### 未移植（有意为之）
- **native hand-inputs 补丁的 20-float 手柄布局**：cv10 已深度演进出更完整的 16-float 输入链路（扳机/握把/摇杆/触摸 + 磁力计/VIO/光学融合）。直接替换会破坏既有修复，因此 parallax 手柄输出映射到现有布局，不改 native controller。
- `ParallaxHeadProbe` / `ParallaxHandCapture` 等探针 UI：属于独立调试 App，不影响 runtime。
- `Cv10KitCalibration/SlamParameters` 的 undistortionMode：cv10 版本更稳健（超时/重试、双枚举值），保留原样。

## 验证

- 算法层用 OpenCV 4.12 `classes.jar` + Android stub 编译通过（62 class）
- 接入层 + runtime 全目录编译通过（180 class，0 error），并修复了一处 `systemProperty` 两参数调用错误
- 复用 6dof-hw 的 4 个算法自测全部通过（数据与 Y700 记录一致）：
  - `HeadStabilityTest`: 61 moving head poses passed
  - `OpticalHandsTest`: 30 Hz hold RMS 0.727→0.519 mm, ramp lag 3.629 mm
  - `HandPointerTest`: Both checks passed
  - `PlaneCalibrationTest`: passed
- native 改动所用符号（`math_quat_rotate*`、`m_relation_history_*`）均已确认存在

## 真机使用

1. 在「Huawei 6DoF Kit」套件页点击「启用 Parallax 双目 6DoF（头显 + 手柄指向）」，允许相机/USB 权限
2. 面向明亮、有纹理的静态场景，等待建立双目参考（约 15 个关键帧）
3. 手柄水平前指，按住摇杆约 1 秒回正；扣扳机选择
4. 手柄偏高/偏低时用「手柄高度校准」微调；双手柄光学实验模式需灯环同时入镜且相距约 15 cm

注意：视差头显位姿依赖定位器的长曝光双目流与出厂标定，参考失效时会进入 head-fallback（保留最后位置、撤掉位置跟踪标志）。这是纯软件方案，不依赖原厂 `libarvr_slam.so` 或 NPU。

## CI 构建修复记录

- 首次推送（commit `5ec1ab8`，run 49074211555）`build-android` 失败：
  `[CXX1212] User is using a static STL but library requires a shared STL [//OpenCV/opencv_java4]`。
  原因：OpenCV 4.12 AAR 的 Prefab CMake 目标 `opencv_java4` 使用共享 C++ 运行时，而项目默认 `c++_static`。
- 修复：`scripts/build-all.sh` 的 Gradle 公共参数增加 `-PsharedStl=true`，切到 `c++_shared`。该开关为项目预留，用于"消费暴露 C++ 接口的库"的场景；原厂 `libarvr_slam.so` 本就依赖 `libc++_shared.so`（已在打包资产清单中），故共享 STL 与原厂库一致。
- 第二次构建（run 49075491870）STL 错误消失，但暴露 `t_frame_cv_mat_wrapper.hpp: fatal error: 'opencv2/opencv.hpp' file not found`。原因：AAR 的 Prefab 让 `find_package(OpenCV CONFIG)` 成功，`XRT_HAVE_OPENCV` 被自动置 ON，触发 native `aux_tracking` 编译 OpenCV C++ 包装，但头文件路径未传入。
- 修复：`build.gradle` 的 CMake 公共参数显式加 `-DXRT_HAVE_OPENCV=OFF`。视差算法只用 OpenCV 的 Java API，native 层保持无 OpenCV，等同加依赖前的状态。

## 手柄漂移修复（第二版）

首版视差移植保留了 cv10 手柄链路，只把 `HandPointer` 的相对朝向写进 `out[0..3]`，真机反馈手柄依然漂移、朝向不准。根因：6dof-hw 的手柄防漂移是 **Java + native 协同**，首版跳过了 native hand-inputs 补丁，导致：

- `HandPointer` 输出的是相对"回正中性帧"的朝向，没有叠加头显水平航向 `pointer_heading`。相对四元数被直接当世界朝向 → 手柄朝向随机、头显转身时手柄不跟随。
- 没有 native 侧的 shoulder/reach 握持点估算，位置仍靠旧 arm model。
- 摇杆回正的 epoch 没有传给 native，native 不知道何时重新捕获头显航向。

本次补全（对照 6dof-hw `monado-cv10-hand-inputs.patch` 手工适配到 cv10 深度演进版）：

- `Cv10KitTrackingService.readHand()` parallax 分支输出标准 type-2 布局：`out[4]=2`、`out[7]=epoch`、`out[8]=世界竖直高度修正`、`out[17..19]=相机系灯环位置`，`poseTimestamp[1]=灯环曝光时刻`。
- `cv10_controller.c`：`CV10_KIT_REPORT_FLOATS` 16→20；新增 `kit_pointer/capture_heading/pointer_heading/ring_*` 字段；识别 `values[4]==2` 为 pointer 模式并撤销位置有效位；新增 `kit_ring_sample()`（轮询线程只存相机系观测）、`resolve_ring_locked()`（查询线程按曝光时刻头显位姿转世界）、`place_kit_pointer()`（回正时捕获头显航向，叠加相对朝向，按肩宽/伸臂估算腕点，融合光学灯环并做高度修正）。
- `cv10_kit_controller_create()` 接收 head 指针（`create` 内部仍传 NULL 以保留 kit 布局，事后补设 `d->head`）；prober 传入头显设备。
- 保留 cv10 现有 16 位输入绑定之外的 Touch 扩展（`kit_inputs`）、组件偏移和原厂光学模式，仅新增 pointer 类型分支。

手柄指向现在随头显航向锚定，摇杆回正即重新对齐真实朝向；长时间 IMU 航向漂移通过再次回正消除（与 6dof-hw 一致的交互）。
