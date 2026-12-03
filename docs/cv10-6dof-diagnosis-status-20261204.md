---
title: CV10 6DoF 手柄：HelloXR 真机诊断状态（2026-12-04）
doc_type: status / handoff
audience: AI-agent + human maintainer
updated: 2026-12-04
repo: niceqwer55555/cv10
head_commit: 65261e5
device: Galaxy Z Fold7 (Android 15+) + HUAWEI VR Glass CV10 + 定位套件 kit
client: Khronos hello_xr OpenGLES 1.1.65 (org.khronos.openxr.hello_xr.opengles)
related_docs:
  - cv10-6dof-hand-fix.md        # 手柄"显示"修复（已解决）
  - cv10-stereo-verification.md  # 双目 PnP + VIO 的设计与自测
---

# CV10 6DoF 手柄：HelloXR 真机诊断状态

## 结论速览

| 项目 | 状态 |
|---|---|
| 手柄在 SteamVR/HelloXR 中**显示** | ✅ 已解决（`518e078` 等） |
| OpenXR 会话建立（HelloXR） | ✅ 正常，跑最新 runtime |
| 手柄**真实 6DoF 位姿** | ❌ 未稳定，当前回退到单目 PnP |
| 双目 PnP 路径 | ⚠️ 在跑，但 LED↔blob 配对失败（matched 0~1/16） |

一句话：**手柄能显示、会话能建立，但位姿跟踪还没打通；精确卡点在双目 PnP 的"LED→光斑关联"这一步。**

---

## 1. 已确认解决的问题：手柄显示

根因：6DoF kit 手柄是 `XRT_DEVICE_SIMPLE_CONTROLLER`，只暴露 `XRT_INPUT_SIMPLE_GRIP_POSE/AIM_POSE`；ALVR 建议 oculus/touch profile，其 binding point 是 `TOUCH_*_POSE`。resolver 里原本只给 CV10_PHONE/HUAWEI_CONTROLLER 做了 TOUCH→SIMPLE 映射，漏了 SIMPLE_CONTROLLER，导致所有 pose binding 被 `INPUT NOT IN CACHE` 拒绝、action `is_active=false`、SteamVR 画灰手柄。

修复：把 `XRT_DEVICE_SIMPLE_CONTROLLER` 加入映射（`518e078`），并同步 input active flags（`0810be2`/`74bff4b`）。

验证：`CV10_GETPOSE active=1`、ALVR 调用 `controller_pose()`、grip/aim 4 条 binding 全绿。

---

## 2. HelloXR 测试环境搭建（踩坑记录）

### 2.1 前置条件
- OpenXR Runtime Broker：要 `pm enable org.khronos.openxr.runtime_broker` 且选中我们的 runtime。
- 我们的 runtime：`pm enable org.cv10.monado.out_of_process.launcher_preview`。
- 在 broker 的 MainActivity UI 里勾选 "Monado CV10"（勾选状态存于
  `/data/data/org.khronos.openxr.runtime_broker/shared_prefs/...preferences.xml` 的
  `selected_runtime`）。

### 2.2 关键坑
**不要反复 `am force-stop` HelloXR 或 `pm clear` broker。** 这会让 loader 查询 broker 的
ContentProvider 时拿到 null cursor，报 `XR_ERROR_RUNTIME_UNAVAILABLE`。一旦会话建立过一次，
后续只重装 runtime 即可，HelloXR 会自动重连。

启动方式用 monkey launcher 更可靠：
```bash
adb shell monkey -p org.khronos.openxr.hello_xr.opengles -c android.intent.category.LAUNCHER 1
```

### 2.3 成功的会话日志（判定标准）
```
hello_xr: Instance RuntimeName=Monado(XRT) by Collabora et al 'cv10-...g58e143d' RuntimeVersion=25.1.0
hello_xr: XrEventDataSessionStateChanged: ... -> XR_SESSION_STATE_FOCUSED
CV10_PNP: stereo baseline=0.1200 m
```

---

## 3. 当前 6DoF 卡点：双目 PnP 的 LED↔光斑关联失败

### 3.1 实测数据链
```
CV10_CAM1_DIAG: cam0=20 cam1=19 stereo=true        ← 双摄都看到光斑，双目路径在跑
CV10_STEREO_PNP: R FAIL matched=0~1 tri=0 too-few-triangulated
                                                   ← 16 个 LED 只配上 0~1 个
CV10_PNP_DIAG: ... t.z=0.05 rms=11.65 usable=false ← 单目 PnP 深度物理上不可能（5cm）
CV10_HAND_POSE: ... PNP pos=(-0.05,-0.02,-0.07)    ← 位姿挤在很小范围，不跟随真实移动
```

### 3.2 根因链
1. 单目 PnP（`Cv10KitPnp`）在真实噪声下解出错误深度 `t.z≈0.05 m`（手柄实际 0.3~0.5 m）。
2. `Cv10KitTrackingService.solveStereoHand()` 无条件用这个单目位姿当 stereo 的 association prior。
3. 用错误的 prior 投影 16 个 LED 到 camera0，位置全错 → 只匹配上 0~1 个光斑（`maxAssocPixels` 内）。
4. 配对数不足以三角测量（`tri=0 < 4`）→ 双目解算返回 null → 回退到同一个坏的单目位姿。

### 3.3 已做的修复尝试（`65261e5`）
- 拒绝物理上不合理的单目 prior 深度（`<0.15 m` 或 `>0.9 m`），改用 IMU 旋转 + 光斑质心 + 名义 0.4 m 深度的 rough prior。
- 放宽关联门限 `maxAssocPixels 12→35`、`maxRowPixels 8→16`。
- 加 `CV10_CAM1_DIAG`（双摄光斑数）和 `CV10_STEREO_PNP FAIL`（失败原因）日志。

**结果**：真机仍 `matched=0~1`。说明不是阈值问题，而是 **prior 的旋转/坐标系不对**——
IMU 给的是世界坐标系（重力对齐）四元数，被直接当作相机坐标系用，方向可能差 90°/180°，
导致 LED 投影到完全错误的位置。

### 3.4 下一步建议（未实施）
跳过 prior 投影，改用**纯双目几何配对**：
1. camera0/camera1 光斑按行接近 + 视差 `u0-u1 ≈ fx·B/Z`（Z 在 0.2~0.8 m 的合理区间）直接配对；
2. 三角测量得到 3D 点；
3. 再用这些 3D 点与 LED rig 做 3D-3D 匹配（旋转由每手 IMU 锚定，避免环形 LED 的循环对称歧义）。

这是较大的算法改动（`Cv10KitStereoPnp` 的配对阶段重写），`StereoPnpSelfTest` 现有 14/14 用例可作回归基准。

---

## 4. 保留的诊断日志（都是 `Log.i` + 2 秒节流，开销可忽略）

| TAG | 位置 | 用途 |
|---|---|---|
| `CV10_CAM1_DIAG` | Cv10KitTrackingService | 双摄光斑数 + 是否走双目 |
| `CV10_STEREO_PNP` | Cv10KitTrackingService | 双目解算成功/失败原因 |
| `CV10_PNP_DIAG` | Cv10KitTrackingService | 单目 PnP 的 seedZ/rms/inliers/t |
| `CV10_HAND_CLASSIFY` | Cv10KitTrackingService | 视觉左右手分类的置信度 |
| `CV10_HEAD_DIAG` | Cv10KitTrackingService | 头部 SLAM readPose 状态 |

抓日志命令：
```bash
adb logcat -d | grep -E 'CV10_(CAM1_DIAG|STEREO_PNP|PNP_DIAG|HAND_CLASSIFY|HEAD_DIAG)'
```

---

## 5. 代码与产物状态

- 分支 `main`，`origin/main` 与本地完全同步（`0 0`），HEAD=`65261e5`。
- 已装机 APK：`.workbuddy/monado-stereofix-full.apk`（含全部诊断日志 + prior 修复）。
- 自检：`PnpSelfTest` 5/5、`StereoPnpSelfTest` 14/14、`VioFusionSelfTest` 通过（JVM，无需真机）。
- `.workbuddy/` 已在 `.gitignore`（3.6 GB 临时文件，不入库）。
- 工作区残留：`docs/reference/` 与 `tools/accessories/` 下的 LFS 大文件在磁盘上缺失（历史遗留，
  非本次有意删除），未 stage；无关临时文件 `1`、`filters.xml`、`apk/archive/` 也未提交。

---

## 6. 一句话交接

手柄显示已彻底解决；6DoF 位姿的精确卡点已定位到双目 PnP 的 LED↔光斑关联
（`matched=0~1/16`），根因是错误/坐标系不匹配的 association prior。
下一步是重写 `Cv10KitStereoPnp` 的配对阶段为纯双目几何匹配，回归用 `StereoPnpSelfTest`。
