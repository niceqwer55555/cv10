---
title: CV10 6DoF 手柄：HelloXR 真机诊断状态（2026-12-04）
doc_type: status / handoff
audience: AI-agent + human maintainer
updated: 2026-12-04
repo: niceqwer55555/cv10
head_commit: 65261e5   # 诊断基线；纯几何配对修复见 §7（提交后 hash 见 git log）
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
| 手柄**真实 6DoF 位姿** | ✅ 关联根因已修复（纯几何配对，见 §7）；待真机验收 |
| 双目 PnP 路径 | ✅ 配对改为纯视差几何，不再依赖错位 prior（见 §7）；待真机验收 |

一句话：**手柄能显示、会话能建立；位姿卡点（双目 LED→光斑关联）已从"投影 prior"重写为"纯双目视差几何"，JVM 自测 21/21 含真机失败场景复现，仍待真机验收。**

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

---

## 7. 修复记录（本轮）：配对改为纯双目几何（参考原厂 P3P 思路）

> 状态：代码已改、JVM 自测通过；**真机验收仍待执行**。

### 7.1 为什么放宽阈值无效（§3.3 的复盘）
`65261e5` 已把 `maxAssocPixels 12→35`、`maxRowPixels 8→16`，并拒绝 `<0.15/>0.9 m` 的坏单目深度，
真机仍 `matched=0~1`。原因不是门限，而是**关联机制本身**：`Cv10KitStereoPnp.solve()` 用
`prior` 把 16 个 LED 投影到 camera0 找最近光斑。`prior.q` 来自每手 IMU，是**世界系（重力对齐）**
四元数，被当作**相机系（+Z forward/+Y down）**用，方向差 90°/180° → LED 全投影到图像外或
错误位置 → 自然配不上。坏 prior 与"用坏 prior 兜底"形成死锁。

### 7.2 修复思路：几何优先（对齐原厂 `P3PSolver::CalcPose` / `P2pWrot`）
原厂框架的 `P3PSolver::CalcPose` 是纯几何 RANSAC 建关联、`P2pWrot` 用已知旋转解位姿——
**关联是几何问题，不需要旋转先验**。据此把 `Cv10KitStereoPnp` 的配对阶段重写为纯双目几何：

1. **候选配对**：cam0/cam1 光斑满足 ① 行接近（水平双目外极线，同点近似同行）；
   ② 视差 `d=u0-u1` 落在物理区间 `[fx·B/1.0, fx·B/0.15]`（相机1 在 +X，故 d>0）。
   **镜像/循环错配的视差为负或超界，直接被门限拒绝**——不需要任何旋转 prior。
2. **视差 consensus**：对所有候选视差排序，滑窗取最密集的视差带 `disp*`（≈手所在深度面），
   每个 cam0 光斑保留离 `disp*` 最近的 cam1 伙伴，一对一贪心配对。这相当于原厂共识投票。
3. **三角测量**：每对用已标定的 `T_c1_c0`（从两相机 Tbc 推出）在 camera0 系三角出真实 3D 点。
4. **平移**：`t = 三角点云质心 − qAnchor·LED rig 质心`。**对称 LED 环质心≈rig 原点**，所以
   后一项≈0，**平移几乎与旋转坐标系无关**——彻底绕开世界系/相机系四元数死锁。
5. **旋转**：`stereo.q` 仅作输出占位；下游 `readHand()` 用每手 IMU 覆盖旋转、`pnpToHmd()`
   只消费平移，所以世界系四元数不会污染最终位姿（等价于原厂 `VrCtrl3Dof` 每手独立朝向）。

### 7.3 改动的接口与开关
- `Cv10KitStereoPnp.solve(...)` 保留旧签名（兼容），内部委托给新的 `solveGeometric(...)`；
  `prior` 不再用于投影关联，只提供输出旋转锚点；`maxAssocPixels` 保留但不再生效。
- `Cv10KitTrackingService.solveStereoHand()`：删掉"单目 prior / rough prior"整套关联逻辑，
  直接调用 `solveGeometric()`，anchor 取 head pose（更接近相机系），每帧无网络/无 SDK 依赖。
- 回退链不变：`SDK → 双目几何 → 单目 P3P → 每手 IMU → 合成 grip`。

### 7.4 自测证据（JVM，无需真机）
`StereoPnpSelfTest` 从 14 → **21/21 PASS**，新增两个直击根因的场景：
- **T6（真机失败复现）**：故意传入 **90° 错误的世界系旋转 + 0.05 m 错误深度** prior——
  旧实现此时 `matched≈0`；新实现 `matched=8/8`、平移误差 **1.4 mm**、形状质量可用。
- **T7（镜像歧义）**：在 camera1 注入镜像行光斑——视差门限拒绝镜像，`matched=8`、平移误差 2.9 cm。

其余回归全绿：True6DoF 20/20、ControllerRecognition 21/21、PnP 5/5、P3P 2/2、
VIO 24/24、HandImu 全过；真实 `Cv10KitTrackingService.java` + Android stub 编译通过。

### 7.5 真机验收步骤（仍需执行）
1. 装机后启动 HelloXR 6DoF 会话，抓日志：
   `adb logcat -d | grep -E 'CV10_(STEREO_PNP|CAM1_DIAG|PNP_DIAG|HAND_POSE)'`
2. 判定标准：`CV10_STEREO_PNP` 出现 `matched=8 tri=8 depth=0.4xx rms=0.00xx`（不再是
   `matched=0~1 / too-few-triangulated`）；`CV10_HAND_POSE` 的 `source=PNP` 且 pos 随手移动。
3. 若仍失败：新日志会给出 `cons=  disp*=  matched=  tri=` 全链路数据，可据此判断是
   标定（Tbc/fx）、光斑检测还是视差区间问题——比旧的"0~1/16"信息量大得多。
