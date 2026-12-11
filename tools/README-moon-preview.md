# moon_preview.py — 月亮圆盘离屏预览

把 `shaders/pipelines/world/sky.rmiss.slang` 里画月亮的那条闭式路径逐行移植到 numpy，
再走一遍渲染器自己的显示链（曝光 → look LMT → 烘焙好的 ACES 2.0 SDR LUT，直接读
`src/main/resources/bettercaustica/color/luts/`，不是近似），出一张 1:1 裁切对照图：

- 旧路径（`current`）：圆盘亮度 = 月照度 ÷ 圆盘立体角（`discRadianceCircular`），表面是原来的二维月海场；
- 新路径（`new`）：圆盘亮度 = look 包的 `lighting.moonDiscLuminanceCdM2`，表面换成球面上的
  月海（fBm 蚀刻边缘）+ 格点陨石坑（暗坑底、弱亮坑缘）+ 高地细颗粒，临边窗口收在圆盘半径以内。

用途：调月面纹理、临边过渡和绘制亮度时几秒出对照图，不必进游戏等世界加载。
**这不是像素级复刻**——DLSS-RR、每像素抖动、bloom 溢出不在范围内；复刻的是圆盘的几何、
亮度与它在显示链里剩下的对比度。

## 运行

```bash
python tools/moon_preview.py                 # 1080p / 70° 垂直 FOV / 满月，输出到 tools/moon-preview-out/
python tools/moon_preview.py --phase 3       # 残月（0 满月 .. 4 新月，可用小数）
python tools/moon_preview.py --check         # 只打印行为判定，不出图
```

其它参数：`--exposure-ev`（显示增益，log2）、`--moon-luminance`（临时代替 look 包里的
`moonDiscLuminanceCdM2`）、`--fov/--width/--height`。

## 结论（默认曝光 -6.87 EV 下测得）

- 旧路径：圆盘亮度 2321 cd/m²（照度 ÷ 立体角），正好落在显示白的 2% 以内 —— ACES 的肩部把
  整个盘压成一个值：满月只剩 **2.4%** 的表面对比度，盈凸月 3.6%，临边在 **2-5 px** 内结束。
  一块平白圆斑，边缘是突然截断；月面画得再细也到不了屏幕。
- 新路径：300 cd/m²（look 包的 `lighting.moonDiscLuminanceCdM2`），满月 **12.5%**、盈凸月
  **33.5%**、残月 **82.5%** 的表面对比度，临边过渡 **~5-7 px**（窗口收在圆盘半径内，没有截断）。
  月照度 `moonIlluminanceLux` 不变，NEE 照到地面上的光不受影响 —— 只改"看到的月亮"，
  不改"月亮给的光"。

曝光是假设出来的：一条"夜景中位 EV100 2.9、默认 -1.5 EV night lift"的帧落在 -6.87。天空占比极高的
帧（曝光顶到 maxEv）会更亮，圆盘会重新贴近白 —— 和照片里对着天空曝光时月亮过曝是同一件事。
想核对别的工况就用 `--exposure-ev` 扫。

## 约定

- `MOON_*` 常量必须与 `sky.rmiss.slang` / `look.json` 同名同值，否则预览会骗人。
  `tools/test_moon_preview.py` 解析两边逐条比对，外加格点哈希、噪声连续性和月面动态范围的
  行为检查。改了 shader 常量后跑：

  ```bash
  python -m unittest tools.test_moon_preview
  ```

- 陨石坑是"每格至多一个、中心内缩"的格点场：内缩量（`MOON_CRATER_INSET`）保证了只采样
  表面点所在的那一个格就够，不需要邻域循环 —— 这是圆盘射线上的成本上限。
- 最细的两层坑和颗粒在临边淡出（`nearLimb`）：那里的特征已经缩到像素以下，保对比度只会出闪烁。
