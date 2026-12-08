# 原厂 libctrl3dof.so — 逆向参考（未集成）

来源：`com.huawei.hvrsdkserverapp.apk` (原包 66.8MB) 内 `assets/arm64-v8a/libctrl3dof.so`
提取日期：2026-12-03　SHA256：`3feb7d8be965952743d461ee249cc040e9fd30f8be6067cc07f3d4ca72f6b41f`
架构：ELF64 aarch64, stripped, 325880 B

## 它是什么

原厂**独立的 3DoF 手柄姿态引擎**（`VrCtrl3Dof`），从手柄 IMU（acc/gyro/mag）直接解算朝向四元数，
**不依赖相机 / 光斑 / 6DoF SLAM**。这正是原厂"手柄没在相机视野里也有朝向、图标不灰"的机制之一。

## 接口（逆向所得）

- 唯一动态导出：`void* GetControllerThreeDoFInterface()` @0x13de8
  返回 `0x50000` 处全局对象（内含 vtable）。
- vtable 方法（内部符号，非动态导出）：
  `VrCtrl3Dof_Create / Init / Start / Stop / PushData / GetData /
   RegisterCallback / SetValue / Deinit / Destroy / UnregisterCallback`
- 状态机：`CTRL_3DOF_HANDLE_INITED → RUNNING`
- IMU 标定：`caliPara acc/gyro left/right`（各 12 组）来自配置 manager
  `HSDK_CONFIG_MANAGER_IMPL_GET_VR_3_DOF_HANDLER_CONFIG`

## 依赖（关键优势）

仅 `liblog / libandroid / libGLESv3 / libEGL / libc / libm / libdl`
—— **不依赖 hivrar vendor HAL**，理论上可在我们 app 进程 `dlopen`。
（对比 `libarvr_slam.so` 硬依赖 vendor HAL，加载失败。）

## 状态

**仅归档参考，未集成、未调用。** 逆向 vtable 布局与 PushData/GetData 数据结构需真机调试。
本项目手柄位姿当前走 `Cv10KitTrackingService.readHand()` 的 SDK→软件PnP→合成grip 三级回退。
