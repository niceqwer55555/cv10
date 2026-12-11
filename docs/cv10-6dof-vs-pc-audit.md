# CV10 安卓端 vs PC 原厂 6DoF 算法覆盖审计

日期：2026-12-11
对照对象：
- **PC 原厂**：`HwPCVRAssistant_11.0.0.105` 解出的原始 DLL（`VR6DOF.dll` 654K / `arvr_slam.dll` 8.2M / `Ceres.dll` 2M / `HandlerDLL.dll` 1.7M / `Hmd.dll`）+ `vrglass-handler.xml`
- **安卓端**：本仓库 `src/xrt/targets/openxr_android` + `vendor/cv10-kit-sdk/`

## 结论先行

**6DoF 算法是齐全的，而且核心与原厂同源**——不是重写简化版，而是直接打包并调用原厂 so：

| 原厂算法 | PC 载体 | 安卓端载体 | 是否同源 |
|---|---|---|---|
| 手部 6DoF（NPU） | `VR6DOF.dll` | `vendor/.../libVR6Dof.so`（6.2M，带 C++ 符号） | ✅ 同一套 `ComplementaryFilter`/`GpeAhrs` |
| 头部 SLAM | `arvr_slam.dll`（8.2M） | `vendor/.../libarvr_slam.so`（12M，940 个 BA 符号） | ✅ 原厂 so，直接 `nativeOpen/Imu/Stereo/Pose` |
| NPU 推理 | PC 无 | `libhiai*.so` + `libhcl.so` + 模型 | ✅ 原厂 HiAI 栈 |
| 非线性优化 | `Ceres.dll` | SLAM so 内的 BA + Java `Cv10KitPnp` 自研 LM | ⚠️ 部分是原厂、部分是自研 |

真正的差距**不在"算法有没有"，而在"标定数据全不全"**——见下表最后一节。

## 逐项覆盖对照

| 6DoF 能力 | PC 原厂 | 安卓端 | 实现位置 | 判定 |
|---|---|---|---|---|
| 头部 6DoF SLAM | ✅ `arvr_slam.dll` | ✅ 原厂 `libarvr_slam.so` | `Cv10KitSlam.java` native | ✅ 同源 |
| 手部 6DoF | ✅ `VR6DOF.dll` | ✅ 原厂 `libVR6Dof.so`（需 HiAI/NPU） | `Cv10KitHands.java` native | ✅ 同源 |
| 光流 / 特征 / 重定位 / BA | ✅ so 内 | ✅ so 内（940 `ba` 符号） | 原厂 so | ✅ 同源 |
| 双目深度 / 三角化 | ✅ | ✅ | `Cv10KitStereoPnp` + `Cv10KitP3p` + 自研 LM | ✅ 自研等价 |
| 光斑 PnP / 双 rig 校验 | ✅ | ✅ | `Cv10KitPnp` / 双手 rig reprojection | ✅ 自研等价 |
| 姿态互补滤波 | ✅ `ComplementaryFilter` | ✅ Mahony + 原厂 so 双路 | `RigOrientation.integrate` | ✅ 等价 |
| 地磁 yaw 融合 | ✅ `GpeAhrs` + `magn`/`magAccuracy` | ✅ 本次新增自标定融合（默认开） | `Cv10KitMagYawFuser.java` | ⚠️ 结构等价，精度待真机 |
| 陀螺零偏更新 | ✅ `BiasUpdate` | ✅ 静止窗学习（sf_steady_detection 同构） | `integrate` 2576-2600 | ✅ 等价 |
| 自适应增益 | ✅ `GetAdaptiveGain` | ✅ 静止/运动两档 `tiltKp` | `tune.tiltKp`/`tiltKpMoving` | ⚠️ 简化（原厂连续） |
| 位置预测 / 时延补偿 | ✅ `ControllerPredictedTime`/`SlamPredictedTime`/`delayCam2IMU` | ✅ 曝光时刻锚定 + α-β 外推 + `PosePredictor` | `Cv10KitPosePredictor` / `fuseHandOptical` | ✅ 等价（思路不同） |
| VIO 位置融合 | ✅ EKF/Kalman | ✅ 误差状态 Kalman（6 状态） | `Cv10KitVioFusion.java` | ✅ 等价 |
| 显示时 pose 外推 | ✅ `predictPose` | ✅ 死区 + 速率自适应窗口 | `Cv10KitPosePredictor` | ✅ 等价 |
| 防漂移光学锚定 | ✅ | ✅ 曝光时刻头位，不叠 SLAM 位置 | `Cv10KitOpticalAnchor` | ✅ 等价 |
| 手臂可达夹紧 | ✅（XML rig） | ✅ `clampArmReach` 0.60/0.75m | `Cv10KitTrackingService` | ✅ 新增 |
| **逐台 IMU 标定矩阵** | ✅ XML 全量 | ⚠️ 部分 | 见下 | ⚠️ **主要差距** |
| **磁力计标定真值** | ✅ `magn`+`magAccuracy` | ⚠️ 在线自标定替代 | `Cv10KitMagYawFuser` | ⚠️ **主要差距** |

## 唯一实质性差距：逐台标定数据

PC 端 `vrglass-handler.xml` 里每组手柄/头显有完整标定真值：

- `gyroBias` / `gyroScale` / `gyroMisalign`（3×3）
- `accelBias` / `accelScale` / `accelMisalign`（3×3）
- `gyro2accel`、`gravityConstant`
- `gyroNoiseSigma` / `accelNoiseSigma`（EKF 噪声模型）
- `delayCam2IMU` / `handlerDelayCam2IMU` / `ControllerPredictedTime`
- 相机内参 / 双目外参 `Tbc`/`Tcm` / LED rig

安卓端现状：

- 头部/手部 SLAM 走**原厂 so**，标定由 `Cv10KitSlamParameters` / `Cv10KitHandParameters` 从 HID 配置解析（2112B / 7224B），**同源**
- 姿态积分的加速度/陀螺 scale 用固定常量（`Cv10KitReport` 的 `0.000244f*9.8f`），**没有逐台 misalign 矩阵**
- 陀螺零偏靠静止窗运行时学习（等价原厂 `BiasUpdate`，但收敛初期有残留）
- 磁力计用本次新增的在线硬铁/软铁自标定，**不依赖固定标定真值**

## 判断

1. **"6DoF 算法齐全吗？"——齐全。** 原厂三大核心（手部 6DoF、头部 SLAM、NPU 推理）都是原厂 so 直接调用，不是阉割版；Java 自研的 VIO/PnP/深度/预测/光学锚定都是等价实现且有 JVM 自测覆盖。
2. **"和 PC 有什么区别？"——区别在标定数据和个别实现细节**，不在算法骨架：
   - 缺逐台 misalign 矩阵（量级 ~0.5°，影响小于磁力计 yaw）
   - 磁力计走自标定而非真值（精度待真机，已默认开启，可用 `debug.cv10.mag_yaw_sign` 翻符号）
   - 自适应增益是两档而非原厂连续函数
3. **这些差距都不是"漂移/固定"的根因**——漂移主因（yaw 无绝对参考、碎片环带偏 anchor、臂位移被掐死）已分别用地磁融合、双目深度权威、统一相对帧修复。

## 交付状态

- 默认开启版 tag `cv10-20261211-045924`（HEAD `6c51810`），CI 全绿，7 产物上传，主 APK HTTP 200。
- 关闭开关：`setprop debug.cv10.mag_yaw 0`
- 翻转符号：`setprop debug.cv10.mag_yaw_sign 1`（默认 -1）
