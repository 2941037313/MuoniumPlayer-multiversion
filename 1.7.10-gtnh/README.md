# MuoniumPlayer — GTNH 1.7.10 非官方兼容移植版

> [!IMPORTANT]
> 本模块为 **[zihe114514/MuoniumPlayer-multiversion](https://github.com/zihe114514/MuoniumPlayer-multiversion)** 的**非官方 GTNH 1.7.10 移植版（纯搬运适配版）**。
> 原作者为 **MuoniumPlayer Team（心事抱抱、云杉、N0ne、eyz2021 / [zihe114514](https://github.com/zihe114514)）** 及上游贡献者，本模块遵循原项目 **Apache-2.0** 开源协议分发。
> 遇到 GTNH 1.7.10 移植版问题请仅在本仓库提交 Issue，**请勿打扰上游原作者与官方群**。

## 运行环境要求

- **整合包 / 环境**：GT: New Horizons（GTNH）**2.8.x** 或 **2.9.x**（Java 17–26 现代运行环境）
- **前置组件**（GTNH Java 17+ 整合包已自带）：
  - Forge `10.13.4.1614`（Minecraft 1.7.10）
  - `lwjgl3ify`（LWJGL 3 运行时）
  - `UniMixins`
  - `Angelica` 1.x（Compat Profile）或 2.x（同时支持 **OpenGL Core Profile** 与 GTNH 2.9.0 正式版 **SDL_GPU / Vulkan** 渲染后端，内置 `RawGL` 隔离、`HUDCaching` 适配与独立 GPU 离屏 Skia 加速）
- **操作系统**：Windows x64（内置 FFmpeg 精简运行时；首次启动会自动下载 Skija 原生伴生库并提示重启一次）

> 不支持原版 Java 8 / 纯 LWJGL 2 的 1.7.10 客户端。

## 安装步骤

1. 将构建产物 `MuoniumPlayer-1.7.10-gtnh-<版本>.jar` 放入 GTNH 实例的 `.minecraft/mods/` 目录。
2. 首次启动游戏后，Mod 会自动下载 Skija Windows 原生伴生库并提示重启游戏。
3. 重启后即可正常使用，默认按 **右 Shift** 打开播放器。

## 本地构建与测试

需要安装 **JDK 25**（运行 GTNHGradle 2.x）和 **JDK 17**（Gradle Toolchain 编译目标）：

```powershell
cd 1.7.10-gtnh
.\gradlew.bat reobfJar test collectDist --no-daemon
```

构建完成后，发行 JAR 位于仓库根目录的 `dist/MuoniumPlayer-1.7.10-gtnh-<版本>.jar`。

## 许可

完整保留上游 [LICENSE](../LICENSE)（Apache License 2.0）、[NOTICE](../NOTICE) 以及随包分发的第三方许可（Skia、Skija、FFmpeg、`folia-sonnet` AGPL-3.0 等）。
