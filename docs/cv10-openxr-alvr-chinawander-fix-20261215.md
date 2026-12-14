# CV10 OpenXR 运行时两项修复说明（2026-12-15）

测试设备：`192.168.43.50:5555`（root）。构建工具链：`D:\Tools\AndroidSDK`（JDK17 / NDK 26.3 / CMake 3.22.1 / build-tools 34）。本文汇总本轮连续完成的两项修复：① 静态 STL 版 runtime 重编，修复 ALVR 加载失败；② 中国街景（ChinaWander）补包可见性声明，修复 OpenXR 初始化失败。

---

## 一、ALVR 无法加载 runtime → 静态 STL 重编

**现象**：ALVR 启动报 `Got runtime ... has functions: no`、`Unable to open broker provided runtime`、`ERROR_RUNTIME_UNAVAILABLE`，VR 打不开。

**根因**：设备上 `libopenxr_monado.so` 带 `DT_NEEDED libc++_shared.so`。ALVR 以绝对路径 `dlopen` 该 so 时，其 linker namespace 找不到这个依赖。用 `dltest` 验证：直接 `dlopen` 失败；加 `LD_LIBRARY_PATH` 后成功——确认症结在动态 STL 依赖，而非包可见性或 Broker。

**改动**（`src/xrt/targets/openxr_android/build.gradle`，两处均为可选 property，默认行为不变）：
- `cv10UvcSrc`：把本地预克隆的 UVCCamera 源传给 CMake（`FETCHCONTENT_SOURCE_DIR_UVCCAMERA`），支持离线构建；
- `cv10OpencvAar`：允许用本地 OpenCV AAR 替换 Maven 依赖。原因是上游 OpenCV 4.12 AAR 的 Prefab 声明 `c++_shared`，AGP 会因此拒绝 native 使用 `c++_static`。本项目 native 侧 `XRT_HAVE_OPENCV=OFF`，只需 Java 类，因此可用剥离 `prefab/` 的本地 AAR。

**构建**（关键点：`glslangValidator` 需在 PATH）：

```bash
export PATH="/f/PY/cv10/.workbuddy/glslang/bin:$PATH"
./gradlew --no-daemon --max-workers 4 \
  -PeigenCMakeDir=.../eigen-cmake -PpythonBinary=.../python.exe \
  -Pcv10Abi=arm64-v8a -Pcv10LauncherPreview=true \
  -Pcv10UvcSrc=.../UVCCamera \
  -Pcv10OpencvAar=.../opencv-4.12.0-noprefab.aar \
  :src:xrt:targets:openxr_android:assembleOutOfProcessDebug
```

**验证（决定性）**：
- 新 APK（约 41.6 MB，含完整 native runtime）中 `libopenxr_monado.so` 的 `DT_NEEDED` **已无** `libc++_shared.so`；
- 设备上不设 `LD_LIBRARY_PATH` 直接 `dlopen` → `OK: negotiate=0x7872dba030`（正是原先失败场景）；
- 因签名不同（旧 `cd55366` HVR 证书 vs 新 `e6b5108` debug），卸载后覆盖安装，版本仍 rc.14 / versionCode 117。

> 注：早期一次 `BUILD SUCCESSFUL` 是"假成功"——native 全 UP-TO-DATE，APK 内根本没有 runtime so。本次通过新增 CMake 参数强制重新 configure，`configureCMakeDebug` 与 `strip` 均实际执行，避免重蹈覆辙。

---

## 二、中国街景无法使用 → 补 package visibility

**现象**：同一 runtime、ALVR 可用，中国街景（`com.wapok.chinawander`）却退回桌面模式。

**根因**：Android 11+ 包可见性。loader 查询 active runtime 走 `content://org.khronos.openxr.runtime_broker/.../runtimes/active` 这个跨进程 content provider，要求对目标**包名**有可见性。反编译 manifest 对比：ALVR 的 `<queries>` 有 4 条 `<package>` 显式声明；中国街景只有 `<provider android:authorities=...>` 和两条 intent——intent 只覆盖 service 绑定，覆盖不了 content provider 读取，因此拿到 Null cursor → `Could access neither the installable nor system runtime broker` → `Failed querying extension properties` → OpenXR 初始化失败。

**改动**：apktool 解密 manifest，在 `<queries>` 中补 4 条 `<package>`（`runtime_broker`、`system_runtime_broker`、`org.cv10.monado.out_of_process.launcher_preview`、`org.freedesktop.monado.openxr_runtime.out_of_process`），回编译 → `zipalign -p 4` → 用 HVR Offline 证书重签。仅改 manifest，未触碰应用代码/资源。

**验证（决定性）**：启动后日志链路全部转成功——
`getActiveRuntimeCursor` 不再 Null cursor → `AbstractRuntimeBroker: Returning runtime: .../libopenxr_monado.so` → `LoadRuntime succeeded` → `xrCreateInstance ... created instance=0xb400...` → `Godot: OpenXR: Created instance for OpenXR 1.1.54` → `xrGetSystem: Selected devices`。`Null cursor`、`desktop controls remain`、`ERROR_RUNTIME_UNAVAILABLE` 等失败标志全部消失，进程稳定存活。

---

## 三、产物与注意事项

| 项 | 路径 / 说明 |
|---|---|
| 静态 STL runtime APK | `src/xrt/targets/openxr_android/build/outputs/apk/outOfProcess/debug/openxr_android-outOfProcess-debug.apk`（已安装到设备） |
| 中国街景修复 APK | `F:\PY\openxr\ChinaWander_OpenXR_v1.2_pkgvisibility-fixed.apk`（294 MB，已安装到设备） |
| 中国街景原包 | `.workbuddy/alvr-diag/chinawander-device.apk`（原签名 `FD:4E:74...`，与新证书 `30:09:4D...` 不同，故卸载重装） |
| 街景用户数据备份 | `.workbuddy/alvr-diag/cw_data_backup.tgz`（原 72 MB，含可能的离线素材）。新装为干净数据，如发现离线素材丢失可用此恢复 |

- ALVR 的 `dlopen` 层面已确凿修复，但端到端串流仍需连上 PC 服务端实测一次。
- 中国街景 OpenXR 初始化已打通；VR 立体画面仍需戴头显实测。
- 本轮唯一纳入版本库的代码改动是 `build.gradle` 的两处可选 property；APK、备份数据、证书等均未入库。
