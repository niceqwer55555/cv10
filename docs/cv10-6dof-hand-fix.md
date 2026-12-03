# CV10 6DoF 手柄识别修复说明

2026-12-03 · Galaxy Z Fold7 / HUAWEI VR Glass CV10 · 对应提交 `e12335c` + `d539643`

## 一句话结论

默认走 **6DoF 左右手柄**;定位套件 kit 找不到或不可用时,**自动回退到手机 + 3DoF**。
修复的目标是"SteamVR/ALVR 里手柄图标灰、认不到手柄",不是位姿精度。

## 一、根因链:手柄为什么会灰

手柄是否显示由一条串联链决定,任一环断开图标就灰。修复前实际断了三处:

```
kit 手柄创建为 XRT_DEVICE_SIMPLE_CONTROLLER
  → binding resolver 的 cv10 判断只认 CV10_PHONE / HUAWEI_CONTROLLER,不含 SIMPLE_CONTROLLER
  → grip/aim action 全部 "No rebinding or fallback"        ← 【断点 A】见 oxr_resolver_for_profiles.c
  → ALVR 拿不到已解析的 grip/aim space,不 locate

原厂手部 SDK 在骁龙 855 Plus 上 state=255(绑定海思 Davinci NPU 的 HiAI 栈,高通跑不了)
  → Cv10KitReport.handPose() 返回 null → leftPose/rightPose=null
  → readHand() 输出 out[4]=tracked=0                        ← 【断点 B】见 Cv10KitTrackingService.java
  → native cv10_controller.c 的 values[4]!=0 不成立 → 不加 POSITION_TRACKED_BIT
  → ALVR 不上报 tracked → SteamVR 手柄灰
  → 两只手还共用同一份固定头锚朝向,左右不独立              ← 【断点 C】
```

三处断点叠加:即使 native 位姿到位(A 之后),没有 binding(断点 A)ALVR 也定位不到;
即使有 binding,没有 tracked(断点 B)手柄仍是灰的;即使亮了,左右朝向不分(断点 C)也不像两只真手柄。

## 二、分层修复

### 层 1 — 默认 6DoF,失败回退手机+3DoF(prober / device)

| 环节 | 位置 | 做法 |
|---|---|---|
| kit 能力探测 | `Cv10KitTrackingService.sixDofCapable()` | 自动探测:手部 SDK 已配置 + 相机权限 + 找到 kit USB(VID `0x12d1`/PID `0x3a09`)且有权限。就绪即 `startForegroundService` 拉起双手 worker,无需手动点 UI |
| 头显模式 | `cv10_device.c:406-411` | `use_kit = sixDofCapable || trackingRequested`;kit worker 启动成功才置 `position_tracking=true`(6DoF 头),否则 USB-IMU 3DoF 头 |
| 手柄枚举 | `android_prober.c:83-99` | 头是 6DoF → 先建左右 `cv10_kit_controller_create`;只要建出一只就用;都失败则 fall through 到 `CF20 + 手机` 3DoF 手柄 |

回退是双层串联:头显层 kit 不可用 → 3DoF 头;控制器层 6DoF 手柄建不出 → 手机+3DoF。
`CV10_6DOF_PROBE` 日志会打出 `slam/hands/camera/usb` 每项结果,回退时一眼看出卡在哪。

### 层 2 — Java `readHand()` 四级回退(tracked 判定)

`Cv10KitTrackingService.readHand()` 在 SDK 位姿失效时逐级降级,始终保证 `out[4]=tracked`:

| 级别 | 来源 | 说明 |
|---|---|---|
| 1 | SDK 真值 | 原厂位姿有效时使用(真 6DoF) |
| 2 | 软件 PnP | 由 LED 光斑几何解算真实平移;纯 Java P3P/RANSAC/LM,不依赖 NPU |
| 3 | 每手 IMU 朝向 | 左右手各自从 HID 的 acc/gyro 积分出朝向(Mahony),位置用头锚 grip;左右独立、跟手转,不需要相机/NPU/BLE/vendor HAL |
| 4 | 头锚合成 grip | 前三级都不可用时,固定偏移+头显朝向,仅保证图标亮、按键可用 |

关键点:kit 的 USB-HID report 一次携带**左右两只手**各自的 acc/gyro(`Cv10KitReport.Hand`,
`HAND_STRIDE=0x24` 分段),所以左右朝向可以独立解算。BLE 的 CF20 报文没有左右位,不能用于区分。
原厂靠 kit 标定的 LED 布局/序列号分左右,SDK pose 用 `'0'/'1'` 标记,我们直接用 HID 的左右分段。

对应提交:`e12335c`(每手 IMU 朝向独立)、`c369ddc`(合成 grip)、`2d95d0f`/`4a5a65b`(纯 Java PnP/RANSAC)、
`b826b13`(双尺度 FPN 检测器)、`48bc68e`(TFLite blob)。

### 层 3 — native 置位 tracked(cv10_controller.c)

`update_report_with_poses()`:`valid = !buttons_only && values[4] != 0 && report_is_fresh(pose_ns)`。
成立则对 kit 手置 `relation_flags |= POSITION_TRACKED_BIT`,并写入 position/orientation;
`controller_update_inputs()` 据此把 grip/aim `active=tracked`;`controller_pose()` 接受
`SIMPLE_GRIP_POSE` / `SIMPLE_AIM_POSE` 返回位姿。修复:跳过非 NPU 主机上的原厂 SDK、容忍手标定失败、
冻结时钟时刷新 arrival,避免 worker 卡死导致手柄灰(f4ff8e8 / a443024)。

### 层 4 — OpenXR oculus/touch binding(ALVR 拿到 pose)

`oxr_resolver_for_profiles.c` 的 `cv10` 判断加入 `dev->name == XRT_DEVICE_SIMPLE_CONTROLLER`,
使 kit 手柄走 native-profile 解析。验证:grip/aim 从 "No resolved binding" 变为
`/user/hand/{left,right}/input/{grip,aim}/pose`(4 条绑定)。ALVR v21 建议的 profile 是
`/interaction_profiles/oculus/touch_controller`,Monado 的 bindings.json 支持它。
对应提交:`64441d3`,根因记录 `1ea9450`。

## 三、伪造数据端到端验证(`d539643`)

`tools/pnp-selftest/ControllerRecognitionSelfTest.java` 逐字节构造合法 kit HID report,
喂给**真实 `Cv10KitReport` 解析器**,逐层核对上面四道关卡,**21/21 断言通过**:

| 关卡 | 判定点 | 结果 |
|---|---|---|
| G1 | 6DoF 头 → 左右两个 SIMPLE_CONTROLLER | PASS |
| G2 | 真实解析器接收伪造左右手报告;按 `0x24` 不串位;左右朝向独立 | PASS |
| G2 | 无 SDK、无相机时 `HAND_IMU`/`SYNTHETIC` 仍输出 `out[4]=tracked=1` | PASS |
| G3 | `values[4]!=0 && fresh` → `POSITION_TRACKED_BIT`,grip/aim active | PASS |
| G4 | simple controller 纳入 oculus/touch binding,ALVR 拿到 grip/aim | PASS |

运行方式见 `tools/pnp-selftest/README.md`。结论:伪造数据下运行时与 ALVR 两条识别链均打通。

## 四、系统属性开关

| 属性 | 默认 | 作用 |
|---|---|---|
| `cv10.no_stock_sdk` | `1` | 非 NPU 主机跳过**手部** SDK(`libVR6Dof.so`,需 HiAI),避免 state=255 卡死;不再影响头部 SLAM |
| `cv10.head_slam` | `1` | 头部 SLAM(`libarvr_slam.so`,零 NPU 依赖)开关;默认开保留头部真 6DoF,置 0 强制 3DoF IMU 头 |
| `cv10.pnp_solver` | `1` | 关闭软件 PnP 回退 |
| `cv10.hand_imu_orientation` | `1` | 关闭每手 IMU 朝向回退 |
| `cv10.synthetic_grip` | `1` | 关闭头锚合成 grip(全关则手柄未 tracked) |
| `cv10.pnp_fake` | `0` | 置 `1` 时运行时注入伪造光斑,可在无套件设备上演练整条上报链 |

## 五、边界与待办

- 识别链解决"能否被识别"(图标亮、按键/摇杆可用)。真 6DoF 位姿于 2026-12-03 补充修复:
  - 头部:`libarvr_slam.so` 无 NPU 依赖,新增 `cv10.head_slam=1` 与 `no_stock_sdk` 解耦,默认恢复头部真 6DoF;旧逻辑误把它和手部一起关掉。
  - 手部:Level 2 软件 PnP(LED 光斑→真实平移)+ 每手 IMU 朝向 = 真 6DoF,已去掉阻挡它的 `hands != null` 门控(此前是死路径)。
  - 完整光学 6DoF 仍需套件 LED 光斑可见 + 逐机标定;无光斑时降级到层 3/4(平移头锚式)。
  - 20/20 JVM 自测(`True6DoFSelfTest.java`)驱动真实 `readHand()` 验证,详见全栈文档 §6.4。
- 伪造数据自测验证的是判定链成立,**最终真机 SteamVR/ALVR 图标显示仍需一次真头显确认**。
- 相机权限未授予时,即使插着 kit,`sixDofCapable()` 也会判定不可用并回退 3DoF,请先查 `CV10_6DOF_PROBE` 日志。
- 逆向归档 `vendor/cv10-kit-sdk/reverse-engineered/`(原厂 `libctrl3dof.so`)仅作参考,未集成、未提交。
