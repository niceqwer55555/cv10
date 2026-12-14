# lc700x rc9-local 纯净同步分支

## 背景

多次按 6dof-hw / lc700x 增量修复手柄"自己移动"，真机仍反馈不可用。用户要求直接放弃当前路线，完整切换到经真机验证的 `lc700x/Monado_CV10` 的 `cv10/rc9-local` 分支。

## 做法

新建独立分支 `lc700x-rc9-sync`（commit `2f2fbcb`），不影响 main：

- **源码完整替换**：用 lc700x rc9-local 覆盖 `src/` 等全部源码（java + native + res + cmake + tests + tools）。删除本仓库深度演进的 parallax 独有文件 1727 个，加入 lc700x 独有文件 80 个，共 2026 文件变更。
- **保留发布基础设施**（lc700x 是纯源码分支，无这些）：`.github/workflows/build.yml`、`scripts/build-all.sh`、`scripts/build-gamepad.ps1`、`vendor/`（签名/Broker/模型/SDK 资产）、`docs/`、`LICENSES`。
- **必要构建适配**：
  - `build.yml` 触发分支加入 `lc700x-rc9-sync`，使该分支 push 自动编译上传。
  - 模块 `build.gradle`：`sdkDirectory` 改回 `android.sdkDirectory`（AGP 内置，CI 可定位 cmake 3.22.1）；`requiredAssets` 移除 vendor 中不存在的 `libcpucl.so`（lc700x 为 SNPE 加入，我们 vendor 无此资产）。

## lc700x 源码含的手柄防漂移实现（即用户认可的版本）

- `HandPointer.java`：`displayed` 低通滤波（静止抑制陀螺噪声自转）+ `recenter()`。
- `place_kit_pointer`：ring 帧转换（openxr_grip 组件）、snap、光学间隙冻结、重获 ease、world-jump 抑制。
- `cv10_device`：`fixed_view` / cinema 判定。

## 验证

- native 语法检查（cv10_controller.c / cv10_device.c / android_prober.c / cv10_pose_models.c）：**0 error**。
- `vendor/SHA256SUMS.vendor`：14 项全部 OK。
- 根级 build.gradle / settings.gradle / CMakeLists.txt / gradle.properties 与 lc700x **完全一致**（构建系统同基础）。
- CI：`49182078123`（OpenCV 硬编码路径失败）、`49182392637`（opencv.hpp 缺失失败）均已修复；最终 `49182851183` 全绿（build-android / build-gamepad / release 均 success）。
- 产物 release tag **`cv10-20261214-000833`**，7 个产物齐全。主 APK HTTP 200、SHA256 与 `SHA256SUMS` 一致（`a04442932fc25abf4a42378adf26b01b2dec87afbc95406591efda76d3a302ed`）；`classes3.dex` 含 lc700x `HandPointer`（recenter/errorDegrees/interpolate/step）；源码快照 `BUILD_INFO.txt` HEAD=`2acb8d4`。
- APK 体积从 31MB 降到 20.9MB、源码包从 173MB 降到 59MB，印证为纯净 lc700x rc9-local 源码（无我们 parallax 分支的额外资产与工具）。

## 构建适配记录（两次 CI 失败修复）
1. run 49182078123：`Cannot convert URL 'F:/HUAWEI_CV10_EVO/.research/opencv/jniLibs'` —— lc700x build.gradle 含作者本机 Windows 硬编码 OpenCV 路径。删除 `jniLibs.srcDirs` 硬编码，`classes.jar` 依赖改为 `org.opencv:opencv:4.12.0`。
2. run 49182392637：`t_frame_cv_mat_wrapper.hpp: opencv2/opencv.hpp file not found` —— OpenCV AAR 的 Prefab 让 `XRT_HAVE_OPENCV` 自动 ON，触发 native wrapper 编译但无 C++ include 路径。在 flavor 全局与 outOfProcess 级均加 `-DXRT_HAVE_OPENCV=OFF`（native wrapper 仅供 euroc 测试工具，Android target 不依赖，安全）。
3. 另提前适配：`sdkDirectory` 改回 `android.sdkDirectory`（CI 可定位 cmake 3.22.1）；`requiredAssets` 移除 vendor 中不存在的 `libcpucl.so`。

## 真机使用

刷入该分支 CI 产出的 arm64 APK（release tag 见构建结果），按 lc700x README 操作：
「启用 Parallax 头显定位 + 双手柄指向（3DoF 模拟位置）」或「双手柄光学定位」，手柄水平前指、按住摇杆约 1 秒回正。

若此分支真机可用，再决定是否合并回 main。若仍不可用，问题不在手柄算法链路，需要回到真机数据与硬件层面排查。


## 分支扶正为 main（2026-12-14）

用户要求把 lc700x 版本扶正为主分支。操作：
- `lc700x-rc9-sync`（25e3875）快进合并到 `main`（原 7a47153），因是后代关系，无需强推。
- 旧 main（7a47153）保留为本地备份分支 `main-pre-lc700x`（未推远端，避免多一个受保护分支）。
- 工作流触发条件从 `[main, lc700x-rc9-sync]` 改回仅 `[main]`（与之前 main 版一致）。
- 远端临时分支 `lc700x-rc9-sync` 已删除；旧分支的 CI run 49186767085 已取消。
- 最终 main HEAD = `3772055a24743c1210cc2c99615e4bde083f6159`。

正式交付：CI run `49187588855` 全绿（build-android/build-gamepad/release 均 success），release tag **`cv10-20261214-005104`**（target: main），7 个产物齐全。主 APK HTTP 200、SHA256 与 `SHA256SUMS` 一致（`17b1241e...3c6c3`）；源码快照 `BUILD_INFO.txt` HEAD=`3772055a`，工作流触发为 `[main]`；`classes3.dex` 含 lc700x `HandPointer`（recenter/errorDegrees/interpolate/step）。
另：同 commit 触发的 `android-guide-pages.yml` publish 任务失败（configure-pages），与编译上传无关。
