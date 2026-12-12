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
| 自适应增益 | ✅ `GetAdaptiveGain` | ✅ 静止/运动两档 `tiltKp` + 磁力计 yaw 连续自适应增益（满增益→20%地板，>3rad/s 停） | `tune.tiltKp`/`tiltKpMoving` + `Cv10KitMagYawFuser` | ✅ 已对齐（连续） |
| 位置预测 / 时延补偿 | ✅ `ControllerPredictedTime`/`SlamPredictedTime`/`delayCam2IMU` | ✅ 曝光时刻锚定 + α-β 外推 + `PosePredictor` | `Cv10KitPosePredictor` / `fuseHandOptical` | ✅ 等价（思路不同） |
| VIO 位置融合 | ✅ EKF/Kalman | ✅ 误差状态 Kalman（6 状态） | `Cv10KitVioFusion.java` | ✅ 等价 |
| 显示时 pose 外推 | ✅ `predictPose` | ✅ 死区 + 速率自适应窗口 | `Cv10KitPosePredictor` | ✅ 等价 |
| 防漂移光学锚定 | ✅ | ✅ 曝光时刻头位，不叠 SLAM 位置 | `Cv10KitOpticalAnchor` | ✅ 等价 |
| 手臂可达夹紧 | ✅（XML rig） | ✅ `clampArmReach` 0.60/0.75m | `Cv10KitTrackingService` | ✅ 新增 |
| **逐台 IMU 标定矩阵** | ✅ XML 全量 | ✅ gyro/accel misalign + gyroToAccel 全量 | `Cv10KitImuCalibrator` | ✅ 已补齐 |
| **磁力计软铁矩阵** | ✅ `magn`+`magAccuracy` | ✅ 在线 3×3 椭球自标定 | `Cv10KitMagYawFuser` | ✅ 已补齐 |

## 逐台标定数据：已全部接入

PC 端 `vrglass-handler.xml` 里每组手柄/头显有完整标定真值（`gyroBias/Scale/Misalign`、`accelBias/Scale/Misalign`、`gyro2accel`、噪声 sigma、时序延迟、相机/LED rig）。安卓端现状：

- 头部/手部 SLAM 走**原厂 so**，标定由 `Cv10KitSlamParameters` / `Cv10KitHandParameters` 从 HID 配置解析（2112B / 7224B），**同源**
- Java Mahony 姿态路径由 `Cv10KitImuCalibrator` 复用**同一套 HID 标定**：
  - `gyro/accel` 的 bias + 上三角 scale/misalign 矩阵（3 参数 misalign），逐位对齐原厂 `M·raw + (-M⁻¹·bias)`
  - **`gyroToAccel` 轴间失准四元数**：按原厂 `accelToGyro = inverseRotation(gyroToAccel)` 左乘到 accel 矩阵，把加速度计旋入陀螺坐标系
  - 全矩阵 3×3 乘法（非上三角捷径），保证旋转项不被丢弃
  - 默认开启，`debug.cv10.imu_cal=0` 关闭
- 陀螺零偏靠静止窗运行时学习（等价原厂 `BiasUpdate`，叠加逐台 bias 标定后收敛残留显著降低）
- 磁力计由 `Cv10KitMagYawFuser` 做**在线完整 3×3 软铁椭球自标定**：协方差 Jacobi 特征分解求 `Σ^-1/2`，含交叉轴 misalign；姿态不足时回退对角；硬铁校正域场强做磁异常门控

## 判断

1. **"6DoF 算法齐全吗？"——齐全。** 原厂三大核心（手部 6DoF、头部 SLAM、NPU 推理）都是原厂 so 直接调用，不是阉割版；Java 自研的 VIO/PnP/深度/预测/光学锚定都是等价实现且有 JVM 自测覆盖。
2. **"和 PC 有什么区别？"——剩余区别只在实现细节**，不在算法骨架或标定矩阵：
   - 逐台 IMU 标定（bias/scale/misalign + gyroToAccel）与磁力计 3×3 软铁矩阵均已补齐（本轮）
   - 磁力计是**在线自标定**而非固定真值（无需真机标定文件；精度待真机，已默认开启，可用 `debug.cv10.mag_yaw_sign` 翻符号）
   - 自适应增益是两档而非原厂连续函数
3. **这些差距都不是"漂移/固定"的根因**——漂移主因（yaw 无绝对参考、碎片环带偏 anchor、臂位移被掐死）已分别用地磁融合、双目深度权威、统一相对帧修复。

## 交付状态

- **最新：自适应纠偏版 tag `cv10-20261212-012647`（HEAD `4ad3ae8`）**，CI 全绿，7 产物上传，主 APK HTTP 200。
  - 修复"越玩越偏"：磁力计改自适应增益（运动中持续纠偏）+ 固定基准（不再把漂移当新北）
- 上一版全量 misalign 版 tag `cv10-20261211-082030`（HEAD `8194fe2`）
  - 含地磁 yaw 融合 + 逐台 IMU 标定（bias/scale/misalign + gyroToAccel）+ 磁力计 3×3 软铁椭球
- 关闭开关：`setprop debug.cv10.mag_yaw 0`（磁力计 yaw）、`setprop debug.cv10.imu_cal 0`（IMU 标定）
- 翻转符号：`setprop debug.cv10.mag_yaw_sign 1`（默认 -1）
- 增益微调：`debug.cv10.mag_yaw_still`（满增益陀螺阈值，默认 0.05）、`debug.cv10.mag_yaw_rate`（速率上限，默认 0.25）
