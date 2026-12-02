# CV10 原厂 AI 光斑检测模型解析（参考存档）

> 归档日期：2026-12-02。本文只做**参考留档**，不改动任何运行时代码。
> 目的：记录原厂 6DoF 链路里 AI 检测环节的真实模型结构，供后续升级 `blob_detector.tflite` 时对照。

## 1. 模型资产盘点

| 文件 | 路径 | 大小 | 格式 |
|---|---|---|---|
| 原厂 NPU 模型 | `vendor/cv10-kit-sdk/SDmmm1_fp16_480_640.om` | 356,336 B | 华为 GE/CANN 离线图（`IMOD`） |
| 我们训练的替代模型 | `vendor/cv10-kit-sdk/blob_detector.tflite` | 27,284 B | TFLite（单尺度 heatmap） |

同一份 `.om` 也存在于兼容层仓库 `huawei-vr-compat/native/{arm64-v8a,cv10-kit-sdk}/`。

仓库文档（`huawei-vr-compat/vr/README.md`、`docs/6DoF-软件栈.md`）把它描述为"MindSpore 离线模型，480×640 输入"；从二进制魔数看更准确的说法是 **HiAI/CANN 的 `.om` 离线图**（见 §3 框架归属）。措辞不影响本文结论。

## 2. `.om` 拓扑解析

文件头：

```
magic = "IMOD"  (49 4d 4f 44)
graph = "ge_default"
version = "3.51.z.0"
```

从内嵌字符串表还原出的网络结构：

| 组成 | 节点证据 | 说明 |
|---|---|---|
| 主干卷积 | `0..17/Conv2D` + 对应 `BiasAdd` + `LeakyRelu` | 约 13 组卷积层，LeakyRelu 激活（YOLO 系特征） |
| 下采样 | `3/MaxPool`、`5/MaxPool`、`7/MaxPool`、`10/MaxPool`、`17` 附近 | 5 级池化降采样 |
| FPN 融合 | `up_sampling2d/ResizeNearestNeighbor` ×2 + `ConcatD` | 最近邻上采样 + 拼接，典型特征金字塔 |
| 检测头 | `out16/Sigmoid`、`out32/Sigmoid` | **双尺度输出**（16× / 32× 降采样），Sigmoid 激活 |
| 输入预处理 | `AIPP_CONFIG_INPUT`、`Aipp*` | 华为 AIPP 图像预处理节点 |

**结论**：原厂 AI 检测（`AIDetection`）本质是一个 **YOLO-tiny 风格的双尺度光斑检测器**，在 480×640 的单目 Y8 图上检测手柄 LED 光斑——并非私有黑盒算子。这与从 PC 端 `HandlerDLL.dll` 反推的 `BlobDetection → PnPModule(P3pDetect/P2pWrot/PnpTrack) → PoseSmooth` 管线完全吻合：

```
V4L2 Y8 480×640
      │
      ▼
AIDetection = YOLO-tiny 双尺度(out16/out32) ──► LED 光斑 bbox
      │
      ▼
PnP(2D bbox ↔ 3D LED 标定) ──► 6DoF pose ──► IMU 互补滤波 ──► tracked
```

## 3. 框架归属（为什么原版不能直接在骁龙上跑）

实读 `libVR6Dof.so` 的 `DT_NEEDED`：

```
libhcl.so
libhiai_hcl_model_runtime.so
libhiai_ir.so
libhiai.so
libirml.so.1
libtbbbind.so.2 / libtbbmalloc.so
```

即运行时通过 **HiAI / Davinci NPU 栈**加载 `.om`。骁龙 855 Plus 没有这套海思框架，因此原版 `.om` 无法直接加载——这与"`AIdetect come out faile`、AI 引擎为 null"的实测现象一致。

注意：`AI 检测失败并非位姿硬门槛`。`AIdetection::ProcessData` 不检查 AI 返回值就 Publish，真正的门槛是 `GetHandPosValid()` + 光斑 bbox 能否喂给 PnP。所以移植 AI 模型不是当前阻塞项。

`libmindspore-lite.so` 只在系统镜像分析（`分析/out/libmindspore-lite.so.kw.txt`）里出现，CV10 SDK 包内并不包含它。

## 4. 对现有实现的参考价值

现有 `blob_detector.tflite` 是**单尺度** heatmap（640×480 → 4×4 maxpool → 120×160 → 30×40 heatmap → 3×3 NMS）。对照原厂结构，可改进点：

1. **双尺度**：模仿 `out16/out32`，高分辨率头检小光斑（远处手柄），低分辨率头检大光斑（近处手柄）。
2. **FPN 融合**：最近邻上采样 + concat，保留多尺度语义。
3. **保持轻量**：原厂约 20 层卷积，TFLite 版可用 depthwise 卷积压到 <1MB，仍远小于 356KB 的 `.om`（`.om` 含 NPU 分形权重）。

前提是**有真机抓帧**做训练数据；纯合成数据下双尺度收益有限，暂不实施。

## 5. 资料库相关节点（均非模型）

| 节点 | 实际内容 |
|---|---|
| `AI-编译指南` | 一加 7T LineageOS 18.1 编译手册，"AI"指接手的 AI 代理，非模型 |
| `01-去华为化对照` | 通用 ALVR 接收端去华为耦合对照，非模型 |

## 6. 结论

- 资料库无 AI 模型；真正的原厂模型是本地 `.om`。
- 原厂模型是标准 YOLO-tiny 双尺度光斑检测器，结构和链路已完整解析，可作升级 `blob_detector.tflite` 的蓝图。
- 原版走 HiAI 栈，骁龙不可直接用；但 AI 检测不是位姿硬门槛，优先级低于真机联调。
- 本文为参考留档，**未改动代码、未触发出包**。
