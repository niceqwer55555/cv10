# ALVR 20.14.1 OpenXR Runtime Broker 可见性修复

## 问题

ALVR 20.14.1 (`alvr.client.stable`) 在 Android 11+ 设备上一启动就崩溃:

```
ALVR panicked: called `Result::unwrap()` on an `Err` value: ERROR_RUNTIME_UNAVAILABLE
Failed to find provider info for org.khronos.openxr.runtime_broker
```

OpenXR Loader 查询 `content://org.khronos.openxr.runtime_broker/openxr/1/abi/<abi>/runtimes/active/0` 时,
系统报 provider 不可见。

## 根因

ALVR 的 `AndroidManifest.xml` 中 `<queries>` 只声明了:
- `com.ultraleap.tracking.service`
- `com.ultraleap.openxr.api_layer`
- intent `org.khronos.openxr.OpenXRRuntimeService`
- provider authorities `org.khronos.openxr.runtime_broker;org.khronos.openxr.system_runtime_broker`

但**没有** `<package android:name="org.khronos.openxr.runtime_broker"/>`。
在 Android 11 的包可见性规则下,provider authority 声明不足以让 app 解析到该 provider,
必须显式声明包名。对比 CV10 应用自己的 manifest,它显式声明了 Broker 包名,所以工作正常。

权限不是问题:ALVR 已声明并被授予 `org.khronos.openxr.permission.OPENXR`;
Broker 的 provider 是 `exported=true`、权限 normal;唤醒 Broker 进程后仍失败,排除进程冻结。

## 修复

在 ALVR 的 `<queries>` 中增加包声明(见 `AndroidManifest.patch`):

```xml
<package android:name="org.khronos.openxr.runtime_broker"/>
<package android:name="org.khronos.openxr.system_runtime_broker"/>
<package android:name="org.cv10.monado.out_of_process.launcher_preview"/>
<package android:name="org.freedesktop.monado.openxr_runtime.out_of_process"/>
```

## 构建

见 `build.sh`。使用 apktool 2.10.0 + JDK 17 + Android build-tools 34.0.0。
因为重签名,需先 `adb shell pm uninstall alvr.client.stable` 再安装。

## 验证

在 OnePlus7T / HD1900 / Android 11 (192.168.43.50:5555) 上验证:

修复前:ALVR 启动即 panic `ERROR_RUNTIME_UNAVAILABLE`。
修复后:
- ALVR 进程稳定运行,无 panic
- 日志出现 `AbstractRuntimeBroker: Returning runtime …/libopenxr_monado.so`
- `OpenXR available extensions` 成功枚举
- Monado Vulkan 设备(Adreno 640)创建成功

注意:修复只能让 ALVR 正常加载 CV10 OpenXR runtime;能否拿到 6DoF 手柄位姿
取决于 runtime 侧,见 `../6dof-diagnostics/README.md`。

## 回滚

原 APK 可从本机备份恢复:`adb uninstall alvr.client.stable` 后安装原版 APK。
