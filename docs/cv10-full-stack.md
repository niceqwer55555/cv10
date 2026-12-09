---
title: CV10 全栈工作链（硬件 → 内核 → Native → Java → OpenXR → ALVR/SteamVR）
doc_type: architecture / full-stack-map
audience: AI-agent + human maintainer
updated: 2026-12-03
repo: niceqwer55555/cv10
head_commit: 429106e
device: Galaxy Z Fold7 (Android 15+) + HUAWEI VR Glass CV10
runtime: Monado CV10 (out-of-process, org.freedesktop.monado.openxr_runtime)
related_docs:
  - controller/kit-6dof-protocol.md      # 6DoF 套件硬件协议（逆向原始字节）
  - controller/cf20-protocol.md          # CF20 BLE 3DoF 手柄协议
  - docs/cv10-6dof-hand-fix.md           # 手柄"灰/认不到"修复说明
  - docs/cv10-ai-model-analysis.md       # 原厂 NPU 光斑模型结构
  - tools/pnp-selftest/README.md         # 伪造数据端到端自测
  - docs/cv10-stereo-verification.md     # 双目攻坚：立体 PnP + 抓帧 + 头部 SLAM 真机验证
keywords: [6DoF, 3DoF, HID, V4L2, Y8, stereo, disparity, baseline, SLAM, PnP, P3P, RANSAC, IMU, Mahony, TFLite, HiAI, OpenXR, interaction-profile, binding, ALVR, SteamVR, tracked]
---

# CV10 全栈工作链

> **给 AI 的速读**：本项目在 Galaxy Z Fold7 上用 Monado OpenXR runtime 驱动 HUAWEI VR Glass CV10。
> 全栈分 6 层。核心设计是**双模式自动回退**：有定位套件（kit）走 6DoF（左右独立手柄），
> 无 kit / 无权限 / 探测失败自动回退到手机 + CF20 3DoF。手柄能否在 SteamVR/ALVR 点亮，
> 由一条**四关卡串联识别链**决定，任一环断开图标就灰。本文逐层给出数据、代码位置与判定点。

## 0. 速查索引（AI 先读这里）

| 我想知道… | 跳到 |
|---|---|
| 有哪些物理设备、USB VID/PID、走什么总线 | §1 硬件层 |
| HID/Camera 原始字节格式、四元数从哪来 | §1.3 / §1.4 |
| Android 侧谁读 HID、谁读相机、谁做 SLAM | §2 HAL/服务层 |
| Java 四级位姿回退、每手 IMU 积分 | §3.4 / §3.5 |
| native 如何轮询 Java、何时置 tracked | §4.2 / §4.3 |
| 为什么 ALVR 认不到手柄、binding 怎么修 | §5.2 |
| 手柄图标灰的三处断点 | §6 识别链 |
| 默认 6DoF / 回退 3DoF 的代码证据 | §4.1 / §6.1 |
| 系统属性开关、logcat 标签 | §7 开关表 / §8 日志 |
| 构建与 Release 流程 | §9 构建链 |

---

## 1. 硬件层（Hardware）

### 1.1 设备清单与总线拓扑

| 设备 | 总线 / 接口 | 标识 | 提供数据 | 用途 |
|---|---|---|---|---|
| CV10 眼镜（头显） | USB-C 显示 + USB HID | VID `0x12d1` PID `0x107e` | 头显 IMU（3DoF 旋转）、显示（3200×1600@90Hz） | 3DoF 头 / 显示 |
| 定位套件 kit（locator） | USB HID | VID `0x12d1` PID `0x3a09`（十进制 4817:14857） | 头显 IMU + 左右手各一份 IMU/按键 + 校准 | 6DoF 追踪源 |
| 定位器双目相机 | USB / Camera2（外接 Y8） | 1280×481 Y8 `0x20203859` | 双目灰度 640×480×2 | 视觉 SLAM / 光斑 |
| CF20 手柄 | BLE GATT | 私有服务 `622f5b2a-…0258` | 20B 报告：四元数+IMU+按键 | 3DoF 手柄 |
| 手机触摸/按键 | Android 输入 | — | 触摸分区、音量/电源键 | 3DoF「手机手柄」 |
| NPU（麒麟 990 HiAI/Davinci） | vendor HAL | libhiai*.so | 光斑检测 .om 推理 | 原厂手柄视觉 |

**关键事实**：CV10 眼镜 IMU 是 `12d1:107e`，定位套件是 `12d1:3a09`，两者是不同 USB 设备。
kit 用 HID 接口 2 的中断 IN 读 128 字节报告。原厂 Android 走 `/dev/hwvr3`，PC 助手走 HID `ReadFile`。

### 1.2 两条独立手柄链路（务必区分）

```
链路 A —— 6DoF 套件（kit，USB HID 12d1:3a09）
  定位器双目 Y8 + 头/左/右三份 HID IMU + 逐机校准
   → 原厂 libarvr_slam.so（头） + libVR6Dof.so（双手，HiAI NPU）
   → 左右手 6DoF 位姿。一次 HID 报告含左右两只手（0x24 字节分段）

链路 B —— CF20 蓝牙手柄（BLE GATT）+ 手机手柄（Android 输入）
  CF20 20B BLE 报告（含四元数 x,y,z,w）+ 手机触摸
   → 3DoF 朝向 + 手臂模型/固定位置的模拟平移
```

> **易错点**：BLE CF20 的四元数**无左右字段**，不能用来区分 kit 的左右手柄。
> kit 的左右区分靠 HID 报告内的 `0x24` 字节分段（左手 `0x31`、右手 `0x55`），
> 原厂 SDK 用手柄索引 1/2 和 pose 里的 ASCII `'0'/'1'` 标记。

### 1.3 kit HID 128B 报告格式（逆向证据）

- 头报告：`[0x14]=0`、`[0x1b]=1`；`0x0c–0x13` 大端纳秒时间；加速度 `0x15/17/19`（×0.000244×9.8）、角速度 `0x1c/1e/20`（×0.07×π/180）。
- 手报告：`[0x30]=0x20` 确认；左手从 `0x31`、右手从 `0x55`，各 0x23 字节有效负载（ stride `0x24`）：

| 相对偏移 | 格式 | 内容 |
|---|---|---|
| 0x00 | u8 位域 | bit5 确认 / bit4 返回 / bit1 Home / bit3 摇杆按下 |
| 0x01 | u32 大端 | 手柄计时（×倍率→秒） |
| 0x05/07/09 | s16×3 | 加速度 ×0.0047884039 |
| 0x0b/0d/0f | s16×3 | 角速度 ×0.0021305280 |
| 0x11/13/15 | u16×3 | 疑似磁传感器 |
| 0x17 | u8 | 计时倍率 |
| 0x18 | u8 | 电量 |
| 0x19/1b | s16×2 | 扳机/握持 ×25 |
| 0x1d/1f | s16×2 | 摇杆 `X=(raw+1499)/3046`，`Y=1-(raw+1642)/3035` |
| 0x21/0x22 | u8 位域 | 触摸位 |

- 校准查询：64B 请求 `02 <选择器> 80 00 <协议> <命令> <序号>`，选择器 0/1/2 = 定位器/左手 `83`/右手 `82`。

### 1.4 相机与 CF20 报告

- 相机：Camera2 选 1280×481 Y8，拆成两路 640×480；末行内嵌 `u64 LE 设备ns / u32 帧号 / u16 曝光 / u8 A帧标志`。
- CF20 输入 20B：偏移0 按键位域；1–8 四组 s16 = x,y,w,z（`/32767`，y/w 取负）；9–14 加速度/角速度；15–16 触摸；17 电量。固件 ≥4.0.5 用 bit0 报校准完成。

### 1.5 位姿数学（原厂，供对照）

- 头 SLAM 结果：`0x10` 三个 f32 位置 xyz，`0x1c` 四元数 wxyz→xyzw；`TransSlamCoord2Hmd` 右乘对齐四元数 `(0.211309,0.211309,0.0468461,0.953154)`，减偏移 `(-0.059,-0.029,0.018)`，轴重排 `(x,z,-y)` 再绕 X +90°。
- 手部接口 `libVR6Dof.so`：输入 `fmt:yuv + imu@helmet + imu@controller + pose@slam`，输出 `fmt:pose@org:vr6dof`；`imu@controller` 载荷 `0x01` 是左右标记（ASCII '0'/'1'）。状态 255 = 无有效位姿（非 NPU 主机常见）。
- 光斑检测 `BlobDetection::DetectBlobs` + `P3PSolver::CalcPose`，模型 `SDmmm1_fp16_480_640.om`（YOLO-tiny 风格双尺度 FPN，见 §3.6）。

---

## 2. Android HAL / 服务层

| 组件 | 类 / 文件 | 职责 |
|---|---|
| HID 读取 | `Cv10KitHid.java` + `cv10_kit_hid.cpp` | USB Host 打开 `12d1:3a09`，中断 IN 读 128B 报告 |
| 相机采集 | `Cv10KitCamera.java`（Camera2）/ `Cv10KitV4l2.java` + `cv10_kit_v4l2.cpp` | 外接 Y8 双目帧，回调 `Frames.onImage/onFrame` |
| 头 SLAM 桥 | `Cv10KitSlam.java` + `cv10_kit_slam.cpp` | `nativeOpen/nativeImu/nativeStereo/nativePose` → `libarvr_slam.so` |
| 手部 SDK 桥 | `Cv10KitHands.java` | `nativePoses/nativeImu/nativeStereo` → `libVR6Dof.so` + HiAI |
| 校准解析 | `Cv10KitCalibration.java` / `Cv10KitSlamParameters` / `Cv10KitHandParameters` | 解 2112B SLAM 参数、7224B 手部配置 |
| 报告解析 | `Cv10KitReport.java` | 纯 Java 解析 HID 头/手/立体帧、手部位姿 `handPose()` |
| **追踪总控** | `Cv10KitTrackingService.java` | 前台服务：读 HID+Y8 → 喂 SLAM/SDK → 四级回退 → 暴露静态 JNI 方法 |
| 探测/入口 | `Cv10HomeActivity.kt` | 申请 USB/相机权限，`sixDofCapable()` 触发自启动 |

**时序要点**（worker 主循环，`Cv10KitTrackingService.java:628-725`）：
1. `hid.read(50ms)` → `Cv10KitReport.head()` 头 IMU；`updateHand()` 左右手（含每手 IMU 积分）。
2. 估算 kit 设备时钟 → Android 单调时钟偏移 `offset`，用样本间隔限增长。
3. `stereo` 双目帧到达后按设备时间对齐；`slam.push(frame)`，必要时 `blobDetector.detect()` + `Cv10KitPnp` 软件 PnP。
4. 手部 SDK 每帧需要头位姿：优先 SLAM pose，否则用 `Cv10KitHands.headPose(deviceNs, rig.x…)` 兜底，避免 `nativeStereo()` 拒帧。
5. `readPose()`（头，7 float）与 `readHand()`（左右，10 float + 时间戳）被 native 线程轮询。

---

## 3. Java 算法与回退层（核心）

### 3.1 静态共享区（JNI 契约）

`Cv10KitTrackingService` 用 `volatile` 静态字段在 worker 与 native 线程间传递位姿：
`latest`（头）、`leftPose/rightPose`（SDK 手部）、`pnpLeftPose/pnpRightPose`（软件 PnP）、
`leftInput/rightInput`（HID 手数据）、`leftHandImu/rightHandImu`（每手朝向积分器）。
新鲜度统一 `STALE_NS = 250 ms`。

### 3.2 头部位姿 `readPose([F)J`（:247）

`out=[x,y,z,qx,qy,qz,qw]`，仅当 `trackingRequested()` 且样本 fresh 才返回时间戳，否则返回 0（native 判 stale → 回退 USB-IMU 3DoF）。

### 3.3 能力探测 `sixDofCapable(Context)Z`（:190-228）

判定 kit 就绪 = **手部 SDK 已配置 + 相机权限已授予 + 找到 kit USB（12d1:3a09）且有权限**。
就绪即 `startForegroundService` 自启双手 worker。任一不满足 → 返回 false → native 走 3DoF。
日志标签 `CV10_6DOF_PROBE` 打印 slam/hands/camera/usb 每项结果。

### 3.4 每手 IMU 朝向积分 `RigOrientation`（:77-135）

Mahony 风格四元数积分器，两个实例 `leftHandImu/rightHandImu` 独立。
`updateHand()` 里对**新到达**的手 HID 报告：
```java
if (handImuOrientationEnabled()) {
    if (right) { rightHandImu.integrate(current); rightImuNs = arrival; }
    else       { leftHandImu.integrate(current);  leftImuNs  = arrival; }
}
```
即使跳过手部 SDK（`cv10.no_stock_sdk=1`）也执行，保证 `readHand()` 有实时、每手独立的旋转源。
`RigOrientation` 同时缓存**世界系线加速度** `axWorld/ayWorld/azWorld`（body 加速度经当前四元数
旋转到世界系，再减去 world +Z 的 9.81 m/s² 重力），供 §3.7 的 VIO 融合预测使用。`reset()`
会一并清零。

### 3.5 四级位姿回退 `readHand(Z[F[J)J`（:361-424）——识别关键

```
输入: right, out[10], poseTimestamp[1]
前置: requested && inputFresh，否则 return 0（未 tracked）

Level 1  SDK 真值     leftPose/rightPose fresh → source="SDK"      （真 6DoF，原厂 NPU）
Level 2  VIO/PnP      pnpLeft/RightPose fresh → source="PNP"        （IMU 预测+光学校正融合平移 + 该手 IMU 朝向 = 真 6DoF）
Level 3  每手 IMU     该手 RigOrientation 四元数 + 头锚位置 → "HAND_IMU"（左右独立，无相机/NPU/BLE，朝向真/平移头锚）
Level 4  头锚合成     固定头锚 grip → "SYNTHETIC"                  （仅保证图标亮、按键可用）

输出: out[0..3]=四元数(qx,qy,qz,qw)  out[4]=tracked(0/1)
      out[5]=select  out[6]=menu     out[7..9]=位置(x,y,z)
      poseTimestamp[0]=位姿时间ns
```
> **Level 2 是真 6DoF**（修复后）：PnP 从 LED 光斑解出真实平移，与该手 IMU 的真实朝向组合
> （`readHand()` `source="PNP"` 分支）。此前该分支被多余的 `hands != null` 门控成死路径，
> 默认 `no_stock_sdk=1` 时永远不执行——已修复。Level 3/4 仍是降级位姿（平移头锚式）。

### 3.6 软件 PnP / 光斑检测（不依赖 NPU）

| 类 | 算法 |
|---|---|
| `Cv10KitP3p.java` | 闭式 P3P：化为四次方程 → Durand–Kerner 求根 → 三点定向 `orient3()` |
| `Cv10KitPnp.java` | RANSAC（采样三元组 + P3P）→ `associate()` 比特关联 → Levenberg–Marquardt 重投影优化（80 迭代，8px 阈值）→ inliers/RMS |
| `Cv10KitBlobDetector.java` | TFLite `blob_detector.tflite`，640×480→4×4 maxpool→1×120×160 输入，双尺度 FPN 模型，3×3 NMS；输出光斑同时供 PnP 位姿与 §3.7 左右分类 |
| `Cv10KitFakeBlobs.java` | 伪造光斑生成器（`cv10.pnp_fake`，仅离线演练，真机默认关闭） |

### 3.7 双目四锚点实现（摄像头 / 左右分类 / 位姿 / 深度）

用户给定的四个技术锚点逐条落到代码：

| 锚点 | 实现 | 代码位置 |
|---|---|---|
| **摄像头：双目 cam0+cam1** | 一帧 1280×481 Y8 并排含两幅 640×480；Camera2 与 V4L2 两路都取左右幅；头部 `nativeStereo(cam0,cam1)`，手部 `Cv10KitStereoPnp` 用两幅 | `Cv10KitReport.stereo()` / `Cv10KitCamera` / `Cv10KitV4l2` |
| **手部检测：AI 分类左右手** | `Cv10KitHandClassifier` 对 AI 光斑簇分别拟合左右 LED rig，`P(right)=sigmoid(w1·rig残差比 + w2·屏幕位置先验)`；独立于 HID 分段，与之**交叉校验**（HID 仍是 IMU 权威源，不回退 BLE）。高置信矛盾 → `CV10_HAND_CLASSIFY` 日志提示镜像/标定交叉 | `Cv10KitHandClassifier.java` + `classifyHandsVisual()` |
| **位姿解算：P3P + IMU 预测 + VIO 融合** | 闭式 P3P（`Cv10KitP3p`）→ RANSAC/LM（`Cv10KitPnp`）得低频光学位姿；`Cv10KitVioFusion` 用每手 IMU 世界系加速度做 6 状态（位置+速度）ESKF 预测，光学位姿按 inlier 质量校正（低质量只轻推）。替代旧"取 PnP 位置+采用 IMU 朝向"硬拼接 | `Cv10KitVioFusion.java` + `fuseHandOptical()` + `RigOrientation.axWorld()` |
| **深度：立体视觉** | `Cv10KitStereoPnp` 从两相机 Tbc 推 `RelativePose`，按预测视差 `u0-u1≈fx·B/Z` 配对消除镜像，三角测距取真实深度（**两目各用各的内参 `Intrinsics`，见 §3.9**），anchor 旋转 + RANSAC 剔粗差 | `Cv10KitStereoPnp.java` + `stereoRel` |

**VIO 融合状态方程**（`cv10.vio_fusion=1` 默认开）：
```
x=[px,py,pz,vx,vy,vz]  世界系
predict: p+=v·dt+½a·dt² ; v+=a·dt ; P=F·P·Fᵀ+Q(a 过程噪声)
update:  z=光学位置, R=σ²/quality² ; K=P·Hᵀ(H·P·Hᵀ+R)⁻¹ ; x+=K(z−Hx)
quality = inliers/pairs（立体/PnP 一致性），低质量只轻推不猛拉
```
加速度 NaN/跳钟/超速（>8 m/s）/`dt>100ms` 全部有守卫，绝不会把 NaN 灌进 OpenXR 位姿。

**开关**：`cv10.vio_fusion=0` 回到旧硬拼接；`cv10.hand_classifier=0` 关闭视觉分类；
`cv10.stereo_pnp=0` 回退单目 PnP。三者可独立灰度。

**自测**：`tools/pnp-selftest/VioFusionSelfTest.java`（24 断言，纯 JVM）覆盖左右分类（rig 残差/位置先验/注入模型/少光斑）、VIO 收敛（静止/移动目标收敛、IMU 航位推算、低质量阻尼、NaN/跳钟/reset）。

### 3.8 手柄漂移修复：原厂 predictPose 抗漂移外推（2026-12-06）

**根因**：`readHand()` 的旋转外推注释声称参考华为 `VrPoseState::predictPose`，但实现只有
`delta = exp(omega·dt)` 的朴素外推 + `omega > 1e-4f` 门槛。原厂 `predictPose`（`libWalleAlg.so`
偏移 `0x22d44`，见 `cv10-oem-reuse-audit.md`）实际有两条抗漂移机制被漏掉：

1. **静止死区**：预计转角 `|omega|·dt ≤ ~0.004 rad` 时**保持原姿态**，不外推。
2. **按角速度缩短外推窗口**：角速度越大，外推时间越短，避免快速转向过冲后回弹。

漏掉死区的后果：陀螺零偏校准后仍残留 ~0.01–0.05 rad/s 偏置，旧代码每帧把它外推
（`0.02 rad/s × 70 ms = 0.0014 rad/帧`），逐帧积分 → 手柄**静止时朝向持续缓慢旋转**，
即真机"手柄漂移"。这是位置侧已有 ZUPT/arm model/optical base 之后，旋转侧最后一块缺口。

**修复**（`Cv10KitPosePredictor.java`，纯 Java 无依赖）：
```
predict(q, omega, dtNs):
  turn = |omega| · dt
  if turn <= 0.004 rad        -> 返回 q（死区，零外推）
  effDt = min(dt, 0.35/|omega|) # 角度封顶 = 按速率缩短窗口
  return normalize(q · exp(omega·effDt/2))   # Hamilton 乘，与既有 quatMul 约定一致
```
- 0.004 rad 是原厂二进制实测常量；0.35 rad 上限防快转过冲。
- `dt>100ms`/`dt<=0`/NaN/`|omega|` 非有限/四元数零范数 → 保持输入姿态，坏 IMU 帧永不甩飞手柄。
- `readHand()` 原外推段整体替换为一次 `Cv10KitPosePredictor.predict(...)` 调用，
  仍用每手样本真实 age 作动态窗口；清理了失效的 `dt/dtPos` 局部变量。

**自测**：`tools/pnp-selftest/GyroDeadbandSelfTest.java` **18/18 通过**（纯 JVM）：
- T1/T8：0.02 rad/s 残余偏置单帧不外推、**连续 300 帧零累积漂移**（直接复现真机 bug→修复）；
- T2/T9：真实 0.5 rad/s 转动不衰减，100 帧累计 3.5 rad 正确；
- T3/T4：死区边界无跳变、8 rad/s 快转角度封顶 0.35 rad；
- T5/T6/T7：3D 旋转轴保持、非单位四元数输入、NaN/跳钟/零 dt 全部安全保持。

**未做（诚实边界）**：磁力计（`Cv10KitReport.Hand.mx/my/mz`）仍只打 `CV10_MAG_RAW` 日志，
未用于 yaw 校正——HID 字段无符号、scale 未记录，开发者注释明确"需真机真实值才能安全接入"。
原厂 `PoseWithMagCalibration` 的 yaw 融合需先有真机磁力计标定数据，属后续独立工作。

**基线说明**：远端 80+ 真机提交新增 `Cv10KitArmModel` 后，位姿来源逻辑已变，旧
`True6DoFSelfTest` 的 PnP 平移/朝向断言（T3/T4）在新逻辑下过时——改动前后用同一 stub 均为
12/20（其余 12 项全过），**本次修复未引入任何新失败**。该基线更新属独立维护项。

### 3.9 双目深度真机修复：两目各用各的内参（2026-12-06）

**根因**：`Cv10KitStereoPnp.solveGeometric()` 三角测量时用 camera0 的内参 `k0` 反投影
**两个相机**的像素（`pixelRay(o1.u, o1.v, k0)`）。但定位器的两个相机是**逐机独立标定**的
（`Cv10KitTrackingService` 分别加载 `pnpIntrinsics` / `pnpIntrinsics1`，来自
`cameras[0]/[1].intrinsics`），焦距/主点并不相同。用 k0 反投影 camera1 的像素会让三角测量的
深度按 `fx1/fx0` 比例偏移——焦距差越大偏差越大。

**复现**（`tools/pnp-selftest` 临时脚本，合成 0.50 m 手部）：
- 焦距差 80 px（480 vs 400）：深度 0.50 → **0.63 m**，平移误差 **16.7 cm**；
- 焦距差 8 px（480 vs 472，更接近真实 kit）：深度 0.50 → 0.477 m，平移误差 **3.05 cm**，
  RMS 0.0173。

真机上两目光斑检测、ring 深度三角（`applyStereoDepth`）本就各用各的内参，唯独
`solveGeometric` 主路径漏了，导致立体手部位姿深度系统性偏浅、手柄随距离"发飘"。

**修复**：
1. `Cv10KitStereoPnp` 新增带 `k1` 的 `solve(...)` / `solveGeometric(...)` 重载；三角测量用
   `pixelRay(o1.u, o1.v, k1)`（camera1 像素用 camera1 内参）。旧 7 参数重载保留为
   "两目共用 k0" 的兼容入口。
2. `solveStereoHand()` 传入 `pnpIntrinsics1`（为空则回退 `pnpIntrinsics`）。
3. `applyStereoDepth()` 本已正确（用 `triangulatePoint(..., k0, k1, rel)`），未改动。

**效果**（同一 8 px 焦距差复现）：平移误差 **3.05 cm → 1.54 cm**，深度 0.477 → 0.521
（真值 0.50），RMS 0.0173 → 0.0120。配对数/内点数不变，未引入额外拒绝。

**自测**：`StereoPnpSelfTest` 新增 **T11**（`projectBoth` 增加双内参重载）：合成两目不同内参
的手部观测，断言①双内参解存在且平移误差 <2.5 cm ②优于旧单 k 路径 ③深度接近真值 ④形状质量
可用。全套 **43/43 通过**（原 21 + T11 分支 + 既有 T1–T10）。结果见
`StereoPnpSelfTest.result.txt`。

**参数化测试数据实测**（`tools/pnp-selftest/StereoDepthTestData.java`，2026-12-06 补）：
用**实测 Tbc**（T9 的真机几何：~45° 相对旋转、0.12 m 基线）合成手部，扫 3 个距离
(0.45/0.55/0.70 m) × 4 档焦距差 (0/1/2/3%) × 3 档像素噪声 (0/0.3/0.5 px)，逐例把
"两目共用 k0"（旧 bug）与"各用各内参"（修复）跑同一组带噪观测对比。结果（见
`StereoDepthTestData.result.txt`）：

| 场景 | 结论 |
|---|---|
| 焦距差 0% | 新旧完全一致（修复无副作用） |
| 焦距差 1–3% | 修复平移误差始终 ≤ 旧版，**焦距差越大收益越大**（0.55 m / 3% 改善 3.2%） |
| 24 个可比场景 | 修复更优 17，**回归 0**（旧版能解而修复解不出的案例为 0） |
| Z=0.70 m | 两版均 `n/a` —— 45° 相机分家下该距离两目共同可见光斑不足 4 个，属真机视野约束，非修复回归 |

> 早先用**纯平移基线**做的简化复现曾在 0.30 m + 小焦距差出现"修复反而更差"的假象；
> 改用实测 Tbc（真实的旋转双目几何）后该假象消失，确认是简化几何下配对错乱的伪影，
> 不是修复缺陷。这也说明**测试必须基于实测 Tbc 几何**才有意义。

**真机判定**：`CV10_STEREO_PNP` 日志 `depth=` 应与手柄实际到相机的距离一致（手持手臂伸直
约 0.4–0.6 m），平移不再随距离系统性偏移；`rms=` 应低于修复前的同场景值。

### 3.10 真机采集数据验证 6DoF（2026-12-06，commit 上游 858a619/b46e74a）

上游推送了真实采集 `captures/6dof-20261206/`（138 MB：raw stereo Y8 帧对、~500–814 Hz
HID、标定、logcat、motion/motion3 运动序列），这是第一份可用于**离线实测 6DoF** 的真机数据。
用它重新审视了整条 6DoF 链：

**校验工具适配**（`tools/cv10-capture/verify_capture.py`）：原版只认 `session.json`+`logcat.txt`，
与真机数据布局（`logs/*.txt`+`calibration.txt`）脱节。已修：
- 日志源：`logcat.txt` → 回退扫描 `logs/*.txt`；新增 `--log` / `--frames` 显式指定；
- 标签：兼容 `CV10_HAND_POSE:` 与 `I/CV10_HAND_POSE(pid):`，新增 `OPTICAL_TAG_RE`；
- 标定：从 `calibration.txt` 读 `cam0_k` / `ring_radius_m`；
- `min-pos-norm` 阈值 0.18 → **0.12 m**：真机静止持握手到头部原点约 0.16 m，旧阈值误报
  "oversized model"，0.12 保留贴脸守卫又不误判正常握持。

**真机静止日志回归**（`live_rc106.txt`，20 s）：适配后 **PASS** —— 20 对完整帧、70 帧光学、
73 个 fix、左右手 45/27 个光学样本、无瞬移、深度窗口稳定。手部位置跨帧 `std=0`（静止正确）。

**真机双目深度实测**（`tools/pnp-selftest/RealCaptureStereoTest.java`）：读真机标定
（cam0 cy=252.0 / cam1 cy=239.6，主点差 12.4 px），检真机 Y8 帧对 LED 光斑，用真实
`Cv10KitStereoPnp.triangulatePoint` 对同一配对跑"双内参（§3.9 修复）"vs"单 k0（旧 bug）"：

| | 修复（各用各内参） | 旧版（单 k0） |
|---|---|---|
| 5 帧深度 | **0.612 m，跨帧零抖动** | 0.746–0.771 m，帧间跳变 |
| 系统偏差 | 基准 | 偏深 **~14–16 cm** |

**3/3 PASS**。真机数据直接证明 §3.9 修复消除了双目深度的系统性偏差。注意真机焦距差仅
0.1%，**主点 cy 差 12.4 px 才是主因**——这正说明"各用各的内参"（含主点，非仅焦距）的必要。

**6DoF 能力边界（截至 rc.108，已被 rc.109 改变，见 §3.11）**：
- 左右手识别、3DoF 朝向、静止/侧移/上下跟随：**已通**（OpticalAssignmentSelfTest 22/22）；
- 前后运动（深度）当时不跟随：`debug.cv10.stereo_depth` 默认 0，单目深度锁死首个 fix
  （`OpticalTrack.measure`），前后移动只改变环的视觉大小、不改变发布 z。motion README 明确
 标记这是"未来 stereo/PnP 深度源"的缺口——§3.9 的修复正是为接通这条链。

---

### 3.11 rc.109 双目深度默认开启 bug 修复 + motion4 前后运动验证（2026-12-06）

上游 rc.109（`d1abd5f`）接通了"双目视差深度跟随前后运动"：默认 `stereoDepth = true`，
新增 LED 级视差匹配（每个 ring fix 用自己的光斑与 camera1 做 `solveGeometric(k0,k1)`，不需
camera1 的 ring fit）、无 ring fit 时的 raw-cloud solve、深度平滑放宽到 0.35 s + 8 cm/fix 限幅。
本轮基于该版本重修，发现并修复一个使整套功能失效的开关 bug，并用 motion4 真机数据验证。

**根因（开关被每秒重载关闭）**：`Tunables` 默认 `stereoDepth = true`，注释与 JNI 语义都承诺
"默认开、`=0` 才关"（与同文件 `absolute = !"0".equals(prop)` 一致）。但 `loadTunables()` 写成
`t.stereoDepth = "1".equals(systemProperty("debug.cv10.stereo_depth").trim())` —— 属性未设置
时 `systemProperty` 返回 `""`，`"1".equals("")` 为 **false**。tracking loop 的
`maybeReloadTunables()` 每秒调用一次，于是真机启动 1 秒后 stereoDepth 被静默改成 false，
rc.109 的双目深度链**从未真正运行**，前后运动深度仍不跟随。

**修复**：改为 `!"0".equals(...)` —— 只有显式 `=0` 才关闭，未设置/`=1` 均保持默认开启。
**回归测试** `StereoDepthToggleSelfTest`（反射断言默认值 + loadTunables 结果）：修复前
**1/2 FAIL**（第二条精确复现 bug），修复后 **2/2 PASS**。

**motion4 真机前后推拉验证**（`Motion4DepthFollowTest.java`，`git lfs pull` 后取真实帧）：
走 rc.109 的实际代码路径 `solveGeometric(k0,k1)` + 出厂 16-LED rig + 实测标定，扫 motion4
的 534 对帧：
- 解出 **238/534** 帧（inliers≥4、rms≤0.08、depth 0.12–0.90 m），与 motion4 README 离线值
  （220/534）一致；
- 深度范围 **0.157–0.853 m（跨度 0.697 m）**，轨迹清晰呈现推拉起伏（0.30→0.22→0.42→
  0.20→0.48），**证明双目深度可被前后运动驱动**，不再是锁死的单目值；
- **3/3 PASS**（解出帧数、跨度 > 0.15 m、深度在物理范围）。

**关于 T11 的恢复**：本轮 rebase 丢弃了与上游重复的 §3.9 生产代码提交（`54f39c7`），其附带的
`StereoPnpSelfTest` T11 回归一度丢失。已用上游现有 API `solveGeometric(k0,k1)` 重写 T11
（不再依赖本地私有的 `solve(k0,k1)` 重载）：双内参解平移误差 0.16 cm、深度 0.545 m（真值 0.55），
优于单 k0 路径。立体自测恢复 **40/40**。

**全套回归**（rc.109 + 本轮修复）：StereoPnp 40/40、StereoDepthTestData PASS（24 例 17 优 0 回归）、
GyroDeadband 18/18、VioFusion 25/25、PnP 5/5、P3P 2/2、OpticalAssignment 22/22、
StereoDepthToggle 2/2、Motion4DepthFollow 3/3。

---

### 3.12 ALVR 扳机/抓取永久为 0 的修复（2026-12-07，rc.115）

**现象**：ALVR/SteamVR 能识别 kit 手柄、位姿可用，但**扳机（trigger）和抓取（squeeze）没有
任何输入**；随后上游 `2cd9804` 用 record `0x22` bit0（gripTouch）伪造扳机后，又变成**扳机常按**。

**根因（真机 HID 数据直接证明）**：`Cv10KitReport.Hand` 把 `0x19`/`0x1b` 读成
`25 * short`，而真机捕获里 short **只取 0..4**（0/25/50/75/100），即整个可用量程是 **0..100**。
但 `Cv10KitTrackingService` 的死区写成了 `KIT_TRIGGER_DEADZONE = 100`、`KIT_GRIP_DEADZONE = 500`
——**等于或高于满量程**，`kitAnalog()` 的 `if (raw <= deadzone) return 0` 把每一个样本都吃掉，
trigger/squeeze 在整段捕获里输出恒 0：

```
hid_motion  117340 样本：trigger 旧死区 nonzero = 0 / 117340
hid_motion3 198108 样本：trigger 旧死区 nonzero = 0 / 198108
（grip 同理，旧死区 500 从未被越过）
```

上游误把"0x19 一直是 0"当成固件不报扳机，改用 `0x22` bit0。但 `motion3`/`motion4`（用户只是
前后推拉、并未按扳机）里该位 **34–44% 时间为 1**，把它驱动成 `trigger=1.0` 只会让扳机长期按下。

**修复**：
- `KIT_TRIGGER_DEADZONE: 100 → 25`（1 个原始步进，去掉 0/1 静息抖动，保留模拟行程）；
- `KIT_GRIP_DEADZONE: 500 → 75`（3 个原始步进：raw 3 是"只是握着柄"的静息档，`motion4` 左手
  整段停在 3；raw 4 才是真正发力抓握，所以阈值放在 3 之上，避免握持被当成抓取）；
- trigger/grip 的 peak 初值由 0 改为已知满量程 `100`，否则第一次轻触会被当作满按（`span=raw-deadzone`
  从 0 起算直接返回 1.0）；
- 原生 `kit_update_inputs_locked()` 不再用 `0x100`(gripTouch) 强制 `trigger_value=1.0`，只用
  `0x19` 模拟量 + 真实触点 `0x21` bit4；`trigger` 布尔改为 `value>0 || contact`。

**真机数据验证**（`KitAnalogSelfTest`，7/7 PASS，喂 `captures/6dof-20261206` 的真实 HID）：

| 检查 | 结果 |
|---|---|
| 旧死区（100/500）在全部真机样本上输出 0 | 0 / 234680 非零（复现 bug） |
| 新 trigger 死区产生非零 + 满量程 + 中间行程 | 517 非零、447 满、有 0.33/0.67 档 |
| 只是握柄（raw≤3）不报抓取 | `motion4` 155588 样本 0 误报 |
| 真实发力抓握（raw=4）达到满量程 | 2091 样本 |
| gripTouch 常高不伪造扳机 | 73450 样本 0 误触发 |

**回归**：StereoPnp 40/40、StereoDepthTestData PASS、GyroDeadband 18/18、VioFusion 25/25、
PnP 5/5、P3P 2/2、OpticalAssignment 22/22、StereoDepthToggle 2/2、Motion4DepthFollow 3/3、
ControllerRecognition 21/21、Phone3DofBinding 16/16；True6DoF 14/20（既有 arm-model 位姿基线，与输入链无关，rc.110–114
的位姿改动带来 12→14）。

### 3.13 控制器组合配置与自动回退（2026-12-07）

**核心原则：默认永远是左右双 6DoF 手柄。** 设置页「控制器组合」按钮循环切换的四种模式是
**回退策略（fallback policy），不是首选布局**——它只决定"kit 手不可用时退成什么"。
写入 `cv10_controller` 的 `controller_mode`（SharedPreferences），**下次启动 OpenXR 会话生效**。

| 模式（回退策略） | 值 | kit 可用时（默认） | kit 不可用时 |
|---|---|---|---|
| 自动 Auto（默认） | 0 | 左右 6DoF | 手机 + CF20 |
| 坚持双 6DoF | 1 | 左右 6DoF | 手机 + CF20（无 kit 硬件，6DoF 不成立） |
| 单手 kit + 手机 | 2 | 左右 6DoF | 手机 + CF20 |
| 手机 + 3DoF 手柄 | 3 | 左右 6DoF | 手机 + CF20 |

> 2026-12-07 修正：旧实现里 mode=3 会**强制 3DoF，即使 kit 健康**——与"默认 6DoF"冲突。
> 现在 `resolve()` 在 `kitCapable=true` 时一律返回 `LAYOUT_KIT_PAIR`，mode 只在 kit 缺席时生效。

三层结构，决策只有一份：

- `Cv10ControllerLayout.resolve(mode, kitCapable)`（纯 Java，无 Android 依赖）是**启动布局**唯一决策点；
  `runtimeFallback(mode)` 给出 kit 手离线时"应退成什么"的策略（纯函数，供将来 role 切换复用）。
- `Cv10ControllerConfig.controllerLayout(Context, boolean)` 是 JNI 入口；native prober 把它**已经探测到的
  头部 kit 能力**传进来，避免重复跑有副作用的 `sixDofCapable()`。
- `android_prober.c` 按返回的 `LAYOUT_*` 创建设备；kit 布局下若手柄实际创建失败，仍
  fall through 到手机 + CF20（启动期双保险）。

**回退分两层**（用户 2026-12-07 确认按此取舍）：

1. **启动期**：套件未连接/无权限/无相机 → `sixDofCapable()=false` → 按 mode 回退到手机 + CF20（`resolve`）。
2. **运行期 kit 手掉线**：沿用 Java `readHand()` 的四级位姿回退（SDK → 软件 PnP → 手 IMU → 头锚合成 grip，
   §3.5），手柄保持可见、不消失。**不做运行期设备/role 热切换**——OpenXR 的 device 列表与 binding 在会话
   启动时固定，虽然 `xrSyncActions` 每帧重读 roles（`oxr_input.c:1537`），但 kit↔手机的 role 互换需要预建
   备用 CF20（BLE 单例）并重写 `controller_roles`，本地无法真机验证，风险大于收益。切换 mode 或 kit 连接
   状态后需重开 OpenXR 会话才按新默认（双 6DoF）启动。

日志：`CV10 controller layout: <0|1|2> (kitCapable=<0|1>)`，回退时 `CV10 kit controllers unavailable, falling back to phone + CF20.`。
自测：`tools/pnp-selftest/ControllerCombinationSelfTest.java`（23 项：默认双 kit、四模式回退、运行期策略、native/Java 常量一致）。

### 3.14 摄像头介入漂移修复：曝光时刻头姿态锚定（2026-12-08）

**现象**：摄像头/SLAM 介入前手柄稳定；介入后（视觉位姿开始输出）手柄在世界里持续缓慢滑动。

**根因**（`fuseHandOptical` → `pnpToHmd`）：相机在曝光时刻 `t_e` 拍到手柄的相机系坐标
`camP = R(Q(t_e))⁻¹·(P_hand − P_head)`，但旧代码：
1. 用 `System.nanoTime()` 的**当前**头姿态 `Q(now)` 去旋转 `camP`——`now` 比曝光晚几十 ms，
   头在这段时间转过的角度被错误地当成手部位移（每帧约 1 cm @0.5 rad/s/60 ms）；
2. 还把**当前 SLAM 头位置** `P_head(now)` 加进世界位置，而 `zero` 是首帧锁定的——
   SLAM 一启动其位置估计收敛/漂移，这个差值直接传导到手柄。

两者叠加，仿真中静止手柄 2.4 s 漂 **71.7 cm**。

**修复**（`Cv10KitOpticalAnchor.java`，纯 Java）：
- 相机系点用 **曝光时刻**头四元数 `headQuatAtExposure(nowNs)`（从 native 每渲染帧喂入的
  `headQuat[]` 历史按时间戳取，不用 SLAM `latest`）旋转进相对世界系：`R(Q(t_e))·camP = P_hand − P_head`；
- **不加** SLAM 头位置，因此其漂移无法进入；
- 首帧锁定 zero，之后发布 `grip + (rotated − zero)`；`grip` 仍是 latch 的一次性世界锚点。
- 另有单帧光学位移 > 0.40 m 的瞬移守卫；VIO 高频 IMU 融合层保持不变。

物理上：世界静止的手柄其 `camP` 随头偏航反向变化，用同一曝光姿态旋回后恒定 → 零漂移；
手相对头的真实移动仍被跟踪；走路的头相对锚点由既有 arm-model/`cameraStale` 路径负责，不在本修复范围。

**验证**：`tools/pnp-selftest/OpticalDriftSelfTest.java` **8/8**（纯 JVM，物理仿真）：
- T1 复现旧路径 2.4 s 漂 71.7 cm；T2 新路径漂 0.000 cm（头偏航 0.6 rad/s + SLAM 位置漂移 0.02 m/s）；
- T3 真实 8 cm 手动被跟随；T4 光学位移瞬移被拒绝；T5 深度重映射夹在 0.22–0.55 m；T6 reset 清 latch。
- 回归：VioFusion 25/25、GyroDeadband 18/18、ControllerCombination 23/23、Phone3Dof 16/16、ControllerRecognition 21/21。
- 诊断：`CV10_POS_DIAG` 现打印 `cam=` / `headQ=` / `grip=` / `target=` / `cur=` / `jump=`；排障看 `jump` 与 `headQ` 是否随头转同步。

### 3.15 恢复真 6DoF：默认关闭头锁，发布时间改用抗漂移光学位姿（2026-12-08）

§3.14 修好了光学位姿本身的漂移，但**默认配置并没有用到它**。运行时有两套光学位置源：

| 来源 | 写出的位姿 | 是否含 SLAM 位置漂移 |
|---|---|---|
| `fuseHandOptical` → `Cv10KitOpticalAnchor` | `pnpRightPose` / `vioRightPose` | **否**（曝光时刻姿态旋回、不叠 SLAM 位置）= §3.14 的修复 |
| `measureOpticalHands` → `OpticalTrack.position()` | `cameraToWorld(headPoseAt())` | **是**（`head[0..2]` 直接加 SLAM 位置） |

**问题**：上游把 `Tunables.lockPosition` 默认设为 `true`，`readHand` 里
`cameraStale = lockPosition || 相机失联>1 s` 恒为真 → `opticalFixed` 分支整条被跳过，
控制器永远走头锁臂部锚点（`worldAnchor = 头位姿 + 固定偏移`，`axUse/ayUse/azUse=0`）。
结果：控制器贴着头、手在真实空间移动时手柄不跟着走——退化为 3DoF 式头锁，而非真 6DoF。

**修复**（`Cv10KitTrackingService.java`）：
1. `Tunables.lockPosition` 默认改为 `false`：`debug.cv10.lock_position` 未设置时保持真 6DoF；
   显式 `=1` 才强制头锁（3DoF 式 fallback，供方向调校或无光学fix的设备）。
2. `readHand` 的 `opticalFixed` 分支优先采用 §3.14 的**抗漂移位姿** `pnpRightPose`（无则 `vioRightPose`），
   仅当两者都不 fresh 时才回退到含漂移的 `OpticalTrack.position()`。
   这样真 6DoF 发布的位置不再被 SLAM 位置漂移拖走，也不会退化到头锁。

**验证**：`tools/pnp-selftest/CameraDriftEndToEndSelfTest.java` **4/4**（反射驱动真实 `readHand`）:
- T1 静止手 + 0.6 m 伪光学漂移 → 位移 < 5 cm（抗漂移保留）；
- T2 手真实平移 +0.30 m → 跟随 0.25 m（是真 6DoF，不是头锁）；
- T3 头偏航 90° → 静止手位移 < 5 cm；
- T4 `lockPosition=1` 头锁 → 头偏航 90° 带动手移动（对比组，证明开关有效）。
- 回归全绿：OpticalDrift 8/8、Gyro 18/18、VioFusion 25/25、ControllerCombination 23/23、
  StereoDepthToggle 2/2、OpticalAssignment 22/22。

**源头级补测**：`tools/pnp-selftest/True6DoFSourceTest.java` **4/4**。端到端测试是直接注入
`pnpRightPose`，跳过了相机→PnP→位姿这一段；本测试反射驱动真实的 `fuseHandOptical()`，
从 PnP 观测出发验证源头本身：
- T1 相机系手平移 +0.25 m → 世界位姿平移 0.226 m（跟随物理位移，确证是真 6DoF 而非头锁）；
- T2 注入 3 m SLAM 头位置漂移 → 位姿位移 0.0000 m（`headQuatAtExposure` 只取四元数、不叠头位置）；
- T3 头偏航 90°（渐进）→ 固化世界点随曝光四元数旋转 0.15 m（证明光学位姿确实消费头朝向）。
两份测试合起来构成"PnP 源头 → readHand 发布"的完整真 6DoF 证据链。

**摄像头介入时序验证**：`tools/pnp-selftest/CameraAcquireDriftSelfTest.java` **4/4**。直接复现
原始 bug 场景"先无摄像头，手柄放入摄像头后漂移"，驱动真实 `readHand()` + `fuseHandOptical()`：
- A 无摄像头：控制器走头锁臂部锚点（Y=1.38）；
- B 手柄进入摄像头：光学位姿首次 latch，低通平滑收敛到光学目标（Y≈-0.21），单帧最大位移
  0.043 m，**无介入瞬移**；
- C 手柄静止于视野内、SLAM 头位置漂移 2.4 m：发布位姿漂移 **0.0000 m**（介入后不漂移）；
- D 手部真实平移 +0.25 m：跟随 0.236 m（介入后仍是真 6DoF）。
排障要点：介入瞬间从臂部位置 (Y=1.38) 滑到光学位姿 (Y=-0.22) 是 `publishedPos` 的低通收敛
（tau=0.45 s，约 1.3 s 走完），**不是 SLAM 漂移**；测试每帧须调 `vio.predict()` 模拟运行期
`updateHand()` 的高频 IMU 路径，否则卡尔曼 P 收缩到 0、增益归零、滤波器冻结（仿真要求）。

**开关**：`debug.cv10.lock_position`（默认 0 / 真 6DoF；`=1` 头锁）、`cv10.use_arm_model`、
`cv10.vio_fusion`。排障看 `CV10_HAND_POSE` 的 `source`：`+OPTICAL` = 真 6DoF 光学位姿；
`+ARM` = 头锁/臂模型回退。

### 3.16 手柄空间平移慢：VIO jump guard / 低增益 / ZUPT 三因修复（2026-12-09）

真 6DoF 已修好后，实测"手柄跟随空间移动明显偏慢"。`TrackingLatencySelfTest` 用真实
`Cv10KitVioFusion` 按运行节奏（光学 15fps/66ms、IMU 125Hz/8ms）、手 0.5 m/s 恒速移动，
量化出三个叠加根因（发布位置相对真值的滞后）：

| 根因 | 位置 | 机制 | 单独滞后 |
| --- | --- | --- | --- |
| **A** jump guard 硬拒绝 | `fuseHandOptical()` `jump<0.15 才 update` | 快速移动时 target 与当前位置差 >0.15 m 就整帧丢弃光学更新，VIO 位置停滞 | avg 0.318 m / max 0.843 m |
| **B** 测量噪声过大 | `Cv10KitVioFusion.measNoiseBase=0.02` | 卡尔曼增益偏低，位置只被光学缓慢拉动 | 去掉 A 后仍 0.132 m |
| **C** ZUPT 阻尼恒速手 | `predict()` `aScale<0.35 → 速度指数衰减` | 恒速手加速度≈0，被当作静止，速度每帧衰减，位置跟不上有光学间隔 | 叠加滞后主因 |

**修复**：
- **A**：jump guard 由"skip"改为"clamp 限幅吸收"——大跳变不丢弃，而是把 target 朝当前
  位置限制到最多 `0.15 m` 再喂滤波器；错误跳变仍被限幅，真实快速手不再整帧停摆。
- **B**：初始化时 `vio.setMeasurementNoise(0.006)`（原 0.02），光学拉力更强但不失控（低
  quality 仍按 `R=r/q²` 放大）。
- **C**：新增 `Cv10KitVioFusion.updateWithVelocity()`，用连续两光学 fix 的有限差分速度
  （相机曝光时钟、限 3 m/s）校正速度状态；`predict()` 在光学速度新鲜（<150 ms）时跳过
  ZUPT，过期后自动恢复抗漂移。reset 同时清除速度时间戳。

**效果**（avg/max 滞后）：原始 0.318/0.843 m → 仅 A 0.132/0.186 → A+B 0.106/0.137 →
**A+B+C ≈0.000/0.000 m**。反漂移/真 6DoF 回归未破：VioFusionSelfTest 25/25、
CameraDriftEndToEnd 4/4、True6DoFSource 4/4、CameraAcquireDrift 4/4、KitAnalog 7/7。
见 `tools/pnp-selftest/TrackingLatencySelfTest.java`。

### 3.17 6DoF 圆环识别脆弱点分析（数据支撑）

`RingRecognitionDiag` 在真机 LED 帧上驱动真实 `detectSpots→findEllipseRings/findSpotRings`：
- **单目 ring fit 对手朝向极敏感**：face-on 的 motion3 圆 RANSAC 48/72 帧识别出环；
  前后推拉、环常 edge-on 的 motion4 仅 7/89。样本帧 `cam_2116.y8` 的 8 个光斑全挤在
  x=508..590（图像右侧），是被右边缘裁切的环。
- **深度主力不是 ring fit**：`solveStereoHand()` 直接对整帧光斑跑双目 `solveGeometric`，
  motion4 解出 238/534 帧（44%），不依赖单目 ring fit。
- **结论**：圆环识别问题集中在"单目 fallback + 左右 ownership"——双目失效或 camera1 无
  视图时，edge-on/裁切环的椭圆拟合易被拒。c0aa907 已放宽门限（b/a 0.3→0.10、弧 106→50°、
  gap 150→230°、中心可在图外 32px）并无条件追加圆 RANSAC。fix 仍是突发式的，dropout 期间
  靠 IMU 递推——这正是 §3.16 的 A/B/C 要解决的滞后窗口。详见
  `tools/pnp-selftest/RingRecognitionDiag.result.txt`。

### 3.18 圆环识别修复：归一化椭圆拟合 + Kasa 圆兜底（2026-12-09）

`RingRejectDiag` 逐 gate 统计拒因，推翻了"阈值太严"的初始猜测——后级 ab/gap/z/center
门限全是 0 拒绝。真正的失败在两个几何层：

1. **`fitEllipseOnce` 圆锥参数化奇异**（motion4 48/123、motion3 41/108 组）：直接最小二乘
   把 x² 系数钉为 1 并在原始像素坐标（x≈500）上求解，edge-on 环长轴近竖直时 x 二阶矩坍缩，
   `den=4C−B²≤0` → 有效环被误判"非椭圆"；叠加固定 5px rms 门槛（motion4 74/123 组）。
   **修复**：先平移到质心、缩放至单位 RMS 半径，在归一化坐标拟合圆锥再反归一化回像素，
   点云各向同性后任意朝向都不奇异；rms 门槛改尺度自适应 `max(4, 0.12·a)`。
2. **`bestCircle` 三点 RANSAC 对裁切短弧召回极低**（motion4 452/501 帧找不到圆）：5–7 点
   近共线弧上随机三点组合几乎都过不了 rms 门。真机 `cam_1900.y8` 的 6 点可拟合出
   center=(577,224) r=67 rms=4.8 弧覆盖 216° 的有效环，却被完全漏掉。
   **修复**：三点 RANSAC 全失败时追加 **Kasa 代数最小二乘圆兜底**（一次用上全部未用点），
   inlier≥4（4 点时要求弧≥140° 防误检）、tol/rms 尺度自适应；只在 `best==null` 时触发，
   不覆盖已有正确结果。

**效果与验证**：motion4 圆 RANSAC 识别 7→10 帧，cam_1900/1905 裁切弧恢复出 0.16–0.17 m
合理深度，face-on 场景 48/72 不退化。反漂移/真 6DoF/双目深度全套回归绿（21 断言），
`RingRecognitionFixSelfTest` 3/3 真机断言通过。深度主力仍是 §3.17 的双目 `solveGeometric`；
本修复提升的是单目 fallback 与左右 ownership 的鲁棒性，不改动 A/B/C（§3.16）与抗漂移语义。

---

## 4. Native 驱动层（Monado C）

### 4.1 设备创建与默认 6DoF 判定（`cv10_device.c`）

```c
bool six_dof_capable = cv10_kit_six_dof_capable();          // JNI → Java sixDofCapable()
bool tracking_requested = cv10_kit_mode("trackingRequested");
d->use_kit = six_dof_capable || tracking_requested;          // 默认要求 6DoF
// kit worker 启动成功才置：
xdev->supported.position_tracking = true;
u_tracking_origin_init(..., XRT_TRACKING_TYPE_EXTERNAL_SLAM, "Huawei CV10 locator");
```
日志：`CV10 tracking path: 6DoF locator kit / 3DoF USB-IMU fallback (sixDofCapable=…, trackingRequested=…)`。

### 4.2 Prober 手柄枚举（`android_prober.c`）——回退点

```c
int layout = cv10_controller_layout(kit_capable);  // JNI → Java resolve(mode, kitCapable)
if (layout == KIT_PAIR || layout == KIT_ONE_PHONE) {
    right = cv10_kit_controller_create(origin, true);
    if (layout == KIT_PAIR) {
        left = cv10_kit_controller_create(origin, false);
        if (left || right) return count;             // 建出任一只 → 用 kit 手柄
    } else if (right) {                              // 右手 kit + 左手手机
        ... phone + buttons; return count;
    }
    // kit 建不出 → fall through 回退 3DoF
}
cf20  = cv10_controller_create(head, false);   // 3DoF CF20
phone = cv10_controller_create(head, true);    // 3DoF 手机
buttons = cv10_phone_buttons_create(head);     // 手机附加按键设备
```

模式与回退决策见 §3.13；`LAYOUT_*` 常量定义在 `cv10_device.h`，与 Java 侧一一对应。

### 4.3 JNI 轮询与 tracked 判定（`cv10_controller.c`）

`kit_controller_reports()`（:463-495）：每 4ms 调 Java `readHand(right, out[10], poseTime[1])`，
返回时间戳 fresh（`CV10_REPORT_TIMEOUT_NS = 250ms`）则 `update_report()`，否则清空。

`update_report_with_poses()` 核心判定（:411-449）：
```c
bool valid = !buttons_only && values[4] != 0 && report_is_fresh(pose_ns);  // ← tracked 总闸
if (valid && pose_ns > d->pose_ns) {
    relation.pose.orientation = {values[0..3]};  // 四元数
    relation.relation_flags = ORIENTATION_VALID|ORIENTATION_TRACKED|POSITION_VALID;
    if (d->kit) {
        relation.pose.position = {values[7],values[8],values[9]};
        relation.relation_flags |= POSITION_TRACKED_BIT;   // ← 6DoF 手柄置位
    }
    // phone: 手臂模型；cf20: 姿态缓存/滤波
    m_relation_history_push(d->history, &relation, pose_ns);
}
d->orientation_valid = valid;
```
`controller_update_inputs()` 据 `orientation_valid` 置 grip/aim `active`；
`controller_pose()` 对 `SIMPLE_GRIP_POSE`/`SIMPLE_AIM_POSE` 返回历史位姿。

头桥接 `cv10_kit_worker()`（:139-）：`readPose([F)J` 每轮读数，喂 `cv10_device` 头位置历史。

### 4.4 设备角色命名

`cv10_kit_controller_create()` → `controller_create(origin,NULL,right,false,false)`，设备 `name=XRT_DEVICE_SIMPLE_CONTROLLER`；
CF20 = `HUAWEI CF20`（`XRT_DEVICE_HUAWEI_CONTROLLER`）；手机 = `XRT_DEVICE_CV10_PHONE`。
名字直接决定 §5.2 的 binding 判定分支。

---

## 5. OpenXR 层（Monado state tracker）

### 5.1 运行时系统

- 包名：`org.freedesktop.monado.openxr_runtime.out_of_process`（launcher preview）。
- 通过 Khronos OpenXR Runtime Broker 被 Loader 发现；ALVR 客户端必须在 `<queries>` 显式声明 Broker 包名（否则 Android 11+ `ERROR_RUNTIME_UNAVAILABLE`，见 `fixes/alvr-manifest/`）。
- 客户端创建会话时 prober 枚举设备，公布头 + 手柄；已运行会话需退出重建才能看到新设备。

### 5.2 interaction profile binding（`oxr_resolver_for_profiles.c:184-232`）——ALVR 识别点

```c
const bool cv10_phone = dev->name == XRT_DEVICE_CV10_PHONE;
const bool cv10 = cv10_phone
               || dev->name == XRT_DEVICE_HUAWEI_CONTROLLER
               || dev->name == XRT_DEVICE_SIMPLE_CONTROLLER;   // ← 修复：纳入 kit 手柄
// 走 native Simple profile 解析 → grip/aim 得到
//   /user/hand/{left,right}/input/{grip,aim}/pose
// 并兼容 /interaction_profiles/oculus/touch_controller（ALVR v21 推荐 profile）
```
> 修复前 `cv10` 不含 `SIMPLE_CONTROLLER`，kit 手柄的 grip/aim 全落 "No rebinding or fallback"，
> ALVR 拿不到已解析 space → 手柄不 locate。对应 commit `64441d3`。

**3DoF 与手机/CF20 绑定（同一套 Touch profile）**：

没有套件时 prober 走 3DoF 分支，公布 CF20（右手）、手机（左手）和手机副手按键设备。
通用 ALVR 只建议 `oculus/touch_controller`，所以这条链路的兼容点在
`oxr_resolver_for_bindings.c` 和 `oxr_instance.c`：

- 三类设备（`CV10_PHONE` / `HUAWEI_CONTROLLER` / `SIMPLE_CONTROLLER`）的
  `TOUCH_GRIP_POSE`、`TOUCH_AIM_POSE` 都映射回设备实际提供的
  `SIMPLE_GRIP_POSE` / `SIMPLE_AIM_POSE`；否则 `INPUT NOT IN CACHE`，action 不激活。
- 手机的 ALVR grip 再映射到 `CV10_PHONE_ALVR_GRIP_POSE`（Quest 2 模型尖端俯仰修正）。
  判定用绑定路径后缀 `/input/grip/pose`，不再依赖 ALVR 的 action 名（不同版本会改）。
- ALVR quirk 从精确匹配 `"ALVR Client"` 放宽为前缀 `"ALVR"`，覆盖通用版、专版和
  带版本后缀的客户端名。
- 手机/CF20 的按键位（`values[20] | values[21]`）与 native `CV10_ACTION_*`
  一一对应；摇杆/pad 走 `TOUCH_THUMBSTICK`，扳机走 `TOUCH_TRIGGER_VALUE`。
- 3DoF 手臂模型只置 `POSITION_VALID`，不伪造 `POSITION_TRACKED`；ALVR 用
  `POSITION_VALID` 判定位姿可用，因此手机/CF20 在 3DoF 下仍能 locate。

回归测试：`tools/pnp-selftest/Phone3DofBindingSelfTest.java`（16 项，无需真机）。

---

## 6. 手柄识别串联链（AI 排障核心）

> 手柄在 SteamVR/ALVR 是否点亮 = 四道关卡串联，**任一断开就灰**。

```
G1 Prober      头 6DoF → 创建左右 SIMPLE_CONTROLLER（§4.2）
   ↓ 失败 → 回退 CF20+手机 3DoF
G2 Java        readHand() 四级回退至少一级命中 → out[4]=tracked=1（§3.5）
   ↓ 全失败 → tracked=0
G3 Native      values[4]!=0 && fresh → POSITION_TRACKED_BIT + grip/aim active（§4.3）
   ↓ 不成立 → orientation_valid=false
G4 OpenXR      SIMPLE_CONTROLLER 纳入 oculus/touch binding → ALVR 拿到 grip/aim（§5.2）
   ↓ 未纳入 → No rebinding
= SteamVR 手柄图标亮 + 按键/摇杆可用
```

### 6.1 三处历史断点（对应 `docs/cv10-6dof-hand-fix.md`）

- **断点 A**：binding 不含 `SIMPLE_CONTROLLER` → G4 断（已修 `64441d3`）。
- **断点 B**：原厂 SDK 在骁龙 855 上 state=255（绑定海思 Davinci NPU/HiAI，高通跑不了）→ `handPose()=null` → G2 `tracked=0`（已用四级回退修）。
- **断点 C**：左右共用同一固定头锚朝向 → 左右不独立（已用每手 IMU 积分修 `e12335c`）。

### 6.2 默认 6DoF / 回退手机+3DoF（代码证据）

- 默认要求 6DoF：`use_kit = sixDofCapable || trackingRequested`（§4.1），能力探测自启 worker。
- 头回退：kit worker 启动失败 → `position_tracking=false` → USB-IMU 3DoF。
- 手柄回退：**默认永远左右双 6DoF**；用户模式只是回退策略，仅在 kit 缺席时决定回退布局（§3.13）；
  kit 布局下手柄建不出 → `android_prober.c` fall through 到 CF20 + 手机（§4.2）。
- **门槛**：相机权限未授予时 `sixDofCapable()` 直接 false，即使插着 kit 也回退 3DoF。排障先看 `CV10_6DOF_PROBE`。
- **运行期切换限制**：模式在会话启动时读取，切换模式需重开会话（不是热切换）。kit 手运行中掉线时不会
  在本会话内换成手机设备，而是走 Java 四级位姿回退（SDK→PnP→手 IMU→头锚合成 grip），手柄保持可见、
  不消失（§3.5）。这是用户 2026-12-07 确认的取舍——避免预建备用 CF20（BLE 单例）与 role 热切换的回归风险。

### 6.3 端到端伪造数据验证（`tools/pnp-selftest/ControllerRecognitionSelfTest.java`）

逐字节构造合法 128B kit HID report → 喂**真实** `Cv10KitReport` 解析器 → 逐层核对 G1–G4，**21/21 断言通过**。
结论：识别判定链成立；真机图标最终显示仍需真头显确认。

### 6.4 真 6DoF 位姿修复验证（`tools/pnp-selftest/True6DoFSelfTest.java`）

反射驱动**真实** `Cv10KitTrackingService.readHand()`，注入伪造 HID/PnP/IMU 数据，**20/20 断言通过**：
- T1 `headSlamEnabled()` 默认 ON、`cv10.head_slam=0` 时 OFF。
- T2 无 SDK/PnP 时走 `HAND_IMU`，左右朝向独立（不同四元数）。
- T3 PnP 真实平移（`out[7..9]=(0.12,-0.45,-0.33)`）+ 该手 IMU 朝向（`out[0..3]`）= 真 6DoF，且证明朝向不是 PnP 的头朝向副本。
- T4 PnP 在 IMU 失效时退化为仅位置；T5 全关时 `tracked=0`。
> 这两条自测一起覆盖"识别链"与"真 6DoF 位姿"两个层次。源码与 stub 编译验证：真实 `Cv10KitTrackingService.java` 可编译。

---

## 7. 系统属性开关表

| 属性 | 默认 | 作用 |
|---|---|---|
| `cv10.no_stock_sdk` | `1` | 非 NPU 主机跳过**手部** SDK（`libVR6Dof.so`，需 HiAI），避免 state=255 卡死；不再影响头部 SLAM |
| `cv10.head_slam` | `1` | 头部 SLAM（`libarvr_slam.so`，零 NPU 依赖）开关；默认开以保留头部真 6DoF，置 0 强制 3DoF IMU 头 |
| `cv10.pnp_solver` | `1` | 软件 PnP 回退（Level 2）开关 |
| `cv10.stereo_pnp` | `1` | 双目立体 PnP（真实视差深度）开关；置 0 回退单目 PnP |
| `cv10.vio_fusion` | `1` | IMU 预测+光学校正的 VIO 融合（Level 2）开关；置 0 回退旧"PnP位置+IMU朝向"硬拼接 |
| `cv10.hand_classifier` | `1` | AI 光斑视觉左右分类（与 HID 分段交叉校验）开关 |
| `cv10.hand_imu_orientation` | `1` | 每手 IMU 朝向回退（Level 3）开关 |
| `cv10.synthetic_grip` | `1` | 头锚合成 grip（Level 4）开关；全关则手柄未 tracked |
| `debug.cv10.lock_position` | `0` | 位置锁定（头锁/3DoF 式）开关；默认 0 = 真 6DoF（光学位姿抗漂移），置 `1` 强制头锁臂部锚点 |
| `cv10.pnp_fake` | `0` | 置 1 注入伪造光斑，离线演练上报链（真机关闭） |

---

## 8. logcat 标签速查

| 标签 | 内容 | 判定 |
|---|---|---|
| `CV10_6DOF_PROBE` | slam/hands/camera/usb 能力探测 | 6DoF 还是回退 3DoF |
| `CV10 tracking path` | native（U_LOG_E） | `6DoF locator kit` vs `3DoF USB-IMU fallback` |
| `CV10_HAND_POSE` | requested/inputFresh、每手 source(SDK/PNP/HAND_IMU/SYNTHETIC)、pos/quat、L/R state | G2 是否 tracked、用哪级回退 |
| `CV10_BLOB_DETECT` | 每帧光斑数、`[NO LED IN VIEW]` | PnP 是否有可用光斑 |
| `CV10_HAND_CLASSIFY` | 视觉左右判定、P(right)、置信度、左右 rig 拟合 RMS | 视觉分类 vs HID 分段是否矛盾（镜像/标定交叉） |
| `CV10_STEREO_PNP` | 双目配对数/inliers/深度/平移 | 立体深度是否有效 |
| `CV10_KIT_JNI` / `CV10_KIT_TRACKING` | JNI 库加载/位姿 | native 桥接健康度 |

常用命令：`adb logcat -d -s CV10_6DOF_PROBE CV10_HAND_POSE CV10_BLOB_DETECT CV10_HAND_CLASSIFY CV10_STEREO_PNP MonadoCV10`

---

## 9. 构建与发布链（CI）

```
push main → GitHub Actions "Build Monado CV10"（.github/workflows/build.yml）
  ├─ build-android (ubuntu-22.04)：JDK17 + Android SDK + Gradle
  │    vendor/sha256sum -c 校验 → assemble 各 ABI APK
  ├─ build-gamepad (windows)：手柄配置工具 zip
  └─ release：合并产物 → SHA256SUMS → 时间戳 tag 发布 7 附件
```
- 附件：Khronos Broker APK、arm64-v8a / armeabi-v7a / full-arm64-v8a APK、source.tar.gz、Gamepad-Windows-x64.zip、SHA256SUMS。
- 本地无 Android SDK，APK 编译完全依赖 GitHub Actions；push 即触发。
- vendor 资产（原厂 .so/.om/.tflite/.glb）用 `vendor/SHA256SUMS.vendor` 校验，未经用户导入不随包分发（用户从原厂 APK 导入或本地内置已校验样本）。

---

## 10. 当前能力边界与未决项

1. **真 6DoF 已恢复（2026-12-03 修复）**：
   - **头部**：`libarvr_slam.so` 零 NPU 依赖（DT_NEEDED 仅标准 Android 库），新增 `cv10.head_slam=1` 与 `no_stock_sdk` 解耦，默认启用头部真 6DoF；旧逻辑把两者一起关是误伤。
   - **手部**：Level 2 软件 PnP（LED 光斑 → 真实平移）+ 每手 IMU 朝向 = 真 6DoF，已去掉阻挡它的 `hands != null` 门控。
   - **Level 2 现已升级为轻量 VIO 融合**（2026-12-03 双目攻坚）：每手 IMU 世界系加速度高频预测位置/速度，P3P/立体光学位姿按 inlier 质量低频校正，取代旧的硬拼接，帧间不再跳变（§3.7）。AI 光斑另做视觉左右分类，与 HID 分段交叉校验（镜像/标定交叉会告警），但 HID 仍是 IMU 权威源，不回退 BLE。
   - 完整能力仍需套件 LED 光斑可见 + 逐机标定；无光斑时降级到 Level 3/4（平移头锚式）。真机光学位姿精度待验收。
   - **诚实的边界**：本修复打通的是"真 6DoF 的数据路径"（头部 SLAM 载入、PnP 平移+IMU 朝向组合），
     但原厂 `libarvr_slam.so` 在无特征输入上会返回 `-1`/全零（协议文档 §头显输入的 Windows 离线探针已记录），
     所以**真机仍需真实双目场景 + 有效标定才能解出非零位姿**。代码路径通 ≠ 光学位姿一定有效，真机必须实测确认。
   - 20/20 JVM 自测（`tools/pnp-selftest/True6DoFSelfTest.java`）驱动真实 `readHand()` 验证通过上述路径。
2. **真机待验收**：Fold7 上外接 Y8、HiAI 模型加载、三设备有效位姿、SteamVR 图标最终显示需真头显确认。模拟器无法验证（无 `/dev/kvm`、无 kit USB）。
3. **逆向归档**：`vendor/cv10-kit-sdk/reverse-engineered/libctrl3dof.so` 仅参考，未集成、未提交。
4. **凭据安全**：历史对话明文出现的 GitHub token 应尽快吊销换发。

---

## 附录 A：关键 commit 索引

| commit | 内容 |
|---|---|
| `e12335c` | 每手 IMU 朝向独立（断点 C 修复） |
| `d539643` | 伪造数据端到端识别自测（21/21） |
| `f9f4e68` | 集中式 6DoF 修复说明文档 |
| `64441d3` | binding 纳入 SIMPLE_CONTROLLER（断点 A 修复） |
| `c369ddc` | 合成 grip（断点 B 兜底） |
| `2d95d0f`/`4a5a65b` | 纯 Java PnP/RANSAC |
| `b826b13` | 双尺度 FPN 检测器 |
| `48bc68e` | TFLite blob |
| `f4ff8e8`/`a443024` | 冻结时钟刷新、标定失败容忍 |

## 附录 B：源码文件地图

```
src/xrt/drivers/android/
  android_prober.c        # 设备枚举 + 6DoF/3DoF 手柄回退
  cv10_device.c           # 头显创建 + use_kit 判定 + readPose 轮询 + 头 worker
  cv10_controller.c       # 手柄 JNI轮询 + tracked 判定 + grip/aim pose + 手臂模型
  cv10_pose_models.c/.h   # CF20 手臂/固定/单次6DoF 位置模型
  cv10_gamepad.c          # 游戏手柄
src/xrt/state_trackers/oxr/actions/
  oxr_resolver_for_profiles.c   # interaction profile binding（ALVR 识别点）
src/xrt/targets/openxr_android/src/main/
  java/.../Cv10Kit*.java        # Java 追踪/算法/回退全链路
  cpp/cv10_kit_*.cpp            # JNI native 实现（SLAM/Hands/V4L2）
  cpp/cv10_spatial_launcher.cpp # 启动器/渲染
tools/pnp-selftest/             # 伪造数据 + IMU 自测
controller/                     # 硬件协议逆向文档 + 离线探针
```
