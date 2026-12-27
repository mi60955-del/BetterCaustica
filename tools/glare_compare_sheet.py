"""Build the offline comparison images for the Glare port (no game process is started).

Produces, into `--out` (default build/glare-preview):
  1. glare-components-cmp.png   Every existing glare component rendered individually and combined on a
                                synthetic HDR solar scene, every ported Glare component rendered on
                                the same linear base, then full-size in-game default Before vs After
                                and 1:1 pixel crops with rectangles marked on the full frames.
  2. glare-raw-before-after.png Two of the user's own local DNG RAW photos decoded offline to linear
                                HDR, compared before and after (with 1:1 highlight crops).
  3. glare-style-candidates.png Four default-strength style candidates on both a solar scene and a
                                lamp-lit RAW photo, for choosing the shipped default look.

Usage:
    .venv/Scripts/python.exe -m tools.glare_compare_sheet
"""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

from tools import godrays_preview
from tools import glare_preview as gp

F32 = np.float32

RAW_INDOOR = Path(r"E:\Minecraft\26.2\photos\2026-12-26_13.00.02.792.dng")
RAW_HARBOR = Path(r"E:\Minecraft\26.2\photos\2026-12-26_13.03.17.434.dng")

BG = (17, 19, 24)
PANEL_BG = (25, 28, 35)
BORDER = (52, 58, 70)
TEXT_MAIN = (240, 242, 248)
TEXT_SUB = (166, 174, 190)
ACCENT_CUR = (112, 166, 240)
ACCENT_NEW = (242, 182, 84)
ACCENT_CMP = (110, 214, 152)


def load_font(size: int, bold: bool = False):
    candidates = []
    if bold:
        candidates += [r"C:\Windows\Fonts\msyhbd.ttc", r"C:\Windows\Fonts\msyh.ttc"]
    candidates += [r"C:\Windows\Fonts\msyh.ttc", r"C:\Windows\Fonts\simhei.ttf"]
    for p in candidates:
        if Path(p).exists():
            return ImageFont.truetype(p, size)
    return ImageFont.load_default()


F_TITLE = load_font(34, True)
F_SUB = load_font(18, False)
F_SEC = load_font(26, True)
F_SEC_SUB = load_font(16, False)
F_CARD_T = load_font(20, True)
F_CARD_S = load_font(14, False)
F_BADGE = load_font(15, True)
F_NOTE = load_font(15, False)


def to_u8(srgb: np.ndarray) -> np.ndarray:
    return (np.clip(srgb, 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)


def make_card(w: int, srgb: np.ndarray, title: str, sub: str, badge: str | None = None,
              badge_color=ACCENT_CMP, border_color=BORDER) -> Image.Image:
    pad = 10
    header_h = 62
    iw = w - 2 * pad
    ih = int(round(iw * srgb.shape[0] / srgb.shape[1]))
    ch = header_h + ih + pad
    card = Image.new("RGB", (w, ch), PANEL_BG)
    draw = ImageDraw.Draw(card)
    draw.rectangle([0, 0, w - 1, ch - 1], outline=border_color, width=2)
    draw.text((pad + 4, 7), title, font=F_CARD_T, fill=TEXT_MAIN)
    draw.text((pad + 4, 33), sub, font=F_CARD_S, fill=TEXT_SUB)
    im = Image.fromarray(to_u8(srgb)).resize((iw, ih), Image.Resampling.LANCZOS)
    card.paste(im, (pad, header_h))
    if badge:
        bx, by = pad + 8, header_h + 8
        tw = draw.textlength(badge, font=F_BADGE)
        draw.rounded_rectangle([bx - 6, by - 2, bx + tw + 8, by + 23], radius=5, fill=badge_color)
        draw.text((bx + 1, by + 1), badge, font=F_BADGE, fill=(14, 16, 20))
    return card


def make_crop_card(w: int, srgb: np.ndarray, crop_box: tuple[int, int, int, int],
                   title: str, sub: str, badge: str, badge_color, border_color) -> Image.Image:
    x0, y0, cw, ch_crop = crop_box
    crop = srgb[y0:y0 + ch_crop, x0:x0 + cw]
    # Upscale with NEAREST for exact 1:1 pixel inspection (no filter smearing of rays/edges), or if card
    # image size differs slightly, scale by integer factor:
    pad = 10
    header_h = 62
    iw = w - 2 * pad
    scale = max(1, int(iw // cw))
    im = Image.fromarray(to_u8(crop)).resize((cw * scale, ch_crop * scale), Image.Resampling.NEAREST)
    ch = header_h + im.height + pad
    card = Image.new("RGB", (w, ch), PANEL_BG)
    draw = ImageDraw.Draw(card)
    draw.rectangle([0, 0, w - 1, ch - 1], outline=border_color, width=2)
    draw.text((pad + 4, 7), title, font=F_CARD_T, fill=TEXT_MAIN)
    draw.text((pad + 4, 33), sub, font=F_CARD_S, fill=TEXT_SUB)
    card.paste(im, (pad, header_h))
    bx, by = pad + 8, header_h + 8
    tw = draw.textlength(badge, font=F_BADGE)
    draw.rounded_rectangle([bx - 6, by - 2, bx + tw + 8, by + 23], radius=5, fill=badge_color)
    draw.text((bx + 1, by + 1), badge, font=F_BADGE, fill=(14, 16, 20))
    return card


def draw_rect_on_srgb(srgb: np.ndarray, box: tuple[int, int, int, int], color) -> np.ndarray:
    im = Image.fromarray(to_u8(srgb))
    draw = ImageDraw.Draw(im)
    x0, y0, cw, ch = box
    draw.rectangle([x0, y0, x0 + cw - 1, y0 + ch - 1], outline=color, width=3)
    return np.asarray(im, dtype=np.float64) / 255.0


def section_banner(width: int, text: str, sub: str, accent) -> Image.Image:
    h = 74
    im = Image.new("RGB", (width, h), (22, 25, 32))
    draw = ImageDraw.Draw(im)
    draw.rectangle([0, 10, 8, h - 10], fill=accent)
    draw.text((24, 8), text, font=F_SEC, fill=TEXT_MAIN)
    draw.text((24, 43), sub, font=F_SEC_SUB, fill=TEXT_SUB)
    return im


def place_grid(canvas: Image.Image, cards: list[Image.Image], cols: int, x0: int, y0: int,
               cell_w: int, gap: int, cell_h: int | None = None) -> int:
    rows = (len(cards) + cols - 1) // cols
    max_h = max(c.height for c in cards) if cell_h is None else cell_h
    for i, c in enumerate(cards):
        cx = x0 + (i % cols) * (cell_w + gap)
        cy = y0 + (i // cols) * (max_h + gap)
        canvas.paste(c, (cx, cy))
    return y0 + rows * (max_h + gap)


def current_context(scene: np.ndarray, exposure: float, depth: np.ndarray | None,
                    sun_uv, sun_host_strength: float, look_bloom: dict):
    """Compute all existing components once and return their exposed-unit contributions."""
    levels, bloom_add = gp.current_bloom_exact(scene, exposure, look_bloom)
    lens_parts = gp.current_lens_parts(scene, exposure, levels)
    exposed_base = scene * F32(exposure)
    if depth is not None and sun_uv is not None and sun_host_strength > 0.0:
        god = godrays_preview.god_rays(exposed_base, depth, sun_uv,
                                       strength=sun_host_strength,
                                       density=godrays_preview.DEFAULT_DENSITY,
                                       decay=godrays_preview.DEFAULT_DECAY,
                                       samples=godrays_preview.DEFAULT_SAMPLES,
                                       divisor=godrays_preview.DEFAULT_RESOLUTION)
    else:
        god = np.zeros_like(exposed_base)
    return {
        "bloom": bloom_add,
        "starburst": lens_parts["starburst"],
        "halo": lens_parts["halo"],
        "dirt": lens_parts["dirt"],
        "god": god.astype(F32),
    }


def render_synthetic_section(W: int, H: int, look_bloom: dict, fast_display: gp.FastDisplay):
    t0 = time.perf_counter()
    scene, exposure, depth, proj_depth, sun_uv, sun_half_tan = gp.make_synthetic_scene(W, H)
    exp_base = scene * F32(exposure)
    cur = current_context(scene, exposure, depth, sun_uv, 1.0, look_bloom)
    ev = gp.GlareEvaluator(scene, exposure, depth=depth, proj_depth=proj_depth, sun_uv=sun_uv,
                           sun_host_strength=1.0, sun_half_tan=sun_half_tan, sun_square=False,
                           tan_half_fov=gp.DEFAULT_TAN_HALF_FOV, f_number=2.8, blade_rotation_deg=45.0)

    def tm(lin_scene: np.ndarray, extra_exposed: np.ndarray | None = None) -> np.ndarray:
        exp = lin_scene * F32(exposure)
        if extra_exposed is not None:
            exp = exp + extra_exposed
        return fast_display(exp)

    zero = np.zeros_like(exp_base)
    cur_all = cur["bloom"] + cur["starburst"] + cur["halo"] + cur["dirt"] + cur["god"]
    cur_default = cur["bloom"] + cur["god"]

    def new_only(**ov):
        overrides = {k: 0.0 for k in ("bloom", "softFocus", "bloomFog", "veilingGlare", "pointSpread",
                                      "halation", "starburst", "ghosts", "streak")}
        overrides.update(ov)
        return ev.apply(overrides)

    panels_cur = [
        (tm(scene, zero), "纯线性底图（无任何炫光/泛光）", "exposed ACEScg → LMT → ACES 2.0 LUT", None),
        (tm(scene, cur["bloom"]), "现有 Bloom 泛光", "阈值 2.0 后加法式金字塔（默认开）", None),
        (tm(scene, cur["starburst"]), "现有 Lens 星芒 Starburst", "仅开星芒：4 对射线 × 32 采样（默认强度）", None),
        (tm(scene, cur["halo"]), "现有 Lens 光晕 Halo", "仅开光晕：色散椭圆环（haloTaps 8×2）", None),
        (tm(scene, cur["dirt"]), "现有 Lens 灰尘 Dirt", "仅开灰尘：程序化灰尘 × 现有 Bloom L0", None),
        (tm(scene, cur["god"]), "现有 God Rays 光束", "屏幕空间径向光束（默认开，48 采样）", None),
        (tm(scene, cur_default), "现有游戏默认组合", "现有 Bloom + GodRays（Lens 默认关闭）", "改前默认"),
        (tm(scene, cur_all), "现有炫光全开组合", "Bloom + 星芒 + 光晕 + 灰尘 + GodRays 全加", "改前全开"),
    ]

    gd = gp.GLARE_DEFAULTS
    base_exp = ev.scene_exposed
    sun_star_base_full = ev._star_lengths(gd["starLength"])[1]
    screen_star_base_full = ev._star_lengths(gd["starLength"])[0]
    # Each single-component tile is pure base_exposed + that component's exposed-linear contribution,
    # evaluated with the exact composite.comp.slang term for that component alone.
    after_panels_raw = [
        (new_only(bloom=gd["bloom"]) * F32(exposure), "物理泛光 Physical Bloom", "无阈值能量守恒金字塔 mix"),
        (new_only(softFocus=gd["softFocus"]) * F32(exposure), "球差柔光辉光 Soft Focus", "窄带柔光 mix（宽口镜头柔焦感）"),
        (new_only(bloomFog=gd["bloomFog"]) * F32(exposure), "远景泛雾 Bloom Fog", "按深度距离混宽带（近清晰远柔）"),
        (new_only(veilingGlare=gd["veilingGlare"]) * F32(exposure), "雾化眩光 Veiling Glare", "最宽带薄雾 + 太阳宽洛伦兹晕"),
        (new_only(pointSpread=gd["pointSpread"]) * F32(exposure), "点扩散辉光 Point Spread", "高光能量重分配（守恒不塌黑）"),
        (new_only(halation=gd["halation"]) * F32(exposure), "胶片红晕 Halation", "中频红橙胶片基底反射辉光"),
        (base_exp + screen_star_base_full * F32(gd["starburst"] * gd["strength"] * gd["screenFlare"]),
         "亮像素星芒（屏幕收集）", "1/4 分辨率紧凑亮源收集，不含太阳解析星芒"),
        (base_exp + ev.screen_ghost_full * F32(gd["ghosts"] * gd["strength"] * gd["screenFlare"]),
         "亮像素鬼影（屏幕收集）", "紧凑灯点沿中心连线映射 + 镀膜色"),
        (new_only(streak=gd["streak"]) * F32(exposure), "水平蓝拉丝 Streak", "太阳解析拉丝 + 亮像素拉丝（涂层蓝）"),
        (base_exp + sun_star_base_full * F32(gd["starburst"] * gd["strength"]),
         "太阳衍射星芒（解析）", "全分辨率 sinc² 衍射（仅太阳）"),
        (base_exp + ev.sun_ghost_base * F32(gd["ghosts"] * gd["strength"]),
         "太阳近轴鬼影（解析）", "自研双高斯光线追迹（仅太阳）"),
        (ev.apply() * F32(exposure), "改后 Glare 全套组合", "新 Glare 全部组件按默认开启（纯 Glare）"),
    ]
    panels_after = [(fast_display(np.maximum(lin, 0.0)), t, s, None) for lin, t, s in after_panels_raw]

    # Actual game output before & after (display pass adds existing bloom/godrays onto glareComposed):
    after_glare_scene = ev.apply()
    before_default_srgb = tm(scene, cur_default)
    after_game_default_srgb = tm(after_glare_scene, cur_default)
    before_all_srgb = tm(scene, cur_all)
    after_game_all_srgb = tm(after_glare_scene, cur_all)

    ps_only = new_only(pointSpread=gp.GLARE_DEFAULTS["pointSpread"]) * F32(exposure)
    ps_luma_delta = float(np.mean(gp.luma(ps_only)) - np.mean(gp.luma(exp_base)))
    elapsed = time.perf_counter() - t0
    stats = {
        "synthetic_elapsed_s": round(elapsed, 2),
        "before_default_mean_luma": round(float(np.mean(gp.luma(fast_display(exp_base + cur_default)))), 4),
        "after_default_mean_luma": round(float(np.mean(gp.luma(fast_display(after_glare_scene * F32(exposure) + cur_default)))), 4),
        "point_spread_only_mean_luma_delta": round(ps_luma_delta, 6),
    }

    ctx_data = {
        "panels_cur": panels_cur,
        "panels_after": panels_after,
        "before_default_srgb": before_default_srgb,
        "after_game_default_srgb": after_game_default_srgb,
        "before_all_srgb": before_all_srgb,
        "after_game_all_srgb": after_game_all_srgb,
        "ev": ev,
        "cur": cur,
        "scene": scene,
        "exposure": exposure,
        "stats": stats,
    }
    return ctx_data


def build_main_cmp(W: int, H: int, look_bloom: dict, out_dir: Path):
    fast_display = gp.FastDisplay()
    data = render_synthetic_section(W, H, look_bloom, fast_display)

    margin, card_w, gap = 32, 452, 20
    sheet_w = 2 * margin + 4 * card_w + 3 * gap
    hero_w = (sheet_w - 2 * margin - gap) // 2
    # Pre-compute heights to size the canvas generously, then crop to actual used height.
    canvas = Image.new("RGB", (sheet_w, 7200), BG)
    draw = ImageDraw.Draw(canvas)
    y = 26
    draw.text((margin, y), "炫光全组件离线对比：本项目现有组件  →  搬入 Ray 风格物理炫光后", font=F_TITLE, fill=TEXT_MAIN)
    y += 48
    draw.text((margin, y), f"纯 Python 离线渲染（未启动 Minecraft）  |  底图为 {W}×{H} 场景线性 HDR  |  显示端统一用项目自带 Look LMT + ACES 2.0 SDR LUT",
              font=F_SUB, fill=TEXT_SUB)
    y += 28
    draw.text((margin, y), "每个组件单格 = 同一线性底图 + 仅开启该组件（其他组件全关），因此可以直接比较各组件本身的形状、颜色与强弱。",
              font=F_SUB, fill=TEXT_SUB)
    y += 44

    # Section 1: existing components
    sec1 = section_banner(sheet_w - 2 * margin, "改前 · 本项目现有的全部炫光组件",
                          "忠实复刻现有 bloom/main.comp.slang、lens/source+main.comp.slang 与 god_rays shader，参数取 CausticaConfig 当前默认值",
                          ACCENT_CUR)
    canvas.paste(sec1, (margin, y))
    y += sec1.height + 14
    cards_cur = [make_card(card_w, srgb, t, s, badge=b, badge_color=ACCENT_CUR,
                           border_color=ACCENT_CUR if b else BORDER)
                 for srgb, t, s, b in data["panels_cur"]]
    # Uniform row height per grid:
    row_h_cur = max(c.height for c in cards_cur)
    y = place_grid(canvas, cards_cur, 4, margin, y, card_w, gap, cell_h=row_h_cur)
    y += 18

    # Section 2: ported components
    sec2 = section_banner(sheet_w - 2 * margin, "改后 · 搬入的新 Glare 组件（逐个单独开启）",
                          "洁净室重写：无阈值物理泛光 + 散射/点扩散/红晕频段混合 + 1/4 亮像素收集 + 全分辨率太阳衍射星芒与自研近轴鬼影",
                          ACCENT_NEW)
    canvas.paste(sec2, (margin, y))
    y += sec2.height + 14
    cards_after = [make_card(card_w, srgb, t, s, badge=b, badge_color=ACCENT_NEW,
                             border_color=ACCENT_NEW if "全套" in t else BORDER)
                   for srgb, t, s, b in data["panels_after"]]
    row_h_after = max(c.height for c in cards_after)
    y = place_grid(canvas, cards_after, 4, margin, y, card_w, gap, cell_h=row_h_after)
    y += 18

    # Section 3: full before/after + 1:1 crops
    sec3 = section_banner(sheet_w - 2 * margin, "同画面整体对比 · 游戏内真实默认组合（保留原 Bloom 与 GodRays）",
                          "上方两张大图框出了青/黄两个局部区域，下方对应 1:1 原像素裁切（不插值放大），可直接看星芒色边、鬼影形状与拉丝细节",
                          ACCENT_CMP)
    canvas.paste(sec3, (margin, y))
    y += sec3.height + 16

    # Pick crop regions on the 960x640 image: sun area (upper-left) and lamp/water glint area (lower-middle).
    cw_crop, ch_crop = 280, 186  # crop size -> integer upscale x2 gives 560x372 (or fit card_w)
    # Use crop 216x144 -> x2 exact upscale = 432x288, which equals standard card image size (432x288)!
    cw_crop, ch_crop = 216, 144
    sx0 = int(min(max(int(data["ev"].sun_uv[0] * W - cw_crop // 2), 0), W - cw_crop))
    sy0 = int(min(max(int(data["ev"].sun_uv[1] * H - ch_crop // 2), 0), H - ch_crop))
    crop_a = (sx0, sy0, cw_crop, ch_crop)
    crop_b = (int(0.44 * W) - cw_crop // 2, int(0.52 * H) - ch_crop // 2, cw_crop, ch_crop)
    crop_b = (max(0, crop_b[0]), max(0, crop_b[1]), cw_crop, ch_crop)

    before_marked = draw_rect_on_srgb(data["before_default_srgb"], crop_a, (80, 225, 235))
    before_marked = draw_rect_on_srgb(before_marked, crop_b, (245, 210, 85))
    after_marked = draw_rect_on_srgb(data["after_game_default_srgb"], crop_a, (80, 225, 235))
    after_marked = draw_rect_on_srgb(after_marked, crop_b, (245, 210, 85))

    hero_cards = [
        make_card(hero_w, before_marked, "改前：当前游戏默认画面", "现有 Bloom + 现有 GodRays（Lens 默认关）；青/黄框为下方 1:1 裁切位置",
                  badge="Before", badge_color=(180, 195, 220), border_color=ACCENT_CUR),
        make_card(hero_w, after_marked, "改后：Glare 开启（其余默认不动）", "新 Glare 默认全套 + 现有默认 Bloom + 现有 GodRays（即装进 mod 后的默认效果）",
                  badge="After", badge_color=ACCENT_CMP, border_color=ACCENT_CMP),
    ]
    hero_h = max(c.height for c in hero_cards)
    for i, c in enumerate(hero_cards):
        canvas.paste(c, (margin + i * (hero_w + gap), y))
    y += hero_h + 16

    # 1:1 crop cards built on exact standard card size (image area 432x288) without resizing crop:
    def pixel_card(srgb: np.ndarray, box, title: str, sub: str, badge: str, accent) -> Image.Image:
        x0, y0, cw, ch = box
        crop = srgb[y0:y0 + ch, x0:x0 + cw]
        # Resize exact 1:1*2 nearest to 432x288 using explicit nearest from exact 2x of 216x144:
        card = Image.new("RGB", (card_w, 360), PANEL_BG)
        draw_c = ImageDraw.Draw(card)
        draw_c.rectangle([0, 0, card_w - 1, card.height - 1], outline=accent, width=2)
        draw_c.text((14, 7), title, font=F_CARD_T, fill=TEXT_MAIN)
        draw_c.text((14, 33), sub, font=F_CARD_S, fill=TEXT_SUB)
        im = Image.fromarray(to_u8(crop)).resize((432, 288), Image.Resampling.NEAREST)
        card.paste(im, (10, 62))
        draw_c.rounded_rectangle([18, 68, 118, 91], radius=5, fill=accent)
        draw_c.text((24, 70), badge, font=F_BADGE, fill=(14, 16, 20))
        return card

    b1 = pixel_card(data["before_default_srgb"], crop_a, "局部 A（太阳）：改前默认", "青框区域 · 原像素最近邻放大 ×2", "Before", ACCENT_CUR)
    a1 = pixel_card(data["after_game_default_srgb"], crop_a, "局部 A（太阳）：改后", "衍射星芒 + 宽 PSF 眩光 + 鬼影 + 拉丝", "After", ACCENT_CMP)
    b2 = pixel_card(data["before_default_srgb"], crop_b, "局部 B（灯光）：改前默认", "黄框区域 · 原像素最近邻放大 ×2", "Before", ACCENT_CUR)
    a2 = pixel_card(data["after_game_default_srgb"], crop_b, "局部 B（灯光）：改后", "亮像素星芒/鬼影/拉丝 + 物理泛光 + 红晕", "After", ACCENT_CMP)
    y = place_grid(canvas, [b1, a1, b2, a2], 4, margin, y, card_w, gap)
    y += 14

    draw.rectangle([margin, y, sheet_w - margin, y + 56], fill=(21, 24, 30))
    draw.text((margin + 12, y + 8),
              "许可证说明：Ray Shader License 1.6 允许独立实现技术/算法/视觉方案，但禁止复制源码与抽取贴图/镜头数据。",
              font=F_NOTE, fill=TEXT_SUB)
    draw.text((margin + 12, y + 28),
              "故本项目采用洁净室重写，未使用 Ray 的任何源码或贴图；鬼影参数来自自研 6 片双高斯处方的 2D 向量 Snell 光线追迹。",
              font=F_NOTE, fill=TEXT_SUB)
    y += 68

    final = canvas.crop((0, 0, sheet_w, y))
    path = out_dir / "glare-components-cmp.png"
    final.save(path, compress_level=6)
    return path, data


def build_raw_cmp(look_bloom: dict, out_dir: Path, W: int = 960, H: int = 640):
    fast_display = gp.FastDisplay()
    margin, card_w, gap = 32, 452, 20
    sheet_w = 2 * margin + 4 * card_w + 3 * gap
    canvas = Image.new("RGB", (sheet_w, 5200), BG)
    draw = ImageDraw.Draw(canvas)
    y = 26
    draw.text((margin, y), "真实 RAW 底图离线前后对比（你的本地 .dng 原片解拜耳，未启动游戏）", font=F_TITLE, fill=TEXT_MAIN)
    y += 48
    draw.text((margin, y), "直接从 10-bit Bayer RAW 线性解拜耳 → 线性 BT.709 → ACEScg；RAW 无深度缓冲，故 GodRays 与深度泛雾在 RAW 上用均匀远距代理（已注明）。",
              font=F_SUB, fill=TEXT_SUB)
    y += 44

    raw_specs = [
        ("室内高光灯光场景", RAW_INDOOR, (0.47, 0.09)),
        ("海湾天空与水面高光场景", RAW_HARBOR, (0.44, 0.66)),
    ]
    summary = {}
    for label, path, crop_center in raw_specs:
        if not path.exists():
            continue
        scene, gain = gp.load_dng_acescg(path, W, H)
        exposure = 1.0
        exp_base = scene * F32(exposure)
        cur = current_context(scene, exposure, None, None, 0.0, look_bloom)
        ev = gp.GlareEvaluator(scene, exposure, depth=None, raw_uniform_fog=True,
                               sun_uv=None, sun_host_strength=0.0, f_number=2.8)
        cur_default = cur["bloom"]  # lens default off, god rays off without depth guide
        cur_all = cur["bloom"] + cur["starburst"] + cur["halo"] + cur["dirt"]
        after_only = ev.apply()
        after_with_default = (after_only + cur["bloom"] / F32(exposure)).astype(F32)

        s_before_def = fast_display(exp_base + cur_default)
        s_after_def = fast_display(after_only * F32(exposure) + cur["bloom"])

        sec = section_banner(sheet_w - 2 * margin,
                             f"真实 RAW · {label}",
                             f"文件 {path.name}  |  已按相机原 PNG 匹配曝光（增益 {gain:.2f}×）  |  默认改前=现有 Bloom；默认改后=新 Glare + 现有 Bloom",
                             ACCENT_NEW)
        canvas.paste(sec, (margin, y))
        y += sec.height + 12

        # 1:1 crop on the brightest highlight cluster:
        lum = gp.luma(exp_base)
        cy_best = int(H * crop_center[1])
        cx_best = int(W * crop_center[0])
        # Search near provided hint for local max mean luma to land crop on lights:
        best_score = -1.0
        best_xy = (cx_best, cy_best)
        search_span_y = 150 if crop_center[1] > 0.4 else 60
        for yy in range(max(0, cy_best - search_span_y), min(H - 140, cy_best + search_span_y), 12):
            for xx in range(max(0, cx_best - 140), min(W - 220, cx_best + 140), 12):
                patch = lum[yy:yy + 120, xx:xx + 200]
                score = float(np.percentile(patch, 98))
                if score > best_score:
                    best_score = score
                    best_xy = (xx, yy)
        bx0, by0 = best_xy
        box = (bx0, by0, 216, 144)

        before_marked = draw_rect_on_srgb(s_before_def, box, (80, 225, 235))
        after_marked = draw_rect_on_srgb(s_after_def, box, (80, 225, 235))
        png_ref_path = path.with_suffix(".png")
        if png_ref_path.exists():
            ref_im = Image.open(png_ref_path).convert("RGB").resize((W, H), Image.Resampling.LANCZOS)
            ref_srgb = np.asarray(ref_im, dtype=np.float64) / 255.0
        else:
            ref_srgb = s_before_def
        cards_r1 = [
            make_card(card_w, ref_srgb, "原相机导出 PNG（曝光参照）", "相机扩展当时直接导出的 PNG，RAW 曝光已按其对齐", "相机原图", badge_color=(150, 170, 200)),
            make_card(card_w, before_marked, "改前：游戏当前默认", "离线 RAW 线性底图 + 现有 Bloom；青框为下方 1:1", "Before", badge_color=(180, 195, 220)),
            make_card(card_w, fast_display(exp_base + cur_all), "现有镜头组件全开", "现有 Bloom + 星芒 + 光晕 + 灰尘", "Before 全开", badge_color=ACCENT_CUR),
            make_card(card_w, after_marked, "改后：新 Glare 默认组合", "新 Glare 全套 + 现有默认 Bloom", "After", badge_color=ACCENT_CMP, border_color=ACCENT_CMP),
        ]
        r_h = max(c.height for c in cards_r1)
        y = place_grid(canvas, cards_r1, 4, margin, y, card_w, gap, cell_h=r_h) + 14

        def crop_card(srgb, title, sub, badge, accent):
            x0, y0, cw, ch = box
            crop = srgb[y0:y0 + ch, x0:x0 + cw]
            card = Image.new("RGB", (card_w, 360), PANEL_BG)
            dc = ImageDraw.Draw(card)
            dc.rectangle([0, 0, card_w - 1, 359], outline=accent, width=2)
            dc.text((14, 7), title, font=F_CARD_T, fill=TEXT_MAIN)
            dc.text((14, 33), sub, font=F_CARD_S, fill=TEXT_SUB)
            dc_img = Image.fromarray(to_u8(crop)).resize((432, 288), Image.Resampling.NEAREST)
            card.paste(dc_img, (10, 62))
            dc.rounded_rectangle([18, 68, 120, 91], radius=5, fill=accent)
            dc.text((24, 70), badge, font=F_BADGE, fill=(14, 16, 20))
            return card

        cards_r2 = [
            make_card(card_w, fast_display(exp_base + cur["starburst"]), "现有星芒（单独参考）", "现有 Lens 星芒单独开启", None),
            make_card(card_w, fast_display(after_only * F32(exposure)), "新 Glare 单独（不加旧 Bloom）", "纯净看新链对 RAW 高光的作用", "Glare Only", badge_color=ACCENT_NEW),
            crop_card(s_before_def, "高光局部 1:1 · 改前默认", f"裁切原点 ({box[0]}, {box[1]})", "Before", ACCENT_CUR),
            crop_card(s_after_def, "高光局部 1:1 · 改后默认", "星芒色尖、拉丝、鬼影与柔光辉光", "After", ACCENT_CMP),
        ]
        y = place_grid(canvas, cards_r2, 4, margin, y, card_w, gap) + 20
        summary[label] = {
            "file": str(path),
            "gain": round(gain, 4),
            "before_mean_luma": round(float(np.mean(gp.luma(s_before_def))), 4),
            "after_mean_luma": round(float(np.mean(gp.luma(s_after_def))), 4),
        }

    final = canvas.crop((0, 0, sheet_w, y))
    out_path = out_dir / "glare-raw-before-after.png"
    final.save(out_path, compress_level=6)
    return out_path, summary


def build_style_candidates(W: int, H: int, look_bloom: dict, out_dir: Path):
    fast_display = gp.FastDisplay()
    margin, card_w, gap = 32, 452, 20
    sheet_w = 2 * margin + 4 * card_w + 3 * gap
    canvas = Image.new("RGB", (sheet_w, 2800), BG)
    draw = ImageDraw.Draw(canvas)
    y = 26
    draw.text((margin, y), "默认外观强度候选（同一底图、同一显示链，供挑选出厂默认值）", font=F_TITLE, fill=TEXT_MAIN)
    y += 48
    draw.text((margin, y), "四档仅改变 Glare 的强度旋钮默认值，组件结构与算法完全相同；每个格子均保留游戏原有默认 Bloom + GodRays（RAW 行保留现有 Bloom）。",
              font=F_SUB, fill=TEXT_SUB)
    y += 44

    styles = [
        ("A · 清透写实（克制星芒）",
         {"bloom": 0.7, "softFocus": 0.15, "bloomFog": 0.15, "veilingGlare": 0.3, "pointSpread": 0.8,
          "halation": 0.15, "starburst": 0.55, "starLength": 0.75, "ghosts": 0.6, "streak": 0.35,
          "screenFlare": 0.6, "bloomSpread": 0.70},
         "star=0.55 len=0.75, ghost=0.6, bloom=0.7, veil=0.3"),
        ("B · 标准均衡（当前默认）",
         dict(gp.GLARE_DEFAULTS),
         "默认配比：star=1.0 len=1.0, ghost=1.0, streak=0.6"),
        ("C · 电影镜头感（蓝拉丝柔雾）",
         {"bloom": 1.2, "softFocus": 0.55, "bloomFog": 0.3, "veilingGlare": 1.1, "pointSpread": 1.0,
          "halation": 0.6, "starburst": 0.7, "starLength": 1.2, "ghosts": 1.3, "streak": 1.6,
          "screenFlare": 1.0, "bloomSpread": 0.84},
         "streak=1.6, veil=1.1, soft=0.55, star=0.7"),
        ("D · 浓郁炫光（长芒鬼影红晕）",
         {"bloom": 1.3, "softFocus": 0.35, "bloomFog": 0.35, "veilingGlare": 0.7, "pointSpread": 1.0,
          "halation": 1.1, "starburst": 1.35, "starLength": 1.65, "ghosts": 1.8, "streak": 0.8,
          "screenFlare": 1.35, "bloomSpread": 0.8},
         "star=1.35 len=1.65, ghost=1.8, halation=1.1"),
    ]

    # Row group 1: synthetic solar scene
    scene, exposure, depth, proj_depth, sun_uv, sun_half_tan = gp.make_synthetic_scene(W, H)
    cur = current_context(scene, exposure, depth, sun_uv, 1.0, look_bloom)
    cur_def = cur["bloom"] + cur["god"]
    ev_s = gp.GlareEvaluator(scene, exposure, depth=depth, proj_depth=proj_depth, sun_uv=sun_uv,
                             sun_host_strength=1.0, sun_half_tan=sun_half_tan, f_number=2.8)

    sec1 = section_banner(sheet_w - 2 * margin, "场景 1 · 合成 HDR 太阳与灯光场景", "包含太阳光解析项 + 亮像素屏幕炫光 + 物理散射频段", ACCENT_CMP)
    canvas.paste(sec1, (margin, y))
    y += sec1.height + 12
    cards_s = []
    for title, ov, sub in styles:
        lin = ev_s.apply(ov)
        srgb = fast_display(lin * F32(exposure) + cur_def)
        cards_s.append(make_card(card_w, srgb, title, sub, badge="Before" if False else None, badge_color=ACCENT_CMP,
                                 border_color=ACCENT_NEW if title.startswith("B") else BORDER))
    y = place_grid(canvas, cards_s, 4, margin, y, card_w, gap) + 18

    # Row group 2: indoor lamp RAW
    if RAW_INDOOR.exists():
        scene_r, _ = gp.load_dng_acescg(RAW_INDOOR, W, H)
        cur_r = current_context(scene_r, 1.0, None, None, 0.0, look_bloom)
        ev_r = gp.GlareEvaluator(scene_r, 1.0, depth=None, raw_uniform_fog=True, sun_uv=None, sun_host_strength=0.0)
        sec2 = section_banner(sheet_w - 2 * margin, "场景 2 · 你的真实室内灯光 RAW", "暗墙与顶棚灯盘的对比更能看出柔光辉光、红晕、星芒与拉丝强弱", ACCENT_NEW)
        canvas.paste(sec2, (margin, y))
        y += sec2.height + 12
        cards_r = []
        for title, ov, sub in styles:
            lin = ev_r.apply(ov)
            srgb = fast_display(lin + cur_r["bloom"])
            cards_r.append(make_card(card_w, srgb, title, sub,
                                     border_color=ACCENT_NEW if title.startswith("B") else BORDER))
        y = place_grid(canvas, cards_r, 4, margin, y, card_w, gap) + 16

    final = canvas.crop((0, 0, sheet_w, y))
    out_path = out_dir / "glare-style-candidates.png"
    final.save(out_path, compress_level=6)
    return out_path


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--width", type=int, default=960)
    ap.add_argument("--height", type=int, default=640)
    ap.add_argument("--out", default="build/glare-preview")
    ap.add_argument("--only", choices=["all", "main", "raw", "style"], default="all")
    args = ap.parse_args(argv)

    out_dir = Path(args.out)
    if not out_dir.is_absolute():
        out_dir = gp.ROOT / out_dir
    out_dir.mkdir(parents=True, exist_ok=True)
    look_bloom = json.loads(gp.LOOK_JSON.read_text(encoding="utf-8"))["bloom"]

    report = {}
    if args.only in ("all", "main"):
        t0 = time.perf_counter()
        p1, data = build_main_cmp(args.width, args.height, look_bloom, out_dir)
        report["main_image"] = str(p1)
        report["main_stats"] = data["stats"]
        print(f"wrote {p1} in {time.perf_counter() - t0:.1f}s", flush=True)
    if args.only in ("all", "raw"):
        t0 = time.perf_counter()
        p2, summary = build_raw_cmp(look_bloom, out_dir, args.width, args.height)
        report["raw_image"] = str(p2)
        report["raw_scenes"] = summary
        print(f"wrote {p2} in {time.perf_counter() - t0:.1f}s", flush=True)
    if args.only in ("all", "style"):
        t0 = time.perf_counter()
        p3 = build_style_candidates(args.width, args.height, look_bloom, out_dir)
        report["style_image"] = str(p3)
        print(f"wrote {p3} in {time.perf_counter() - t0:.1f}s", flush=True)

    (out_dir / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
