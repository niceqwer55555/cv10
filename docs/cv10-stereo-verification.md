---
title: CV10 双目攻坚：验证方案与真机步骤
doc_type: verification / runbook
audience: AI-agent + human maintainer
updated: 2026-12-03
repo: niceqwer55555/cv10
related_docs:
  - cv10-full-stack.md            # 全栈工作链
  - cv10-6dof-hand-fix.md         # 手柄识别修复
  - ../controller/kit-6dof-protocol.md  # 双目/标定原始字节协议
device: Galaxy Z Fold7 (Android 15+) + HUAWEI VR Glass CV10 + 定位套件 kit
---

# CV10 双目攻坚：验证方案与真机步骤

本文说明"双目"两条战线的**代码现状、判定标准、真机验证步骤**。分两部分：手部双目立体 PnP（已实现，纯软件）与头部双目 SLAM（原厂库，需真机特征/标定）。

## 1. 手部双目立体 PnP（本次新增，代码已打通）

### 1.1 原理与价值
原 `Cv10KitPnp` 只用 camera0 单目：LED 环近似平面，深度靠 IMU 锚点 + 几何启发式猜测，误差厘米级且依赖锚点质量。新增 `Cv10KitStereoPnp` 用**两个相机**：

1. camera0/camera1 各自跑 TFLite 光斑检测；
2. 用 monocular P3P 粗解建立"LED↔blob"关联（与检测顺序无关）；
3. **用视差预测解决双目镜像配对歧义**（关键：水平双目下同名点行相同，纯行匹配会把环形 LED 配成镜像）——正确的视差 `u0-u1 ≈ fx·B/Z`；
4. 双目三角测量得真实深度；
5. **旋转沿用每手 IMU 锚点**（LED 环 45° 循环对称，3D-3D Kabsch 无法确定绕法线旋转，这和原厂 P2pWrot 同理），**平移用双目三角测量质心**。

**结果**：真实平移 + 真实每手朝向 = 完整手部 6DoF，不依赖 NPU/BLE/相机光斑以外的任何私有库。

### 1.2 关键几何事实（为什么这么设计）
- 双目基线来自两相机 `Tbc`（相机→定位器 IMU）平移分量之差，`tbc` 四元数范数已验证为 1。
- **LED 环是循环对称的**：纯 Kabsch 会把旋转解成 45° 的整数倍（自测 T3 早期失败正是 95°≈2×45° 循环错配）。所以旋转必须由 IMU 提供。
- 视差配对若只用行距离会镜像错配（自测诊断：disp 从 +60px 变成 -30px）。已用视差预测修正，0.3px 噪声下平移误差 **1.4 mm**。

### 1.3 开关（system property）
| 属性 | 默认 | 作用 |
|---|---|---|
| `cv10.stereo_pnp` | `1` | 双目立体 PnP 总开关；`=0` 回退单目 PnP |
| `cv10.pnp_solver` | `1` | 软件 PnP 总开关 |
| `cv10.hand_imu_orientation` | `1` | 每手 IMU 朝向（也是双目解的旋转锚点） |

### 1.4 自测证据（JVM，无需真机）
```
StereoPnpSelfTest: 14/14 PASS
  噪声 0.0px → 平移误差 0.0mm,  inliers 8/8
  噪声 0.3px → 平移误差 1.4mm,  inliers 8/8   (rms 0.0040m)
  噪声 1.0px → 平移误差 ~1mm,   inliers 7/8
```
编译命令见 `tools/pnp-selftest/README.md`。真实 `Cv10KitTrackingService.java`（含集成）已用 Android stub 编译通过。

### 1.5 真机验证步骤
1. 装含本次修复的 APK，启动 OpenXR 6DoF kit 会话（HomeActivity 会自动拉起双手 worker）。
2. logcat 过滤 `CV10_PNP`：
   - `stereo baseline=0.0xxx m` → 双目标定成功、基线合理（几 cm）。
   - 若 `stereo baseline implausible` → Tbc 异常，双目自动回退单目，检查标定。
3. logcat 过滤 `CV10_STEREO_PNP`：
   - 每 2 秒一行 `R/L matched=8 tri=8 depth=0.5xx rms=0.00xx inliers=8/8 t=(...)` → 双目解算成功。
   - `too-few-inliers` → 光斑关联失败（视野内 LED 太少或标定错），回退单目。
4. logcat 过滤 `CV10_HAND_POSE`：state 脱离 255、`source=PNP` 且位姿随手柄真实移动 → 手部真 6DoF 生效。

### 1.6 边界
- 双目仍需要**视野内至少 5 个 LED 光斑**（双手各自）；手柄完全不在相机视野时无法解算，回退 IMU/合成 grip。
- 平移是**相机坐标系经头位姿锚定到 HMD**（`pnpToHmd`），头部无有效位姿时用名义头位姿，绝对精度依赖头部 SLAM。

## 2. 抓帧与离线分析工具（本次新增）

### 2.1 真机抓帧
诊断页"Cv10 Kit Activity"→"Sample OV580 camera · 采样 OV580 相机"按钮：5 秒采样窗口内现在会保存**连续最多 20 帧**双目到一个 zip：
```
f000-camera0.y8 / f000-camera1.y8 / f000-frame.txt ...   (每帧左右目 + 元数据)
manifest.txt   (帧数、分辨率)
SHA256SUMS     (每个 y8 的 sha256)
```
路径经 logcat/界面显示（通常在 `getExternalFilesDir("kit-stereo")`）。
配合"Read kit calibration · 读取套件校准"导出的标定 zip（含 `calibration.bin`）一起用于离线分析。

### 2.2 离线分析
`tools/pnp-selftest/StereoPnpSelfTest.java` 提供合成双目帧的端到端验证；真机抓帧后可用相同求解器（`Cv10KitStereoPnp`）在 JVM 上按帧喂入光斑坐标复算位姿，核对 `CV10_STEREO_PNP` 日志。纯 Java，无 Android/native 依赖。

## 3. 头部双目 SLAM（原厂 libarvr_slam.so，需真机验证）

### 3.1 现状
头部走原厂 `libarvr_slam.so`：`nativeImu(head)` + `nativeStereo(camera0, camera1)` → `nativePose()`。该库 `DT_NEEDED` 仅标准 Android 库，**零 HiAI/NPU 依赖**；`cv10.head_slam=1`（默认）已与 `no_stock_sdk` 解耦（详见 cv10-6dof-hand-fix.md）。

### 3.2 返回码语义（`Cv10KitSlam.java`）
| 返回 | 含义 | 处理 |
|---|---|---|
| `nativeImu/nativeStereo = 0` | 接受 | 继续 |
| `nativePose = 0` + `valid()` | 有有效视觉位姿 | 更新 `latest`（头部真 6DoF） |
| `nativePose = -1` + 全零 | 无有效视觉位姿（无特征/标定差） | `readPose()` 返回 0 → 头部降级 3DoF |

`poseStatus()` 输出：
- `No valid visual pose (query returned -1).` → 原厂库没解出位姿（**最常见，属正常边界**，非 bug）。
- `SLAM pose at ... state x/y Position (...)` → 解出有效位姿。

### 3.3 真机判定标准
- logcat `CV10_6DOF_PROBE`：`head SLAM session created (real head 6DoF available)` → SLAM 已加载。
- 若随后 `poseStatus()` 仍 `No valid visual pose (-1)`：**库加载成功但没解算**，需检查：
  1. 双目画面是否有足够纹理特征（纯色/黑暗/快速运动 → 解不出）；
  2. 逐机标定是否有效（`stereo baseline` 是否合理、tbc 四元数范数≈1）；
  3. 用 §2 抓帧的原始数据 + "Replay head SLAM · 离线回放头显 SLAM"按钮回灌原厂库，确认是数据问题还是实时时序问题。
- 若 `readPose` 拿到非零位姿且随转头变化 → 头部真 6DoF 生效。

### 3.4 降级行为（已实现，优雅）
头部 SLAM 无位姿时，native 侧 `cv10_device.c` 取不到 `kit_history` 会走 USB-IMU 3DoF 并清 `POSITION_VALID_BIT`；手部仍由双目 PnP + IMU 保持 tracked。即：**头部降级 3DoF 不会让手柄变灰**——这是与最初"手柄灰"问题的关键区别。

## 4. 结论
- 手部双目：代码链路打通 + 14/14 自测 + 集成编译通过；真机需验 `CV10_STEREO_PNP`/`CV10_PNP` 日志。
- 头部双目：原厂库零 NPU 依赖、开关已解耦；真机能否解出有效位姿取决于特征与标定，用抓帧+回放工具定位。
- 两条线都不依赖 HiAI/NPU；最坏情况优雅降级 3DoF，手柄保持可用。
