# Fold7 与 Monado CV10 rc.11

2026-12-01。主仓配套发布汇集三个子模块对应的 ARM64 安装包、Khronos Runtime Broker、Windows 和 Android 原厂线盒工具及两份 C9.53.6 镜像。[全套附件与 SHA-256](https://github.com/RayforLoy/HUAWEI_CV10_EVO/releases/tag/cv10-fold7-20261201.1) · [安卓连接配置教程](https://rayforloy.github.io/HUAWEI_CV10_EVO/)

| 主仓子模块 | 发布版本 | 源码提交 |
| --- | --- | --- |
| Monado CV10 | [v0.1.4-rc.11 ARM64 完整版](https://github.com/RayforLoy/Monado_CV10/releases/tag/v0.1.4-rc.11) | `5dd714549ca9b4c9f3500694399a0af7f1bc07e5` |
| PiliPlus CV10 | [RC6，Android 10–14 与 Android 15+](https://github.com/RayforLoy/piliplus_monado/releases/tag/cv10-monado-rc6-20261201) | `154578e014dedbd558604bc112b44d5c1d186319` |
| CV10 Spatial Desk | [1.6.33 ARM64](https://github.com/RayforLoy/pocket-xr-cv10/releases/tag/cv10-v1.6.33-monado-rc5) | `c700944ec389d7e0421a24db47ac9686451d7710` |

Monado rc.11 的签名包沿用包名 `org.cv10.monado.out_of_process.launcher_preview`，版本代码为 114。APK 通过签名校验、16 KiB ZIP 对齐及资源检查，四个内置模型和九项定位资源的内容与 rc.10 完整版一致。APK SHA-256 为 `1b9e2310c1d79ef9197c7d659f58791861dfd89e2bdc8834a1f23a907e348832`。

## Fold7 首启复测

rc.10 在音频会话轮询时可能占住 Android 主线程。受控复现中，查询等待 IPC 锁约 2.8 秒，合成器在等待外显窗口两秒后放弃。rc.11 所含修复在锁忙时将查询留到下次轮询，窗口主线程可以继续处理创建回调。

同一修复的签名预览 `fa3f76e` 在 Fold7 上先插回带辅助供电的华为原厂线，再冷启动未经修改的 Khronos `hello_xr`。在同一次启动内完成 USB 授权，左镜片拍到蓝块。外显 3200×1600 @ 90 Hz，实呈 89.95 帧/秒，从选中外显到收到窗口回调约 62 毫秒，眼镜 IMU 持续输出。rc.11 发布提交在这份修复源码上更新了版本元数据和说明。[rc.10 有声录屏、兼容性验证与构建参数](fold7-rc10-handoff-20261201.md)

## 原厂线盒

Windows x64 EXE 使用主仓已归档的较新版本。安卓线盒工具为 v1.2。配套发布中两份 C9.53.6 BIN 与 Monado 的内置镜像一致，经离线解析和 CRC-16/USB 校验。Pin C 版为 `A5CB`，使用前确认主机支持 DP Pin C。原版参考镜像为 `D0DB`，实际回刷优先用自己线盒的备份。[工具、固件和操作步骤](https://rayforloy.github.io/HUAWEI_CV10_EVO/#cable-firmware)
