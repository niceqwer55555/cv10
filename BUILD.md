# 离线一键构建 Monado CV10

本仓库可以**从源码离线构建发布包中的全部附件**。所有构建产物输出到 `build/dist/`，并生成 `SHA256SUMS`（含所有 APK、zip 与源码 tar.gz）。每个 tag 都会附一份 `Monado-CV10-<tag>-source.tar.gz` 完整源码快照，下载解压后即可离线重建。

## 产物与来源

| 产物 | 构建方式 | 平台 |
|------|----------|------|
| `Monado-CV10-<tag>-arm64-v8a.apk` | `scripts/build-all.sh`（本仓库源码） | Linux / macOS |
| `Monado-CV10-<tag>-armeabi-v7a.apk` | 同上 | Linux / macOS |
| `Monado-CV10-<tag>-full-arm64-v8a.apk` | 同上，附加 `vendor/cv10-kit-sdk` + `vendor/cv10-models` | Linux / macOS |
| `Khronos-OpenXR-Runtime-Broker-1.0.0.apk` | 同上，`vendor/Khronos-OpenXR-Android-Broker` 源码 | Linux / macOS |
| `Monado-CV10-Gamepad-Windows-x64.zip` | `scripts/build-gamepad.ps1`（本仓库 `tools/cv10-gamepad` 源码 + vendored NuGet） | Windows |
| `Monado-CV10-<tag>-source.tar.gz` | `git archive HEAD` 打包的完整源码快照（含 `vendor/` 私有资产、模型、Broker 源码，附 `BUILD_INFO.txt` 标注 tag/commit） | 全部 |

`vendor/` 内的私有资产来源见 `tools/extract-assets/`（其中模型是从已发布 full APK 中原样提取，SHA-256 记录在 `vendor/SHA256SUMS.vendor`）。Broker 源码来自 Khronos 上游 `release-1.0.0`，见 `vendor/Khronos-OpenXR-Android-Broker/SOURCE.md`。

## 前置条件

- JDK 17、Python 3、CMake 3.22.1（Android SDK 内）、NDK 26.3.11579264
- Android SDK：platform 35、build-tools 34.0.0 与 36.0.0
- `glslangValidator`（Debian/Ubuntu: `apt install glslang-tools`）
- Eigen 3（`apt install libeigen3-dev`，提供 `/usr/share/eigen3/cmake/Eigen3Config.cmake`）
- 环境变量 `ANDROID_HOME`（或 `ANDROID_SDK_ROOT`）指向 Android SDK

## 本地一键构建

Linux / macOS（构建 Android 侧全部产物）：

```bash
./scripts/build-all.sh
# 自定义输出目录和 tag
OUT_DIR=./build/release TAG=cv10-$(date -u +%Y%m%d-%H%M%S) ./scripts/build-all.sh
```

Windows（构建 Gamepad 接收端 zip）：

```powershell
./scripts/build-gamepad.ps1
```

然后把生成的 zip 交给 Linux 侧一起校验：

```bash
GAMEPAD_ZIP=/path/to/Monado-CV10-Gamepad-Windows-x64.zip ./scripts/build-all.sh --checksums-only
```

## 正式签名（可选）

设置以下环境变量后，一键脚本会用正式证书签名（否则用临时 debug key）：

| 变量 | 说明 |
|------|------|
| `CV10_KEYSTORE_BASE64` | keystore 文件的 Base64 内容 |
| `CV10_KEYSTORE_PASSWORD` | store 密码 |
| `CV10_KEY_ALIAS` | key 别名 |
| `CV10_KEY_PASSWORD` | key 密码（若同 store 密码可省略） |

在 GitHub 上把这些配置为仓库 Secrets（Settings → Secrets and variables → Actions），CI 会自动读取。

## GitHub Actions

`.github/workflows/build.yml` 在每次 push 到 `main` 或 `6dof` 时：

1. **build-android**（ubuntu）：调用 `scripts/build-all.sh` 构建 3 个 APK + Broker；
2. **build-gamepad**（windows）：调用 `scripts/build-gamepad.ps1` 构建接收端 zip；
3. **build-host**（ubuntu）：检查 `tools/cv10-offload-host/vendor/win64` 的 DLL 完整性、跑主机测试并用 MinGW 交叉编译 `cv10-offload-host.exe`；
4. **build-alvr-client**（ubuntu）：从 `niceqwer55555/alvr-hw` 的 `6dof` 分支构建 ALVR 客户端 APK；
5. **build-alvr-server**（windows）：构建 ALVR streamer/launcher（含 CV10 无线 6DoF 覆盖），并打包 ALVR 源码快照；
6. **release**（ubuntu）：把全部产物合并成三个附件——`alvr-client-<tag>.zip`（ALVR 客户端 + Monado 运行时 APK + Broker）、`alvr-server-<tag>.zip`（ALVR streamer/launcher + `cv10-offload-host.exe` + `vendor/win64` + Gamepad）、`alvr-cv10-<tag>-source.tar.gz`（本仓库源码 + `alvr-hw` 源码），生成统一 `SHA256SUMS`，创建带注释的时间戳 tag（`<分支名>-<UTC 时间戳>`，注释内含分支、提交与运行链接）并发布 Release。

手动触发：Actions 页面 → "Build Monado CV10" → Run workflow。

## 从发布包恢复私有资产

若 `vendor/` 被精简，可从上游 full APK 重新提取：

```bash
python3 tools/extract-assets/extract_from_release.py /path/to/full-arm64-v8a.apk .
(cd vendor && sha256sum -c SHA256SUMS.vendor)
```
