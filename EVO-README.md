# HUAWEI CV10 EVO

**[交互式 CV10 安卓连接配置教程](https://rayforloy.github.io/HUAWEI_CV10_EVO/)** · 按机型与接法配置 Monado、核对 USB 和外显，并验证镜片出图。

项目目标是在 Galaxy Z Fold7 上运行标准 OpenXR 应用，由 HUAWEI VR Glass CV10 显示独立双目画面并提供头部 3DoF。Fold7 上未经修改的 Khronos `hello_xr` 已通过双眼镜片实拍、立体视差和眼镜姿态验证。当前使用定制运行时 **Monado CV10**。

[Fold7 配套 APK、线盒工具与校验](https://github.com/RayforLoy/HUAWEI_CV10_EVO/releases/tag/cv10-fold7-20261201.1) · [Monado CV10 v0.1.4-rc.11](https://github.com/RayforLoy/Monado_CV10/releases/tag/v0.1.4-rc.11) · [稳定版 v0.1.3](https://github.com/RayforLoy/Monado_CV10/releases/tag/v0.1.3) · [协作指南](AGENTS.md)

[Fold7 rc.11 发布交接](docs/fold7-rc11-handoff-20261201.md) · [rc.10 兼容性与有声录屏实测](docs/fold7-rc10-handoff-20261201.md) · [手机触摸板与 CF20 双手输入](docs/fold7-dual-controller.md) · [公司电脑实验记录](docs/cv10-company-handoff-20261128.md)

## Android 源码与安装包

教程源码位于 [site](site/)。在仓库根目录运行 `python -m http.server --directory site` 可本地预览。推送 `main` 后由 [GitHub Pages 工作流](.github/workflows/android-guide-pages.yml)发布。

| 项目 | 源码及构建 | 安装包 |
| --- | --- | --- |
| Monado CV10 运行时 | [源码及构建说明](https://github.com/RayforLoy/Monado_CV10/blob/v0.1.4-rc.11/README.md)，本地位于 `ports/Monado_CV10` | 在 Broker 选择 **Monado CV10**（`org.cv10.monado.out_of_process.launcher_preview`）。[rc.11 ARM64 完整版和校验值](https://github.com/RayforLoy/Monado_CV10/releases/tag/v0.1.4-rc.11) · [Broker 和 Windows 手柄接收端](https://github.com/RayforLoy/Monado_CV10/releases/tag/v0.1.4-rc.9) |
| PiliPlus Monado 播放器 | [RC6 源码](https://github.com/RayforLoy/piliplus_monado/tree/cv10-monado-rc6-20261201)，本地位于 `ports/piliplus_monado` | [ARM64 APK，分 Android 10–14 和 Android 15+](https://github.com/RayforLoy/piliplus_monado/releases/tag/cv10-monado-rc6-20261201) |
| Pocket XR CV10 | [构建和显示接入](https://github.com/RayforLoy/pocket-xr-cv10/blob/cv10-v1.6.33-monado-rc5/docs/CV10.md)，本地位于 `ports/pocket-xr-cv10` | [CV10 Spatial Desk ARM64 APK 与 SHA-256](https://github.com/RayforLoy/pocket-xr-cv10/releases/tag/cv10-v1.6.33-monado-rc5) |
| Moonlight XR CV10 串流客户端 | [源码补丁、构建及实机记录](ports/moonlight-xr/README.md) | 构建 `nonRootRelease` 的 arm64-v8a APK。正常退出及重进已使用带卸载修复的 Monado 预览包验证 |

新电脑运行以下命令，获取主项目及对应版本的子模块。

```shell
git clone --branch main https://github.com/RayforLoy/HUAWEI_CV10_EVO.git
```

进入仓库后运行 `git submodule update --init --recursive`。仅检出源码时，可在运行前为当前终端设置 `GIT_LFS_SKIP_SMUDGE=1`，跳过 Pocket XR 的历史 Play 发布附件。

rc.10 首次启动会打开 CV10 兼容性检查，覆盖更新后可从「设置 → 诊断」复查。头显录屏可录入当前 OpenXR 应用允许捕获的播放音频，首页可选 VR 音频输出。会话高刷和输出切换在进入、退出 VR 时使用 Shizuku，播放期间由 Android 保持设置。[安装、复测与发布摘要](docs/fold7-rc10-handoff-20261201.md)

rc.11 修复首次冷启动时音频会话查询可能阻塞外显窗口创建的问题。用 Fold7 和原厂线先接眼镜，再冷启动样例，修复预览首次就拍到蓝色方块。[首启复测](docs/fold7-rc11-handoff-20261201.md#fold7-首启复测)

rc.9 支持在手机上开始和停止头显录屏。设备首页显示协商分辨率、刷新率及系统服务。普通手机手柄使用 Android 竖屏，Xbox 界面使用横屏，CF20 和手机的激光角度可单独调整。新装默认沿用 Fold7 实测配置，虚拟瞳距 71 mm、每眼 2240×2240、中心锐化开启、眼镜亮度 4 档，Pocket XR 预览开启宽画布。[实测、资源配置与发布摘要](docs/fold7-rc9-handoff-20261129.md)

rc.8 的 3D 启动器通过标准 OpenXR Actions 获取左右手指向、确认与返回，并通过 OpenXR 渲染模型扩展显示内置手机模型及已导入的 CF20 模型。[启动器与手柄说明](https://github.com/RayforLoy/Monado_CV10/blob/v0.1.4-rc.8/README.md) · [Fold7 原厂线黑屏对照](docs/device-openxr-check.md#11-月-29-日再次复现)

rc.7 默认开启 CF20 的 300 Hz 姿态插值和一帧缓冲，卡尔曼滤波和姿态预测默认关闭。诊断构建使用同样的设置在 Fold7 上与原版 Hello XR 复测，连续运动中应用收到的 CF20 重复姿态从 26.1% 降至 0/632，相对手机的姿态滞后由约 27 ms 增至 33 ms。佩戴测试反馈更流畅，延迟增量可接受。正式包还加入眼镜亮度调节、手机握持姿态修正和浮动摇杆。[设置与实测说明](https://github.com/RayforLoy/Monado_CV10/blob/v0.1.4-rc.7/README.md)

rc.6 在「设备」首页加入刷新率、悬浮窗授权和原装线固件更新入口，并更新应用图标。「设置 → 输入」提供可点选的 CF20 正面按键图，以及可以在全屏预览中拖动和缩放控件的手机手柄布局编辑器。原装线更新内置五个 VL105 固件镜像。rc.6 已通过主机构建、APK 签名和固件写入与回滚模拟，实际刷线及 Fold7 显示和输入仍待实测。[原装线固件对照](docs/cable-c9536-pin-c.md)

rc.5 的「设备」页引导安装 Broker、检查运行时和 USB 授权。「应用」页提供本机 XR 应用与离线 3D 启动器。「设置 → 显示与画质」提供刷新率、超分辨率和 55–80 mm 软件瞳距，瞳距默认 63 mm。rc.5 已通过 Android 静态构建、主机单测、APK 签名与 16 KB 对齐检查，以及 Windows 接收端协议自检。发布页上的修正版解决了 Fold7 的首页启动闪退，并通过两次实机冷启动。rc.5 的镜片、呈现频率、触感与串流输入待实机复验。PiliPlus 和 Pocket XR 配套发布复用上一轮的源码及 APK。[历史光学与瞳距实测](https://github.com/RayforLoy/Monado_CV10/blob/v0.1.4-rc.5/history/fold7-oem-optics.md)

[整合版实测与原厂实现对照计划](docs/cv10-unified-runtime.md) · [2026-11-27 夜间维护交接](docs/cv10-maintenance-20261127.md)

当前源码的原厂交互适配、中心超分辨率和增强渲染设置见以下文档。[Monado CV10 使用说明](https://github.com/RayforLoy/Monado_CV10/blob/v0.1.4-rc.11/README.md) · [原厂渲染对照](docs/cv10-oem-rendering.md) · [原厂手机与 CF20 切换](controller/oem-controller-switching.md) · [Fold7 已知问题](docs/fold7-openxr-known-issues.md)

## 各会话进度 · 2026-11-26

| 会话 | 已验证 | 待验证或待取得的材料 |
| --- | --- | --- |
| 核对资源并移植OpenXR | 在 Fold7 上，Monado CV10 经 USB 开屏、从眼镜 IMU 以约 1 kHz 采样，官方 `hello_xr` 进入 FOCUSED。两台摄像头分别拍到正读的 L↑、R↑ 和样例方块，双眼水平视差方向正确。[构建及证据](https://github.com/RayforLoy/Monado_CV10/blob/v0.1.2/README.md) | 当前提供旋转 3DoF。镜片畸变、个体瞳距与三轴角度精度待标定；Android XR 通用启动器兼容性尚未验证。 |
| 核对资源并移植OpenXR · 桌面与时序 | Globalka 已把手机桌面和 Windows 桌面投到镜片，接入眼镜姿态。Monado 的 MAILBOX 配合会话刷新率脚本，使外屏图层从约 60 升至 90 次呈现/秒，画面就绪到呈现中位等待从 27.5 降至 10.3 ms，佩戴者确认转头拖影明显减少。[Globalka 移植](ports/globalka/README.md) · [Windows 发送端](docs/windows-desktop-sender.md) · [时序实测](research/evidence/fold7-cv10-frame-pacing.json) | v0.1.0 使用 ADB 会话脚本。[v0.1.1 Shizuku 版](https://github.com/RayforLoy/Monado_CV10/blob/v0.1.2/history/shizuku-120.md) 已验证在手机上启动和恢复；完整运动到成像延迟仍待测量。 |
| 移植 PiliPlus VR 播放器 | 11.19 版已在 Fold7 从推荐页选片播放，mpv 切换到 VR SurfaceTexture，OpenXR 会话进入 FOCUSED。1920×1080 视频交换链在两个三秒窗口分别收到 90、91 帧。[移植与构建](https://github.com/RayforLoy/piliplus_monado/blob/de31798f68501b75c96977e9f64dbaf61944119a/README.md) · [可复用移植流程](.agents/skills/cv10-openxr-port/SKILL.md) | 该轮仅验证手机端播放；仍需用 Monado CV10 对播放器本身做双眼镜片实拍和转头测试。 |
| 核对资源并移植OpenXR · 原厂手机线 | 在接外部 5 V / 2 A、装有 2 A 测试固件的原厂线上，Fold7 独立启动了原版 `hello_xr`。运行时重新取得眼镜 HID 后会再检查来源、发送开屏。先接线再开应用拍到右眼蓝块，用户随后两次复测通过。[实机记录](docs/device-openxr-check.md#原厂线重接时的黑屏) | 已观察到开屏应答 OK 而镜片仍黑的状态。实测保留手机端和供电、只重插眼镜端可恢复；触发条件仍待定位。 |
| 研究固件升级工具 | 原厂 C9.52.6 和 C9.49.6 已做过对照，回刷后双读的 49,152 字节与备份一致。Windows 工具可读电量计原值。[头显升级器](docs/firmware-resource-analysis.md) · [连接线协议](docs/cable-firmware-research.md) · [工具与操作记录](docs/cable.md) | 两个原厂镜像在早期 Fold7 对照中均黑屏；后续 2 A 测试配置的结果见下表。电池健康状况仍待实测。[早期对照与镜片实拍](docs/cv10-original-cable-overnight-20261126.md) |
| 调研 VRglass 点亮开源项目 | 比较了七个项目或构建分支，整理了 Globalka 在三星设备上的出图记录、Flip5 的 IMU 实验和 Jetson 的显示异常。Fold7 本地复测确认同一条普通 C-C 线在 DeX 扩展与镜像模式下表现不同。[开源项目调研与原始出处](docs/vrglass-open-source-survey.md) | B 站所述闪烁评论的原文尚未定位。 |

## 硬件实测 · 更新于 2026-11-26

| 主机与线材 | 镜片观察 | 已确认的系统行为 |
| --- | --- | --- |
| P40 Pro+，普通 C-C | 用户实测可见 | 作为同一副眼镜、同一根线的对照 |
| Windows，普通 C-C | 用户实测 SteamVR 可见 | 本机安装 HiSuite 和 NOLO HOME |
| P40 Pro+，原厂手机线 | 早期测试黑屏；同一根线装入 2 A 测试固件并外接 5 V 后，华为 VR 可见 | P40 使用 3200×1600、70 Hz。[右眼实拍](research/evidence/p40-original-2a-vr-right-20261126.jpg) |
| Fold7，原厂手机线，2 A 测试固件，外接 5 V / 2 A | 原版 `hello_xr` 右眼蓝块可见 | 读取眼镜 IMU。面板 3200×1600、90 Hz，图层实测 89.96 次/秒。[先接线后启动实拍](research/evidence/fold7-original-2a-delayed-start-right-20261126.jpg) |
| Windows，RTX 3070 Laptop，以上原厂线及供电 | 右镜片拍到 SteamVR 菜单，转动眼镜后测得约 14° 姿态变化 | NOLO HOME 连接后使用 NVIDIA 直连 90 Hz。个别会话控制接口掉线，需重插眼镜端。[实测与恢复步骤](docs/device-openxr-check.md#windows-原厂手机线与-nolo-steamvr) |
| Fold7，普通 C-C，三星 DeX 扩展 | 镜片黑屏，摄像头复测一致 | HUAWEIAV03 为 640×480 @ 60 Hz，PCUI 开屏返回 OK |
| Fold7，同一接法，三星「已镜像」 | 左右镜片均拍到正向测试图和官方 hello_xr 方块 | Monado CV10 向 HUAWEIAV03 提交双目画面，使用眼镜 USB IMU；面板活动模式 3200×1600 @ 90 Hz |

**Fold7 启动方法**　在三星 DeX 外接显示器设置选择「已镜像」。普通 C-C 线可直接接眼镜。使用原厂手机线时，先给线盒接入 5 V，再接已解锁的 Fold7。打开 Monado CV10 的「设备」页，按提示在 Khronos OpenXR Runtime Broker 选择 **Monado CV10** 并授权访问 HUAWEI GLASS HID。随后从「应用」页或手机桌面打开 `hello_xr`。需要会话高刷时，先启动并授权 Shizuku，在「设备 → 系统服务 → 刷新率」选择「仅在 VR 会话中保持高刷」。[接线、权限与刷新率验收](AGENTS.md#设备与验收)

## 研究与工具

- [原厂线固件逆向与诊断](docs/cable-firmware-research.md) 对照 C9.49.6 镜像与实机 USB 应答，记录显示与供电功能、配置常量和诊断上位机的使用方法。

- [USB 开屏研究](docs/usb-panel-research.md) 对照公开项目、原厂服务及本机识别出的 PCUI 端点。
- [Fold7 与 P40 真机记录](docs/device-openxr-check.md) 包含无线 ADB、设备版本、当前显示模式和 OpenXR 验证。
- [PC 升级器与眼镜固件](docs/firmware-resource-analysis.md) 给出两份镜像的版本、目标、校验和升级日志。
- [原厂线实测与使用方法](docs/cable.md)和[连接线工具](tools/cable.py) 用于区分线缆控制器与头显，核对固件。运行 `python tools/cable.py --help` 查看命令。
- [Android 显示测试程序](probe/Probe.java) 用系统 Presentation 接口向外屏提交左右眼测试图。Windows 构建命令为 `python probe/build.py`，输出在 `.research/probe/cv10-display.apk`。同一程序可经 USB 读取 CV10 型号、发送开屏命令及短时采集头显 HID 报告。需要 JDK、Android SDK Platform 36 和 Build-Tools 36.0.0。用 `adb -s <设备> install -r .research/probe/cv10-display.apk` 安装。解锁手机并打开「CV10 显示测试」，按屏幕名选择目标。通过 ADB 启动时可用 `adb -s <设备> shell am start --display 0 -n org.cv10.displayprobe/.Probe --ez auto_cv10 true` 在已识别的 HUAWEIAV03 上自动显示。
- [Fold7 点亮手册](docs/fold7-bringup.md)、[原厂 APK 分析](docs/apk-research.md)及[样本清单](research/sources.json)保留复测步骤和前期证据。

## 资料归档与发布规则

| 资料 | 存放及获取方式 |
| --- | --- |
| 固件与烧录工具 | 线盒原版和测试镜像归入 `firmware_update/firmware/`。Windows、Android 烧录工具放在 `firmware_update/tools/`，厂商头显升级套件保留在 `firmware_update/official/`。按型号、CRC 和 SHA-256 选择文件。[固件与升级工具](docs/firmware-update.md) |
| 文档和参考资料 | 指南、研究报告放在 `docs/`。PDF、Office 文档与升级日志放在 `docs/reference/`，保留原文件名。升级程序自带的许可和运行文件随套件保存。 |
| Android 参考安装包 | 从设备提取的应用及群共享的独立 APK 作为 GitHub Release 附件。提取包命名为 `<原文件名去掉扩展名>_extracted.apk`，先按原文件字节计算 MD5 去重，再以 SHA-256 核对下载结果。群共享包保留普通 `.apk` 后缀。项目自建的 Android 烧录工具归固件目录。[APK 下载与校验清单](docs/apk-archive.md) |
| 其他工具和附件 | 桌面发送端和定制 Globalka 客户端放在 `tools/globalka/`，外设助手、手柄模型及配套程序放在 `tools/accessories/`。 |

`resources/` 仅作临时收件目录，整理完保持为空，整个目录由 Git 忽略。新资料按上表归档后再更新链接、构建脚本和校验清单。原始本机快照和未分发的厂商样本保留在本地。项目原创代码与第三方附件各自沿用其许可。
