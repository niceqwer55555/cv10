# CV10 软件 PnP 链路 + 伪造数据自测

## 背景

原厂 `libVR6Dof.so` 的 AI 检测绑定华为 HiAI/Davinci NPU 栈，高通 855 Plus 上没有这套框架，
因此原厂手部位姿始终无效（`state=255`），SteamVR 手柄图标为灰色。AI 检测返回值本身并非
位姿硬门槛；真正门槛是 `GetHandPosValid()` + PnP 光斑 bbox。

本仓库在软件层补齐了一条**独立于 HiAI** 的 6DoF 求解链路：

```
TFLite 光斑检测 (Cv10KitBlobDetector)
        │ 2D 光斑像素
        ▼
软件 PnP 求解 (Cv10KitPnp)
        │ 若 LED 索引已知：直接 2D↔3D 对应 + LM 精修
        │ 若索引未知：RANSAC + 闭式 P3P 求初值 → 交替关联精修
        │ 有 IMU 朝向：采用 P2pWrot（IMU 旋转 + 视觉平移），消除共面环旋转退化
        ▼
手部位姿 → tracked → native 上报 → SteamVR
```

改进参考了华为 PC SteamVR 服务端驱动 `HandlerDLL.dll` 暴露的原厂管线类名
（`AIDetection`/`BlobDetection`/`PnpModule`/`P3pDetect`/`P2pWrot`/`PnpTrack`）：
纯 Java 版用闭式 P3P 复刻 `P3pDetect`，用 IMU 旋转+视觉平移复刻 `P2pWrot`。

关键点：套件标定里本来就有 **16 个 LED 的 3D 坐标**（`HandCalibration.ledPositions`）和相机
内参 `[fx,fy,cx,cy]`（`CameraCalibration.intrinsics`），配合 TFLite 光斑检测输出的 2D 像素，
足以纯软件解出刚体位姿，无需任何 NPU。

## 位姿来源优先级（`Cv10KitTrackingService.readHand`）

| 级别 | 来源 | 说明 |
|---|---|---|
| 1 | SDK 真值 | 原厂位姿有效时使用（真 6DoF） |
| 2 | 软件 PnP | SDK 失效时，由 LED 光斑几何解算真实平移 |
| 3 | 每手 IMU 朝向 | 光斑也不可用时，左右手各自从 HID 的 acc/gyro 积分出朝向（等价原厂 libctrl3dof），位置仍为头锚偏移；左右独立、跟手转，不需要相机/NPU/BLE |
| 4 | 头锚合成 grip | 前三级都不可用时，固定偏移+头显朝向，仅保证图标亮、按键可用 |

关键点：kit 的 USB-HID report 一次携带**左右两只手**各自的 acc/gyro（`Cv10KitReport.Hand`，
`HAND_STRIDE=0x24` 分段），所以左右朝向可以独立解算，不需要 BLE（BLE 的 CF20 报文里
根本没有左右位，是独立的 3DoF 链路）。原厂靠 kit 标定的 LED 布局/序列号分左右，
SDK pose 用 `'0'/'1'` 标记；我们直接用 HID report 的左右分段。

系统属性开关：

- `cv10.pnp_solver=0` — 关闭软件 PnP
- `cv10.hand_imu_orientation=0` — 关闭每手 IMU 朝向（退回固定头锚）
- `cv10.synthetic_grip=0` — 关闭头锚合成 grip

## 伪造数据闭环自测（无需真机）

两套 JVM 自测（无需真机、无 Android 依赖）：

```bash
cd <repo>
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
javac -d /tmp/pnp-test \
  "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitFakeBlobs.java" "$SRC/Cv10KitP3p.java" \
  tools/pnp-selftest/PnpSelfTest.java tools/pnp-selftest/P3pSelfTest.java
java -cp /tmp/pnp-test org.freedesktop.monado.openxr_runtime.P3pSelfTest   # 闭式 P3P
java -cp /tmp/pnp-test org.freedesktop.monado.openxr_runtime.PnpSelfTest   # 端到端

# 每手 IMU 朝向自测（无包依赖，可直接编译运行）
javac -d /tmp/handimu tools/pnp-selftest/HandImuSelfTest.java
java -cp /tmp/handimu HandImuSelfTest

# 端到端「伪造手柄数据 → runtime 识别 → ALVR binding」自测（复用真实 Cv10KitReport 解析器）
javac -d /tmp/recog \
  "$SRC/Cv10KitReport.java" tools/pnp-selftest/ControllerRecognitionSelfTest.java
java -cp /tmp/recog org.freedesktop.monado.openxr_runtime.ControllerRecognitionSelfTest

# 3DoF 回退 + 手机/CF20 绑定自测（通用 ALVR 的 Touch profile，无需真机）
javac -d /tmp/phone3dof \
  src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerActions.java \
  tools/pnp-selftest/Phone3DofBindingSelfTest.java
java -cp /tmp/phone3dof org.freedesktop.monado.openxr_runtime.Phone3DofBindingSelfTest

# 控制器组合 + 自动回退自测（4 种模式，含 native/Java 常量一致性，无需真机）
javac -d /tmp/combo \
  "$SRC/Cv10ControllerLayout.java" tools/pnp-selftest/ControllerCombinationSelfTest.java
java -cp /tmp/combo org.freedesktop.monado.openxr_runtime.ControllerCombinationSelfTest

# 双目立体 PnP 自测（Cv10KitStereoPnp，无 Android 依赖，可直接编译运行）
javac -d /tmp/stereo \
  "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitP3p.java" "$SRC/Cv10KitStereoPnp.java" \
  tools/pnp-selftest/StereoPnpSelfTest.java
java -cp /tmp/stereo org.freedesktop.monado.openxr_runtime.StereoPnpSelfTest

# 双目深度真机几何参数化测试（StereoDepthTestData，纯 JVM）
# 用实测 Tbc（~45° 相对旋转、0.12m 基线）合成双手，扫 距离×焦距差×像素噪声，
# 逐例对比「两目共用 k0」(旧 bug) vs 「各用各的内参」(修复)，验证修复无回归且焦距差越大收益越大。
javac -d /tmp/depthdata \
  "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitP3p.java" "$SRC/Cv10KitStereoPnp.java" \
  tools/pnp-selftest/StereoDepthTestData.java
java -cp /tmp/depthdata org.freedesktop.monado.openxr_runtime.StereoDepthTestData
# 结果：24 个可比场景 17 个修复更优、0 个回归；Z=0.70m 两版均 n/a 属真机视野约束。
# 详见 StereoDepthTestData.result.txt

# 真机采集数据立体深度验证（RealCaptureStereoTest，读 captures/6dof-20261206）
# 从 calibration.txt 读真机内参/相对位姿，检真机 Y8 帧对的 LED 光斑，用真实
# Cv10KitStereoPnp.triangulatePoint 对同一配对跑 双内参(修复) vs 单k0(旧bug)，
# 验证真机上修复深度稳定、且消除旧版 ~15cm 系统性偏差。
javac -d /tmp/realcap \
  "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitP3p.java" "$SRC/Cv10KitStereoPnp.java" \
  tools/pnp-selftest/RealCaptureStereoTest.java
java -cp /tmp/realcap org.freedesktop.monado.openxr_runtime.RealCaptureStereoTest \
  captures/6dof-20261206
# 真机结果：修复 0.612m 跨5帧零抖动；旧k0 0.746~0.771m（偏深~15cm且跳变）。3/3 PASS。
# 详见 RealCaptureStereoTest.result.txt

# rc.109 双目深度默认开启开关自测（StereoDepthToggleSelfTest，需 TrackingService + stub）
# rc.109 注释承诺"默认 on、=0 才关闭"，但 loadTunables 用 "1".equals(prop) 在属性未设置
# (真机常态) 时返回 false，被 maybeReloadTunables 每秒重载关掉 → 前后运动深度永不跟随。
# 本测试用反射断言：默认 true 且 loadTunables() 在无属性时保持 true。
# 编译命令见主文档；JVM 下 systemProperty 返回 "" 恰好模拟真机"未设置"场景。
# 结果：2/2 PASS（修复前 1/2，第二条 FAIL 复现 bug）。详见 StereoDepthToggleSelfTest.result.txt

# motion4 前后推拉深度跟随验证（Motion4DepthFollowTest，需 git lfs pull 真实帧）
# 用 rc.109 实际代码路径 solveGeometric(k0,k1) + 出厂 16-LED rig + 实测标定，
# 扫 motion4 的 534 对真机帧求深度轨迹，断言深度非锁死（跨度 > 0.15m）。
# 结果：238/534 帧解出，深度 0.157-0.853m（跨度 0.697m），3/3 PASS。
# 详见 Motion4DepthFollowTest.result.txt

# ALVR 扳机/抓取死区回归（KitAnalogSelfTest，读真机 HID + 反射真实 kitAnalog）
# 真机 HID 的 trigger/grip 原始 short 只有 0..4（×25 = 0..100），旧死区 100/500 把全部
# 有效值吃掉，trigger/squeeze 恒 0；而上游用 0x22 bit0(gripTouch，motion3/4 中 34-44%
# 时间为 1) 伪造扳机又导致常按。本测试断言：旧死区全 0、新死区有真实行程、握柄不误抓、
# gripTouch 常高不触发。
javac -d /tmp/kit \
  $(find /tmp/cv10-stub -name '*.java') \
  "$SRC/Cv10KitReport.java" "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitP3p.java" \
  "$SRC/Cv10KitCalibration.java" "$SRC/Cv10KitPosePredictor.java" "$SRC/Cv10KitArmModel.java" \
  "$SRC/Cv10KitVioFusion.java" "$SRC/Cv10KitHandClassifier.java" "$SRC/Cv10KitStereoPnp.java" \
  "$SRC/Cv10KitTrackingService.java" tools/pnp-selftest/KitAnalogSelfTest.java
java -cp /tmp/kit org.freedesktop.monado.openxr_runtime.KitAnalogSelfTest captures/6dof-20261206
# 结果：7/7 PASS（旧死区 0/234680 非零；新死区 517 非零/447 满；gripTouch 73450 样本 0 误触发）。
# 详见 KitAnalogSelfTest.result.txt
```

**真 6DoF 自测（True6DoFSelfTest）** 需要一套最小 Android stub 才能编译（因为要驱动真实的
`Cv10KitTrackingService.readHand()`）。stub 是通过反射注入数据的测试替身，不参与运行时。
编译单元 = 所有 stub + 真实 `Cv10KitReport/Pnp/P3p/Calibration/TrackingService` + 测试类。
直接用已生成的 class 运行：`java -cp <classes> org.freedesktop.monado.openxr_runtime.True6DoFSelfTest`。
20/20 断言覆盖：头部 SLAM 开关、每手 IMU 朝向独立、PnP 真实平移 + 每手 IMU 朝向 = 真 6DoF、
PnP 单独降级、全关 tracked=0。结果见 `True6DoFSelfTest.result.txt`。

**OpticalAssignmentSelfTest**（合成 LED 环像素 → 真实 `measureOpticalHands` / `readHand`）
不需要手机、相机、HID 或 OpenXR，直接验证真机反馈过的光学问题：

```powershell
powershell -ExecutionPolicy Bypass -File tools\pnp-selftest\run-optical-test.ps1 `
  -JavaHome D:\Tools\AndroidSDK\jdk17tmp\jdk
```

脚本用 Gradle 已编译的 app classes 作 classpath，单独重编改动过的
`Cv10KitTrackingService.java`，并注入 `android.util.Log` stub 后运行。22 断言覆盖：
Tbc 上轴符号（抬起手柄不能向下）、相机→世界垂直方向、图像下移→世界 Y 增加、
单环归属稳定（不再左右手互抢）、另一只手不被唤醒、无光学手在 90° 转头后位置不变、
静止 1 px 噪声不漂移（X/Y <2 cm、锁深 <1 cm）、双环按左右分配、
横向/纵向扫环跟随、稀疏 fix（0.23/0.13 m）不重播已锁定的深度。
结果见 `OpticalAssignmentSelfTest.result.txt`（**22/22 通过**）。

**VioFusionSelfTest**（双目四锚点新增，纯 JVM，无 Android 依赖）验证两个新模块：
```bash
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
javac -d /tmp/vio "$SRC/Cv10KitHandClassifier.java" "$SRC/Cv10KitVioFusion.java" \
  tools/pnp-selftest/VioFusionSelfTest.java
java -cp /tmp/vio org.freedesktop.monado.openxr_runtime.VioFusionSelfTest
```
- `Cv10KitHandClassifier`（AI 视觉左右分类）：用左右 LED rig 的重投影残差比 + 屏幕位置先验
  算 P(right)，可注入真实 TFLite 模型；验证 rig 判定、位置兜底、少光斑 UNKNOWN、阈值/注入模型、
  split 分流。
- `Cv10KitVioFusion`（6 状态 ESKF）：验证静止/移动光学位姿收敛、纯 IMU 航位推算
  （x=½at²、v=at）、低质量光学更新只轻推、NaN 输入拒绝且状态不被污染、跳钟忽略、reset。
- **25/25 通过**，结果见下方与 full-stack 文档。

**TrackingLatencySelfTest**（诊断，不是回归测试）量化"手柄空间平移慢"的成因，并验证
A/B/C 修复。用真实 `Cv10KitVioFusion`，按运行节奏驱动（光学 15fps/66ms、IMU 125Hz/8ms），
手以 0.5 m/s 恒速移动，测发布位置相对真值的滞后：
```bash
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
javac -d /tmp/vio "$SRC/Cv10KitHandClassifier.java" "$SRC/Cv10KitVioFusion.java" \
  tools/pnp-selftest/TrackingLatencySelfTest.java
java -cp /tmp/vio org.freedesktop.monado.openxr_runtime.TrackingLatencySelfTest
```
- A：jump guard 从 `jump<0.15 才 update` 改为 clamp 限幅吸收（不丢弃大跳变）；
  B：`measNoiseBase` 0.02→0.006（更强光学拉力）；
  C：连续光学 fix 的有限差分速度注入 VIO 速度状态，且在速度新鲜时跳过 ZUPT。
- 结果（avg/max 滞后）：原始 0.318/0.843 m → 仅 A 0.132/0.186 → A+B 0.106/0.137 →
  A+B+C ≈0.000/0.000 m；**6/6 根因断言通过**。VioFusionSelfTest 回归 25/25 不破。

**RingRecognitionDiag**（诊断，需 Android stub + 真实 BlobDetector）在真机 motion3/motion4
LED 帧上驱动真实 `detectSpots`→`findEllipseRings`/`findSpotRings`，统计圆环识别率。编译
需排除 stub 版 BlobDetector、用真实版，并附 TFLite/AssetManager stub（详见 result 文件注释）。
- 结论：单目 ring fit 对手朝向极敏感（face-on 的 motion3 圆 RANSAC 48/72 帧成；推拉的
  motion4 仅 7/89），被图像边缘裁切/edge-on 是主因；双目 LED 视差几何 `solveGeometric`
  才是 motion4 深度的主力（238/534 帧）。详见 `RingRecognitionDiag.result.txt`。

**圆环识别修复（本轮）**：拒因诊断（`RingRejectDiag`）显示问题不在后级阈值（ab/gap/z/center
全 0），而在两个几何层：
1. `fitEllipseOnce` 用原始像素坐标、把 x² 系数钉为 1，edge-on 环（长轴近竖直）时 x 二阶矩
   坍缩 → `den=4C−B²≤0` 误判"非椭圆"（motion4 48/123 组），且固定 5px rms 门槛过严。
   **修复**：先在零均值/单位半径的归一化坐标里做圆锥拟合再反归一化，各向同性不再有奇异朝向；
   rms 门槛改尺度自适应 `max(4, 0.12a)`。
2. `bestCircle` 三点定圆 RANSAC 对 5–7 点裁切短弧召回极低（motion4 452/501 帧找不到圆），
   cam_1900 的 6 点明明能拟合成 r=67/rms=4.8/弧216° 的有效环却被漏掉。
   **修复**：RANSAC 全失败时追加 Kasa 代数最小二乘圆兜底（一次用上全部点），放宽 inlier/
   rms 门槛，4 点弱拟合要求弧≥140° 防误检。

- 效果：motion4 圆 RANSAC 识别 7→10 帧，cam_1900/1905 等裁切弧恢复出合理深度（0.16–0.17 m）；
  face-on 场景 48/72 不退化。全套回归绿：StereoDepth 2/2、KitAnalog 7/7、
  CameraDrift/True6DoF/CameraAcquire 各 4/4。**3/3 真机断言自测**通过。
- `RingRecognitionFixSelfTest`（断言，需 stub + 真实 BlobDetector）固化上述三帧，防止回退。

**OpticalDriftSelfTest**（摄像头介入漂移修复，纯 JVM，无 Android 依赖）用物理仿真复现并
验证修复：世界静止手柄 + 头偏航 + SLAM 位置漂移下，旧 `pnpToHmd`（当前姿态 + SLAM 位置）
2.4 s 漂 71.7 cm；新 `Cv10KitOpticalAnchor`（曝光时刻姿态、不加头位置）零漂移。
```bash
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
javac -d /tmp/optdrift "$SRC/Cv10KitOpticalAnchor.java" \
  tools/pnp-selftest/OpticalDriftSelfTest.java
java -cp /tmp/optdrift org.freedesktop.monado.openxr_runtime.OpticalDriftSelfTest
```
- 覆盖：旧路径漂移复现、曝光锚定零漂移、真实手动跟随、光学位移瞬移拒绝、深度重映射边界、reset。
- **8/8 通过**。

**CameraDriftEndToEndSelfTest**（真 6DoF 端到端，反射驱动真实 `readHand()`，需 stub）验证默认
真 6DoF 配置既抗漂移又跟随真实手移动，并对比头锁 fallback：
```bash
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
STUB=( $(find /tmp/cv10-stub -name '*.java' | sort) )
CORE=( "$SRC/Cv10KitReport.java" "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitP3p.java" \
  "$SRC/Cv10KitCalibration.java" "$SRC/Cv10KitPosePredictor.java" "$SRC/Cv10KitArmModel.java" \
  "$SRC/Cv10KitVioFusion.java" "$SRC/Cv10KitHandClassifier.java" "$SRC/Cv10KitStereoPnp.java" \
  "$SRC/Cv10KitOpticalAnchor.java" "$SRC/Cv10KitTrackingService.java" )
javac -d /tmp/e2e "${STUB[@]}" "${CORE[@]}" tools/pnp-selftest/CameraDriftEndToEndSelfTest.java
java -cp /tmp/e2e org.freedesktop.monado.openxr_runtime.CameraDriftEndToEndSelfTest
```
- 覆盖：真6DoF 静止手无视 0.6m 伪光学漂移、真实 +0.30m 手位移跟随、90° 转头手不动、
  头锁模式下转头带动手（对比组）。
- **4/4 通过**（T1–T4）。stub 目录由主文档的 Android stub 步骤生成。

**True6DoFSourceTest**（源头级真 6DoF，反射驱动真实 `fuseHandOptical()`，需 stub）补上端到端
测试的直接注入盲点——从 PnP 观测出发验证相机链路本身确实编码了真 6DoF：
```bash
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
STUB=( $(find /tmp/cv10-stub -name '*.java' | sort) )
CORE=( "$SRC/Cv10KitReport.java" "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitP3p.java" \
  "$SRC/Cv10KitCalibration.java" "$SRC/Cv10KitPosePredictor.java" "$SRC/Cv10KitArmModel.java" \
  "$SRC/Cv10KitVioFusion.java" "$SRC/Cv10KitHandClassifier.java" "$SRC/Cv10KitStereoPnp.java" \
  "$SRC/Cv10KitOpticalAnchor.java" "$SRC/Cv10KitTrackingService.java" )
javac -d /tmp/src6dof "${STUB[@]}" "${CORE[@]}" tools/pnp-selftest/True6DoFSourceTest.java
java -cp /tmp/src6dof org.freedesktop.monado.openxr_runtime.True6DoFSourceTest
```
- 覆盖：T1 相机系手位移被编码成世界 6DoF 位移（+0.25m 输入 → 0.226m 输出，非头锁）、
  T2 3m SLAM 头位置漂移不进入位姿（0.0000m）、T3 位姿随曝光头四元数旋转（90° yaw）。
- **4/4 通过**。与 `CameraDriftEndToEndSelfTest` 合起来构成"源头→发布"的完整真 6DoF 证据链。

**CameraAcquireDriftSelfTest**（摄像头介入时序，反射驱动真实 `readHand()` + `fuseHandOptical()`，需 stub）
复现原始 bug 报告"先无摄像头，把手柄放入摄像头后漂移"：
```bash
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
STUB=( $(find /tmp/cv10-stub -name '*.java' | sort) )
CORE=( "$SRC/Cv10KitReport.java" "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitP3p.java" \
  "$SRC/Cv10KitCalibration.java" "$SRC/Cv10KitPosePredictor.java" "$SRC/Cv10KitArmModel.java" \
  "$SRC/Cv10KitVioFusion.java" "$SRC/Cv10KitHandClassifier.java" "$SRC/Cv10KitStereoPnp.java" \
  "$SRC/Cv10KitOpticalAnchor.java" "$SRC/Cv10KitTrackingService.java" )
javac -d /tmp/acq "${STUB[@]}" "${CORE[@]}" tools/pnp-selftest/CameraAcquireDriftSelfTest.java
java -cp /tmp/acq org.freedesktop.monado.openxr_runtime.CameraAcquireDriftSelfTest
```
- 覆盖四阶段：A 无摄像头（头锁 Y=1.38）→ B 手柄进入摄像头，平滑收敛到光学位姿 Y≈-0.21
  （单帧最大位移 0.043m，无瞬移）→ C 手柄静止于视野内、SLAM 头位置漂移 2.4m，位姿漂移
  **0.0000m** → D 手部真实平移 +0.25m 被跟随 0.236m（仍是真 6DoF）。
- **4/4 通过**。注意：测试每帧调用 `vio.predict()` 模拟运行期 `updateHand()` 的高频 IMU 路径——
  否则卡尔曼 P 矩阵会收缩到 0、增益归零、滤波器冻结，手移动无法跟随（这是仿真正确性要求，非产品 bug）。

**GyroDeadbandSelfTest**（手柄漂移修复，纯 JVM，无 Android 依赖）验证原厂
`VrPoseState::predictPose` 抗漂移外推：
```bash
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
javac -d /tmp/gyro "$SRC/Cv10KitPosePredictor.java" tools/pnp-selftest/GyroDeadbandSelfTest.java
java -cp /tmp/gyro org.freedesktop.monado.openxr_runtime.GyroDeadbandSelfTest
```
- `Cv10KitPosePredictor`：预计转角 ≤0.004 rad 保持原姿态（原厂实测死区），角度封顶 0.35 rad
  （按速率缩短外推窗口），NaN/跳钟/零范数全部安全保持。
- 验证静止残余偏置 300 帧零漂移（真机 bug 复现→修复）、真实转动不衰减、死区边界无跳变、
  快转封顶、3D 旋转轴与异常输入鲁棒——**18/18 通过**。

**HandImuSelfTest** 验证左右手朝向独立：给左右各 1 秒不同角速度（左手绕 Y、右手绕 X），
检查两手四元数明显不同、全程单位范数、reset 恢复单位四元数——**4/4 通过**。

**P3pSelfTest**（闭式解，三组点 + 噪声射线）2/2 通过：无噪声角/平移误差 0；0.3px 噪声随机三点 10/12 收敛。

**PnpSelfTest** 用已知真值位姿把 3D LED 投影成 2D 光斑，加噪声、随机丢弃 25%、打乱顺序，分别验证两条路径：

| 路径 | 用例 | 结果 |
|---|---|---|
| 已知 LED 索引（SDK 现实路径） | 无噪声 | rms 0.012px, 17/17, 0.11°, 0mm |
| 已知 LED 索引 | 噪声+25%遮挡+错误种子 | 0.914px, 8/8, 0.86°, 0.3mm |
| 已知 LED 索引 | 8 组随机位姿 | 8/8 收敛，最差 3.06°/3.6mm |
| 自动关联（RANSAC-P3P，无索引） | 无噪声 | 0.004px, 17/17, 2.5°, 0mm |
| 自动关联 | 噪声+25%遮挡，6 组 | 5/6 收敛，最差 3.4°/46mm |

> 说明：LED 是近似共面的环形阵列，绕法线旋转与深度尺度从 2D 弱可观。运行时用手部/头显 IMU
> 朝向锁定旋转、只由视觉定平移（P2pWrot），自测中"IMU 朝向带几度噪声"一项模拟该情形。
> 自动关联是 SDK 不提供 LED 索引时的兜底；正常硬件走已知索引路径（精度最高）。
> 相机坐标系到 HMD 坐标系的安装外参需用真机标定一次（`pnpToHmd` 目前用近似轴映射）。

## 伪造数据端到端识别自测（ControllerRecognitionSelfTest）

回答一个具体问题：**伪造一份 kit HID 数据，左右 6DoF 手柄能否一路被识别到 ALVR？**
识别是四道串联关卡，全部通过 ALVR/SteamVR 才会画出可使用的手柄；任一关断了手柄就灰掉。
自测用逐字节构造的合法 kit report（`0x30=0x20`、左手记录 `0x31`、右手 `0x31+0x24`，
各 `0x23` 字节小端）喂给**真实的 `Cv10KitReport` 解析器**（同包一起编译），再镜像 Java
回退与 native 判定谓词，最后静态核对 binding 接线。逐层输出 PASS/FAIL：

| 关卡 | 判定点 | 伪造数据下的结果 |
|---|---|---|
| G1 prober | 6DoF 头 → 左右两个 `XRT_DEVICE_SIMPLE_CONTROLLER` | PASS |
| G2 Java | 真实解析器接收伪造左右手报告；左右按 `0x24` 步进不串位；trigger/buttons/deviceNs 保留 | PASS |
| G2 Java | 无 SDK、无相机时 `HAND_IMU`（及兜底 `SYNTHETIC`）仍输出 `out[4]=tracked=1`，左右朝向独立 | PASS |
| G3 native | `values[4]!=0 && fresh` → `POSITION_TRACKED_BIT`，grip/aim active | PASS |
| G4 OpenXR | simple controller 纳入 oculus/touch binding，ALVR 拿到已解析的 grip/aim | PASS |

**实测 21/21 全通过**，结论：伪造数据下运行时与 ALVR 两条识别链均打通。
两侧手柄用不同角速度伪造，验证左右朝向相互独立（不是同一份数据复制）。
> 注意：这是用逐字节伪造 HID 输入对「识别链」的验证；最终真机 SteamVR/ALVR 图标显示仍需在
> 真头显上做一次确认。此自测只证明代码路径与判定条件成立，不替代真机光学位姿精度验证。

## 涉及文件

- `ControllerRecognitionSelfTest.java` — 伪造 kit HID → 四关识别链端到端自测（21 断言）
- `True6DoFSelfTest.java` — 反射驱动真实 `readHand()`，验证头部 SLAM 解耦 + PnP 真平移 + 每手 IMU 朝向组合成真 6DoF（20 断言）
- `Cv10KitStereoPnp.java`（源码在 `src/.../openxr_runtime/`）— 双目立体 PnP：视差预测配对 + 三角测量真实深度 + IMU 锚定旋转
- `StereoPnpSelfTest.java` — 合成双目帧验证：基线/配对/三角测量/平移精度/抗噪（14 断言，0.3px 噪声平移误差 1.4mm）
- `Cv10KitP3p.java` — 纯 Java 闭式 P3P 求解器（四次方程 + Durand–Kerner + 三点定向）
- `Cv10KitPnp.java` — 纯 Java PnP 求解器（RANSAC-P3P 初值 + LM/Huber + IMU P2pWrot）
- `Cv10KitFakeBlobs.java` — 伪造数据生成器（投影/噪声/遮挡/打乱）
- `Cv10KitTrackingService.java` — 四级位姿回退接入（含每手 IMU 朝向 `RigOrientation`、世界系线加速度、VIO 融合接入、视觉分类交叉校验）
- `Cv10KitHandClassifier.java`（源码在 `src/.../openxr_runtime/`）— AI 光斑视觉左右分类：rig 残差比 + 位置先验，可注入 TFLite 模型，与 HID 分段交叉校验
- `Cv10KitVioFusion.java`（源码在 `src/.../openxr_runtime/`）— 轻量 VIO：IMU 世界系加速度预测 + 光学位姿按质量校正的 6 状态 ESKF
- `Cv10KitPosePredictor.java`（源码在 `src/.../openxr_runtime/`）— 原厂 predictPose 抗漂移外推：0.004 rad 静止死区 + 角度封顶，防手柄静止朝向漂移
- `Cv10KitOpticalAnchor.java`（源码在 `src/.../openxr_runtime/`）— 摄像头介入漂移修复：用曝光时刻头姿态旋相机系点、不加 SLAM 头位置，首帧锁 zero
- `VioFusionSelfTest.java` — 视觉分类 + VIO 融合 JVM 自测（25 断言）
- `TrackingLatencySelfTest.java` — 平移慢诊断：A/B/C 修复前后滞后对比（6 断言）
- `RingRecognitionDiag.java` — 真机 LED 帧圆环识别率诊断（反射驱动真实识别链）
- `RingRejectDiag.java` — 逐 gate 拒因诊断（定位到 den_nonellipse / rms 为主因）
- `RingRecognitionFixSelfTest.java` — 圆环识别修复真机断言自测（3 断言，裁切弧恢复+无退化）
- `OpticalDriftSelfTest.java` — 摄像头介入漂移 JVM 自测（8 断言，物理仿真 71.7 cm→0）
- `GyroDeadbandSelfTest.java` — 抗漂移外推 JVM 自测（18 断言，含 300 帧零漂移复现）
- `PnpSelfTest.java` / `P3pSelfTest.java` / `HandImuSelfTest.java` — JVM 可运行自测
