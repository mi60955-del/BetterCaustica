"""Offline Python renderer of BetterCaustica's glare components, before vs after the Glare port.

No game is launched. Everything runs on CPU in numpy from scene-linear HDR input:

  * "Before" (existing components) mirrors the current shaders and CausticaConfig defaults exactly:
      - Bloom: shaders/pipelines/bloom/main.comp.slang (13-tap Karis prefilter with threshold and soft
        roll-off, 13-tap downsamples, in-place 3x3 tent upsamples; look.json levels/strength and the
        display pass's bloomStrength / levels normalisation).
      - Lens starburst / halo / dirt: shaders/pipelines/lens/source.comp.slang (exact 4x4 box taps at
        1/8 display size, exposed threshold 2.5 and soft ceiling 50) and main.comp.slang (reusing
        tools/lens_preview.py's test-pinned starburst/halo/lens_dirt ports; dust lit by real bloom L0).
      - Screen-space god rays: tools/godrays_preview.py's test-pinned port of god_rays/main.comp.slang.

  * "After" (the new Glare chain) mirrors shaders/pipelines/glare/ and glare_common.slang. Constants
    are pinned against Slang by tools/test_glare_preview.py, and the ghost paraxial matrix table is
    parsed straight out of ghost_model.slang so Python and GPU share one table by construction.

  * Display mapping uses the packaged look LMT and ACES 2.0 SDR output LUT (via godrays_preview.Display),
    matching the default display chain (look-enabled=true, gamma=1.0).

Base scenes:
  - A synthetic HDR scene with a round sun disc, sky/clouds, mountains, compact practical lamps, lit
    windows and a row of specular glints on water, plus a physically consistent reversed-Z depth buffer
    and known sun projection (exercises the analytic solar terms too).
  - Real local DNG RAW photos decoded offline (10-bit packed or 16-bit uncompressed CFA RGGB, bilinear
    demosaic, linear BT.709 -> ACEScg), exposed relative to median scene luminance. Real photos carry no
    depth buffer or sun position, so depth fog uses a documented uniform distance proxy and solar-only
    analytic terms are left off on them; bright-pixel flare, scatter, point spread, halation and veil all
    run normally on them.

Usage:
    .venv/Scripts/python.exe tools/glare_preview.py --out tools/glare-preview-out
    .venv/Scripts/python.exe tools/glare_preview.py --only synthetic --width 960 --height 640
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import struct
import time
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

from tools import lens_preview
from tools import godrays_preview

F32 = np.float32
ROOT = Path(__file__).resolve().parent.parent
GLARE_SHADER_DIR = ROOT / "shaders/pipelines/glare"
LOOK_JSON = ROOT / "src/main/resources/bettercaustica/color/looks/default/look.json"
CONFIG_JAVA = ROOT / "src/main/java/dev/comfyfluffy/caustica/CausticaConfig.java"

BT709_TO_ACESCG = np.array([
    [0.61309743, 0.33952314, 0.04737945],
    [0.07019372, 0.91635388, 0.01345240],
    [0.02061559, 0.10956977, 0.86981463],
], dtype=F32)
ACESCG_LUMA = np.array([0.2722287168, 0.6740817658, 0.0536895174], dtype=F32)
GLARE_ACESCG_LUMA = ACESCG_LUMA

# --- Pinned constants from shaders/pipelines/glare/glare_common.slang (test compares by name) ---------
GLARE_PI = 3.14159265359
GLARE_TAU = 6.28318530718
GLARE_SKY_DEPTH = 1.0e-6
GLARE_POINT_SPREAD_WHITE = 1.0
BLOOM_BASE_MIX = 0.08
SOFT_FOCUS_BASE = 0.3
FOG_BASE_MIX = 0.3
BLOOM_FOG_DISTANCE = 110.0
VEIL_HAZE_BASE = 0.04
POINT_SPREAD_BASE = 0.32
POINT_SPREAD_PER_VEIL = 0.05
POINT_SPREAD_CORE_SHARE = 0.28
POINT_CORE_RADIUS_PX = 1.1
HALATION_THRESHOLD = 0.45
HALATION_KNEE_FRAC = 0.5
HALATION_BASE = 2.736125
HALATION_SOFT_CAP = 2.5
HALATION_TINT = np.array([1.0, 0.25, 0.07], dtype=F32)
COAT_MULTI_NF = 1.42
COAT_MULTI_LAM0 = 505.0
COAT_SINGLE_NF = 1.38
COAT_SINGLE_LAM0 = 480.0
COAT_GAIN_UNCOATED = 2.2
COAT_GAIN_SINGLE = 1.3
COAT_GAIN_MULTI = 1.0
STAR_ANGULAR_WIDTH = 0.0075
STAR_AIRY_TAN = 0.065
STAR_RADIAL_POWER = 1.05
STAR_MAX_RADIUS = 0.95
SUN_STAR_GAIN = 5.0
REF_TAN_HALF_FOV = 0.7
REF_F_NUMBER = 2.8
SUN_VEIL_SIGMA = 0.26
SUN_VEIL_GAIN = 0.09
SUN_STREAK_LEN = 0.55
SUN_STREAK_WIDTH = 0.003
SUN_STREAK_GAIN = 1.075652
STREAK_TINT = np.array([0.36, 0.62, 1.0], dtype=F32)
SUN_FLARE_SOFT_KNEE = 45.0
GHOST_RIM_GAIN = 1.3
GHOST_SUN_SATURATION = 0.88
GHOST_SUN_BASE = 1.2
GHOST_REF_AREA_TAN2 = 0.0016
GHOST_MAX_AREA_GAIN = 1.6
GHOST_CATEYE_SHIFT = 0.42
GHOST_BARE_REF = 0.0035
SCREEN_STAR_LENGTH = 0.12
SCREEN_STAR_SPACING_PX = 6.0
SCREEN_STAR_TAPS_MIN = 10
SCREEN_STAR_TAPS_MAX = 28
SCREEN_STAR_DECAY = 3.6
STAR_CONTRAST_BASE = 1.08
STAR_LUMA_GATE = 0.7
STAR_KNEE_HALF = 0.35
STAR_SOURCE_CEIL = 5.0
SCREEN_STAR_GAIN = 0.215529

GHOST_CONTRAST_BASE = 1.06
GHOST_LUMA_GATE = 0.65
GHOST_KNEE_HALF = 0.25
GHOST_SOURCE_CEIL = 3.0
GHOST_SCREEN_SATURATION = 0.58
GHOST_GATHER_CAP = 1.2
GHOST_DISPERSION = 0.016
GHOST_SCREEN_GAIN = 0.027684

STREAK_HALF_LENGTH = 0.18
STREAK_TAPS_HALF = 36
STREAK_DECAY_FRAC = 0.22
STREAK_CONTRAST_BASE = 1.08
STREAK_LUMA_GATE = 0.7
STREAK_KNEE_HALF = 0.3
STREAK_SOURCE_CEIL = 4.0
SCREEN_STREAK_GAIN = 5.287701

MAX_PYRAMID_VALUE = 16000.0
GLARE_MODEL_F_OPEN = 2.0
GHOST_COUNT = 8
DEFAULT_TAN_HALF_FOV = 0.7
DEFAULT_SUN_HALF_TAN = math.tan(math.radians(0.6))

CUR_BLOOM_STRENGTH_CFG = 1.0
CUR_LENS_ENABLED = False
CUR_LENS_RESOLUTION = 4
CUR_LENS_SAMPLE_RATE = 2.0
CUR_LENS_STARBURST_ENABLED = True
CUR_LENS_STARBURST = 0.25
CUR_LENS_SPIKES = 4
CUR_LENS_SPIKE_LENGTH = 0.2
CUR_LENS_SAMPLES = 16
CUR_LENS_HALO_ENABLED = False
CUR_LENS_HALO = 0.05
CUR_LENS_HALO_RADIUS = 0.04
CUR_LENS_DISPERSION = 0.29
CUR_LENS_HALO_TAPS = 8
CUR_LENS_DIRT_ENABLED = False
CUR_LENS_DIRT = 0.85
CUR_LENS_DIRT_SCALE = 0.25

F_NUMBER_DEFAULT = 2.8

GLARE_DEFAULTS = {
    "enabled": True,
    "strength": 1.0,
    "bloom": 1.0,
    "bloomSpread": 0.78,
    "softFocus": 0.25,
    "bloomFog": 0.22,
    "veilingGlare": 0.6,
    "pointSpread": 0.7,
    "halation": 0.4,
    "starburst": 1.0,
    "blades": 7,
    "starLength": 1.0,
    "ghosts": 1.0,
    "coating": 0,
    "streak": 0.6,
    "screenFlare": 1.0,
    "resolution": 4,
}

F_NUMBER_DEFAULT = 2.8


# =====================================================================================================
# Sampling & basic math (Vulkan SampleLevel CLAMP_TO_EDGE convention)
# =====================================================================================================

def load_glare_ghost_table() -> np.ndarray:
    text = (GLARE_SHADER_DIR / "ghost_model.slang").read_text(encoding="utf-8")
    m = re.search(r"GLARE_GHOST_PARAMS\[GLARE_GHOST_COUNT\]\s*=\s*\{(.*?)\};", text, re.S)
    assert m, "GLARE_GHOST_PARAMS not found in ghost_model.slang"
    rows = []
    for row in re.findall(r"float4\(([^)]+)\)", m.group(1)):
        rows.append([float(v.strip().rstrip("fF")) for v in row.split(",")])
    arr = np.array(rows, dtype=F32)
    assert arr.shape == (GHOST_COUNT, 4), arr.shape
    return arr


GHOST_PARAMS = load_glare_ghost_table()
def load_glare_ghost_cosi() -> np.ndarray:
    text = (GLARE_SHADER_DIR / "ghost_model.slang").read_text(encoding="utf-8")
    m = re.search(r"GLARE_GHOST_COSI\[GLARE_GHOST_COUNT\]\s*=\s*\{(.*?)\};", text, re.S)
    assert m, "GLARE_GHOST_COSI missing"
    vals = [float(v.strip().rstrip("fF")) for v in m.group(1).replace("\n", " ").split(",") if v.strip()]
    arr = np.array(vals, dtype=F32)
    assert arr.shape == (GHOST_COUNT,), arr.shape
    return arr


GHOST_COSI = load_glare_ghost_cosi()


# =====================================================================================================
# Sampling & basic math (Vulkan SampleLevel CLAMP_TO_EDGE convention)
# =====================================================================================================

def luma(c: np.ndarray) -> np.ndarray:
    return (c[..., 0] * ACESCG_LUMA[0] + c[..., 1] * ACESCG_LUMA[1] + c[..., 2] * ACESCG_LUMA[2]).astype(F32)


def saturate(x):
    return np.clip(x, 0.0, 1.0)


def smoothstep(e0, e1, x):
    t = saturate((x - e0) / (e1 - e0))
    return (t * t * (3.0 - 2.0 * t)).astype(F32)


def lerp(a, b, t):
    if np.ndim(t) == 0:
        return (a + (b - a) * F32(t)).astype(F32)
    t_arr = t[..., None] if (np.ndim(t) == np.ndim(a) - 1 and np.ndim(a) == 3) else t
    return (a + (b - a) * t_arr).astype(F32)


def sample_uv(img: np.ndarray, u: np.ndarray, v: np.ndarray) -> np.ndarray:
    """Exact Vulkan CLAMP_TO_EDGE bilinear SampleLevel at mip 0: texel centres at (i+0.5)/W."""
    h, w = img.shape[:2]
    xf = u.astype(F32) * F32(w) - F32(0.5)
    yf = v.astype(F32) * F32(h) - F32(0.5)
    x0 = np.floor(xf).astype(np.int32)
    y0 = np.floor(yf).astype(np.int32)
    fx = xf - x0.astype(F32)
    fy = yf - y0.astype(F32)
    x0c = np.clip(x0, 0, w - 1)
    x1c = np.clip(x0 + 1, 0, w - 1)
    y0c = np.clip(y0, 0, h - 1)
    y1c = np.clip(y0 + 1, 0, h - 1)
    if img.ndim == 3:
        fx = fx[..., None]
        fy = fy[..., None]
    c00 = img[y0c, x0c]
    c10 = img[y0c, x1c]
    c01 = img[y1c, x0c]
    c11 = img[y1c, x1c]
    top = c00 + (c10 - c00) * fx
    bot = c01 + (c11 - c01) * fx
    return (top + (bot - top) * fy).astype(F32)


def resize_bilinear_uv(img: np.ndarray, w: int, h: int) -> np.ndarray:
    if img.shape[0] == h and img.shape[1] == w:
        return img.astype(F32, copy=False)
    uu, vv = np.meshgrid(
        ((np.arange(w, dtype=F32) + F32(0.5)) / F32(w)),
        ((np.arange(h, dtype=F32) + F32(0.5)) / F32(h)),
    )
    return sample_uv(img, uu, vv)


def pixel_grid(w: int, h: int):
    yy, xx = np.mgrid[0:h, 0:w].astype(F32)
    return (xx + F32(0.5)) / F32(w), (yy + F32(0.5)) / F32(h)


def soft_knee_highlight(color: np.ndarray, threshold: float, knee: float) -> np.ndarray:
    c = np.maximum(color, F32(0.0))
    l = luma(c)
    k = max(float(knee), 1e-5)
    x = np.clip(l - F32(threshold) + F32(k), 0.0, F32(2.0 * k))
    over = np.maximum(l - F32(threshold), x * x / F32(4.0 * k))
    return (c * (np.maximum(over, 0.0) / np.maximum(l, F32(1e-5)))[..., None]).astype(F32)


def contrast_excess_source(local: np.ndarray, surround: np.ndarray, contrast_base: float,
                          luma_gate: float, knee_half: float, ceiling: float) -> np.ndarray:
    local_lum = luma(local)
    gate = smoothstep(luma_gate * 0.65, luma_gate, local_lum)
    d = np.maximum(local - surround * F32(contrast_base), F32(0.0))
    l = luma(d)
    comp = F32(ceiling) * (l / (l + F32(knee_half))) * gate
    return (d * (comp / np.maximum(l, F32(1e-5)))[..., None]).astype(F32)


def coating_surface_r(glass_n: float, lam_nm: float, mode: int, cos_inc: float) -> float:
    c0 = min(max(float(cos_inc), 0.2), 1.0)
    if mode == 2:
        st2 = (1.0 - c0 * c0) / (glass_n * glass_n)
        ct = math.sqrt(max(0.0, 1.0 - st2))
        rs = (c0 - glass_n * ct) / (c0 + glass_n * ct)
        rp = (glass_n * c0 - ct) / (glass_n * c0 + ct)
        return 0.5 * (rs * rs + rp * rp)
    film_n = COAT_MULTI_NF if mode == 0 else COAT_SINGLE_NF
    lam0 = COAT_MULTI_LAM0 if mode == 0 else COAT_SINGLE_LAM0
    cos_f = math.sqrt(max(0.0, 1.0 - (1.0 - c0 * c0) / (film_n * film_n)))
    delta = math.pi * (lam0 / lam_nm) * cos_f
    r1 = (1.0 - film_n) / (1.0 + film_n)
    r2 = (film_n - glass_n) / (film_n + glass_n)
    num = r1 * r1 + r2 * r2 + 2.0 * r1 * r2 * math.cos(delta)
    den = 1.0 + r1 * r1 * r2 * r2 + 2.0 * r1 * r2 * math.cos(delta)
    return min(max(num / max(den, 1e-12), 0.0), 1.0)


def coating_ghost_tint(glass_n: float, cos_inc: float, mode: int, saturation: float) -> np.ndarray:
    rr = coating_surface_r(glass_n, 650.0, mode, cos_inc)
    rg = coating_surface_r(glass_n, 550.0, mode, cos_inc)
    rb = coating_surface_r(glass_n, 450.0, mode, cos_inc)
    r2 = np.array([rr * rr, rg * rg, rb * rb], dtype=F32)
    mean_r = (r2[0] + r2[1] + r2[2]) * F32(1.0 / 3.0)
    tint = lerp(np.ones(3, dtype=F32), r2 / max(float(mean_r), 1e-12), saturation)
    return (tint / max(float(luma(tint)), 1e-5)).astype(F32)


def coating_relative_gain(mode: int) -> float:
    return COAT_GAIN_UNCOATED if mode == 2 else (COAT_GAIN_SINGLE if mode == 1 else COAT_GAIN_MULTI)


def polygon_aperture_radius(angle: np.ndarray, blades: int, rotation: float) -> np.ndarray:
    n = max(int(blades), 3)
    step_angle = GLARE_TAU / float(n)
    local = angle - F32(rotation) - F32(0.5 * step_angle)
    local = local - F32(step_angle) * np.floor((local + F32(0.5 * step_angle)) / F32(step_angle))
    return (F32(math.cos(GLARE_PI / float(n))) / np.maximum(np.cos(local), F32(1e-4))).astype(F32)


def wide_lorentz_psf(d: np.ndarray, sigma: float) -> np.ndarray:
    s = max(float(sigma), 1e-5)
    t = 1.0 + (d * d) / F32(s * s)
    return (F32(1.0) / (F32(2.0 * GLARE_PI * s * s) * t * np.sqrt(t))).astype(F32)


def sinc_pi(x):
    px = F32(GLARE_PI) * x
    small = 1.0 - (px * px) * F32(1.0 / 6.0)
    safe = np.where(np.abs(px) < 1e-3, F32(1e-3), px)
    return np.where(np.abs(px) < 1e-3, small, np.sin(safe) / safe).astype(F32)


def sinc2_pi(x):
    s = sinc_pi(x)
    return (s * s).astype(F32)


def edge_min_uv(uv_u, uv_v):
    mu = np.minimum(uv_u, 1.0 - uv_u)
    mv = np.minimum(uv_v, 1.0 - uv_v)
    return np.minimum(mu, mv)


def hash_u32(x: np.ndarray) -> np.ndarray:
    with np.errstate(over="ignore"):
        x = x.astype(np.uint32)
        x ^= x >> np.uint32(16)
        x *= np.uint32(0x7FEB352D)
        x ^= x >> np.uint32(15)
        x *= np.uint32(0x846CA68B)
        x ^= x >> np.uint32(16)
    return x


def pixel_phase_indices(pix_x: np.ndarray, pix_y: np.ndarray) -> np.ndarray:
    h = hash_u32(pix_x.astype(np.uint32) * np.uint32(1973) + pix_y.astype(np.uint32) * np.uint32(9277)
                 + np.uint32(26699))
    return ((h >> np.uint32(8)).astype(F32) * F32(1.0 / 16777216.0))


# =====================================================================================================
# Existing BetterCaustica components (current shaders + current defaults)
# =====================================================================================================

def bloom_upsample3x3(src: np.ndarray, dst_w: int, dst_h: int, radius: float) -> np.ndarray:
    uu, vv = pixel_grid(dst_w, dst_h)
    src_h, src_w = src.shape[:2]
    ox = F32(radius / src_w)
    oy = F32(radius / src_h)
    acc = np.zeros((dst_h, dst_w, 3), dtype=F32)
    weights = {
        (-1, 1): 1, (0, 1): 2, (1, 1): 1,
        (-1, 0): 2, (0, 0): 4, (1, 0): 2,
        (-1, -1): 1, (0, -1): 2, (1, -1): 1,
    }
    for (dx, dy), w in weights.items():
        acc += sample_uv(src, uu + F32(dx) * ox, vv + F32(dy) * oy) * F32(w)
    return (acc * F32(1.0 / 16.0)).astype(F32)


def bloom_downsample13_plain(src: np.ndarray, u, v, src_texel) -> np.ndarray:
    """Non-Karis 13-tap group weights from bloom/main.comp.slang MODE_DOWNSAMPLE."""
    offs = [(-2, -2), (0, -2), (2, -2), (-1, -1), (1, -1), (-2, 0), (0, 0), (2, 0), (-1, 1), (1, 1),
            (-2, 2), (0, 2), (2, 2)]
    t = [sample_uv(src, u + F32(ox) * F32(src_texel[0]), v + F32(oy) * F32(src_texel[1])) for (ox, oy) in offs]
    a, b, c, d, e, f, g, h, i, j, k, l, m = t
    g0 = (d + e + i + j) * F32(0.25)
    g1 = (a + b + g + f) * F32(0.25)
    g2 = (b + c + h + g) * F32(0.25)
    g3 = (f + g + l + k) * F32(0.25)
    g4 = (g + h + m + l) * F32(0.25)
    return (g0 * F32(0.5) + (g1 + g2 + g3 + g4) * F32(0.125)).astype(F32)


def cur_bloom_downsample13_exposed(src: np.ndarray, u, v, src_texel, exposure: float):
    """Prefilter's exposed 13-tap input: returns (plain downsample, Karis-weighted downsample) in exposed units."""
    offs = [(-2, -2), (0, -2), (2, -2), (-1, -1), (1, -1), (-2, 0), (0, 0), (2, 0), (-1, 1), (1, 1),
            (-2, 2), (0, 2), (2, 2)]
    t = [np.clip(sample_uv(src, u + F32(ox) * F32(src_texel[0]), v + F32(oy) * F32(src_texel[1])) * F32(exposure),
                 0.0, 65504.0) for (ox, oy) in offs]
    a, b, c, d, e, f, g, h, i, j, k, l, m = t
    groups = [(d + e + i + j) * F32(0.25), (a + b + g + f) * F32(0.25), (b + c + h + g) * F32(0.25),
              (f + g + l + k) * F32(0.25), (g + h + m + l) * F32(0.25)]
    base_w = [0.5, 0.125, 0.125, 0.125, 0.125]
    ws = [F32(bw) * (F32(1.0) / (F32(1.0) + luma(grp))) for bw, grp in zip(base_w, groups)]
    wsum = ws[0] + ws[1] + ws[2] + ws[3] + ws[4]
    karis = (sum(grp * wk[..., None] for grp, wk in zip(groups, ws))
             / np.maximum(wsum[..., None], F32(1e-6))).astype(F32)
    plain = (groups[0] * F32(0.5) + (groups[1] + groups[2] + groups[3] + groups[4]) * F32(0.125)).astype(F32)
    return plain, karis


def current_bloom_exact(scene_linear: np.ndarray, exposure: float, look_bloom: dict):
    """Exact port of shaders/pipelines/bloom/main.comp.slang and RtBloomPipeline/RtComposite wiring.

    Returns (pyramid levels after in-place upsample accumulation, display-level bloom addition in
    exposed ACEScg). Level 0's input is `downsample(..., karis=true) * exposure` then soft-knee
    `prefilter()` with roll-off (prefilter() in shader clamps input to HALF_MAX before thresholding).
    """
    h, w = scene_linear.shape[:2]
    req = int(look_bloom["levels"])
    sizes = []
    cw, ch = max(1, w // 2), max(1, h // 2)
    while len(sizes) < min(req, 8):
        sizes.append((cw, ch))
        if cw <= 8 or ch <= 8 or len(sizes) >= min(req, 8):
            break
        cw = max(1, cw // 2)
        ch = max(1, ch // 2)
    levels = len(sizes)
    threshold = float(look_bloom["thresholdSceneLinear"])
    soft_knee = threshold * float(look_bloom["softKneeFraction"])
    radius = float(look_bloom["radius"])
    start, ceiling = 25.0, 50.0
    shoulder = ceiling - start

    pyramid: list[np.ndarray] = []
    for k, (dw, dh) in enumerate(sizes):
        u, v = pixel_grid(dw, dh)
        if k == 0:
            _, karis_e = cur_bloom_downsample13_exposed(scene_linear, u, v, (1.0 / w, 1.0 / h), exposure)
            color = np.clip(karis_e, 0.0, 65504.0)  # shader prefilter clamps input before luma
            lum = luma(color)
            knee = max(soft_knee, 1e-6)
            soft = np.clip(lum - F32(threshold) + F32(knee), 0.0, F32(2.0 * knee))
            soft = soft * soft / F32(4.0 * knee)
            contribution = np.maximum(lum - F32(threshold), soft)
            rolled = np.where(contribution <= F32(start), contribution,
                              F32(start) + F32(shoulder) * (F32(1.0) - np.exp(-(contribution - F32(start)) / F32(shoulder))))
            pyramid.append((color * (rolled / np.maximum(lum, F32(1e-6)))[..., None]).astype(F32))
        else:
            src = pyramid[k - 1]
            sh, sw = src.shape[:2]
            pyramid.append(bloom_downsample13_plain(src, u, v, (1.0 / sw, 1.0 / sh)))
    for k in range(levels - 2, -1, -1):
        dw, dh = sizes[k]
        pyramid[k] = (pyramid[k] + bloom_upsample3x3(pyramid[k + 1], dw, dh, radius)).astype(F32)
    bloom_l0_full = resize_bilinear_uv(pyramid[0], w, h)
    bloom_display_contrib = (bloom_l0_full * F32(float(look_bloom["strength"]) * CUR_BLOOM_STRENGTH_CFG / levels)).astype(F32)
    return pyramid, bloom_display_contrib


def current_lens_parts(scene_linear: np.ndarray, exposure: float, levels: list[np.ndarray]):
    """Exact existing lens chain at CausticaConfig defaults: returns individual exposed-unit parts."""
    h, w = scene_linear.shape[:2]
    sw, sh = max(1, w // 8), max(1, h // 8)
    u, v = pixel_grid(sw, sh)
    # source.comp.slang: 4x4 bilinear taps at (x - 1.5) display texels around each 1/8-texel centre.
    sum_c = np.zeros((sh, sw, 3), dtype=F32)
    for ty in range(4):
        for tx in range(4):
            off_u = F32((tx - 1.5) / float(w))
            off_v = F32((ty - 1.5) / float(h))
            sum_c += sample_uv(scene_linear, u + off_u, v + off_v)
    avg = sum_c * F32(1.0 / 16.0)
    exposed = np.maximum(avg * F32(exposure), F32(0.0))
    lum = luma(exposed)
    above = np.maximum(lum - lens_preview.SHADER_HOT_THRESHOLD, F32(0.0))
    val = exposed * (above / np.maximum(lum, F32(1e-6)))[..., None]
    hot = (val / (F32(1.0) + val / lens_preview.SHADER_HOT_CEILING)).astype(F32)

    fw, fh = max(1, w // CUR_LENS_RESOLUTION), max(1, h // CUR_LENS_RESOLUTION)
    samples = max(1, round(CUR_LENS_SAMPLES * CUR_LENS_SAMPLE_RATE))
    halo_taps = max(8, round(CUR_LENS_HALO_TAPS * CUR_LENS_SAMPLE_RATE))
    star = (lens_preview.starburst(hot, CUR_LENS_SPIKES, samples, CUR_LENS_SPIKE_LENGTH, shape=(fh, fw))
            * F32(CUR_LENS_STARBURST)).astype(F32)
    ring = (lens_preview.halo(hot, halo_taps, CUR_LENS_HALO_RADIUS, CUR_LENS_DISPERSION, shape=(fh, fw))
            * F32(CUR_LENS_HALO)).astype(F32)
    glow_small = resize_bilinear_uv(levels[0], fw, fh)
    dirt = (lens_preview.lens_dirt(glow_small, CUR_LENS_DIRT_SCALE) * F32(CUR_LENS_DIRT)).astype(F32)
    return {
        "starburst": resize_bilinear_uv(star, w, h),
        "halo": resize_bilinear_uv(ring, w, h),
        "dirt": resize_bilinear_uv(dirt, w, h),
    }


# =====================================================================================================
# New Glare chain: exact numpy mirror of shaders/pipelines/glare/*
# =====================================================================================================

def glare_downsample_pyramid(exposed_scene: np.ndarray, count: int = 7) -> list[np.ndarray]:
    """Mirror of downsample.comp.slang: rgba levels where alpha is above-white excess at level 0."""
    h, w = exposed_scene.shape[:2]
    sizes = []
    cw, ch = max(1, w // 2), max(1, h // 2)
    for _ in range(count):
        sizes.append((cw, ch))
        cw = max(1, cw // 2)
        ch = max(1, ch // 2)

    levels: list[np.ndarray] = []
    for k, (dw, dh) in enumerate(sizes):
        u, v = pixel_grid(dw, dh)
        src_w, src_h = (w, h) if k == 0 else (sizes[k - 1][0], sizes[k - 1][1])
        stx, sty = F32(1.0 / src_w), F32(1.0 / src_h)
        offs = [(-2, -2), (0, -2), (2, -2), (-1, -1), (1, -1), (-2, 0), (0, 0), (2, 0), (-1, 1), (1, 1),
                (-2, 2), (0, 2), (2, 2)]
        taps = []
        for ox, oy in offs:
            pos_u = u + F32(ox) * stx
            pos_v = v + F32(oy) * sty
            if k == 0:
                e = np.clip(sample_uv(exposed_scene, pos_u, pos_v), 0.0, MAX_PYRAMID_VALUE)
                ex = np.clip(luma(e) - GLARE_POINT_SPREAD_WHITE, 0.0, MAX_PYRAMID_VALUE)
                taps.append(np.concatenate([e, ex[..., None]], axis=-1))
            else:
                taps.append(np.clip(sample_uv(levels[k - 1], pos_u, pos_v), 0.0, MAX_PYRAMID_VALUE))
        a, b, c, d, e, f, g, hh, i, j, kk, l, m = taps
        g0 = (d + e + i + j) * F32(0.25)
        g1 = (a + b + g + f) * F32(0.25)
        g2 = (b + c + hh + g) * F32(0.25)
        g3 = (f + g + l + kk) * F32(0.25)
        g4 = (g + hh + m + l) * F32(0.25)
        out = g0 * F32(0.5) + (g1 + g2 + g3 + g4) * F32(0.125)
        levels.append(np.clip(out, 0.0, MAX_PYRAMID_VALUE).astype(F32))
    return levels


class GlareEvaluator:
    """Precomputes shape/gather bases once; apply() evaluates any strength combination exactly."""

    def __init__(self, scene_linear: np.ndarray, exposure: float, *, depth: np.ndarray | None = None,
                 proj_depth: tuple[float, float] = (0.0000500025, 0.0500025),
                 sun_uv: tuple[float, float] | None = None, sun_host_strength: float = 0.0,
                 sun_half_tan: float = DEFAULT_SUN_HALF_TAN, sun_square: bool = False,
                 tan_half_fov: float = DEFAULT_TAN_HALF_FOV, f_number: float = F_NUMBER_DEFAULT,
                 blade_rotation_deg: float = 45.0, blades: int | None = None, star_length: float | None = None,
                 coating: int | None = None, resolution: int | None = None, raw_uniform_fog: bool = False):
        self.exposure = float(exposure)
        self.scene_exposed = (np.maximum(scene_linear, 0.0) * F32(exposure)).astype(F32)
        self.h, self.w = self.scene_exposed.shape[:2]
        self.depth = depth
        self.proj_depth = proj_depth
        self.raw_uniform_fog = raw_uniform_fog
        self.sun_uv = sun_uv
        self.sun_host_strength = float(sun_host_strength)
        self.sun_half_tan = float(sun_half_tan)
        self.sun_square = bool(sun_square)
        self.tan_half_fov = float(tan_half_fov)
        self.f_number = float(f_number)
        self.blade_rotation = math.radians(blade_rotation_deg)
        self.blades = int(GLARE_DEFAULTS["blades"] if blades is None else blades)
        self.star_length = float(GLARE_DEFAULTS["starLength"] if star_length is None else star_length)
        self.coating = int(GLARE_DEFAULTS["coating"] if coating is None else coating)
        self.resolution = int(GLARE_DEFAULTS["resolution"] if resolution is None else resolution)

        self.u_full, self.v_full = pixel_grid(self.w, self.h)
        self.levels = glare_downsample_pyramid(self.scene_exposed, 7)

        # Full-resolution per-octave samples (cached once for cheap band mixing in apply):
        self.L = [sample_uv(lv, self.u_full, self.v_full) for lv in self.levels]

        # Bands not depending on slider settings:
        self.narrow = ((self.L[0][..., :3] + self.L[1][..., :3] + self.L[2][..., :3]) * F32(1.0 / 3.0)).astype(F32)
        self.mid = ((self.L[1][..., :3] + self.L[2][..., :3] + self.L[3][..., :3]) * F32(1.0 / 3.0)).astype(F32)
        self.wide = ((self.L[3][..., :3] + self.L[4][..., :3] + self.L[5][..., :3] + self.L[6][..., :3])
                     * F32(0.25)).astype(F32)
        self.widest = ((self.L[5][..., :3] + self.L[6][..., :3]) * F32(0.5)).astype(F32)

        # Bloom fog factor (computed once from depth; constant proxy on photos without depth):
        if self.raw_uniform_fog or self.depth is None:
            self.fog_factor = np.full((self.h, self.w), F32(1.0 - math.exp(-120.0 / BLOOM_FOG_DISTANCE)), dtype=F32)
        else:
            uint, vint = self.u_full, self.v_full
            dh, dw = self.depth.shape
            z = self.depth[np.clip((vint * dh).astype(np.int32), 0, dh - 1),
                           np.clip((uint * dw).astype(np.int32), 0, dw - 1)]
            denom = np.abs(z + F32(self.proj_depth[0]))
            dist = np.where((z <= GLARE_SKY_DEPTH) | (denom < 1e-7), F32(10000.0),
                            np.clip(abs(self.proj_depth[1]) / np.maximum(denom, F32(1e-12)), 0.0, 10000.0))
            self.fog_factor = (1.0 - np.exp(-dist / F32(BLOOM_FOG_DISTANCE))).astype(F32)

        # Point spread tail and core arrays (computed once):
        self.ps_tail = (0.25 * (self.L[1][..., 3] + self.L[2][..., 3] + self.L[3][..., 3]
                                + self.L[4][..., 3])).astype(F32)
        core_step_x = F32(POINT_CORE_RADIUS_PX / self.w)
        core_step_y = F32(POINT_CORE_RADIUS_PX / self.h)
        b0 = self.levels[0]
        c_n = (sample_uv(b0[..., 3:4], self.u_full + core_step_x, self.v_full)[..., 0]
               + sample_uv(b0[..., 3:4], self.u_full - core_step_x, self.v_full)[..., 0]
               + sample_uv(b0[..., 3:4], self.u_full, self.v_full + core_step_y)[..., 0]
               + sample_uv(b0[..., 3:4], self.u_full, self.v_full - core_step_y)[..., 0])
        self.ps_core = ((self.L[0][..., 3] * F32(4.0) + c_n) * F32(0.125)).astype(F32)

        # Halation base (gain = 1):
        self.hal_base = self._halation_base()

        # Screen bright-pixel gather bases (computed at 1/resolution then upsampled once):
        sw = max(1, self.w // self.resolution)
        sh = max(1, self.h // self.resolution)
        su, sv = pixel_grid(sw, sh)
        pix_x, pix_y = np.meshgrid(np.arange(sw, dtype=np.int32), np.arange(sh, dtype=np.int32))
        phase = pixel_phase_indices(pix_x, pix_y)
        self.disp_aspect = float(self.w) / float(self.h)
        self.display_h_from_band0 = float(self.levels[0].shape[0]) * 2.0
        self._grid_sw, self._grid_sh, self._grid_su, self._grid_sv, self._grid_phase = sw, sh, su, sv, phase
        ghost_low = self._screen_ghost_base(su, sv)
        streak_low = self._screen_streak_base(su, sv, phase)
        self.screen_ghost_full = resize_bilinear_uv(ghost_low, self.w, self.h)
        self.screen_streak_full = resize_bilinear_uv(streak_low, self.w, self.h)

        # Sun analytic bases (all except length-dependent starburst computed once):
        self.sun_factor_vis, self.sun_sky_vis, self.sun_peak_luma = self._sun_measurement()
        _, self.sun_ghost_base, self.sun_veil_base, self.sun_streak_base = self._sun_bases(self.star_length)
        self._star_len_cache = {}
        self._sun_star_cache = {}
        self._star_lengths()  # warm default length

    # ---- screen_flare.comp.slang mirrors ----
    def _sun_source_mask(self, u, v) -> np.ndarray:
        if self.sun_host_strength <= 0.0 or self.sun_uv is None:
            return np.ones(np.broadcast(u, v).shape, dtype=F32)
        d_u = (u - F32(self.sun_uv[0])) * F32(self.disp_aspect)
        d_v = v - F32(self.sun_uv[1])
        r_sun = max(self.sun_half_tan / (2.0 * max(self.tan_half_fov, 1e-4)) * 1.25, 0.02)
        return smoothstep(F32(r_sun), F32(r_sun * 1.6), np.hypot(d_u, d_v))

    def _star_local(self, u, v):
        b0 = sample_uv(self.levels[0][..., :3], u, v)
        b1 = sample_uv(self.levels[1][..., :3], u, v)
        return b0 * F32(0.75) + b1 * F32(0.25)

    def _star_surround(self, u, v, f):
        near_s = sample_uv(self.levels[2][..., :3], u, v)
        far_s = sample_uv(self.levels[3][..., :3], u, v)
        return lerp(near_s, far_s, saturate(f * 1.5))

    def _screen_star_base(self, u, v, sw, sh, phase, star_length: float | None = None) -> np.ndarray:
        # Unit-gain base (pc.starGain = 1); caller multiplies by starburst * strength * screenFlare.
        blades = self.blades
        lines = max(blades // 2, 2) if blades % 2 == 0 else max(blades, 3)
        length_in = self.star_length if star_length is None else star_length
        len_y = SCREEN_STAR_LENGTH * max(length_in, 0.05) * (self.tan_half_fov / REF_TAN_HALF_FOV)
        len_px = len_y * self.display_h_from_band0
        taps = int(np.clip(math.ceil(len_px / SCREEN_STAR_SPACING_PX), SCREEN_STAR_TAPS_MIN, SCREEN_STAR_TAPS_MAX))
        acc = np.zeros((sh, sw, 3), dtype=F32)
        f_vals = np.clip((np.arange(taps, dtype=F32)[None, None, :] + phase[..., None]) / F32(taps), 0.0, 1.0)
        w_r = np.exp(F32(-SCREEN_STAR_DECAY) * f_vals / F32(1.12)).astype(F32)
        w_g = np.exp(F32(-SCREEN_STAR_DECAY) * f_vals).astype(F32)
        w_b = np.exp(F32(-SCREEN_STAR_DECAY) * f_vals / F32(0.88)).astype(F32)

        for k in range(lines):
            angle = self.blade_rotation + k * (GLARE_PI / float(lines))
            dir_u = F32(math.cos(angle) / self.disp_aspect) * F32(len_y)
            dir_v = F32(math.sin(angle)) * F32(len_y)
            line_sum = np.zeros((sh, sw, 3), dtype=F32)
            for t in range(taps):
                f_t = f_vals[..., t]
                off_u = F32(dir_u) * f_t
                off_v = F32(dir_v) * f_t
                for sign in (1.0, -1.0):
                    pu = u + off_u * F32(sign)
                    pv = v + off_v * F32(sign)
                    inside = (pu >= 0.0) & (pu <= 1.0) & (pv >= 0.0) & (pv <= 1.0)
                    if not np.any(inside):
                        continue
                    loc = self._star_local(pu, pv)
                    sur = self._star_surround(pu, pv, f_t)
                    hl = contrast_excess_source(loc, sur, STAR_CONTRAST_BASE, STAR_LUMA_GATE, STAR_KNEE_HALF, STAR_SOURCE_CEIL)
                    env = np.stack([w_r[..., t], w_g[..., t], w_b[..., t]], axis=-1)
                    contrib = hl * env * self._sun_source_mask(pu, pv)[..., None]
                    line_sum += contrib * (inside.astype(F32) * F32(1.0 / taps))[..., None]
            acc += line_sum
        return (acc * F32(SCREEN_STAR_GAIN)).astype(F32)

    def _ghost_local(self, u, v, radius_guess: float):
        s1 = smoothstep(0.0, 0.03, radius_guess)
        s2 = smoothstep(0.03, 0.09, radius_guess)
        w0 = F32(1.0) - s1
        w1 = s1 - s2
        w2 = s2
        b0 = sample_uv(self.levels[0][..., :3], u, v) * F32(w0)
        b1 = sample_uv(self.levels[1][..., :3], u, v) * F32(w1)
        b2 = sample_uv(self.levels[2][..., :3], u, v) * F32(w2)
        return (b0 + b1 + b2).astype(F32)

    def _ghost_surround(self, u, v, size_mix: float):
        b4 = sample_uv(self.levels[4][..., :3], u, v)
        b5 = sample_uv(self.levels[5][..., :3], u, v)
        return lerp(b4, b5, size_mix)

    def _screen_ghost_base(self, u, v) -> np.ndarray:
        # Unit ghostGain=1 base: returns un-tinted channel local-highlight gathers per ghost index.
        # Coating tint depends on mode and is applied in apply() so coating is baked per evaluator.
        sh, sw = u.shape
        accum = np.zeros((sh, sw, 3), dtype=F32)
        channel_scale = (1.0 + GHOST_DISPERSION, 1.0, 1.0 - GHOST_DISPERSION)
        coats = [coating_ghost_tint(float(GHOST_PARAMS[g, 2]), float(GHOST_COSI[g]), self.coating, GHOST_SCREEN_SATURATION)
                 for g in range(GHOST_COUNT)]
        for g in range(GHOST_COUNT):
            s_base = float(GHOST_PARAMS[g, 0])
            if abs(s_base) < 1e-3:
                continue
            r_spot_open = float(GHOST_PARAMS[g, 1])
            radius_guess = r_spot_open * 0.4
            size_mix = float(smoothstep(0.02, 0.09, r_spot_open))
            coat = coats[g]
            out_c = np.zeros((sh, sw, 3), dtype=F32)
            for c in range(3):
                sc = s_base * channel_scale[c]
                if abs(sc) < 0.05:
                    sc = -0.05 if sc < 0.0 else 0.05
                src_u = F32(0.5) + (u - F32(0.5)) / F32(sc)
                src_v = F32(0.5) + (v - F32(0.5)) / F32(sc)
                valid = (src_u > 0.0) & (src_u < 1.0) & (src_v > 0.0) & (src_v < 1.0)
                if not np.any(valid):
                    continue
                fade = smoothstep(0.0, 0.07, edge_min_uv(src_u, src_v)) * self._sun_source_mask(src_u, src_v)
                local_c = self._ghost_local(src_u, src_v, radius_guess)
                surround = self._ghost_surround(src_u, src_v, size_mix)
                hl = contrast_excess_source(local_c, surround, GHOST_CONTRAST_BASE,
                                            GHOST_LUMA_GATE, GHOST_KNEE_HALF, GHOST_SOURCE_CEIL)
                ch_val = hl[..., c]
                energy = min(1.0 / (sc * sc), GHOST_GATHER_CAP)
                out_c[..., c] = np.where(valid, ch_val * (F32(coat[c]) * F32(energy)) * fade * F32(valid), 0.0)
            accum += out_c
        return (accum * F32(GHOST_SCREEN_GAIN)).astype(F32)

    def _screen_streak_base(self, u, v, phase) -> np.ndarray:
        # Unit streakGain=1 base:
        reach = STREAK_HALF_LENGTH
        step_uv = (2.0 * reach) / float(2 * STREAK_TAPS_HALF)
        b1_img = self.levels[1][..., :3]
        shape = np.broadcast(u, v).shape
        total = np.zeros(shape + (3,), dtype=F32)
        for i in range(-STREAK_TAPS_HALF, STREAK_TAPS_HALF):
            x = (F32(i) + phase) * F32(step_uv)
            w = np.exp(-np.abs(x) / F32(reach * STREAK_DECAY_FRAC)).astype(F32)
            pu = u + x
            pv = v + F32(0.0)
            in_x = (pu >= 0.0) & (pu <= 1.0)
            local = sample_uv(self.levels[0][..., :3], pu, pv) * F32(0.75) + sample_uv(b1_img, pu, pv) * F32(0.25)
            surround = sample_uv(self.levels[3][..., :3], pu, pv)
            hl = contrast_excess_source(local, surround, STREAK_CONTRAST_BASE, STREAK_LUMA_GATE, STREAK_KNEE_HALF, STREAK_SOURCE_CEIL)
            contrib = hl * (w * self._sun_source_mask(pu, pv))[..., None] * in_x[..., None]
            total += contrib
        avg = total / F32(2 * STREAK_TAPS_HALF)
        tint = STREAK_TINT / F32(luma(STREAK_TINT))
        # Remove SCREEN_STREAK_GAIN from unit base so apply multiplies exact SCREEN_STREAK_GAIN * gain:
        return (tint * (luma(avg) * F32(SCREEN_STREAK_GAIN))[..., None]).astype(F32)

    # ---- composite.comp.slang sun mirrors ----
    def _sample_depth_at(self, u: float, v: float) -> float:
        if self.depth is None:
            return F32(GLARE_SKY_DEPTH)
        dh, dw = self.depth.shape
        x = min(max(int(u * dw), 0), dw - 1)
        y = min(max(int(v * dh), 0), dh - 1)
        return float(self.depth[y, x])

    def _sun_measurement(self):
        if self.sun_uv is None or self.sun_host_strength <= 0.0:
            return 0.0, 0.0, 0.0
        su, sv = self.sun_uv
        sun_radius_px = max(self.sun_half_tan / (2.0 * self.tan_half_fov) * self.h, 2.0)
        offsets = [(0.0, 0.0), (sun_radius_px * 0.7, 0.0), (-sun_radius_px * 0.7, 0.0),
                   (0.0, sun_radius_px * 0.7), (0.0, -sun_radius_px * 0.7)]
        vis_sum = 0.0
        for ox, oy in offsets:
            u = su + ox / self.w
            v = sv + oy / self.h
            d = self._sample_depth_at(u, v)
            vis_sum += 1.0 if d <= GLARE_SKY_DEPTH else 0.0
        sky_vis = vis_sum * 0.2

        peak = 0.0
        step_u = sun_radius_px * 0.65 / self.w
        step_v = sun_radius_px * 0.65 / self.h
        for yy in (-1, 0, 1):
            for xx in (-1, 0, 1):
                u = su + xx * step_u
                v = sv + yy * step_v
                if u < 0.0 or u > 1.0 or v < 0.0 or v > 1.0:
                    continue
                px = min(max(int(u * self.w), 0), self.w - 1)
                py = min(max(int(v * self.h), 0), self.h - 1)
                e = self.scene_exposed[py, px]
                peak = max(peak, float(luma(e)))
        sun_light = peak / (peak + SUN_FLARE_SOFT_KNEE)
        sun_factor = (self.sun_host_strength * sky_vis) * sun_light if sky_vis > 1e-4 else 0.0
        return sun_factor, sky_vis, peak

    def _sun_bases(self, star_length: float | None = None):
        h, w = self.h, self.w
        if star_length is None:
            star_length = self.star_length
        zero = np.zeros((h, w, 3), dtype=F32)
        if self.sun_uv is None or self.sun_host_strength <= 0.0:
            return zero, zero, zero, zero
        aspect = float(w) / float(h)
        tan_span_u, tan_span_v = F32(2.0 * self.tan_half_fov * aspect), F32(2.0 * self.tan_half_fov)
        ytan_u = (self.u_full - F32(0.5)) * tan_span_u
        ytan_v = (self.v_full - F32(0.5)) * tan_span_v
        ltan_u, ltan_v = F32((self.sun_uv[0] - 0.5)) * tan_span_u, F32((self.sun_uv[1] - 0.5)) * tan_span_v
        du = ytan_u - ltan_u
        dv = ytan_v - ltan_v
        px_tan = tan_span_v / F32(h)

        # sunStarburst with pc.starburst = 1, pc.strength = 1 (multiplied later by starburst*strength):
        star_base = np.zeros((h, w, 3), dtype=F32)
        blades = self.blades
        if blades >= 3:
            r = np.hypot(du, dv)
            fov_scale = self.tan_half_fov / REF_TAN_HALF_FOV
            length_scale = max(star_length, 0.05) * fov_scale
            r_max = STAR_MAX_RADIUS * length_scale
            region = r < r_max * 1.2
            if np.any(region):
                if self.sun_square:
                    q_u = np.maximum(np.abs(du) - self.sun_half_tan, 0.0)
                    q_v = np.maximum(np.abs(dv) - self.sun_half_tan, 0.0)
                    r_out = np.hypot(q_u, q_v).astype(F32)
                else:
                    r_out = np.maximum(r - F32(self.sun_half_tan), 0.0).astype(F32)
                rim_mask = smoothstep(0.0, max(self.sun_half_tan * 0.2, float(px_tan) * 3.0), r_out)
                spikes = max(blades, 4) if blades % 2 == 0 else max(blades * 2, 6)
                period = GLARE_TAU / float(spikes)
                phi0 = self.blade_rotation + GLARE_PI / float(blades)
                phi = np.arctan2(dv, du) - F32(phi0)
                wrapped = phi - F32(period) * np.floor(phi / F32(period))
                delta_angle = np.minimum(wrapped, F32(period) - wrapped)
                width_base = max(STAR_ANGULAR_WIDTH * fov_scale * math.sqrt(length_scale), float(px_tan) * 2.2)
                r_airy_base = STAR_AIRY_TAN * length_scale
                window = 1.0 - smoothstep(F32(r_max * 0.7), F32(r_max * 1.2), r_out + self.sun_half_tan * 0.5)
                radial_scale = F32(r_airy_base) / np.maximum(F32(r_airy_base) + r_out, F32(1e-5))
                lam_scale = (1.12, 1.0, 0.88)
                for c in range(3):
                    lam = lam_scale[c]
                    angular = sinc2_pi(delta_angle / F32(max(width_base * lam, 1e-6)))
                    radial = np.power(np.maximum(radial_scale, 0.0), F32(STAR_RADIAL_POWER / lam))
                    star_base[..., c] = angular * radial
                stop_gain = float(np.clip(math.sqrt(self.f_number / REF_F_NUMBER), 0.5, 2.5))
                star_base = (star_base * F32(SUN_STAR_GAIN * stop_gain) * rim_mask[..., None] * window[..., None]).astype(F32)
                star_base = np.where(region[..., None], star_base, 0.0).astype(F32)

        # sunGhosts with pc.ghosts = 1, pc.strength = 1 (unit base before ghosts*strength scaling):
        ghost_base = np.zeros((h, w, 3), dtype=F32)
        light_off = float(np.hypot(float(ltan_u), float(ltan_v)))
        cat_eye = float(smoothstep(0.12, 0.85, light_off)) * GHOST_CATEYE_SHIFT
        ldir_u = float(ltan_u) / max(light_off, 1e-5)
        ldir_v = float(ltan_v) / max(light_off, 1e-5)
        for g in range(GHOST_COUNT):
            s_c, r_spot_open, glass_n, r_bare = [float(x) for x in GHOST_PARAMS[g]]
            r_ghost = max(r_spot_open * (GLARE_MODEL_F_OPEN / max(self.f_number, 0.5)), 1e-4)
            rel_u = ytan_u - F32(s_c) * ltan_u
            rel_v = ytan_v - F32(s_c) * ltan_v
            mask = np.hypot(rel_u, rel_v) <= r_ghost * 1.6
            if not np.any(mask):
                continue
            ru = rel_u[mask]
            rv = rel_v[mask]
            rim_n = np.hypot(ru, rv) / F32(r_ghost * 1.15)
            st_u = ru + F32(ldir_u * r_ghost * cat_eye)
            st_v = rv + F32(ldir_v * r_ghost * cat_eye)
            bound_r = polygon_aperture_radius(np.arctan2(st_v, st_u), blades, self.blade_rotation)
            stop_n = np.hypot(st_u, st_v) / np.maximum(F32(r_ghost) * bound_r, F32(1e-5))
            px_norm = float(px_tan) / max(r_ghost, 1e-4)
            edge_rim = np.clip(px_norm * 1.4 + 0.025, 0.03, 0.35)
            edge_stop = np.clip(px_norm * 1.4 + 0.025, 0.03, 0.35)
            cov_rim = smoothstep(0.0, 1.0, saturate((1.0 - rim_n) / edge_rim + 0.5))
            cov_stop = smoothstep(0.0, 1.0, saturate((1.0 - stop_n) / edge_stop + 0.5))
            inside = cov_rim * cov_stop
            rim_band = smoothstep(0.62, 0.95, stop_n) * (1.0 - smoothstep(0.95, 1.08, stop_n))
            body = 0.30 + 0.25 * np.maximum(1.0 - stop_n * stop_n, 0.0)
            profile = inside * (body + F32(GHOST_RIM_GAIN) * rim_band)
            area_gain = min(GHOST_REF_AREA_TAN2 / max(r_ghost * r_ghost, 1e-6), GHOST_MAX_AREA_GAIN)
            refl_scale = float(np.clip(r_bare / GHOST_BARE_REF, 0.6, 1.5))
            coat = coating_ghost_tint(glass_n, float(GHOST_COSI[g]), self.coating, GHOST_SUN_SATURATION)
            contrib = (coat[None, :] * (profile * area_gain * refl_scale)[:, None]).astype(F32)
            ghost_base[mask] += contrib
        ghost_base = (ghost_base * F32(GHOST_SUN_BASE * coating_relative_gain(self.coating))).astype(F32)

        # Sun veil (unit veilingGlare) and sun streak (unit streak) bases:
        fov_scale = self.tan_half_fov / REF_TAN_HALF_FOV
        sigma = SUN_VEIL_SIGMA * fov_scale
        psf = wide_lorentz_psf(np.hypot(du, dv), sigma)
        peak_norm = psf * F32(2.0 * GLARE_PI * sigma * sigma)
        veil_base = np.repeat((peak_norm * F32(SUN_VEIL_GAIN))[..., None], 3, axis=-1).astype(F32)

        len_t = SUN_STREAK_LEN * fov_scale
        w_t = SUN_STREAK_WIDTH * fov_scale
        sx = du / F32(max(len_t, 1e-5))
        sy = dv / F32(max(w_t, 1e-5))
        streak = np.exp(-np.abs(sx) * F32(2.2)).astype(F32) * np.exp(-sy * sy).astype(F32)
        tint = STREAK_TINT / F32(luma(STREAK_TINT))
        streak_base = (tint[None, None, :] * (streak * F32(SUN_STREAK_GAIN))[..., None]).astype(F32)

        # Fold sunFactor into each base so apply() only multiplies slider gains:
        sf = F32(self.sun_factor_vis)
        return ((star_base * (sf * F32(3.0))).astype(F32),
                (ghost_base * (sf * F32(3.0))).astype(F32),
                (veil_base * (sf * F32(4.0))).astype(F32),
                (streak_base * (sf * F32(4.0))).astype(F32))

    def _star_lengths(self, length: float | None = None):
        length = self.star_length if length is None else float(length)
        key = round(length, 5)
        if key not in self._star_len_cache:
            star_low = self._screen_star_base(self._grid_su, self._grid_sv, self._grid_sw, self._grid_sh, self._grid_phase, length)
            self._star_len_cache[key] = resize_bilinear_uv(star_low, self.w, self.h)
            star_sun_full, _, _, _ = self._sun_bases(length)
            self._sun_star_cache[key] = star_sun_full
        return self._star_len_cache[key], self._sun_star_cache[key]

    def _halation_base(self) -> np.ndarray:
        hl = soft_knee_highlight(self.mid, HALATION_THRESHOLD, HALATION_THRESHOLD * HALATION_KNEE_FRAC)
        hal_lum = luma(hl)
        hal_lum = hal_lum / (F32(1.0) + hal_lum / F32(HALATION_SOFT_CAP))
        hal_tint = HALATION_TINT / F32(luma(HALATION_TINT))
        return (hal_tint[None, None, :] * (hal_lum * F32(HALATION_BASE))[..., None]).astype(F32)

    def apply(self, overrides: dict | None = None) -> np.ndarray:
        """Exact composite.comp.slang sequential order; returns scene-linear pre-exposure image."""
        p = dict(GLARE_DEFAULTS)
        if overrides:
            p.update(overrides)
        strength = float(p["strength"])
        hdr = self.scene_exposed.astype(F32, copy=True)
        if strength <= 0.0:
            return (self.scene_exposed / F32(self.exposure)).astype(F32)

        if p["bloom"] > 0.0:
            s = float(np.clip(p["bloomSpread"], 0.3, 0.99))
            ws = [s ** k for k in range(7)]
            bsum = sum(self.L[k][..., :3] * F32(ws[k]) for k in range(7))
            wsum = sum(ws)
            bloom_avg = bsum / F32(wsum)
            k_b = min(max(BLOOM_BASE_MIX * float(p["bloom"]) * strength, 0.0), 1.0)
            hdr = (hdr + (bloom_avg - hdr) * F32(k_b)).astype(F32)

        if p["softFocus"] > 0.0:
            k_s = min(max(SOFT_FOCUS_BASE * float(p["softFocus"]) * strength, 0.0), 1.0)
            hdr = (hdr + (self.narrow - hdr) * F32(k_s)).astype(F32)

        if p["bloomFog"] > 0.0:
            mix = np.clip(FOG_BASE_MIX * float(p["bloomFog"]) * strength * self.fog_factor, 0.0, 1.0).astype(F32)
            hdr = (hdr + (self.wide - hdr) * mix[..., None]).astype(F32)

        if p["veilingGlare"] > 0.0:
            k_v = min(max(VEIL_HAZE_BASE * float(p["veilingGlare"]) * strength, 0.0), 1.0)
            hdr = (hdr + (self.widest - hdr) * F32(k_v)).astype(F32)

        if p["pointSpread"] > 0.0:
            own_excess = np.maximum(luma(self.scene_exposed) - GLARE_POINT_SPREAD_WHITE, 0.0).astype(F32)
            base_white_lum = np.minimum(luma(self.scene_exposed), F32(1.0))
            headroom = np.maximum(luma(hdr) - base_white_lum, 0.0).astype(F32)
            spread_share = min(POINT_SPREAD_BASE * float(p["pointSpread"]) * strength
                               + POINT_SPREAD_PER_VEIL * float(p["veilingGlare"]), 1.0)
            core_share = min(POINT_SPREAD_CORE_SHARE * float(p["pointSpread"]) * strength, 1.0 - spread_share)
            given = np.minimum((spread_share + core_share) * own_excess, headroom)
            luma_hdr = np.maximum(luma(hdr), F32(1e-5))
            hdr = hdr * ((np.maximum(luma_hdr - given, 0.0) / luma_hdr)[..., None]).astype(F32)
            tint = lerp(np.ones(3, dtype=F32)[None, None, :],
                        self.scene_exposed / np.maximum(luma(self.scene_exposed), F32(1e-4))[..., None], 0.5)
            tint = tint / np.maximum(luma(tint), F32(1e-4))[..., None]
            add_lum = (spread_share * self.ps_tail + core_share * self.ps_core).astype(F32)
            hdr = (hdr + tint * add_lum[..., None]).astype(F32)

        if p["halation"] > 0.0:
            hdr = (hdr + self.hal_base * F32(float(p["halation"]) * strength)).astype(F32)

        screen_gain = F32(strength * float(p["screenFlare"]))
        need_star = (p["starburst"] > 0.0)
        screen_star_term, sun_star_term = (self._star_lengths(float(p.get("starLength", self.star_length)))
                                           if need_star else (None, None))
        if p["starburst"] > 0.0:
            hdr = (hdr + screen_star_term * (F32(p["starburst"]) * screen_gain)).astype(F32)
        if p["ghosts"] > 0.0:
            hdr = (hdr + self.screen_ghost_full * (F32(p["ghosts"]) * screen_gain)).astype(F32)
        if p["streak"] > 0.0:
            hdr = (hdr + self.screen_streak_full * (F32(p["streak"]) * screen_gain)).astype(F32)

        if self.sun_uv is not None and self.sun_host_strength > 0.0 and self.sun_factor_vis > 1e-4:
            sun_add = np.zeros_like(hdr)
            if p["starburst"] > 0.0:
                sun_add += sun_star_term * F32(p["starburst"] * strength)
            if p["ghosts"] > 0.0:
                sun_add += self.sun_ghost_base * F32(p["ghosts"] * strength)
            if p["veilingGlare"] > 0.0:
                sun_add += self.sun_veil_base * F32(p["veilingGlare"] * strength)
            if p["streak"] > 0.0:
                sun_add += self.sun_streak_base * F32(p["streak"] * strength)
            hdr = (hdr + np.maximum(sun_add, 0.0)).astype(F32)

        return (np.maximum(hdr, 0.0) / F32(self.exposure)).astype(F32)


# =====================================================================================================
# Display LUT mapper (packaged LMT + ACES 2.0 SDR LUT, row-chunked to bound RAM)
# =====================================================================================================

class FastDisplay:
    def __init__(self):
        self.disp = godrays_preview.Display()

    def __call__(self, exposed_acescg: np.ndarray) -> np.ndarray:
        out = np.empty(exposed_acescg.shape, dtype=np.float64)
        chunk = 128
        for y0 in range(0, exposed_acescg.shape[0], chunk):
            out[y0:y0 + chunk] = self.disp(exposed_acescg[y0:y0 + chunk])
        return np.clip(out, 0.0, 1.0)


# =====================================================================================================
# Offline RAW DNG reader (uncompressed 10-bit packed or 16-bit CFA RGGB, written by RawDng.java)
# =====================================================================================================

def read_dng_mosaic(path: Path) -> np.ndarray:
    raw = path.read_bytes()
    if raw[:2] != b"II":
        raise ValueError(f"{path}: expected little-endian TIFF")
    ifd = struct.unpack("<I", raw[4:8])[0]
    n = struct.unpack("<H", raw[ifd:ifd + 2])[0]
    tags = {}
    for i in range(n):
        tag, typ, cnt, val = struct.unpack("<HHII", raw[ifd + 2 + i * 12: ifd + 14 + i * 12])
        tags[tag] = (typ, cnt, val)
    w, h = tags[256][2], tags[257][2]
    bps = tags[258][2]
    white = tags[50717][2]
    row_bytes = (w * bps + 7) // 8
    offs = struct.unpack("<" + "I" * tags[273][1], raw[tags[273][2]:tags[273][2] + 4 * tags[273][1]])
    lens = struct.unpack("<" + "I" * tags[279][1], raw[tags[279][2]:tags[279][2] + 4 * tags[279][1]])
    strips = b"".join(raw[o:o + ln] for o, ln in zip(offs, lens))
    arr = np.frombuffer(strips, dtype=np.uint8).reshape(h, row_bytes)
    if bps == 16:
        values = arr.view("<u2").reshape(h, w).astype(F32)
    elif bps == 10:
        b = arr.reshape(h, w // 4, 5).astype(np.uint32)
        s0 = (b[:, :, 0] << 2) | (b[:, :, 1] >> 6)
        s1 = ((b[:, :, 1] & 0x3F) << 4) | (b[:, :, 2] >> 4)
        s2 = ((b[:, :, 2] & 0x0F) << 6) | (b[:, :, 3] >> 2)
        s3 = ((b[:, :, 3] & 3) << 8) | b[:, :, 4]
        values = np.stack([s0, s1, s2, s3], axis=-1).reshape(h, w).astype(F32)
    else:
        raise ValueError(f"unsupported BitsPerSample={bps} in {path}")
    return values / F32(white)


def demosaic_rggb(rawf: np.ndarray) -> np.ndarray:
    h, w = rawf.shape
    p = np.pad(rawf, 1, mode="edge")
    s = {(dy, dx): p[1 + dy:1 + dy + h, 1 + dx:1 + dx + w] for dy in (-1, 0, 1) for dx in (-1, 0, 1)}
    yy, xx = np.indices((h, w))
    is_r = (yy % 2 == 0) & (xx % 2 == 0)
    is_g = ((yy + xx) % 2 == 1)
    is_b = (yy % 2 == 1) & (xx % 2 == 1)
    diag = 0.25 * (s[-1, -1] + s[-1, 1] + s[1, -1] + s[1, 1])
    horiz = 0.5 * (s[0, -1] + s[0, 1])
    vert = 0.5 * (s[-1, 0] + s[1, 0])
    r = np.where(is_r, s[0, 0], np.where(is_b, diag, np.where(yy % 2 == 0, horiz, vert)))
    b = np.where(is_b, s[0, 0], np.where(is_r, diag, np.where(yy % 2 == 0, horiz, vert)))
    g = np.where(is_g, s[0, 0], 0.25 * (s[-1, 0] + s[1, 0] + s[0, -1] + s[0, 1]))
    return np.stack([r, g, b], axis=-1).astype(F32)


_RAW_MATCH_DISPLAY = None


def load_dng_acescg(path: Path, target_w: int = 960, target_h: int = 640, reference_png: Path | None = None):
    """Decode local camera DNG to linear ACEScg and exposure-match to its exported PNG when present.

    Matching mean display-referred sRGB luma after the renderer's own LMT + ACES 2.0 LUT keeps the
    baseline brightness faithful to the photograph so Before/After differ only by lens glare.
    Returns (scene_linear_acescg_at_exposure_1, applied_linear_gain).
    """
    global _RAW_MATCH_DISPLAY
    mosaic = read_dng_mosaic(path)
    rgb = demosaic_rggb(mosaic)
    acescg_full = np.einsum("...j,ij->...i", rgb, BT709_TO_ACESCG).astype(F32)
    acescg_full = np.maximum(acescg_full, 0.0).astype(F32)

    ref_png = reference_png if reference_png is not None else path.with_suffix(".png")
    if ref_png.exists():
        if _RAW_MATCH_DISPLAY is None:
            _RAW_MATCH_DISPLAY = FastDisplay()
        small = resize_bilinear_uv(acescg_full, 160, 107)
        ref_im = Image.open(ref_png).convert("RGB").resize((160, 107), Image.Resampling.LANCZOS)
        target_luma = float(np.mean(luma(np.asarray(ref_im, dtype=F32) / F32(255.0))))
        lo, hi = -6.0, 10.0
        for _ in range(18):
            mid = 0.5 * (lo + hi)
            m = float(np.mean(luma(_RAW_MATCH_DISPLAY(small * F32(2.0 ** mid)))))
            if m < target_luma:
                lo = mid
            else:
                hi = mid
        gain = 2.0 ** (0.5 * (lo + hi))
    else:
        med = float(np.median(luma(acescg_full)))
        gain = 0.28 / max(med, 1e-5)

    full = resize_bilinear_uv(acescg_full, target_w, target_h) * F32(gain)
    return full.astype(F32), float(gain)


# =====================================================================================================
# Synthetic HDR scene with known reversed-Z depth and sun geometry
# =====================================================================================================

def value_noise_2d(u, v, freq_x: float, freq_y: float, seed: int) -> np.ndarray:
    x = u * F32(freq_x)
    y = v * F32(freq_y)
    ix = np.floor(x).astype(np.int32)
    iy = np.floor(y).astype(np.int32)
    fx = x - ix.astype(F32)
    fy = y - iy.astype(F32)
    fx = fx * fx * (3.0 - 2.0 * fx)
    fy = fy * fy * (3.0 - 2.0 * fy)

    def h2(cx, cy):
        n = (cx.astype(np.uint32) * np.uint32(73856093) ^ cy.astype(np.uint32) * np.uint32(19349663)
             ^ np.uint32(seed))
        return ((n & np.uint32(0xFFFFFF)).astype(F32) / F32(16777215.0))

    top = h2(ix, iy) + (h2(ix + 1, iy) - h2(ix, iy)) * fx
    bot = h2(ix, iy + 1) + (h2(ix + 1, iy + 1) - h2(ix, iy + 1)) * fx
    return (top + (bot - top) * fy).astype(F32)


def make_synthetic_scene(w: int, h: int, sun_uv=(0.30, 0.27), tan_half_fov: float = DEFAULT_TAN_HALF_FOV):
    """Returns (scene_linear_acescg, exposure=1.0, depth_reversed_z, proj_depth, sun_uv, sun_half_tan)."""
    u, v = pixel_grid(w, h)
    aspect = F32(w) / F32(h)
    sun_u, sun_v = F32(sun_uv[0]), F32(sun_uv[1])

    # Sky gradient: deeper blue zenith to warm pale horizon so bright rays pop against sky.
    sky_top = np.array([0.09, 0.23, 0.62], dtype=F32)
    sky_hor = np.array([0.62, 0.56, 0.50], dtype=F32)
    t_sky = np.clip(v / F32(0.64), 0.0, 1.0) ** F32(0.75)
    sky = sky_top[None, None, :] + (sky_hor - sky_top)[None, None, :] * t_sky[..., None]

    tan_span_u, tan_span_v = F32(2.0 * tan_half_fov * float(aspect)), F32(2.0 * tan_half_fov)
    d_tan_u = (u - sun_u) * tan_span_u
    d_tan_v = (v - sun_v) * tan_span_v
    r_tan = np.hypot(d_tan_u, d_tan_v)

    # Soft clouds (broad low-frequency shapes must NOT launch starbursts), cleared around the sun disc:
    n1 = value_noise_2d(u, v, 5.0, 8.0, 101)
    n2 = value_noise_2d(u, v, 11.0, 17.0, 202)
    n3 = value_noise_2d(u, v, 23.0, 31.0, 303)
    cloud_field = n1 * F32(0.55) + n2 * F32(0.3) + n3 * F32(0.15)
    clouds = smoothstep(0.55, 0.80, cloud_field) * smoothstep(0.64, 0.35, v)
    clouds = clouds * (1.0 - np.exp(-((r_tan / F32(0.11)) ** 2)).astype(F32))
    sky = sky + clouds[..., None] * np.array([0.36, 0.35, 0.34], dtype=F32)[None, None, :]

    # Solar aureole (Mie in-scatter around sun in sky) + round sun disc:
    sun_half_tan = DEFAULT_SUN_HALF_TAN
    aureole = np.exp(-r_tan / F32(0.045)).astype(F32) * F32(1.4) + np.exp(-r_tan / F32(0.010)).astype(F32) * F32(4.0)
    sky = sky + aureole[..., None] * np.array([1.0, 0.84, 0.64], dtype=F32)[None, None, :]
    sun_disc = (r_tan <= F32(sun_half_tan)).astype(F32)
    sky = sky + sun_disc[..., None] * np.array([420.0, 385.0, 320.0], dtype=F32)[None, None, :]

    # Distant mountain ridge at v ~ 0.58-0.64:
    ridge = F32(0.60) + F32(0.025) * np.sin(u * F32(17.0) + F32(0.6)) + F32(0.015) * np.sin(u * F32(41.0))
    mountain = (v >= ridge) & (v < F32(0.67))
    mountain_col = np.array([0.11, 0.13, 0.17], dtype=F32) * F32(0.8)
    scene = np.where((v < F32(0.67))[..., None], sky, mountain_col[None, None, :] * (1.0 - 0.3 * (v - 0.6))[..., None])

    # Foreground plaza ground (perspective depth ramp):
    ground_t = np.clip((v - F32(0.66)) / F32(0.34), 0.0, 1.0)
    ground_col = np.array([0.12, 0.115, 0.11], dtype=F32) * (0.8 + 0.4 * ground_t)[..., None]
    ground_mask = v >= F32(0.66)
    scene = np.where(ground_mask[..., None], ground_col, scene).astype(F32)

    # Building blocks on left and right (dark structural surfaces for contrast):
    left_bld = (u > F32(0.06)) & (u < F32(0.21)) & (v > F32(0.42)) & (v < F32(0.88))
    right_bld = (u > F32(0.78)) & (u < F32(0.95)) & (v > F32(0.38)) & (v < F32(0.86))
    scene[left_bld] = np.array([0.14, 0.13, 0.13], dtype=F32)
    scene[right_bld] = np.array([0.16, 0.15, 0.14], dtype=F32)

    # Lit window panels on buildings (moderate bright area sources):
    for wx, wy in ((0.10, 0.50), (0.14, 0.50), (0.10, 0.60), (0.14, 0.60), (0.83, 0.48), (0.89, 0.48), (0.86, 0.60)):
        win = (np.abs(u - F32(wx)) < F32(0.010)) & (np.abs(v - F32(wy)) < F32(0.018))
        scene[win] = np.array([3.2, 2.3, 1.3], dtype=F32)

    # Compact practical lamps (lantern-like emitters, varied hues & brightnesses):
    lamps = [
        (0.27, 0.55, 0.0055, 38.0, (1.0, 0.62, 0.26)),
        (0.47, 0.48, 0.0045, 55.0, (1.0, 0.78, 0.48)),
        (0.63, 0.52, 0.0050, 48.0, (0.55, 0.82, 1.0)),
        (0.74, 0.36, 0.0038, 65.0, (1.0, 0.86, 0.62)),
        (0.38, 0.64, 0.0040, 30.0, (0.95, 0.45, 0.22)),
    ]
    for lx, ly, rad, power, tint in lamps:
        dx = (u - F32(lx)) * aspect
        dy = v - F32(ly)
        d = np.sqrt(dx * dx + dy * dy)
        disc = (1.0 - smoothstep(F32(rad * 0.8), F32(rad * 1.15), d)).astype(F32)
        scene += disc[..., None] * (np.array(tint, dtype=F32) * F32(power))[None, None, :]

    # Specular glints on a reflective water channel along the bottom strip:
    water = (v > F32(0.82)) & (u > F32(0.28)) & (u < F32(0.72))
    scene[water] = np.array([0.018, 0.026, 0.038], dtype=F32)
    rng = np.random.default_rng(42)
    for _ in range(18):
        gx = rng.uniform(0.30, 0.70)
        gy = rng.uniform(0.83, 0.98)
        rx = rng.uniform(0.002, 0.006)
        ry = rng.uniform(0.0008, 0.0018)
        glint = ((np.abs(u - F32(gx)) < F32(rx)) & (np.abs(v - F32(gy)) < F32(ry))).astype(F32)
        val = rng.uniform(8.0, 28.0)
        scene += glint[..., None] * (np.array([1.0, 0.9, 0.72], dtype=F32) * F32(val))[None, None, :]

    # Distance buffer in blocks and reversed-Z projection encoding z = m32/d - m22:
    m32 = 1.0 / (1.0 / 0.05 - 1.0 / 1500.0)
    m22 = m32 / 1500.0
    dist_blocks = np.full((h, w), F32(60.0), dtype=F32)
    # Sky pixels (above mountain ridge, not buildings/lamps overlapping sky? Approximate sky mask by background):
    sky_region = (v < ridge) & (~left_bld) & (~right_bld) & (v < F32(0.62))
    # Exclude lamp cores that sit in front of sky from sky depth (they are foreground lamps):
    for lx, ly, rad, _, _ in lamps:
        dx = (u - F32(lx)) * aspect
        dy = v - F32(ly)
        sky_region &= (np.hypot(dx, dy) > F32(rad * 1.4))
    # Ground & water distance by perspective plane:
    depth_plane = 9.0 / np.maximum(v - F32(0.62), F32(0.015))
    dist_blocks = np.where(v >= F32(0.66), np.clip(depth_plane, 6.0, 400.0), dist_blocks)
    dist_blocks[mountain] = 420.0
    dist_blocks[left_bld | right_bld] = 35.0
    z = (F32(m32) / np.maximum(dist_blocks, F32(0.05)) - F32(m22)).astype(F32)
    z[sky_region] = F32(0.0)

    scene = np.maximum(scene, F32(0.0)).astype(F32)
    return scene, 1.0, z, (m22, m32), (float(sun_u), float(sun_v)), sun_half_tan
