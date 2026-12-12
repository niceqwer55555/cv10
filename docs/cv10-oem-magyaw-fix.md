# 华为 VR 原厂姿态算法逆向与磁力计 yaw 漂移修复

日期：2026-12-11

## 1. 背景与问题

真机反馈：手柄仍存在**朝向漂移**（静止时缓慢旋转）与**位置固定/悬空**。此前的位置侧修复
（`a57fcee` 可达球夹紧、`d34bc19` 碎片环深度、`5fbf162` tilt 修复）覆盖了位置与 pitch/roll，
但 yaw 一直缺一个**绝对参考**：6 轴 IMU 只能靠陀螺积分 yaw，静止时残余零偏
（代码注释：`0.005 rad/s → ~18°/min`）会持续积分成可见漂移。

`Cv10KitTrackingService` 早有注释：磁力计 `Cv10KitReport.Hand.mx/my/mz` 只打 `CV10_MAG_RAW`
日志没接入，因为 HID 字段是**无符号 16 位**（偏移 0x11/0x13/0x15），符号和 scale 都未记录。

## 2. 逆向资料与证据链

用户提供了三批资料，逐一核实：

| 资料 | 内容 | 价值 |
|---|---|---|
| `HuaweiVR_Full_Package.zip` | 升级器(刷机/RSA验签/DFU)逆向 + 43 脚本 + C# 源码重建 | 与位姿无关 |
| `work.rar` | PC VR 驱动的**重建桩 DLL**（内部实现被 stub 替换，1万+ stubs） | 仅剩接口/字符串 |
| 华为知识库 `W00026754` | `HwPCVRAssistant_11.0.0.105.exe`，Inno Setup → 解出**原始未修改 DLL** | 核心真货 |

关键发现（全部来自原始二进制 / XML，可复现）：

### 2.1 原厂姿态算法结构（`vendor/cv10-kit-sdk/libVR6Dof.so`，带完整 C++ 符号）

- 姿态融合用 **`ARVR_CONTROLLER::ComplementaryFilter`**（互补滤波），不是简单 Mahony：
  - `BiasUpdate` — 零偏更新
  - `GetAdaptiveGain` — 按运动状态自适应增益
  - `GpeAhrs(...)` — **地磁 AHRS 融合**（geomagnetic + AHRS），即 yaw 绝对参考
  - `UpdateWithAhrs` / `VioCorrection` / `GetMeasurement`
- `ImuPreProc::CompensateImu` — 3×3 标定矩阵补偿 `M·v + b`（scale+misalign+bias）
- `Hmd.dll` 导出数据格式含 **`magn:x,y,z,magAccuracy`** —— 磁力计是接入算法的，且带精度字段

### 2.2 原厂逐台 IMU 标定（`vrglass-handler.xml`）

三组标定（头显 locator + 左右手柄），每组：
```xml
gyroBias / gyroScale / gyroMisalign
accelBias / accelScale / accelMisalign
gyro2accel / gyroNoiseSigma / accelNoiseSigma / gyroBiasSigma
gravityConstant=9.8, delayCam2IMU=-0.0299, handlerDelayCam2IMU=-0.032
```
gyroBias 量级 `0.003~0.009 rad/s` —— **正是 CV10 注释里"残留 0.005 rad/s"的来源**。
原厂是逐台标定后减掉零偏，CV10 端只靠运行时慢学习（只消 ~90%）。

### 2.3 推论

原厂解决 yaw 漂移 = **磁力计绝对参考（GpeAhrs）+ 逐台 IMU 标定**。
CV10 缺的是前者（后者有部分 scale + 运行时 bias 学习）。

## 3. 修复实现

### 3.1 新增 `Cv10KitMagYawFuser.java`（纯 Java，无 Android 依赖）

对齐原厂 `GpeAhrs` 思路，但用**在线自标定**摆脱对未知固定 scale 的依赖：

1. **硬铁/软铁自标定**：长窗口跟踪每轴 min/max，`center=(max+min)/2` 为硬铁偏置，
   `radius=(max-min)/2` 为软铁尺度。至少有 2 轴出现 spread 才认为标定有效
   （水平罗盘绕垂直轴旋转只改变两轴，符合物理）。
2. **倾斜补偿**：用当前姿态把磁力计转到世界系，取水平投影算磁北。
3. **闭环 yaw 融合**：锁定首个有效水平航向为参考，把航向误差经比例+限幅后作为
   world-Y 修正速率；**参考固定不跟随**（旧版缓慢跟随会把漂移"合法化"为新风北，
   导致漂移永远追不回来）。
4. **自适应增益 + 磁异常门控**（见第 7 节）：陀螺速率仅决定增益大小而非开关
   （静止满增益、运动降到不低于 20% 的地板增益、剧烈旋转 >3 rad/s 才停）；磁场强度
   偏离基线（磁干扰）→ 不修正。
5. **强守卫**：NaN/非法四元数/磁力计、未标定、场近垂直 → 返回 0。
6. **符号可调**：`setSign()`，默认 -1；依赖四元数约定，真机可用属性翻转无需重编译。

### 3.2 接入 `Cv10KitTrackingService`

- `Tunables` 加开关与增益，**`debug.cv10.mag_yaw` 默认 0（关闭）**。
- `RigOrientation.integrate(Hand)`：`observe` 磁力计 → 计算修正 → 以
  `quatMul(dq, q)`（world-Y 左乘）叠加到四元数。**关闭时逐字节走原路径**。
- `reset()` 重置 fuser 与时间戳。

调试属性：
```
debug.cv10.mag_yaw=1        # 开启（默认0）
debug.cv10.mag_yaw_sign=-1  # 符号，漂移变大就改 1
debug.cv10.mag_yaw_still=0.05   # 静止判定陀螺阈值(rad/s)
debug.cv10.mag_yaw_rate=0.25    # 修正速率上限(rad/s)
debug.cv10.mag_yaw_warmup=600   # 自标定预热样本数
```

## 4. 验证

- `MagYawSelfTest` **16/16**：含标定收敛、闭环符号、运动/磁异常门控、NaN 守卫、
  以及**精确模拟服务接入路径**（dtNs→秒换算 + quatMul 左乘）的闭环收敛。
- 修复过程中发现并修正了一个单位 bug（`dtNs` 纳秒转秒应为 `1e-9`，误写 `1e-6`），
  T10 专门守住这一点。
- 回归：`GyroDeadbandSelfTest` 18/18、`HandImuSelfTest` 全过。

## 5. 真机启用步骤（诚实边界）

沙箱**无任何真机磁力计样本**（`CV10_MAG_RAW` 历史日志全为 0 / 合成数据），
无法离线拟合出原厂那种固定 scale/符号——这正是采用在线自标定的原因。启用流程：

1. 抓日志确认磁力计有数据：
   ```
   adb logcat | grep -E "CV10_MAG_RAW|CV10_GYRO_RAW" > mag.txt
   ```
   静止手柄时应看到 `raw=(x,y,z)` 三轴有非零读数；把手柄各方向转一圈让三轴都有变化。
2. `adb shell setprop debug.cv10.mag_yaw 1`，观察静止 yaw 是否收敛。
3. 若漂移**变大**，符号反了：`setprop debug.cv10.mag_yaw_sign 1`。
4. 若修正太慢/太快，调 `mag_yaw_rate`。

确认后，把这些属性固化为代码默认值即可默认开启。

## 6. misalign 标定矩阵补全（后续轮次）

本修初始版本只用了 IMU 的 bias + 对角 scale、磁力计的对角软铁。后续按"与 PC 全部对齐"
补齐了三处 misalign：

1. **IMU gyro/accel misalign**：`Cv10KitImuCalibrator` 用与 `Cv10KitSlamParameters` 一致的
   上三角 scale/misalign 矩阵 + `M·raw + (-M⁻¹·bias)`，逐位等价原厂；默认开启（`debug.cv10.imu_cal=0` 关）。
2. **gyroToAccel 轴间失准**：把原厂 `accelToGyro = inverseRotation(gyroToAccel)` 四元数左乘到
   accel 标定矩阵，把加速度计旋入陀螺坐标系；`apply()` 改为完整 3×3 乘法（上三角捷径会丢旋转项）。
3. **磁力计完整 3×3 软铁**：`Cv10KitMagYawFuser` 从 per-axis min/max 升级为协方差 Jacobi
   特征分解求 `W = Σ⁻¹⁄²` 的在线椭球拟合，含交叉轴 misalign；姿态不足时回退对角；磁异常门控
   改用硬铁校正域场强 `|m-mean|`，避免白化长度随姿态波动造成误杀。

自测：IMU 18/18、磁力计 20/20（含交叉轴剪切闭环收敛）、GyroDeadband 18/18。

- **PC 集中方案**（用户另一问）：原厂 PC `VR6DOF.dll` 确实把 IMU/SLAM/图像集中处理，
  架构可行；但无论数据放哪算，标定与磁力计参考都必须在，本修复补的正是这个核心。

## 7. 真机"越玩越偏"根因与修复（2026-12-12）

补齐全部 misalign 矩阵后真机仍反馈"越玩越偏"（累积漂移）。定位到问题**不在公式/标定，
而在磁力计修正被两个逻辑 bug 废掉**——它虽然默认开启，实际在游戏中几乎从不生效：

1. **静止门控卡死（主因）**：旧 `correction()` 首行 `if (gyroMag > 0.05 rad/s) return 0`。
   玩游戏时手柄一直在动，gyro 远超过 0.05，于是修正**每帧都被丢弃**。而陀螺零偏学习
   同样只在静止窗（`gyroMag<0.06 && gyroDevAvg<0.004`）进行，游戏中也不更新。两者叠加，
   残余零偏（`~0.008 rad/s`）全程无对抗地积分，就是"越玩越偏"。
   PC 原厂 `GetAdaptiveGain` 是**运动时增益变小但持续修正**，不是"静止才修"。
2. **基准自我吸收（次因）**：旧代码每帧 `refHx += 0.001*(hx-refHx)` 把锁定基准拉向当前读数，
   修正生效后读数与基准一起收敛到"已漂移"的方向，漂移被当成新北，永远追不回。

**修复**（`Cv10KitMagYawFuser`，纯内部逻辑，对外 API/开关不变）：

- 自适应增益：`gyroMag <= stillGyroRad` 满增益；到 `FAST_GYRO_CUTOFF=3.0 rad/s` 线性降到
  `MOTION_GAIN_FLOOR=0.20` 地板；`>3.0 rad/s` 剧烈旋转才停止修正（AHRS 不可信时保护）。
- 修正速率 `sign*err*0.5*gain` 乘上运动增益，使漂移在游戏中持续被 bleed off。
- 移除参考基准的每帧自我吸收，锁定后**固定不变**。

自测：`MagYawSelfTest` **25/25**（新增 T14 运动中与残余零偏对抗下漂移有界、T15 基准多次
修正后保持稳定、T16 静态漂移无残差收敛；并把旧 T4 "运动即停修"改为"运动中仍修正、
剧烈旋转才停"）。IMU 18/18、GyroDeadband 18/18 无回归。

> 说明：这是"按 PC 自适应增益对齐"的算法修复，最终效果仍需真机确认。若真机反而更偏，
> 优先用 `setprop debug.cv10.mag_yaw_sign 1` 翻符号；若怀疑磁力计基准在开机时已漂移，
> 重开一次会话让 fuser 重新 latch。
