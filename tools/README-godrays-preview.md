# godrays_preview.py — 屏幕空间体积光（god rays）离屏预览

把 `shaders/pipelines/god_rays/main.comp.slang` 的径向积分逐行移植到 numpy，在同一张合成场景上出图，
再走渲染器真实的显示链（look LMT -> ACES 2.0 SDR LUT），不启动游戏就能判断效果与代价。

要验证的命题有三条：

1. **光柱来自遮挡结构，而不是介质。** 每个输出像素沿屏幕直线向太阳积分，只累加天空里超过阈值的亮部；
   树冠、窗框、山脊挡住太阳的一侧，楔形区域就变暗。这正是“丁达尔光”在屏幕空间的来源。
2. **它不是路径追踪的体积项。** 通道只读已完成的显示帧与深度 guide，发生在 DLSS-RR 之后；把雾关掉
   它照样工作，也完全不碰 volume raygen 的寄存器。这是它和 `itrp_volume.slang` 里真实 in-scatter 的分界。
3. **预算是固定的。** 每个输出 texel 恰好 `samples` 次采样，与太阳远近、遮挡多少、雾密度都无关；
   分辨率把输出 texel 数除以 `resolution²`，成本只随这两个设置走。

**这不是像素级复刻**：场景是手工搭的替身（没有路径追踪），天空用解析梯度加太阳盘。复刻的是
“光从哪来”“谁挡住它”“花几次采样”，以及显示链本身。显示链走 look LMT + ACES 2.0 SDR LUT
（与 `moon_preview.py` 同一条）；游戏内默认的 AgX 只改变曲线形状，不改变光束的几何结构。

## 运行

```bash
python tools/godrays_preview.py                     # 4 格对照图 + 诊断，输出到 tools/godrays-preview-out/
python tools/godrays_preview.py --check             # 只跑行为判据，不出图
python tools/godrays_preview.py --width 1280 --height 720 --samples 64 --density 0.8
python -m unittest tools.test_godrays_preview       # 常量/默认值/行为/接线审计
```

表格四格依次是：关闭 / 默认参数 / 短射程（density 0.55、decay 0.92）/ 纯新增光。`rays.png` 单独存
新增光的 4 倍曝光图，便于检查楔形方向。

## 读数

- `pixels changed by the pass`：显示链输出差超过 1/255 的像素占比。它只说明“有没有变化”，不说明好坏：
  很暗的区域也会被很小的加光推动 1 个 8-bit 台阶。
- `added light`：新增光的均值/峰值与理论上限。上限是 `HOT_CEILING * SHAFT_GAIN * strength`——一次
  采样最多贡献一个软上限，而输出是采样均值，所以任何像素都不可能超过它。峰值贴着上限说明太阳
  附近某个缝隙正对太阳。
- `--check`：两条行为判据——强度为 0 时必须**恰好**为 0；纯遮挡线后方的像素不得有新增光。

## 约定

- `SHADER_*` 常量必须与 `shaders/pipelines/god_rays/main.comp.slang` 的 `static const` 同名同值，
  `DEFAULT_*` 必须与 `CausticaConfig.java` 的 `Rt.GodRays` 默认值一致；`tools/test_godrays_preview.py`
  解析两边声明逐条比对。改动任意一侧之后跑一遍单元测试。
- `SKY_DEPTH` 必须与 `exposure_hist/main.comp.slang` 的天空判定一致：曝光表与光柱对“天空”的分界
  不一致时，一个会把云当作天空、另一个当作几何，同一帧里的亮斑会凭空多出或消失。
- `GodRaysPush` 的字段由 `layout_probe.slang` + `GenerateShaderRecords` 反射生成，Java 侧不手写偏移；
  push 常量 32 字节，显示链的 `DisplayPush` 只在末尾追加了 `godRayStrength`。
- 显示 pass 的取样条件是 `pc.godRayStrength <= 0`：关闭时光柱图可能从未被写过，读它就是未定义内容，
  所以是“跳过读取”，不是乘 0。

## 进游戏核对

效果在显示链里，不改变 `tracePrimary / traceIndirect` 的耗时。开
`-Dcaustica.rt.gpuTiming=true` 后 `rt-frame-stats/gpu.csv` 会多一列 `godRays`（位于 `lens` 与
`display` 之间），这一列的毫秒数就是整条通道（一次 dispatch，输出为屏幕的 1/16 像素、默认 48 次采样）。
对比实验用同一个机位：

1. `god-rays.enabled` 关 → 该列接近 0，画面与 `volume.fog`、lens 同一份基线；
2. 开 → 只多该列与画面上的太阳光柱，`tracePrimary / traceIndirect` 的数字不变。

`-Dcaustica.rt.godRays.samples` 一类系统属性可以临时覆盖，用来确认成本只随采样数线性变化。
