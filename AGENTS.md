# 跨电脑协作指南

项目当前目标是在 Galaxy Z Fold7 上用标准 OpenXR 应用驱动 HUAWEI VR Glass CV10。另一台电脑接手时，以 Git 提交、发布附件摘要与实机读数对齐进度。四个会话的工作索引见 [README](README.md)。

## 接手工作树

主项目的 `main` 固定 Monado CV10 v0.1.4-rc.11、PiliPlus CV10 RC6 和 CV10 Spatial Desk 1.6.33。在仓库根目录运行以下命令，核对未提交工作、与远端的差距以及各子模块提交。[发布版本及 Fold7 复测](docs/fold7-rc11-handoff-20261201.md) · [首次检出和初始化子模块](README.md#android-源码与安装包)

```powershell
git fetch origin --tags
git status --short --branch
git log --oneline --left-right HEAD...origin/main
git ls-tree HEAD ports/Monado_CV10 ports/piliplus_monado ports/pocket-xr-cv10
git -C ports/Monado_CV10 describe --tags --always
```

已在协作分支且工作树干净、仅落后时，用 `git pull --ff-only` 同步。遇到两端都有提交或本地改动时，先核对差异，保留其他会话的工作。交接时分别记下测试用提交或 APK 摘要、机型、接线、验证结果和剩余问题。在报告中区分本地提交、远端分支与已发布版本。

## 在新电脑上复现

- **直接安装**　Monado CV10 v0.1.4-rc.11 提供含 CF20、原厂 6DoF 模型及定位资源的 ARM64 完整版。用 `Get-FileHash <文件> -Algorithm SHA256` 与发布附件核对。覆盖安装已有运行时需要相同签名。[完整版与摘要](https://github.com/RayforLoy/Monado_CV10/releases/tag/v0.1.4-rc.11) · [应用、Windows 线盒工具与固件](https://github.com/RayforLoy/HUAWEI_CV10_EVO/releases/tag/cv10-fold7-20261201.1)
- **验证整合功能**　首次启动会进入兼容性检查，之后可从「设置 → 诊断」打开。通过「设备」页选择 Broker 中的 **Monado CV10**，授权 USB 并核对协商输出。首页提供音频输出和头显录屏，使用中可从手机手柄长按菜单录制。真机 6DoF 需要定位套件、设备标定以及经校验的厂商资源。[本轮实测范围](docs/fold7-rc10-handoff-20261201.md#fold7-实测)
- **构建 Monado**　更新干净工作树后运行 `git submodule update --init --recursive`。ARM64 预览包使用 `-Pcv10Abi=arm64-v8a -Pcv10LauncherPreview=true`。完整版另外提供手柄模型及定位资源。[完整版构建参数](docs/fold7-rc10-handoff-20261201.md#重新构建)
- **移植其他应用**　可复用仓库内的 [OpenXR 移植流程](.agents/skills/cv10-openxr-port/SKILL.md)。[Globalka](ports/globalka/README.md) 已实测手机和 Windows 桌面投屏。[PiliPlus RC6](https://github.com/RayforLoy/piliplus_monado/releases/tag/cv10-monado-rc6-20261201)分别提供 Android 10–14 和 Android 15+ 的 ARM64 包，Fold7 使用 Android 15+ 包。
- **本地资料**：`.research/` 是本机构建、日志和厂商样本的工作目录，`resources/` 为 Git 忽略的临时收件目录，整理后保持为空。固件与烧录工具、文档、APK 附件和其余工具按 [README 归档规则](README.md#资料归档与发布规则)存放。新电脑上需另外准备所需上游源码、SDK 或样本；目录名和 ADB 序列号以当前机器为准。

## 设备与验收

手机与 CF20 同时使用时，在「设置 → 手柄与输入 → 手机手柄与左右手」核对角色。默认手机左、CF20 右，手机单独使用时为右手。手机手柄音量栏旁可长按菜单切换竖屏手柄或横屏 Xbox 界面，按需开始或停止录屏。[双手柄历史验收](docs/fold7-dual-controller.md)

1. 用 `adb devices -l` 找出当前 Fold7 的序列号。另一部 P40 Pro+ 可能同时在线，所有手机操作使用 `adb -s $serial …`。Fold7 可通过无线 ADB 观察，三星 DeX 外接显示器选择「已镜像」。可用普通 C-C 直连。原厂线的成功配置为用户已刷 2 A 测试固件的线盒、外接 5 V / 2 A，先接辅助供电，再接已解锁的手机。
2. 使用本轮 APK 时，Broker 选择 **Monado CV10**（`org.cv10.monado.out_of_process.launcher_preview`）。官方 Monado 可共存。以未经修改的 Khronos OpenGLES `hello_xr` 测试；样例 APK 的 SHA-256 为 `29ae01ef6a4fea41d67816f7051698f2694ab08ced4c16c02bdd978e62975962`。确认 USB 访问已允许、OpenXR 会话进入 FOCUSED，再分别拍摄左右镜片。
3. 测手机高刷时，在「设备 → 系统服务」选择仅会话高刷，并授权 Shizuku。记录手机主屏活动模式、眼镜面板模式与眼镜图层实际呈现频率，三项典型读数分别为 120 Hz、90 Hz、约 90 次/秒。会话高刷与音频路由在进入和退出时使用 Shizuku，运行期间由 Android 保持。若退出时 Shizuku 已关闭，重新启动它后核验恢复值。[实测与操作说明](docs/fold7-rc10-handoff-20261201.md#fold7-实测)
4. 黑屏或帧率异常时先在兼容性检查中分开核对 USB 与 DP，再用以下只读命令获取显示及刷新率数据。通过 SurfaceFlinger 的显示名称和图层列表查当前 ID，每次插拔都可能改变逻辑显示 ID。

```powershell
adb -s $serial shell dumpsys SurfaceFlinger --display-id
adb -s $serial shell cmd display get-active-mode 0
adb -s $serial shell settings get system min_refresh_rate
adb -s $serial logcat -d -s Cv10RefreshLease Cv10AudioRoute Cv10VrRecording MonadoCV10
```

## 原厂线与发布

Fold7 接原厂线后可从手机桌面启动原版 `hello_xr`。记录接线、运行时 APK 摘要和镜片实际画面。在 2 A 测试配置上，外显活动时序为 3200×1600、90 Hz，右镜片拍到蓝块，用户随后复测两次通过。若系统截图有双目方块而镜片仍黑，可保留手机端和辅助电源，拔下眼镜端约 5 秒再接回，按系统提示允许 USB 访问。该操作曾在同一 OpenXR 会话内恢复画面。[重接日志与镜片实拍](docs/device-openxr-check.md#原厂线重接时的黑屏)

Windows 连接线工具面向单独接入电脑的原厂手机线。早期对照使用原厂 C9.52.6 和 C9.49.6，均在 Fold7 复现黑屏，回刷后断电双读与原备份一致。后续 2 A 镜像仍可报告原版本字段，交接时应另记线盒使用的镜像及其来源。详见[连接线实测](docs/cable.md)、[头显固件研究](docs/firmware-resource-analysis.md)及[早期手机、电脑与镜片对照](docs/cv10-original-cable-overnight-20261126.md)。

发布时把标签固定到已推送的提交。运行时与诊断工具的版本发布核对包名、签名和附件 SHA-256。单独的 APK 资料归档按 [README 规则](README.md#资料归档与发布规则)发布提取包和群共享包，按 MD5 去重并记录 SHA-256。其余本地厂商样本按固件索引留存。
