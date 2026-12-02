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
        │ 标记点 2D↔3D + 尺度初值 + LM 精修 + IMU 旋转锚定
        ▼
手部位姿 → tracked → native 上报 → SteamVR
```

关键点：套件标定里本来就有 **16 个 LED 的 3D 坐标**（`HandCalibration.ledPositions`）和相机
内参 `[fx,fy,cx,cy]`（`CameraCalibration.intrinsics`），配合 TFLite 光斑检测输出的 2D 像素，
足以纯软件解出刚体位姿，无需任何 NPU。

## 位姿来源优先级（`Cv10KitTrackingService.readHand`）

| 级别 | 来源 | 说明 |
|---|---|---|
| 1 | SDK 真值 | 原厂位姿有效时使用（真 6DoF） |
| 2 | 软件 PnP | SDK 失效时，由 LED 光斑几何解算真实平移 |
| 3 | 头锚合成 grip | 前两级都不可用时，固定偏移，仅保证图标亮、按键可用 |

系统属性开关：

- `cv10.pnp_solver=0` — 关闭软件 PnP，退回原两级逻辑
- `cv10.synthetic_grip=0` — 关闭头锚合成 grip

## 伪造数据闭环自测（无需真机）

`PnpSelfTest.java` 用已知真值位姿把 3D LED 投影成 2D 光斑，加上像素噪声、随机丢弃 25%
光斑、打乱顺序、故意给一个错误种子，再求解并与真值比较：

```bash
cd <repo>
SRC=src/xrt/targets/openxr_android/src/main/java/org/freedesktop/monado/openxr_runtime
javac -d /tmp/pnp-test \
  "$SRC/Cv10KitPnp.java" "$SRC/Cv10KitFakeBlobs.java" \
  tools/pnp-selftest/PnpSelfTest.java
java -cp /tmp/pnp-test org.freedesktop.monado.openxr_runtime.PnpSelfTest
```

最近一次结果（3/3 通过）：

| 用例 | 结果 |
|---|---|
| 无噪声 | rms 0.012px, 17/17 inliers, 角度误差 0.11°, 平移误差 0mm |
| 噪声+25%遮挡+错误种子 | rms 0.914px, 8/8 inliers, 角度误差 0.86°, 平移误差 0.3mm |
| 8 组随机位姿 | 8/8 收敛，最差角度误差 3.06°, 最差平移误差 3.6mm |

> 说明：LED 是近似共面的环形阵列，绕法线旋转与深度尺度从 2D 弱可观。运行时用手部/头显 IMU
> 朝向作为软锚（rotation anchor）来解算；这是自测中"IMU 朝向带几度噪声"一项模拟的情形。
> 相机坐标系到 HMD 坐标系的安装外参需用真机标定一次（`pnpToHmd` 目前用近似轴映射）。

## 涉及文件

- `Cv10KitPnp.java` — 纯 Java PnP 求解器（LM + Huber + IMU 锚定 + 尺度初值）
- `Cv10KitFakeBlobs.java` — 伪造数据生成器（投影/噪声/遮挡/打乱）
- `Cv10KitTrackingService.java` — 三级位姿回退接入
- `PnpSelfTest.java` — JVM 可运行自测
