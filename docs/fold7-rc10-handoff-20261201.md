# Fold7 与 Monado CV10 rc.10 交接

2026-12-01，香港时间。主仓库 `main` 的 Monado CV10 子模块指向 `2f2123c71b9bacf4cf5515ce347255ee189fc102`，与运行时发布标签 `v0.1.4-rc.10` 一致。PiliPlus 和 Pocket XR CV10 继续使用各自当前的子模块提交和发布附件。

## 安装包

| 项目 | 值 |
| --- | --- |
| 发布和附件 | [Monado CV10 v0.1.4-rc.10](https://github.com/RayforLoy/Monado_CV10/releases/tag/v0.1.4-rc.10) · [ARM64 完整版](https://github.com/RayforLoy/Monado_CV10/releases/download/v0.1.4-rc.10/Monado-CV10-0.1.4-rc.10-arm64-v8a.apk) · [SHA256SUMS](https://github.com/RayforLoy/Monado_CV10/releases/download/v0.1.4-rc.10/SHA256SUMS) |
| 包名和版本代码 | `org.cv10.monado.out_of_process.launcher_preview`，113 |
| APK SHA-256 | `6e9db6c156532868d192c4383e979e33ab0385e9b77cc0b6a51413acc20ed9c3` |
| 签名证书 SHA-256 | `68365fa0904432aaa86a8904c691f9e6487414dc959786d72831a083b9f23fca` |
| 完整版内容 | 手机、CF20、原厂 6DoF 左右手 GLB，及九项定位资源。四个模型和九项资源均逐字节与构建输入核对，APK 通过 16 KiB ZIP 对齐检查。 |

预览包沿用 rc.9 的签名，可覆盖同签名安装并保留设置。Broker 和 Windows XInput 接收端可从上一版附件取得。[rc.9 配套工具](https://github.com/RayforLoy/Monado_CV10/releases/tag/v0.1.4-rc.9)

## 使用与复测

1. 全新安装后首次打开会进兼容性检查，之后从「设置 → 诊断 → CV10 兼容性检查」复查。诊断分别显示 Android 和 ABI、Vulkan、USB 控制与权限、DP 视频、外显时序和 Broker。若只有 USB，核对视频线、扩展坞输出口及系统外显模式。系统缺少 DP 能力证据时显示「待验证」。
2. Fold7 使用普通全功能 C-C 线或已验证的原厂线。原厂线使用辅助供电时先接电源，再接已解锁的手机。三星外接显示器选择「已镜像」。在 Broker 选择 **Monado CV10**，允许访问 HUAWEI GLASS HID，并在「设备」核对协商输出。
3. 首页「VR 音频输出」可选眼镜扬声器或系统默认，下次进入 VR 时生效。路由临时作用于 Android 媒体输出，因此同时播放的其他媒体也可能随之切换。点「录制头显」并响应 Android 播放捕获相关授权。文件保存到 `Movies/Monado CV10`，音轨取自当前 OpenXR 应用允许捕获的播放音频。也可从手机手柄长按菜单开始或停止录制。
4. 若使用「仅在 VR 会话中保持高刷」，开场前启动并授权 Shizuku。Android 持有刷新率及音频设置。退场时若 Shizuku 已关闭，启动后会完成待恢复操作。旧 Pocket XR 虚拟屏预览在标准 rc.10 构建中关闭。

## Fold7 实测

签名完整版覆盖安装到 Galaxy Z Fold7（SM-F9660），回读 APK 摘要与发布文件一致。覆盖更新后从设备首页启动，手动打开兼容性诊断，各项均通过，外显为 3200×1600、90 Hz。诊断功能构建此前在 Android 16 模拟器验证过干净安装首次进诊断、再次打开回首页，以及覆盖更新时保持常规入口。

原厂线的 USB 版本字段为 C9.53.6，测试时接有辅助电源。在基于 Khronos `hello_xr` 的音频测试应用中，运行期间停止 Shizuku。手机主屏仍为 120 Hz，CV10 面板仍为 90 Hz，图层实呈采样从约 89.24 次/秒变为约 89.96 次/秒。左镜片拍到样例蓝块。首轮启动时系统已枚举外显，但未建立录制所需的外显窗口，重新打开测试应用后恢复。

同一轮录下约 23.55 秒的 1600×800 双目 MP4，音轨为 AAC-LC、48 kHz 双声道。停止 Shizuku 前后都解码到约 659 Hz 测试音。退出应用后重新启动 Shizuku，测试前的自适应下限与原媒体输出设置恢复。

当前证据覆盖眼镜 USB 扬声器及手机外放两种选择的功能测试。蓝牙路由和接入实体定位套件后的实时 6DoF 仍待单独验证。[输出时序取样方法](../.agents/skills/cv10-openxr-port/references/fold7-device-check.md) · [rc.9 历史实测](fold7-rc9-handoff-20261129.md)

## 重新构建

更新主仓库 `main` 后运行以下命令，对齐子模块和标签。

```powershell
git submodule update --init --recursive
git -C ports/Monado_CV10 rev-parse HEAD
git -C ports/Monado_CV10 rev-parse 'v0.1.4-rc.10^{commit}'
```

在 Monado CV10 源码目录构建。先按构建说明配置 Android SDK、JDK 和 Eigen，再替换三处资源路径。

```powershell
.\gradlew.bat "-Pcv10Abi=arm64-v8a" "-Pcv10LauncherPreview=true" `
  "-Pcv10ControllerModel=<CF20 GLB>" "-Pcv10KitControllerModelDir=<左右手 GLB 目录>" `
  "-Pcv10KitSdkAssets=<包含 cv10-kit-sdk 的目录>" :src:xrt:targets:openxr_android:assembleOutOfProcessRelease
```

构建后执行 16 KiB ZIP 对齐并用原预览包证书签名，再核对包名、版本代码及 SHA-256。定位资源输入目录、模型命名和标定要求请参照构建说明。[完整资源清单](https://github.com/RayforLoy/Monado_CV10/blob/v0.1.4-rc.10/README.md) · [定位套件](../controller/README.md)
