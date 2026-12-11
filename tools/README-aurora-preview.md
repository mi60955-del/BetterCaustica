# aurora_preview.py — 雪夜极光离屏预览

把 `shaders/pipelines/world/sky.slang` 里的极光发射层（`auroraRadiance()`）逐行移植到 numpy，再走一遍
渲染器自己的显示链（曝光 → look LMT → 烘焙好的 ACES 2.0 SDR LUT，直接读
`src/main/resources/bettercaustica/color/luts/`，不是近似），出三行对照图：

- `control`：同一场景关掉极光——验证雪夜原有的星空与月光；
- `aurora`：雪地 + 夜间 + 极光开启；
- `aurora t+420s`：同一场景晚 420 秒，用来看帘幕的漂移和折叠。

星空是 `sky.rmiss.slang` 的格点星场逐行移植（三次哈希、立方体面网格、方形星点、色温斜坡）；
雪地、山脊和月光是替身（Lambert + 预览用的一次散射增益），只负责让画面读起来像一个雪夜。
**这不是像素级复刻**——DLSS-RR、每像素抖动、bloom 溢出不在范围内；复刻的是极光的几何、夜色门控、
天气压暗、绿色/紫色分层和它在显示链里剩下的对比度。

## 运行

```bash
./.venv/Scripts/python.exe tools/aurora_preview.py                 # 960×540 对照图
./.venv/Scripts/python.exe tools/aurora_preview.py --check         # 只打印行为判定，不出图
./.venv/Scripts/python.exe tools/aurora_preview.py --time 240 --exposure-ev -4.5
./.venv/Scripts/python.exe tools/aurora_preview.py --width 1920 --height 1080
```

其它参数：`--fov`、`--pitch`、`--sun-y`（太阳高度正弦；0.25 是白天，-0.45 是深夜）。
输出到 `tools/aurora-preview-out/`。

## 行为判定（`--check`）

- 雪夜 + 极光：非零、覆盖屏幕 8% 以上、绿色通道占优（G/(R+B) ≥ 1.2）、过曝像素 < 10%；
- 白天（`--sun-y 0.25`）：极光辐射**恰好为零**，因为 `AURORA_NIGHT_LOW/HIGH` 的 smoothstep 已关死；
- 没有雪地因子：同样为零，宿主把该通道清零后着色器只付一次比较。

## 约定

- `AURORA_*` 常量必须与 `sky.slang` 的 `public static const` 同名同值；`AURORA_LUMINANCE_CDM2`
  必须与 `look.json` 的 `lighting.auroraLuminanceCdM2` 一致，否则预览会骗人。
  `tools/test_aurora_preview.py` 解析两边逐条比对，并检查 WorldPush 的 `aurora` 通道和
  `CausticaConfig` 的 `sky.aurora` 开关仍在。改了任何一侧之后跑：

  ```bash
  ./.venv/Scripts/python.exe -m unittest tools.test_aurora_preview
  ```

- 极光的几何是一个绕观察者的圆柱：`u` 是地平线上的弧长，`h` 是视线穿过半径为 `AURORA_SHELL`
  的壳层时的高度（再乘以 `AURORA_HEIGHT_SCALE` 压向地平线）。帘幕因此是一条等方位角的带子，竖纹一路
  向上，而不是像贴图一样向天顶收敛。壳层远在世界之外，所以这层只有方向、没有视差。

- 夜色门控用太阳高度（`state.sunDir.y`），不是星空亮度：星空亮度是 Minecraft 的属性，可能被
  数据包改写；太阳高度是物理量，和天空 LUT 用的是同一个。

- 天气压暗已经由 `skyState()` 折进 `auroraLuminance`（与星星、气辉同一个 `weatherDim`），预览里
  对应参数就是传入的 `luminance`；不要在两边各乘一次。

- 极光只进入每帧一次的 SH 辐照度烘焙（`sky_lut/irradiance.comp.slang`），不进入
  `skyDiffuseRadiance()` 本身：后者还是雾、雨和渲染边缘的天空参照，会被内联进 raygen，帘幕场不该
  花 raygen 的寄存器。雪地在游戏里因此会吃到极光的绿光；预览的雪地替身用峰值的 4% 估这个环境项，
  **不是** 逐项对齐的数值。
