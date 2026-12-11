# HUAWEI PC VR 助手 11.0.0.105 —— 原厂安装包解包快照

本目录是华为官方 PC VR 助手安装包的完整解包内容,仅作 6DoF 算法逆向审计与
离线诊断存档使用。所有文件按原厂安装包字节解出,未做修改。

## 来源与校验

| 项 | 值 |
|---|---|
| 名称 | `HwPCVRAssistant_11.0.0.105.zip` |
| 下载来源 | 华为消费者知识库 `contextNo=W00026754`(公开下载链接) |
| 安装包 SHA-256 | `01abe6b8e5ff71dd9d44b07348eacbbead86dd624bda9f3bedffb837fbc90b36` |
| 安装器 exe | `HwPCVRAssistant_11.0.0.105.exe`,SHA-256 `93070f41afe2a60dc17ed32e0785f212076895d9d2457a6d338e5172e97d10be` |
| 解包方式 | `innoextract -s`(Inno Setup 安装器) |
| 解包目录结构 | `app/`(运行时)、`tmp/`(安装器临时) |

安装器 exe 与仓库内 `firmware_update/official/6dof/HwPCVRAssistant_11.0.0.105.exe`
字节完全一致(同一 SHA-256),本目录保留的是**完整解包树**,而非仅主程序。

## 6DoF 算法位置

全部 6DoF 算法集中在
`app/steamVRDriver/huaweiVR/bin/win64/`,共 9 个 DLL + 2 份标定 XML + `XmlRead.exe`:

| 模块 | 导出 / 角色 |
|---|---|
| `HandlerDLL.dll` | `GetVR6DofInterface` —— 手部 6DoF 入口(ComplementaryFilter / P2pWrot) |
| `VR6DOF.dll` | `GetHwSlamClient` —— 6DoF 驱动、时间预测 |
| `arvr_slam.dll` | `GetSlamInterface` —— 头部 SLAM/BA/特征提取 |
| `Ceres.dll` | 非线性优化(BA) |
| `opencv_world452.dll` | P3PSolver 等视觉求解 |
| `HiORBLib.dll` | `ExtractFeature` —— ORB 特征提取 |
| `Hmd.dll` | `getHWVR6DofPose` —— 头部 6DoF 位姿 |
| `ControllerStatus.dll` | 手柄共享状态 |
| `driver_huaweiVR.dll` | SteamVR 驱动工厂 `HmdDriverFactory` |
| `vrglass-handler*.xml` | 逐台 IMU / 双目 / LED rig 标定 |

这 9 个 DLL 与 `tools/cv10-offload-host/vendor/win64/` 中随项目分发的核心 DLL
逐字节一致(已用 SHA-256 核对)。`tools/cv10-offload-host/vendor/win64/` 另外补齐了
原厂安装器不随附、由系统提供的 VC++ 运行库(`msvcp140*` / `vcruntime140*` /
`concrt140*`)以保证独立主机自包含。

`app/pcCastScreen/` 下的 DLL 属于投屏/显示链路(`GetIhwvrClient`、`DisplayPlugIn`,
以及 3DoF `getHWVRPose`),**不是** 6DoF 算法。

## 已知用途

- 审计"安卓端 6DoF 是否与原厂同源":见 `docs/cv10-6dof-vs-pc-audit.md`。
- 用原厂 DLL 跑无硬件 ABI 探针:见 `controller/probe-slam-head.py`,用法
  `python controller/probe-slam-head.py <本目录>/app/steamVRDriver/huaweiVR/bin/win64`
  (加 `--controllers` 测手部 6DoF;需在 64 位 Windows Python 下运行,亦可在 Wine 中)。
- 从安装包提取 DLL 更新 vendor:见 `tools/cv10-offload-host/copy-vendor.ps1`。

## 许可与归属

`app/steamVRDriver/huaweiVR/` 内二进制为华为原厂文件,版权归华为所有;此处仅作
互操作与诊断存档,不声明任何权利。目录内不含任何第三方开源许可证之外的内容变更。
