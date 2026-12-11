# CV10 无线串流：把双手 6DoF 计算放到 PC

目标：手机只负责采集 kit 原始数据和 ALVR 视频解码，双手的光斑检测 / 双目几何 /
原厂 VIO 全部在 PC 上用官方 `HandlerDLL.dll` 计算，再把 grip 位姿直接交给
`alvr_server_core`。算法已经内嵌进 ALVR 服务端，不再需要单独的
`cv10-offload-host.exe` 进程（该工具保留为脱机诊断用途）。

## 数据流

```
CV10 眼镜 ──USB──> 手机（Monado CV10 运行时 + ALVR 客户端）
                        │  UDP：手柄 IMU；TCP：双目 + 头部 pose + 7224 字节手柄配置
                        ▼  Wi-Fi
                alvr_server_core（vrserver.exe 进程内）
                        │  原厂 HandlerDLL.dll（GetVR6DofInterface）
                        ▼
                tracking_loop ──> SteamVR
```

头部继续由手机现有的 SLAM 计算，不经过 PC：头部 90 Hz 的位姿如果多走一次
“手机→PC→手机”会直接增加晕动，而手柄对几十毫秒的额外延迟不敏感。手机原本发给
ALVR 的手柄位姿保留为 fallback，PC 掉线时自动退回。

手柄位姿的时间对齐要注意：IMU 与相机帧的时间戳来自眼镜设备的时钟，而 ALVR 的
`poll_timestamp` 是手机的 `CLOCK_MONOTONIC`（XrTime），两者不是同一时钟域。串流因此
额外以 2 Hz 上报 `System.nanoTime() - device_ns` 的偏移；服务端先把手柄帧时刻映射到
手机时钟，再用平滑后的速度外推到跟踪包时刻，让头和手处于同一时间基准。没有收到偏移
（旧版 APK）时不做外推，退回原始行为。

## 代码改动点

- 手机端：新增 `Cv10KitRawStreamer`，并在 `Cv10KitTrackingService` 的 worker 里挂四个点：
  1. 需要时也生成 `handsParameters`（`no_stock_sdk=1` 的机器同样适用）；
  2. worker 启动时创建串流（`debug.cv10.offload.host` 非空即启用；仅作用于 ALVR 的手柄
     位姿，6DoF 与 3DoF 会话都用 PC 算法，手机本地算法不再参与）；
  3. 每个手柄 HID 样本调用 `offerImu`，并按 2 Hz 调用 `offerClockOffset` 上报设备时钟偏移；
  4. 每一帧双目调用 `offerFrame`，头部 pose 原样转发。
- ALVR 服务端：
  - `alvr/server_core/cv10_host/`：原厂模块的薄封装 + C ABI（`bridge.cpp`），
    `build.rs` 仅在 Windows 上用 `cc` 编译；
  - `alvr/server_core/src/cv10_offload.rs`：监听 UDP 41940 / TCP 41941，解析 IMU、
    配置和双目帧，驱动进程内模块并把 grip 位姿写入共享状态；
  - `tracking_loop` 读取这些位姿并覆盖左右手 `DeviceMotion`；环境变量
    `ALVR_CV10_OFFLOAD=1` 才启用。
- 独立工具：`tools/cv10-offload-host` 仍可单独运行并把位姿发到 localhost UDP 41942，
  但正常游玩不再需要它，也不能与进程内接收端同时运行（会抢占 41940 端口）。

## 为什么能复现手机端结果

串流的三类输入与手机本地 SDK 收到的完全一致：

1. `nativeImu` 的 6 轴样本；
2. `nativeStereo` 的双目 Y8 帧与 0x38 头部 pose 记录；
3. `HandSession::parameters` 的 7224 字节按设备标定配置。

PC 端用的 ABI 与 `controller/probe-slam-head.py`、`controller/probe/HeadSlamAbi.cpp`
已经验证过的接口相同，只是把输入从探针换成了网络。输出后再套用手机 native 层本来就
会套的 grip 偏移（10 cm 后移 + 20.6° 俯仰）。

## 协议与构建

见 `tools/cv10-offload-host/PROTOCOL.md` 与 `tools/cv10-offload-host/README.md`。
