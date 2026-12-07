# ALVR 华为专版对照笔记

参考对象：[`LHT02/HuaweiVRGlass-ALVR`](https://github.com/LHT02/HuaweiVRGlass-ALVR)（基于 ALVR v20.14.1 的华为定制分支，MIT）。
本文只回答一件事：**这套专版里哪些做法值得搬到我们「CV10 + Monado runtime + ALVR v21」链路上，哪些不适用。**

结论：**控制器的可移植部分我们已经有等价实现；显示/解码/生命周期部分绑定华为 Runtime 与海思，搬不过来；唯一值得照抄的是 PC 端「已验证配置」的数值。** 不需要为了这个专版去替换客户端。

## 1. 专版是什么

| 项目 | 专版 | 我们 |
| --- | --- | --- |
| 客户端 | 华为专版 APK（`com.lht.huaweivr.alvr`），v20.14.1 | 上游 `alvr.client.dev` v21.0.0-dev17 |
| OpenXR runtime | 华为 VR SDK Service 3.5.0.82（手机厂商私有） | CV10 Monado（`libopenxr_monado.so`） |
| 手机 | HUAWEI LYA-AL00 / HarmonyOS 4.2 | OnePlus 7T / Android 11 |
| 解码 | HiSilicon `OMX.hisi.video.decoder.avc` | 高通 `OMX.qcom.video.decoder.avc` |
| 交互 profile | `/interaction_profiles/huawei/6dof_controller` | `/interaction_profiles/oculus/touch_controller` |

专版的很多「修复」是在补华为 Runtime 的坑（FOV 外倾、Y 镜像、PTS 错位、SDK 生命周期），这些坑 Monado 侧不存在。

## 2. 逐项对照

| 专版改动 | 专版做法 | 我们的现状 | 是否要搬 |
| --- | --- | --- | --- |
| 摇杆中心 | Runtime 输出 0～1、中心 0.5；`(raw-0.5)*2`，Y 取负，圆形死区 0.12 后重映射 | `Cv10KitReport` 先按实测中心归一化（X 偏 1499/3046，Y 偏 1642/3035），native 再 `*2-1` + 圆形死区 0.15 + 重映射（`cv10_controller.c:451-466`） | 已有，等价；死区常数不同 |
| 扳机/握把 | 读 Runtime 的 `trigger/value`、`squeeze/value` | 读 HID `0x19`/`0x1b` 模拟量，去死区、峰值跟踪；`0x21 bit4` 只作 contact，`0x22 bit0` 不再伪造扳机（`0c942ec`） | 已有，且修过真机常高问题 |
| 双手独立 Pose | 每只手单独建 Grip/Aim Action + ActionSpace | Monado touch profile 解析出 4 条 pose binding（`/user/hand/{left,right}/input/{grip,aim}/pose`），`518e078` 起 SIMPLE_CONTROLLER 也走这条 | 已有 |
| 按键全集 | X/Y、A/B、Menu/System、Squeeze click/touch/value、Trigger click/touch/value、Stick click/touch | `kit_inputs[]` 提供 Trigger value/touch、Squeeze value、Stick x/y/click/touch、A/B/X/Y click/touch、Menu/System | 够用：ALVR v21 的 Quest profile 本身只要 `squeeze/value`、`trigger/value`、`trigger/touch`（上游 `inputs.rs`），不请求 click |
| 95° FOV 保留 | Runtime 每眼外倾，ALVR 通用正交化把 95° 扩到 102.82°；专版直接透传原始 FOV | `u_device_setup_split_side_by_side` 生成**平行、对称** 95° 视图（只有 IPD 平移，无外倾旋转），不会触发那 12.9% 扩张 | 不用搬 |
| 3200×1600 / 70 Hz | 透传 Runtime 面板参数 | `cv10_device.c:432` 报 3200×1600，刷新率从实际显示模式读 | 已有 |
| Y 镜像 / 每眼 90° | 华为 acquire-bound 帧缓冲方向特殊 | Monado 合成器自己出图，ALVR 只收视频流 | 不适用 |
| 解码时间戳 | 从 Surface 时间戳反推 ALVR PTS | 高通路径，无 HiSilicon 的 PTS 重解释问题 | 不适用 |
| 版本校验 | 客户端/服务端不再因版本字符串不同拒连 | 两端都是 v21-dev17 | 仅在混用 20.14.1 客户端时需要 |
| 桌面配置 | `apply-verified-profile.ps1` 推 1.0×、72 Hz、H.264、14 Mbps、TCP、1 帧缓冲 | 取决于本机 `session.json`，未固化 | **值得照抄** |

## 3. 为什么 `huawei/6dof_controller` 用不上

三道门，缺一不可：

1. **构建里没有**：上游 ALVR master 的 `alvr/common/src/inputs.rs` 中 `HUAWEI` 出现 0 次；`system_info` 也没有 `HuaweiVrGlass`。华为 profile 只存在于专版（v20.14.1 基线）。
2. **平台判定挡住**：专版 `Platform::HuaweiVrGlass` 只在 `Build.MANUFACTURER` 为 `HUAWEI`/`HONOR` 时命中（`system_info/src/lib.rs:162-168`），否则落到 `_ => QUEST_CONTROLLER_PROFILE_PATH`（`interaction.rs:235`）。一加 7T 是 `AndroidUnknown`；`MANUFACTURER` 在 zygote 里缓存，改系统属性无效（已实测）。
3. **Runtime 没有这个 profile**：`src/xrt/auxiliary/bindings/bindings.json:320` 只有 `/interaction_profiles/huawei/controller`（对应手机自带 `XRT_DEVICE_HUAWEI_CONTROLLER`），没有 `huawei/6dof_controller`。kit 手柄是 `XRT_DEVICE_SIMPLE_CONTROLLER`，靠 `oxr_resolver_for_profiles.c:191-205` 的 native override 走 touch profile。硬切过去只会回到 "No binding profile"，手柄再次变灰。

另外，专版服务端在 SteamVR 里注册的设备类型仍是 `oculus_touch`（`server_openvr/src/props.rs:329`），并不存在「华为手柄」这个 SteamVR 设备。所谓华为 profile 只是客户端↔Runtime 的按键绑定层。

## 4. 值得照抄的 PC 配置

来自 `scripts/huawei/apply-verified-profile.ps1`，对我们的 CV10 同样成立：

| 设置 | 值 | 备注 |
| --- | --- | --- |
| 编解码单眼分辨率 | Runtime 推荐 1.0× | 我们即 1600×1600（专版华为 Runtime 是 1552→1536） |
| 模拟头显单眼分辨率 | 1.0× | 不要动，动了 FOV/几何会变 |
| 首选刷新率 | 72 Hz | 面板实际 70 Hz，ALVR 取最近值 |
| 编解码器 | H.264 | 高通硬解 `OMX.qcom` |
| 码率 | 14 Mbps 起 | 弱网降到 8～10 |
| 网络 | TCP | — |
| 客户端缓冲 / PC 队列 | 1 帧 / 1 帧 | — |
| 固定注视点编码 | 关 | — |
| `hand_skeleton.enabled` | false | 否则 SteamVR 注册成 hand_tracker，手柄不出现 |

最后一项是我们 12-02 抓到的真实根因，与专版无关，但必须一起写进配置清单。

## 5. 如果以后真要接专版客户端

需要同时做三件事，且当前没有华为真机可验证，风险高于收益：

1. 客户端强制 `Platform::HuaweiVrGlass`（绕过厂商判定）；
2. Monado `bindings.json` 增加 `huawei/6dof_controller`，把 `trigger/squeeze/thumbstick/ABXY` 映射到 `XRT_INPUT_TOUCH_*`；
3. `oxr_resolver_for_profiles.c` 允许 SIMPLE_CONTROLLER 解析该 profile。

不建议现在做。当前 touch 路径已被 ALVR v21 完整支持，控制器输入链路（binding → pose → SteamVR）已打通。

## 6. 参考坐标

- 专版技术说明：`HUAWEI_VR_GLASS.md`（FOV、解码、摇杆、PC 配置）
- 摇杆实现与测试向量：`alvr/client_openxr/src/huawei_input.rs`
- profile 选择：`alvr/client_openxr/src/interaction.rs:224-235`
- 厂商判定：`alvr/system_info/src/lib.rs:162-168`
- 验证配置脚本：`scripts/huawei/apply-verified-profile.ps1`
