# CV10 位姿流水线离线回放

把一次真机会话的 `logcat` 直接喂回位置流水线的 Python 副本，在 PC 上重算"如果换成这套参数，
手柄位置会怎么走"。**不需要重编译、不需要戴头显、不需要再挥手**。

## 为什么可行

`logcat` 里已经包含了决策层需要的全部输入：

| 日志行 | 内容 |
| --- | --- |
| `CV10_OPTICAL` | 每个相机帧的**所有**环拟合：`r=` 像素半径、`cells`、`cam=`、`world=`，以及两只手滤波器自己的输出 `L=`/`R=`（含 `v=`、`age=`） |
| `CV10_ARM_BASE` | `headQ=` 头部四元数（用于把环位移从相机系转到世界系） |
| `CV10_HAND_POSE` | 设备实际发布的位姿（用于和回放结果对账） |
| `CV10_DEPTH` | 历史深度重锁事件 |

`age` 下降 ⟺ 那一帧被 `measure()` 真正采纳；`age` 持续增长 ⟺ 被门槛拒掉。所以回放能精确知道
每一帧的接受/拒绝状态，并在其上叠加新门槛重算。

## 用法

```bash
# 同一段录像，旧门槛 vs 当前门槛 并排对比（最常用）
python tools/cv10-replay/replay_pose.py captures/v5-2233.txt --compare

# 单跑一套参数，输出 JSON（含每只手的最大帧间跳变统计）
python tools/cv10-replay/replay_pose.py captures/v5-2233.txt

# 复现历史行为（接受碎片拟合 + 单帧硬重锁深度）
python tools/cv10-replay/replay_pose.py captures/v5-2233.txt --legacy

# 导出逐帧轨迹，画图或做别的统计
python tools/cv10-replay/replay_pose.py captures/v5-2233.txt --csv trace.csv
```

可调参数：`--min-radius`（碎片门槛，px）、`--depth-wild`（判定为"野生深度"的偏差）、
`--depth-relock`（单帧最多改多少深度）、`--min-depth` / `--max-depth`（物理深度区间）、
`--track-gap-ms`（环丢失多久后重置积分）。

## 已复现的结论（captures/v5-2233.txt，42 秒真机动作）

```
                          legacy   shipped
accepted L / R           20 / 19   11 / 10
fragments rejected         0 / 0     9 / 7
wild depth rejected        0 / 0     0 / 2
depth relocks                 16         1
ring offset peak           0.214     0.076
relock values legacy : -0.42 -0.18 -0.36 -0.13 -0.23 -0.11 -0.28 -0.38 -0.28
                       -0.34 -0.18 -0.30 -0.11 -0.41 -0.29 -0.38
relock values shipped: -0.20
```

同一只手在 42 秒里被单帧重锁了 8～9 次，锁到的深度在 0.11～0.42 m 之间乱跳。而深度是
**缩放因子**（`depthSmooth / z` 同时缩放横向），所以每换一次深度，手柄就沿视线方向滑一段，
横向误差还会被放大 —— 这就是"卡在半空 / 一下跳老远"的量化来源。新门槛把重锁从 16 次压到 1 次，
环位移峰值从 0.214 m 压到 0.076 m。

代价是采纳的 fix 数从 20/19 掉到 11/10（碎片帧被丢弃）。**这是刻意的**：碎片拟合只给出
2–3 颗 LED 的质心，方向和深度同时不可信，用它只会制造瞬移。要补回这部分的响应性，得提高
环检出率，而不是放宽门槛。

## 局限

- 只回放 `OpticalTrack` + `trackOffset` + 深度锁；不含 PnP 收敛、手臂模型、VIO 融合 —— 那几路的
  输入（LED 3D 对应关系、IMU 原始序列）没有落在 logcat 里。
- 环到手的分配用的是"离该手新位置最近的拟合"，不是设备里的完整分配逻辑；单环帧偶尔会认错，
  对统计结论影响很小（`unmatched` 一般 0–2）。
- 需要先把 logcat 里 `CV10_OPTICAL` 打开（`setprop debug.cv10.pose_log_ms 200` 才 5 Hz，
  想更密就调小）。
