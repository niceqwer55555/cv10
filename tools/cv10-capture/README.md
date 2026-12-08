# CV10 真实数据流采集与无人回归校验

面向 6DoF 手柄/头显调参后的**无人复测**：先把一次真机会话完整落盘，再在 PC 上离线判定
是否出现“深度跳变 / 模型变大 / 瞬移 / 手贴脸”这类已经踩过的回归。全程不需要人看日志，
退出码 0/1 可直接挂到计划任务或 CI。

## 采集

前提：手机上 OpenXR 会话已在运行（3D 启动器或 hello_xr），USB/无线 ADB 可用。

```powershell
# 默认 30 秒、每 30 个检测帧转储一对 Y8，输出到 captures\<时间戳>
powershell -ExecutionPolicy Bypass -File tools\cv10-capture\capture.ps1

# 指定无线 ADB、采集 60 秒
powershell -ExecutionPolicy Bypass -File tools\cv10-capture\capture.ps1 `
  -Serial 192.168.43.50:5555 -Seconds 60 -DumpEvery 20

# 指定目录（便于 CI 归档）
powershell ... -OutDir captures\rc77-idle
```

采集内容：

```
captures/<stamp>/
  session.json     设备型号/Android/APK versionName+versionCode/帧清单/采集参数
  logcat.txt       本段时间内的 CV10_* 与系统日志（含 CV10_CALIB 标定）
  calibration.txt  CV10_CALIB 行（相机内参、Tbc、双目相对位姿）
  frames/
    cam_<frame>.y8    camera0 640x480 Y8（307200 字节）
    cam1_<frame>.y8   camera1 同帧
```

采集只拉取本次新产生的帧（先记录已有文件再取差集），不会重复下载历史转储。
`captures/` 已在 `.gitignore` 中，二进制帧不要提交。

## 离线校验

```bash
python tools/cv10-capture/verify_capture.py captures/<stamp>
# 可选：要求两只手都进入光学
python tools/cv10-capture/verify_capture.py captures/<stamp> --require-both
```

校验器支持两种落盘布局，自动识别：

- **capture.ps1 布局**：`session.json` + `logcat.txt` + `frames/`；
- **真机 motion 采集布局**（如 `captures/6dof-20261206`）：`logs/*.txt` + `calibration.txt` + `frames/`（含 `motion/`、`motion3/` 子目录）。

后者用 `--log` / `--frames` 指定具体来源；日志标签兼容旧 `CV10_HAND_POSE:` 与新
`I/CV10_HAND_POSE(pid):` 两种格式，标定优先读 `calibration.txt` 的 `cam0_k` / `ring_radius_m`：

```bash
python tools/cv10-capture/verify_capture.py captures/6dof-20261206 \
  --log logs/live_rc106.txt --frames frames --allow-no-frames
```

输出 `verify.json`，退出码 0 通过、1 失败。硬性检查项：

| 检查 | 含义 |
|---|---|
| 帧对完整 | 每个 `cam_N` 有同号 `cam1_N`，均为 307200 字节 |
| 双目/单目深度一致 | `ST` 环的三角深度需在单目环半径深度 0.7–1.5 倍内（防配错环导致模型忽大忽小） |
| 手不在头内 | 发布位置到头部原点距离 ≥ 0.12m（防“手柄贴在头顶/变大”；0.12 是基于 2026-12-06 真机静止采集的下调——正常持握手约 0.16m，旧 0.18m 会误报） |
| 深度稳定 | 每只手连续 15 个光学样本的 z 极差 ≤ 0.12m（防单目半径跳变） |
| 无瞬移 | 同手相邻样本（间隔 ≤0.3s）位移 ≤ 0.40m |
| 双手光学 | 默认仅告警；`--require-both` 时左手/右手样本不足即失败 |

阈值都可用参数调整，例如：

```bash
python tools/cv10-capture/verify_capture.py captures/x --max-z-range 0.10 --max-jump 0.30
```

## 自动调参（不漂移、不变大）

[autotune.py](autotune.py) 在采集结果上做两类自动校准：

1. **环半径/深度**：如果本次采集有双目解，直接用 `R = depth * radius_px / fx` 反算每帧的
   环半径并取中值，使单目深度与双目一致；没有双目时用 `--target-depth`（默认 0.30m）结合
   环半径中值反算。这样模型大小不会因手填常数偏大/偏小而“变大”。
2. **深度滤波**：把记录到的环序列按运行时的算法（中值播种 + 冻结，仅双目更新）重放，
   网格搜索 `depth_window ∈ {3,5,7,9}`、`track_gap_ms ∈ {200,300,500}`，取整段深度总变差
   最小的一组。目标就是静止时深度不跳、不缩放。

```bash
python tools/cv10-capture/autotune.py captures/<stamp>
# 直接下发到运行中的会话（跟踪服务每秒重读参数，无需重装）
python tools/cv10-capture/autotune.py captures/<stamp> --apply --serial 192.168.43.50:5555
```

调参结果会打印“静态段位置抖动”；如果采集期间手柄没有静止 2 秒以上，会明确告警，
避免拿运动噪声当调参依据（此时只用深度序列校准）。

## 一键自动诊断（推荐先跑）

[auto-debug.ps1](auto-debug.ps1) 把“启动会话 → 采集 → 判定”合成一条命令，不需要人看眼镜：

```powershell
powershell -ExecutionPolicy Bypass -File tools\cv10-capture\auto-debug.ps1 `
  -Serial 192.168.43.50:5555 -Seconds 30
```

没有活动会话时脚本会自动用 `am start` 打开 hello_xr；采集时临时把
`debug.cv10.pose_log_ms` 设为 100 ms，让 [drift_check.py](drift_check.py) 有足够样本
量化“静止时是否漂移”，结束后恢复 2 s。退出码 0/1 可直接用于自动回归。

`drift_check.py` 只读 `logcat.txt`，输出 `drift.json`，重点指标：

| 指标 | 含义 |
|---|---|
| shared-ring | 单环画面里两只手拿到同一个环的比例（左右手互抢，主要漂移源） |
| jumps | 相邻样本（≤0.5 s）位移超过 8 cm 的次数 |
| source flaps | 同一只手在光学/回退之间切换的次数（归属不稳） |
| depth range | 每手光学深度极差（锁深失效会变大） |
| overhead | 非光学样本位于头顶上方的比例（悬空） |
| optical ratio | 每手实际拿到光学的样本占比（太低说明环不在视野） |

`-Apply` 会扫描 `ring_radius / depth_window / track_gap_ms` 组合并按 drift 分数取最优；
采集期间请把两只手柄都静止放在定位器视野内，否则运动本身会被计入 path。

## 无人调参闭环

```powershell
powershell -ExecutionPolicy Bypass -File tools\cv10-capture\tune-loop.ps1 `
  -Serial 192.168.43.50:5555 -Iterations 3 -Seconds 20
```

每轮：采集 → 自动调参 + setprop → 下一轮；最后在调好的参数下再采集一次并用
`verify_capture.py --require-both` 判定。要求采集时手柄在定位器视野内；最后一段
保持静止，才能验证“不漂移、不变大”。退出码 0 表示通过。

## 典型无人流程

```powershell
# 1) 启动会话后自动采集 + 判定；失败返回非 0
powershell -File tools\cv10-capture\capture.ps1 -Seconds 45 -OutDir captures\ci
python tools\cv10-capture\verify_capture.py captures\ci
if ($LASTEXITCODE -ne 0) { exit 1 }
```

后续可把“启动会话”也纳入：在设备端用 `am start` + 现有主页按钮坐标打开 3D 启动器
（见 `README` 的设备章节），本工具不绑定具体 UI，避免因界面改版失效。

## 说明

- 帧转储由系统属性 `debug.cv10.dump_frames=N` 控制（每 N 个检测帧写一对）；采集结束会复位为 0。
- 自动调参下发的运行时可调项（每秒生效）：`debug.cv10.ring_radius`、`debug.cv10.depth_window`、
  `debug.cv10.track_gap_ms`；垂直零点为 `debug.cv10.hand_y_offset`。
- 校验只依赖日志与原始帧，不需要复跑 TFLite/PnP，因此可以在任何装有 Python 3 的机器上运行。
- 若日志中没有 `CV10_CALIB`（旧版本 APK），校验使用默认 `fx=235, ring_radius=0.087`；
  新构建会在会话开始时打印一次真实标定。
