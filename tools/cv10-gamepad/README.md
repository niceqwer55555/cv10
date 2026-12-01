# Monado CV10 · Windows 手柄接收端

需要 Windows x64、.NET Framework 4.8，以及 [ViGEmBus](https://github.com/nefarius/ViGEmBus/releases) 驱动。此工具用于让 Windows 游戏通过 XInput 读取手机手柄。仅使用本地 OpenXR 的应用可直接在手机菜单选择 Xbox 布局。原版 ALVR 可使用 Touch 手柄映射。

1. 将电脑和手机接入同一局域网，在电脑解压此包，打开 `MonadoCV10Gamepad.exe`。有多块网卡时选择手机可达的 IPv4 地址。Windows 防火墙如有提示，允许专用网络访问 TCP 41860。
2. 在手机进入「设置 → 手柄与输入 → 配对串流电脑」，填写窗口显示的地址与密钥。密钥保存在电脑当前 Windows 用户下。
3. 启动 XR 应用，在手机手柄上长按菜单键，选择 Windows XInput。保持接收窗口开启。Windows 游戏可选择 Xbox 360 Controller。关闭或切换手柄、退出会话及断开连接后，接收端会松开按键并移除虚拟设备。

## 构建与离线校验

在 Windows 安装 .NET Framework 4.8 Developer Pack，运行 `./build.ps1 -OutDir ./out`。仓库已在 `vendor/nefarius.vigem.client.1.21.256.nupkg` 附带官方 NuGet 1.21.256 副本（SHA-256 `ff460031b33e0882cd1166fe2d072d0fe97578480c61ed85dccfa6c930fdb55e`），build.ps1 默认优先使用它，**无需网络**；只有该副本缺失时才会联网下载。也可用 `-ClientPackage` 显式指定其他副本。执行 `MonadoCV10Gamepad.exe --self-test` 可校验协议固定向量、篡改和重放检测，无需手机、驱动或网络。发送端和接收端通过随机挑战以及逐帧 HMAC-SHA256 验证配对，配对密钥仅适合在个人局域网使用。依赖的客户端库按 MIT 许可分发，见 ViGEm-LICENSE.txt。
