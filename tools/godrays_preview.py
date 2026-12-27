"""Offline preview of the screen-space god rays (shaders/pipelines/god_rays/main.comp.slang).

The pass marches from every output texel toward the sun's projected screen position and gathers the
sky's over-bright light along that line. What makes beams is not a medium: it is the OCCLUSION
STRUCTURE of the frame. A canopy gap, a window bar or a mountain silhouettes the sun, and the bright
sky it hides is invisible along exactly those radial wedges. This preview renders a synthetic canopy
scene through the same gather and then through the renderer's display chain (look LMT -> ACES 2.0
SDR LUT), so the ON/OFF difference can be judged without launching the game. The in-game AgX option
changes the curve, not the beams' geometry.

Constants prefixed `SHADER_` are parsed and pinned against the shader source by
tools/test_godrays_preview.py, and the config defaults against CausticaConfig.java the same way.
The scene is a stand-in (a hand-built canopy, no path tracer); the pass maths and the display chain
are not.

Usage:
    python tools/godrays_preview.py                 # sheet + diagnostics into tools/godrays-preview-out/
    python tools/godrays_preview.py --check         # behavioural verdicts only
    python tools/godrays_preview.py --width 1280 --height 720 --samples 48
"""

from __future__ import annotations

import argparse
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SHADER = os.path.join(ROOT, "shaders", "pipelines", "god_rays", "main.comp.slang")
CONFIG = os.path.join(ROOT, "src", "main", "java", "dev", "comfyfluffy", "caustica", "CausticaConfig.java")
RESOURCES = os.path.join(ROOT, "src/main/resources/bettercaustica")

try:
    from tools.moon_preview import load_lut, lut_fetch, shaper_encode, shaper_decode
except ImportError:  # running as `python tools/godrays_preview.py`
    from moon_preview import load_lut, lut_fetch, shaper_encode, shaper_decode

F32 = np.float32

# ---- Constants mirrored from shaders/pipelines/god_rays/main.comp.slang (test-pinned) ----
SHADER_HOT_THRESHOLD = 1.0      # exposed ACEScg luma a sample must exceed to launch a beam
SHADER_HOT_CEILING = 32.0       # soft ceiling per tap: v / (1 + v / ceiling)
SHADER_SHAFT_GAIN = 0.20        # authored scale on the normalised gather
SHADER_SKY_DEPTH = 1.0e-6       # gDepth at or below this is sky (reversed-Z far plane)

# ---- Config defaults, mirrored from CausticaConfig.java (Rt.GodRays) ----
DEFAULT_ENABLED = True
DEFAULT_STRENGTH = 1.0
DEFAULT_DENSITY = 1.0
DEFAULT_DECAY = 0.94
DEFAULT_RESOLUTION = 4
DEFAULT_SAMPLES = 48

HOT_THRESHOLD = SHADER_HOT_THRESHOLD
HOT_CEILING = SHADER_HOT_CEILING
SHAFT_GAIN = SHADER_SHAFT_GAIN
SKY_DEPTH = SHADER_SKY_DEPTH

ACESCG_LUMA = np.array([0.2722287168, 0.6740817658, 0.0536895174], dtype=F32)


# ---- The shader, ported ------------------------------------------------------------------------

def _hash_u32(x: np.ndarray) -> np.ndarray:
    """uint32 hashUint from the shader; wrap-around is intended."""
    with np.errstate(over="ignore"):
        x = x.astype(np.uint32)
        x ^= x >> np.uint32(16)
        x *= np.uint32(0x7FEB352D)
        x ^= x >> np.uint32(15)
        x *= np.uint32(0x846CA68B)
        x ^= x >> np.uint32(16)
    return x


def _pixel_jitter(pix_x: np.ndarray, pix_y: np.ndarray) -> np.ndarray:
    seed = pix_x.astype(np.uint32) * np.uint32(1973) + pix_y.astype(np.uint32) * np.uint32(9277) + np.uint32(26699)
    return (_hash_u32(seed) >> np.uint32(8)).astype(F32) * F32(1.0 / 16777216.0)


def _bilinear(image: np.ndarray, u: np.ndarray, v: np.ndarray) -> np.ndarray:
    """Clamped bilinear fetch; the shader only calls it with 0 < u,v < 1."""
    height, width = image.shape[:2]
    x = np.clip(u * width - 0.5, 0.0, width - 1.0)
    y = np.clip(v * height - 0.5, 0.0, height - 1.0)
    x0 = np.floor(x).astype(np.int32)
    y0 = np.floor(y).astype(np.int32)
    x1 = np.minimum(x0 + 1, width - 1)
    y1 = np.minimum(y0 + 1, height - 1)
    fx = (x - x0).astype(F32)[..., None]
    fy = (y - y0).astype(F32)[..., None]
    top = image[y0, x0] * (1.0 - fx) + image[y0, x1] * fx
    bottom = image[y1, x0] * (1.0 - fx) + image[y1, x1] * fx
    return top * (1.0 - fy) + bottom * fy


def sky_mask_luma(exposed: np.ndarray) -> np.ndarray:
    """The source field: over-bright light, scaled onto its own colour (the shader's mask)."""
    luma = np.maximum(exposed @ ACESCG_LUMA, 0.0)
    above = np.maximum(luma - F32(HOT_THRESHOLD), 0.0)
    value = exposed * (above / np.maximum(luma, F32(1.0e-6)))[..., None]
    return value / (F32(1.0) + value / F32(HOT_CEILING))


def god_rays(exposed: np.ndarray, depth: np.ndarray, sun_uv: tuple[float, float],
             *, strength: float = 1.0, density: float = DEFAULT_DENSITY,
             decay: float = DEFAULT_DECAY, samples: int = DEFAULT_SAMPLES,
             divisor: int = DEFAULT_RESOLUTION) -> np.ndarray:
    """The pass at display / divisor, bilinearly upsampled, in exposed ACEScg units."""
    height, width = depth.shape
    low_w = max(1, width // divisor)
    low_h = max(1, height // divisor)
    pix_x, pix_y = np.meshgrid(np.arange(low_w, dtype=np.int32), np.arange(low_h, dtype=np.int32))
    uv_u = (pix_x.astype(F32) + F32(0.5)) / F32(low_w)
    uv_v = (pix_y.astype(F32) + F32(0.5)) / F32(low_h)
    to_sun_u = F32(sun_uv[0]) - uv_u
    to_sun_v = F32(sun_uv[1]) - uv_v
    jitter = _pixel_jitter(pix_x, pix_y)

    acc = np.zeros((low_h, low_w, 3), dtype=F32)
    weight = F32(1.0)
    density = float(np.clip(density, 0.0, 1.0))
    decay = float(np.clip(decay, 0.0, 1.0))
    for i in range(max(1, samples)):
        f = (F32(i) + jitter) / F32(max(1, samples))
        pos_u = uv_u + to_sun_u * (f * F32(density))
        pos_v = uv_v + to_sun_v * (f * F32(density))
        inside = (pos_u >= 0.0) & (pos_u <= 1.0) & (pos_v >= 0.0) & (pos_v <= 1.0)
        safe_u = np.clip(pos_u, 0.0, 1.0)
        safe_v = np.clip(pos_v, 0.0, 1.0)
        depth_x = np.clip((safe_u * width).astype(np.int32), 0, width - 1)
        depth_y = np.clip((safe_v * height).astype(np.int32), 0, height - 1)
        sky = depth[depth_y, depth_x] <= F32(SKY_DEPTH)
        take = inside & sky
        value = sky_mask_luma(_bilinear(exposed, safe_u, safe_v)) * F32(weight) * take[..., None]
        acc += value.astype(F32)
        weight *= F32(decay)

    scale = F32(SHAFT_GAIN * strength / float(max(1, samples)))
    low = acc * scale
    # Bilinear upsample back to display resolution, exactly like the display pass's sampler.
    return _bilinear(low, ((np.arange(width, dtype=F32) + 0.5) / F32(width))[None, :].repeat(height, 0),
                     ((np.arange(height, dtype=F32) + 0.5) / F32(height))[:, None].repeat(width, 1))


class Display:
    """Exposed ACEScg -> look LMT -> ACES 2.0 SDR LUT -> sRGB, exactly the display pass' order."""

    def __init__(self):
        lut_dir = os.path.join(RESOURCES, "color/luts")
        look_dir = os.path.join(RESOURCES, "color/looks/default")
        self.size, self.tone, self.lo, self.hi = load_lut(os.path.join(lut_dir, "sdr_aces2_rec709.bin"))
        lmt_size, self.lmt, lmt_lo, lmt_hi = load_lut(os.path.join(look_dir, "lmt.bin"))
        if lmt_size != self.size or abs(lmt_lo - self.lo) > 1e-6 or abs(lmt_hi - self.hi) > 1e-6:
            raise ValueError("look LMT and output LUT disagree on size or shaper range")

    def __call__(self, exposed_acescg: np.ndarray) -> np.ndarray:
        looked = shaper_decode(
            lut_fetch(self.size, self.lmt, shaper_encode(exposed_acescg, self.lo, self.hi)), self.lo, self.hi)
        return np.clip(lut_fetch(self.size, self.tone, shaper_encode(looked, self.lo, self.hi)), 0.0, 1.0)


# ---- Synthetic scene ---------------------------------------------------------------------------

def _ellipse(height: int, width: int, cx: float, cy: float, rx: float, ry: float) -> np.ndarray:
    y, x = np.mgrid[0:height, 0:width].astype(F32)
    dx = (x / width - cx) / max(rx, 1e-6)
    dy = (y / height - cy) / max(ry, 1e-6)
    return dx * dx + dy * dy <= 1.0


def make_scene(width: int, height: int, sun_uv: tuple[float, float]):
    """A 16:9 stand-in: clear sky, a sun, and a canopy with gaps the beams can pass through."""
    y, x = np.mgrid[0:height, 0:width].astype(F32)
    u = (x + 0.5) / width
    v = (y + 0.5) / height
    horizon = 0.62
    t = np.clip(v / horizon, 0.0, 1.0)[..., None]
    zenith = np.array([0.16, 0.30, 0.62], dtype=F32)
    low = np.array([0.72, 0.80, 0.94], dtype=F32)
    sky = zenith * (1.0 - t) + low * t

    sun_u, sun_v = sun_uv
    aspect = F32(width) / F32(height)
    du = (u - sun_u) * aspect
    dv = v - sun_v
    r2 = du * du + dv * dv
    disc = np.exp(-r2 / (2.0 * 0.022 ** 2))[..., None] * np.array([64.0, 52.0, 38.0], dtype=F32)
    halo = np.exp(-r2 / (2.0 * 0.13 ** 2))[..., None] * np.array([2.6, 2.2, 1.7], dtype=F32)
    sky = sky + disc + halo

    scene = sky.astype(F32).copy()
    depth = np.zeros((height, width), dtype=F32)

    # Ground: a dark field below the horizon.
    ground = v > horizon + 0.02 * np.sin(u * 9.0)
    grass = np.array([0.035, 0.065, 0.022], dtype=F32)
    texture = (0.75 + 0.25 * np.sin(x * 0.7) * np.sin(y * 0.9)).astype(F32)[..., None]
    scene[ground] = (grass[None, :] * texture[ground]).astype(F32)
    depth[ground] = 0.12

    # Distant hill silhouettes at the horizon.
    hill = (v > horizon - 0.055 * np.exp(-((u - 0.22) / 0.16) ** 2)
            - 0.035 * np.exp(-((u - 0.82) / 0.20) ** 2)) & (v <= horizon + 0.05)
    scene[hill] = np.array([0.05, 0.075, 0.045], dtype=F32)[None, :]
    depth[hill] = 0.35

    # Canopy: three leaf masses and one branch, leaving the sun partly visible below an overhang.
    # Seeded so every run produces the same sheet.
    rng = np.random.default_rng(20261212)
    leaves = np.zeros((height, width), dtype=bool)
    masses = [((0.00, 0.45), (0.00, 0.30), 150),
              ((0.78, 1.02), (0.00, 0.32), 70),
              ((0.45, 0.80), (0.02, 0.34), 110)]
    for (u0, u1), (v0, v1), count in masses:
        for _ in range(count):
            cx = float(rng.uniform(u0, u1))
            cy = float(rng.uniform(v0, v1))
            rx = float(rng.uniform(0.008, 0.038))
            ry = rx * float(rng.uniform(0.35, 0.75))
            leaves |= _ellipse(height, width, cx, cy, rx, ry)
    # The branch that crosses the sun's disc: a thin line of small leaves.
    for _ in range(26):
        t = float(rng.uniform(0.0, 1.0))
        cx = 0.50 + 0.36 * t + float(rng.normal(0.0, 0.012))
        cy = 0.09 + 0.28 * t + float(rng.normal(0.0, 0.012))
        rx = float(rng.uniform(0.005, 0.016))
        leaves |= _ellipse(height, width, cx, cy, rx, rx * 0.45)
    # A trunk on the right, so part of the frame has a solid occluder.
    trunk = _ellipse(height, width, 0.94, 0.45, 0.014, 0.30)
    leaves |= trunk
    leaf_color = np.array([0.028, 0.055, 0.018], dtype=F32)
    leaf_shade = leaf_color[None, :] * (0.7 + 0.5 * np.sin(x * 3.1 + y * 1.7))[..., None].astype(F32)
    scene[leaves] = leaf_shade[leaves]
    depth[leaves] = 0.22
    return scene.astype(F32), depth


# ---- Presentation ------------------------------------------------------------------------------

def to_png(image: np.ndarray) -> np.ndarray:
    return (np.clip(image, 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)


def label(draw: ImageDraw.ImageDraw, x: int, y: int, text: str) -> None:
    draw.rectangle([x + 8, y + 8, x + 8 + 7 * len(text) + 8, y + 30], fill=(0, 0, 0))
    draw.text((x + 12, y + 12), text, fill=(255, 255, 255))


def render(args) -> dict:
    scene, depth = make_scene(args.width, args.height, (args.sun_u, args.sun_v))
    display = Display()
    off = display(scene)
    rays = god_rays(scene, depth, (args.sun_u, args.sun_v), strength=args.strength,
                    density=args.density, decay=args.decay, samples=args.samples,
                    divisor=args.resolution)
    on = display(scene + rays)
    return dict(scene=scene, depth=depth, off=off, on=on, rays=rays, display=display)


def diagnostics(result: dict, args) -> dict:
    off, on, rays = result["off"], result["on"], result["rays"]
    delta = np.abs(on - off)
    changed = float(np.mean(delta.max(axis=-1) > 1.0 / 255.0))
    # The gather's energy is bounded by the soft ceiling and the gain: a pixel can never receive more
    # than one tap at the ceiling (the normalised sum is a mean).
    bound = float(HOT_CEILING * SHAFT_GAIN * args.strength)
    return dict(coverage=changed, ray_mean=float(rays.mean()), ray_max=float(rays.max()),
                bound=bound, passed=changed > 0.02 and float(rays.max()) <= bound + 1e-3)


def control_check(args) -> dict:
    """With the sun strength at zero the pass must add nothing at all."""
    scene, depth = make_scene(320, 180, (args.sun_u, args.sun_v))
    rays = god_rays(scene, depth, (args.sun_u, args.sun_v), strength=0.0,
                    density=args.density, decay=args.decay, samples=args.samples,
                    divisor=args.resolution)
    return dict(energy=float(np.abs(rays).sum()), passed=not np.any(rays))


def occlusion_check(args) -> dict:
    """The same sky and sun, less light behind a depth occluder than on the open side."""
    width, height = 160, 90
    scene = np.full((height, width, 3), 8.0, dtype=F32)
    depth = np.zeros((height, width), dtype=F32)
    # A vertical depth bar left of the sun: the probe below it marches through the bar, the mirrored
    # probe on the open side does not. Both see the same sky, so only the occlusion can differ.
    y, x = np.mgrid[0:height, 0:width].astype(F32)
    band = (x + 0.5) / width
    row = (y + 0.5) / height
    occluder = (np.abs(band - 0.40) < 0.06) & (row > 0.30) & (row < 0.70)
    depth[occluder] = F32(0.4)
    scene[occluder] = F32(0.01)
    sun = (0.50, 0.10)
    rays = god_rays(scene, depth, sun, strength=1.0, density=1.0, decay=0.94,
                    samples=48, divisor=2)
    probe_row = int(0.85 * height)
    shadow = float(rays[probe_row, int(0.40 * width)].max())
    open_ = float(rays[probe_row, int(0.80 * width)].max())
    return dict(shadow=shadow, open=open_,
                passed=open_ > shadow * 1.5 and open_ > 0.0)


def check_mode(args) -> bool:
    control = control_check(args)
    occlusion = occlusion_check(args)
    print(f"control (strength 0): energy={control['energy']:.6g} passed={control['passed']}")
    print(f"occluder wedge: open={occlusion['open']:.4g} shadowed={occlusion['shadow']:.4g} "
          f"passed={occlusion['passed']}")
    ok = control["passed"] and occlusion["passed"]
    print("PASS" if ok else "FAIL")
    return ok


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--width", type=int, default=960)
    parser.add_argument("--height", type=int, default=540)
    parser.add_argument("--sun-u", type=float, default=0.66)
    parser.add_argument("--sun-v", type=float, default=0.30)
    parser.add_argument("--strength", type=float, default=DEFAULT_STRENGTH)
    parser.add_argument("--density", type=float, default=DEFAULT_DENSITY)
    parser.add_argument("--decay", type=float, default=DEFAULT_DECAY)
    parser.add_argument("--samples", type=int, default=DEFAULT_SAMPLES)
    parser.add_argument("--resolution", type=int, default=DEFAULT_RESOLUTION)
    parser.add_argument("--check", action="store_true", help="behavioural verdicts only")
    args = parser.parse_args(argv)

    if args.check:
        return 0 if check_mode(args) else 1

    result = render(args)
    report = diagnostics(result, args)
    print(f"pixels changed by the pass: {report['coverage'] * 100.0:.1f}%")
    print(f"added light: mean={report['ray_mean']:.4g} max={report['ray_max']:.4g} "
          f"bound={report['bound']:.4g} passed={report['passed']}")

    # A second arm at a shorter reach, so the density/decay dials are visible next to the default.
    short = god_rays(result["scene"], result["depth"], (args.sun_u, args.sun_v),
                     strength=args.strength, density=0.55, decay=0.92,
                     samples=args.samples, divisor=args.resolution)
    short_display = result["display"](result["scene"] + short)

    out_dir = os.path.join(HERE, "godrays-preview-out")
    os.makedirs(out_dir, exist_ok=True)
    off_png, on_png = to_png(result["off"]), to_png(result["on"])
    short_png = to_png(short_display)
    diff = np.abs(result["on"] - result["off"])
    diff_png = to_png(diff / max(float(diff.max()), 1e-6) * 0.9)

    sheet = Image.new("RGB", (args.width * 2, args.height * 2))
    tiles = [("OFF", off_png), ("GOD RAYS", on_png),
             ("SHORT REACH (density 0.55, decay 0.92)", short_png), ("ADDED LIGHT", diff_png)]
    for index, (text, image) in enumerate(tiles):
        tile = Image.fromarray(image)
        sheet.paste(tile, ((index % 2) * args.width, (index // 2) * args.height))
        label(ImageDraw.Draw(sheet), (index % 2) * args.width, (index // 2) * args.height, text)
    sheet_path = os.path.join(out_dir, "sheet.png")
    sheet.save(sheet_path)
    Image.fromarray(to_png(result["rays"] * 4.0)).save(os.path.join(out_dir, "rays.png"))
    print(f"wrote {sheet_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
