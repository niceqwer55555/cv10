# Quest / Oculus 游戏移植到 CV10 OpenXR 实操指南

> 以《荒野生存 Strayed v0.18.0.5.432》(`com.CrustaceanInteractive.Strayed`) 在 CV10 + Monado(out_of_process) 上的完整修复为样本，沉淀一套可复用的 Quest→OpenXR 移植排障流程。
> 适用环境：Android 11（OnePlus7T HD1900 等）、CV10 眼镜 HDMI 外接屏（display 8，3200×1600）、`org.cv10.monado.out_of_process` 作为 active OpenXR runtime、`org.khronos.openxr.runtime_broker` 作为 installable broker。

---

## 1. 三类典型故障与速查表

Quest 平台 Unity 游戏（OVRPlugin + `libopenxr_loader_*`）移植到 CV10 时，绝大多数「打不开 / 黑屏」由下面三类叠加造成，**按顺序逐一排除**：

| # | 症状（日志关键字） | 根因 | 修复 |
|---|---|---|---|
| 1 | `XR_ERROR_RUNTIME_UNAVAILABLE`、`Null cursor when querying installable content resolver`、`Failed to find provider info for org.khronos.openxr.runtime_broker` | Android 11 包可见性：应用 manifest `<queries>` 未声明 OpenXR broker，`xrCreateInstance` 找不到运行时 | 给 manifest 补 `<queries>`（见 §2） |
| 2 | `TMPro.TMP_Settings.get_defaultStyleSheet` NullReferenceException 刷屏、手机屏黑屏、OpenXR 会话已建立但无游戏画面 | 缺 OBB 扩展资源包 `main.<ver>.<pkg>.obb`（内含 `assets/bin/Data/resources.resource`） | 推送 OBB 到 `/sdcard/Android/obb/<pkg>/`（见 §3） |
| 3 | 游戏画面没出现在眼镜上，眼镜显示 pocketxr Spatial Desk「开窗模式：未安装 Shizuku」 | pocketxr 桌面常驻 display 8，遮挡 Monado presentation | `am force-stop org.cv10.pocketxr` 让出眼镜屏（见 §4） |

另有两处**安装/存档坑**，见 §5：卸载重装后签名变化、恢复存档时 uid 不匹配。

> 判据优先级：先确认 §2 让 `xrCreateInstance` 成功，再确认 §3 让 Unity 主循环不刷 TMP 错误，最后确认 §4 让画面落到眼镜屏。三步缺一不可。

---

## 2. 补 `<queries>`（解决 OpenXR runtime 不可见）

### 2.1 原理
Android 11 (API 30) 引入包可见性限制。OpenXR Loader 通过 `ContentResolver` 查询 `content://org.khronos.openxr.runtime_broker/openxr/1/abi/arm64-v8a/runtimes/active`。若调用方 manifest 没有对应 `<queries>` 声明，系统层直接返回空 cursor（broker 进程甚至收不到请求、无任何日志），Loader 报 `XR_ERROR_RUNTIME_UNAVAILABLE`。

对照组：HelloXR 声明完整可用同一 URI 成功拿到 `libopenxr_monado.so`；Strayed 的 `<queries>` 只有 billing intent，故空 cursor。`appops set <pkg> QUERY_ALL_PACKAGES allow` 在本机 Android 11 上对该 provider 查询**无效**，不要浪费时间，直接补 manifest。

### 2.2 标准 `<queries>` 片段
在 `<manifest>` 下（与 `<application>` 同级）加入/合并：

```xml
<queries>
    <package android:name="org.khronos.openxr.runtime_broker"/>
    <package android:name="org.khronos.openxr.system_runtime_broker"/>
    <provider android:authorities="org.khronos.openxr.runtime_broker;org.khronos.openxr.system_runtime_broker"/>
    <intent>
        <action android:name="org.khronos.openxr.OpenXRRuntimeService"/>
    </intent>
    <intent>
        <action android:name="org.khronos.openxr.OpenXRApiLayerService"/>
    </intent>
    <!-- 保留应用原有的 queries（如 billing intent） -->
</queries>
```

`system_runtime_broker` 设备上未必安装，但一并声明无害且更稳妥。

### 2.3 重打包命令
使用 apktool 解包只改 manifest，再回编译、对齐、签名：

```bash
JAVA="D:/Tools/AndroidSDK/jdk17tmp/jdk/bin/java.exe"
APKTOOL="/f/PY/VrGlass/Andriod/huawei_vr_compat_main/tools/apktool_2.10.0.jar"

# 解包（大游戏 500MB+ 需 -Xmx2g，耗时长）
"$JAVA" -Xmx2g -jar "$APKTOOL" d original.apk -o decoded -f

# —— 编辑 decoded/AndroidManifest.xml，补 <queries> ——

# 回编译
"$JAVA" -Xmx2g -jar "$APKTOOL" b decoded -o rebuilt-unsigned.apk

# 对齐 + 签名（debug.keystore；正式发布请换自己的 keystore）
export JAVA_HOME="/d/Tools/AndroidSDK/jdk17tmp/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
ZA="D:/Tools/AndroidSDK/build-tools/36.0.0/zipalign.exe"
"$ZA" -f -p 4 rebuilt-unsigned.apk aligned.apk
"D:/Tools/AndroidSDK/build-tools/34.0.0/apksigner.bat" sign \
  --ks "$HOME/.android/debug.keystore" --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android aligned.apk
```

### 2.4 完整性校验（务必做）
确认 apktool 没有破坏 Unity 资源——除 `AndroidManifest.xml` / `resources.arsc` / `classes.dex` 外，其余条目（尤其 `assets/bin/Data/data.unity3d`、`sharedassets0.resource`）CRC 与压缩方式必须完全一致（`data.unity3d` 等大资源通常为 STORED，即 `compress_type=0`，不能被改成 DEFLATED）：

```python
import zipfile
o, f = zipfile.ZipFile("original.apk"), zipfile.ZipFile("aligned.apk")
co = {i.filename:(i.compress_type,i.CRC) for i in o.infolist() if not i.filename.startswith("META-INF/")}
cf = {i.filename:(i.compress_type,i.CRC) for i in f.infolist() if not i.filename.startswith("META-INF/")}
diff = [n for n in co if co[n] != cf.get(n)]
# 期望 diff == ['AndroidManifest.xml', 'resources.arsc', 'classes.dex']
```

验证 `<queries>` 已进包：
```bash
aapt dump xmltree aligned.apk AndroidManifest.xml | grep -A16 "E: queries"
dumpsys package <pkg> | sed -n '/^Queries:/,/^Shared libraries:/p'
```

---

## 3. 推送 OBB 扩展资源包（解决 TMP_Settings 空引用）

### 3.1 路径规则
Unity 应用的 OBB 必须放在：
```
/sdcard/Android/obb/<pkg>/main.<versionCode>.<pkg>.obb
```
`<versionCode>` 来自原 APK 的 `aapt dump badging`。Strayed 为 `main.432.com.CrustaceanInteractive.Strayed.obb`（547MB，zip 格式，内含 `assets/bin/Data/resources.resource`、`assets/bin/Data/data.unity3d` 等）。

**注意**：`TMP_Settings` 空引用几乎总是缺 OBB 导致，不要去改 APK 里的资源；先把 OBB 放对位置。

### 3.2 用 USB 推送（Git Bash 必加 `MSYS_NO_PATHCONV=1`）
```bash
ADB="/f/Tools/AndroidSDK/platform-tools/adb.exe"
DEV="b94827b4"   # USB 设备序列号，adb devices -l 查看
OBB="F:/.../main.432.com.CrustaceanInteractive.Strayed.obb"

# 关键：MSYS_NO_PATHCONV=1 防止 Git Bash 把 /sdcard/... 误转成 Windows 路径
MSYS_NO_PATHCONV=1 "$ADB" -s "$DEV" push "$OBB" \
  "/sdcard/Android/obb/com.CrustaceanInteractive.Strayed/main.432.com.CrustaceanInteractive.Strayed.obb"
```
- **务必 `MSYS_NO_PATHCONV=1`**：否则 `/sdcard/...` 被转成 `F:/WorkBuddy/.../sdcard/...`，报 `remote secure_mkdirs failed: No such file or directory`。
- **优先 USB**：TCP (`192.168.43.32:5555`) 实测仅 2.4MB/s，USB 38.2MB/s（547MB 约 14 秒）。
- 校验属主应为 `u0_aXXX:sdcard_rw`（Android 会按包自动归属，无需手动 chown OBB）。

---

## 4. 让出眼镜屏（display 8 presentation）

CV10 的 pocketxr 常驻桌面 `org.cv10.pocketxr/com.hayeco.flipspaces.GlassesHomeActivity` 占着 display 8（HDMI 3200×1600），会遮挡 VR 应用的 presentation。OpenXR 应用进入 VR 画面前临时停掉它：

```bash
adb shell am force-stop org.cv10.pocketxr
```
MonadoView 会打印 `CV10 target id=8 name=HDMI 屏幕 ... path=presentation`、`surfaceChanged, w = 3200 h = 1600`，随后进入 `XR_SESSION_STATE_FOCUSED`。

退出游戏后如需回到眼镜桌面，重启 `org.cv10.pocketxr` 即可。

> 眼镜屏带 `FLAG_SECURE`，`adb exec-out screencap -d 8` 会返回 0 字节，这是正常现象。改用手机屏 `screencap`（本方案下手机屏会显示双目镜像）与 logcat 会话状态联合判断成功与否。

---

## 5. 安装、签名与存档迁移坑

1. **签名变化**：debug.keystore 重签后与原包签名不一致，必须先卸载原包再 `install -r`：
   ```bash
   adb uninstall <pkg>
   adb install -r patched.apk
   ```
   签名变化会导致内购/云账号失效（Quest 破解游戏通常只离线玩，可接受）。

2. **存档恢复 + uid 修正（极易踩）**：卸载会清掉 `/data/user/0/<pkg>`。若提前备份了存档，用 `cp -a` 恢复会**保留旧 uid**，而新装包的 uid 可能变化，导致游戏读不到自己的数据目录、再次触发资源/配置空引用。恢复后必须按新 uid 修正属主：
   ```bash
   NEWUID=$(adb shell dumpsys package <pkg> | grep -oP 'userId=\K[0-9]+' | head -1)
   adb shell su -c "chown -R $NEWUID:$NEWUID /data/user/0/<pkg>"
   adb shell su -c "chgrp $NEWUID /data/user/0/<pkg>/cache /data/user/0/<pkg>/code_cache"
   ```
   Strayed 实测：旧 uid `u0_a222`，新装 `u0_a256`(10256)，未修正即报 TMP 空引用。

3. **运行时权限**：首次启动会弹存储/麦克风权限框阻塞初始化，可提前授予：
   ```bash
   for p in READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE RECORD_AUDIO; do
     adb shell pm grant <pkg> android.permission.$p
   done
   ```

---

## 6. 验证判据（成功标志）

干净重启游戏后，从 logcat 逐条确认：

```bash
adb logcat -c
adb shell monkey -p <pkg> -c android.intent.category.LAUNCHER 1
sleep 15
adb logcat -d -b main | grep -iE \
  "xrCreateInstance|XR_SESSION_STATE|MonadoView|TMP_Settings|UnityPluginLoad"
```

必须全部满足：
- `OpenXR-Loader: LoaderInstance::CreateInstance succeeded`
- `OVRPlugin: Initialize: xrCreateInstance() succeeded`（注意是 `Initialize` 而非仅 `Preinitialize` 探测）
- `xrGetSystem()` 正确列出 `Huawei VR Glass CV10 (USB IMU)` 及左右手柄
- `XR_SESSION_STATE_IDLE → READY → SYNCHRONIZED → VISIBLE → FOCUSED`，且 `running 1 visible 1 focused 1`
- `TMP_Settings` 空引用计数为 **0**
- 手机屏出现左右双目游戏画面（LOADING → 主菜单/场景）

Strayed 实测：`TMP_Settings` 630+ 次 → 0；会话稳定在 `FOCUSED`；双目画面正常。

### 可忽略的无害兼容报错
以下均不阻断运行，属于 Quest 游戏对 CV10/Monado 的适配差异，排查时不要误判为失败：
- `XR_ERROR_PATH_UNSUPPORTED`：`xrSuggestInteractionProfileBindings` 里 pico/bytedance 等不存在的手柄绑定路径
- `XR_ERROR_FUNCTION_UNSUPPORTED`：`xrPerfSettingsSetPerformanceLevelEXT` 性能扩展未实现
- `XR_ERROR_FEATURE_UNSUPPORTED`：`xrCreateHandTrackerEXT` 系统不支持手势追踪
- `XR_ERROR_SESSION_NOT_RUNNING`：首帧 `xrWaitFrame` 时 session 尚未启动
- 联网提示 `Failed to get an access token from backend ... offline mode`：需联网账号，不影响离线游玩

---

## 7. 通用移植检查清单（新游戏套用）

- [ ] 备份原 APK 与 `/data/user/0/<pkg>` 存档、确认 OBB 文件与 `versionCode`
- [ ] apktool 解包，补标准 `<queries>`（§2.2），回编译 + zipalign + 签名
- [ ] 校验非 manifest/arsc/dex 条目 CRC 与 STORED 压缩方式未变（§2.4）
- [ ] 卸载原包 → 安装补丁包 → 恢复存档并 `chown -R` 到新 uid → 授予运行时权限
- [ ] USB + `MSYS_NO_PATHCONV=1` 推送 OBB 到 `/sdcard/Android/obb/<pkg>/main.<ver>.<pkg>.obb`
- [ ] `am force-stop org.cv10.pocketxr` 让出 display 8
- [ ] 干净启动，按 §6 判据逐条确认 `xrCreateInstance` / `FOCUSED` / TMP=0 / 双目画面
- [ ] 若失败：先比对同 URI 下 HelloXR 能否拿到 runtime，定位是包可见性还是 broker 侧问题

---

## 8. 样本记录：Strayed v0.18.0.5.432

| 项 | 值 |
|---|---|
| 包名 | `com.CrustaceanInteractive.Strayed` |
| versionCode / OBB | `432` / `main.432.com.CrustaceanInteractive.Strayed.obb` (547,769,991 B) |
| 原包 / 修补包 | `.workbuddy/strayed-fix/strayed-original.apk` / `strayed-queries-fixed.apk` |
| 签名 SHA-256 前缀 | `e6b51083...`（debug.keystore） |
| 测试设备 | OnePlus7T HD1900 / Android 11，`192.168.43.32:5555` / USB `b94827b4` |
| 眼镜屏 | display 8, HDMI 3200×1600 @90Hz, physical `9841138550715652` |
| uid 迁移 | `u0_a222` → `u0_a256` (10256) |
| 修复结果 | `<queries>` 补齐 + OBB 就位 + 让出 display 8 → `XR_SESSION_STATE_FOCUSED`、TMP 错误 0、双目 VR 画面正常 |
