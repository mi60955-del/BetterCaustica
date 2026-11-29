<br><br>

<h1 align = "center">BetterCaustica</h1>

<p align = "center">光线追踪渲染器</p>

[English](README.md) | 简体中文

BetterCaustica 是 [ComfyFluffy](https://github.com/ComfyFluffy) 的
[Caustica](https://github.com/ComfyFluffy/Caustica) 的分支，后者是面向 Minecraft
26.2 Vulkan 后端的实验性光线追踪渲染器。Caustica 用硬件光线追踪和 NVIDIA DLSS
系列功能替换原版世界渲染，同时保留 Minecraft 熟悉的界面与玩法。

两者都处于早期阶段：请预期 bug、缺失的视觉效果，以及渲染器开发期间频繁的变动。

![Caustica 光线追踪的 Minecraft 场景](docs/gallery/2026-11-28_13.48.18.jpg)

## 本分支新增内容

由 island_i 维护。在上游 Caustica 的基础上：

- 从 Caustica Horizon 移植的 ITRP 风格云层：沿高度剖面步进的积云、按视线方向索引的边缘
  侵蚀、朝向太阳的 Beer 透射率、随雨闭合，以及所有直接光站点共用的一层解析云影
- 画进光追画面的雨丝，含天气压暗、随雨浸润并在雨停后缓慢变干的表面，
  以及平坦地面上的积水
- 按通道吸收、并自带散射光的水体介质
- Distant Horizons LOD：把 DH 的远方地形网格化进光追场景，地平线因此跟随
  DH 的渲染距离而不是原版的
- 团雾层（"云海"）与均匀高度雾：每段路径只取一个随机散射点，均由当帧天空照亮
- 锐化与镜头光晕后期效果
- 面向 LabPBR 高度图的视差样式（锐利/平滑）与视差自阴影
- DLSS-RR 透明层与引导缓冲修复、实体纹理修复，以及受伤/生成闪光叠加层
- AMD FidelityFX（FSR）帧生成后端，可在任意 Vulkan 1.3 设备上运行，与仅限
  NVIDIA 的 DLSS 帧生成并列
- 雾与云的调试视图，以及对应的视频设置选项
- 简体中文与繁体中文选项翻译
- Mod Menu 与 Sodium Config API 设置入口
- 游戏内光线追踪开关（默认 F9）
- 累积静帧渲染（默认 F10）：把正在查看的若干帧平均成一张 PNG，游戏继续运行，推荐关闭 DLSS 降噪使用
- 间接光的辐照度缓存与间接光降采样，两者默认关闭
- 把光追通道的世界矩阵转交给 Xaero 小地图的路径点标记

光线追踪核心、DLSS 支持与 ACES HDR 管线来自上游。

## 链接

- [BetterCaustica 发布页](https://github.com/mi60955-del/BetterCaustica/releases) — 在此下载 jar
- [BetterCaustica 源码](https://github.com/mi60955-del/BetterCaustica)
- [画廊](docs/gallery.md)

上游 Caustica（本分支的构建不会发布在那里）：

- [上游仓库](https://github.com/ComfyFluffy/Caustica)
- [Discord](https://discord.gg/SeWCjyKu2)
- [Modrinth](https://modrinth.com/mod/caustica)
- [CurseForge](https://www.curseforge.com/minecraft/mc-mods/caustica/preview)

## 功能

- Vulkan 硬件路径追踪世界渲染
- 云层（步进体积）、团雾层与高度雾、水体介质
- 雨丝、天气压暗、随雨浸润并缓慢变干的表面与积水
- 作为 LOD 几何网格化进光追场景的 Distant Horizons 远方地形
- 后期效果：锐化、镜头光晕、泛光强度与 AgX 色调控制
- DLSS 光线重建支持，包含透明层与引导缓冲修复
- 通过 DLSS（NVIDIA，实验性）或 FSR（任意 Vulkan 1.3 设备）进行帧生成
- HDR 输出
- 动态实体渲染：受伤/生成闪光叠加、附魔光泽与纹理槽位回收
- 视差高度映射：锐利/平滑样式与自阴影
- LabPBR 风格材质支持
- SER（着色器执行重排序），用于连贯的二次光线
- 游戏内光线追踪开关，以及 Mod Menu / Sodium Config 设置界面

## 需求

- **启用 Vulkan 图形后端**
- 支持 Vulkan 光线追踪的 GPU 与驱动
- 使用 DLSS 功能需要 NVIDIA RTX GPU 与受支持的驱动
- HDR 输出需要支持 HDR 的显示设备，并在系统中开启 HDR 模式
- Linux 上的 HDR 输出需要支持 HDR 的 Wayland 合成器与原生 Wayland 会话
- 安装 LabPBR 资源包（如 [SPBR](https://modrinth.com/resourcepack/spbr)）以获得更好的画面
- 可选：安装 [Distant Horizons](https://modrinth.com/mod/distanthorizons) 以使用远方地形的 LOD

## 安装

1. 为 Minecraft `26.2` 安装 Fabric Loader。
2. 安装 Fabric API。
3. 从 [Releases](https://github.com/mi60955-del/BetterCaustica/releases) 下载
   `bettercaustica-<version>.jar`，放入 Minecraft 的 `mods` 文件夹。
4. **FSR 帧生成无需额外下载**：从 0.1.1 起的发布 jar 已内置 AMD 的
   `amd_fidelityfx_vk.dll` 与项目自带的 `ffxshim.dll`，FSR 后端首次加载时模组会把
   两者解压到 `<游戏目录>/bettercaustica-ffx/natives/windows-x64/`。自行构建且
   构建时未设置 `FFX_SDK` 的 jar 不含这两个文件，需要手动复制，也可以用
   `-Dcaustica.ffx.path` 指向同时存放这两个 DLL 的文件夹。两种情况下 DLSS
   帧生成都不受影响。
5. 使用 Vulkan 图形后端启动游戏。
6. 打开视频设置调整渲染器选项，或在游戏内按 F9 切换光线追踪（可在
   “控制 → Caustica” 中改键）。按 F10 把配置数量的帧平均成 `screenshots/`
   里的一张截图；运行期间保持相机不动，再按一次即放弃本次运行（开启无限静帧渲染时，
   那一次按下会完成并保存）。

BetterCaustica 会替代上游 Caustica 安装：两个 jar 共用 `caustica` 系统属性命名空间，
因此请先移除 Caustica。

## 使用说明

- Caustica 仅客户端可用。
- DLSS 光线重建与 DLSS 帧生成需要受支持的 NVIDIA 硬件与驱动。
- 在 Linux 上，如果 Minecraft 启动时因栈溢出崩溃，可在 Java 参数中加入
  `-Xss2M` 增大栈大小。
- 使用 Java 参数改善性能。Minecraft 启动器默认值：
  `-XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC`
- 帧生成仍是实验性功能，需要在配置中开启。
- HDR 输出需要 HDR 交换链与正确配置的 HDR 显示设备。
- 在 Linux 上启用 HDR 时，Caustica 会自动选择 GLFW 的原生 Wayland 后端；
  X11/XWayland 表面通常不提供所需的 HDR10/PQ 格式。
- 如果 Minecraft 在崩溃后回退到 OpenGL，请重新启用 Vulkan 后端后再使用 Caustica。

## 兼容性

Caustica 接管世界渲染，因此其他大幅修改世界渲染、着色器管线、后期处理或
Vulkan 后端的模组可能发生冲突。仅修改界面的模组更有可能正常工作。

不支持 Sodium，也没有支持计划。Caustica 绕过原版渲染路径，因此当两个模组同时
占据 `LevelRenderer` 入口点、Vulkan 设备和视频设置界面时，Sodium 不会带来性能
收益。两者都没有声明冲突，加载器会直接启动这个有问题的组合。请使用独立配置，
或让 Sodium 与 Caustica 的渲染器关闭（`-Dcaustica.rt=false`，或在游戏内按 F9）
共存，此时 Caustica 保持惰性。

## 状态

Caustica 还不是一个完成的渲染器。当前工作重点是视觉正确性、世界覆盖范围、
稳定性，以及让 SDR/HDR 呈现路径的行为保持一致。

## 许可证

Caustica 的项目自有源代码与文档采用 GNU Lesser General Public License v3.0
或更高版本许可。BetterCaustica 的修改采用相同条款。参见 [LICENSE.md](LICENSE.md)、
[COPYING](COPYING) 与 [COPYING.LESSER](COPYING.LESSER)。

发布产物可能按 NVIDIA 自己的许可条款捆绑 NVIDIA DLSS/NGX SDK 组件。参见
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## TODO 列表

- [x] 下界/末地天空与天气
- [x] 雾与云（本分支，移植自 Caustica Horizon）
- [ ] 面向非 NVIDIA GPU 的 NRD 降噪
- [x] 面向非 NVIDIA GPU 的 FSR 帧生成（本分支）
- [x] LOD（本分支）
- [x] ReSTIR 发光体重采样
- [ ] ReSTIR 时序蓄水池复用（已实现且可开关；目前测得的噪声高于每帧重新采样，
      价值尚未证实）
- [x] 可见表面的 RTXDI 直接光（本分支；通过 `rtxdi.enabled` 手动开启，初始 + 时序 +
      空间三级 ReSTIR DI 来自 NVIDIA 随项目引入的 RTXDI 着色器库；`rtxdi.samples`
      设置每像素的发光体候选数，取自内置采样器用的同一个光源网格）
