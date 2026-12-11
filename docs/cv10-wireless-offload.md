# CV10 无线串流：把双手 6DoF 计算放到 PC

这是 `tools/cv10-offload-host/` 的设计说明。目标：手机只负责采集 kit 原始数据和
ALVR 视频解码，双手的光斑检测 / 双目几何 / 原厂 VIO 全部在 PC 上用官方
`HandlerDLL.dll` 计算，再把 grip 位姿回灌给 `alvr_server_core`。

## 数据流

```
CV10 眼镜 ──USB──> 手机（Monado CV10 运行时 + ALVR 客户端）
                        │  UDP：手柄 IMU；TCP：双目 + 头部 pose + 7224 字节手柄配置
                        ▼  Wi-Fi
                cv10-offload-host.exe（Windows x64）
                        │  原厂 HandlerDLL.dll（GetVR6DofInterface）
                        │  localhost UDP 41942
                        ▼
                alvr_server_core（alvr-hw 补丁）──> SteamVR
```

头部继续由手机现有的 SLAM 计算，不经过 PC：头部 90 Hz 的位姿如果多走一次
“手机→PC→手机”会直接增加晕动，而手柄对几十毫秒的额外延迟不敏感。手机原本发给
ALVR 的手柄位姿保留为 fallback，PC 掉线时自动退回。

## 代码改动点

- 手机端：新增 `Cv10KitRawStreamer`，并在 `Cv10KitTrackingService` 的 worker 里挂四个点：
  1. 需要时也生成 `handsParameters`（`no_stock_sdk=1` 的机器同样适用）；
  2. worker 启动时创建串流：`debug.cv10.offload.host` 非空**且本次为 6DoF 会话**
     （head SLAM 已建立）才启用；3DoF 会话保持手机原有流水线，不打开任何 socket；
  3. 每个手柄 HID 样本调用 `offerImu`；
  4. 每一帧双目调用 `offerFrame`，头部 pose 原样转发。
- PC 端：`cv10-offload-host` 接收并驱动原厂 x64 模块，输出已含 grip 偏移的位姿。
- ALVR 端：`alvr/server_core/src/cv10_offload.rs` 监听 localhost，把左右手
  `DeviceMotion` 覆盖掉；环境变量 `ALVR_CV10_OFFLOAD=1` 才启用。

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
