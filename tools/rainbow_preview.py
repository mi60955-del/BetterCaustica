"""Offline study of the after-rain rainbow in `sky.slang` and the rain on the lens in the display pass.

Both effects are closed-form functions of the view direction (the bow) or of the display pixel (the
beads), so the whole visible result can be reproduced on the CPU and pushed through the renderer's
own display chain (exposure -> look LMT -> ACES 2.0 SDR LUT, read from the packaged resources).

What is faithful:

  * the bow's geometry and spectrum: both bands' angular radii around the anti-solar point, the
    reversed secondary, the sun-elevation and horizon gates, and the radiometric scale
    (a fraction of the sun's illuminance, so it dims with the weather like every other sunlit value);
  * the bead field: the hashed lattice, two layers, the ball-lens refraction offset, the chromatic
    fringe, the limb darkening and the glint, all ported line by line from `display/main.comp.slang`;
  * the display transform.

The sky and ground around them are stand-ins (a post-shower sky with dark cloud remnants and a wet
dark ground). The drops refract that scene through the gradient of their mask, so they show up where
the background has structure and vanish against a flat gradient -- which is the reference behaviour. They exist so the bow has something plausible to be seen against, not to match a
particular world.

    python tools/rainbow_preview.py            # control + bow + bow with rain on the lens
    python tools/rainbow_preview.py --check    # behavioural verdicts only

The constants mirrored below are pinned to the shader by `tools/test_rainbow_preview.py`.
"""

import argparse
import math
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
RESOURCES = os.path.join(ROOT, "src/main/resources/bettercaustica")

try:
    from tools.moon_preview import Display
except ImportError:  # running as `python tools/rainbow_preview.py`
    from moon_preview import Display

# ---- Constants mirrored from sky.slang (test-pinned) ----
RAINBOW_GAIN = 0.030
RAINBOW_PRIMARY_IN = 0.695
RAINBOW_PRIMARY_OUT = 0.744
RAINBOW_SECONDARY_IN = 0.873
RAINBOW_SECONDARY_OUT = 0.936
RAINBOW_SECONDARY_GAIN = 0.22
RAINBOW_VIOLET = (0.30, 0.02, 0.62)
RAINBOW_BLUE = (0.02, 0.16, 0.85)
RAINBOW_GREEN = (0.02, 0.75, 0.12)
RAINBOW_YELLOW = (0.95, 0.75, 0.02)
RAINBOW_RED = (1.00, 0.06, 0.01)

# ---- Constants mirrored from display/main.comp.slang (test-pinned) ----
DROPLET_LAYER_CELLS = 12.0       # falling-layer lattice: columns per frame height
DROPLET_LAYER_ROWS = 2.2         # rows per frame height
DROPLET_LAYER_RADIUS = 52.0      # head radius in frameHeight / DROPLET_LAYER_RADIUS
DROPLET_LAYER_DENSITY = 0.45     # share of falling cells carrying a drop at full weather
DROPLET_LAYER2_DENSITY = 0.28
DROPLET_STATIC_CELLS = 26.0      # mist lattice: cells per frame height
DROPLET_STATIC_DENSITY = 0.12
DROPLET_WARP = 0.055             # frameHeight fraction the mask gradient may move a sample
DROPLET_WARP_LIMIT = 0.012
DROPLET_TRAIL = 0.35             # trail mask amplitude, relative to the head
DROPLET_TRAIL_LENGTH = 2.6       # trail length in head radii
DROPLET_ABSORB = 0.10            # share of the scene a drop's own water removes
DROPLET_LAYER_SPEED = 0.104      # cycles per second; the field's whole pace
DROPLET_LAYER2_SPEED = 0.195
DROPLET_DRY_SLOWDOWN = 0.65      # drying drops slide 35% slower

# ---- Constants mirrored from look.json (test-pinned) ----
SUN_ILLUMINANCE_LUX = 128000.0

TWO_PI = 6.283185307179586


def smoothstep(edge0, edge1, x):
    t = np.clip((x - edge0) / (edge1 - edge0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


# ---- The bow, ported from sky.slang ----------------------------------------------------------------

def rainbow_spectrum(t):
    """Sequential lerp through five stops; identical to rainbowSpectrum() in sky.slang."""
    t = np.clip(t, 0.0, 1.0)[..., None]
    color = np.array(RAINBOW_VIOLET)
    color = color + (np.array(RAINBOW_BLUE) - color) * smoothstep(0.00, 0.28, t)
    color = color + (np.array(RAINBOW_GREEN) - color) * smoothstep(0.25, 0.52, t)
    color = color + (np.array(RAINBOW_YELLOW) - color) * smoothstep(0.50, 0.74, t)
    color = color + (np.array(RAINBOW_RED) - color) * smoothstep(0.72, 0.95, t)
    return color


def rainbow_band(t):
    return smoothstep(0.0, 0.18, t) * (1.0 - smoothstep(0.90, 1.0, t))


def rainbow_radiance(dirs, sun_altitude_deg, strength, sun_illuminance=SUN_ILLUMINANCE_LUX):
    """Both bows as seen along `dirs`; the sun stands behind the camera at the given altitude."""
    sun_y = math.sin(math.radians(sun_altitude_deg))
    sun = np.array([0.0, sun_y, math.cos(math.radians(sun_altitude_deg))])
    anti_sun = -sun
    out = np.zeros(dirs.shape[:-1] + (3,), dtype=np.float64)
    if strength <= 0.0 or sun_y <= 0.0:
        return out
    angle = np.arccos(np.clip(dirs @ anti_sun, -1.0, 1.0))

    primary = (angle - RAINBOW_PRIMARY_IN) / (RAINBOW_PRIMARY_OUT - RAINBOW_PRIMARY_IN)
    bands = rainbow_spectrum(primary) * rainbow_band(primary)[..., None]
    secondary = (angle - RAINBOW_SECONDARY_IN) / (RAINBOW_SECONDARY_OUT - RAINBOW_SECONDARY_IN)
    bands = bands + (rainbow_spectrum(1.0 - secondary)
                     * rainbow_band(secondary)[..., None] * RAINBOW_SECONDARY_GAIN)

    sun_fade = smoothstep(0.0, 0.10, np.full_like(angle, sun_y))
    horizon_fade = smoothstep(0.0, 0.015, dirs[..., 1])
    scale = sun_illuminance * RAINBOW_GAIN * strength * sun_fade * horizon_fade
    return bands * scale[..., None]


# ---- The bead field, ported from the display pass --------------------------------------------------

def _hash_u32(values):
    values = np.asarray(values, dtype=np.uint32)
    values = values * np.uint32(747796405) + np.uint32(2891336453)
    word = ((values >> ((values >> np.uint32(28)) + np.uint32(4))) ^ values) * np.uint32(277803737)
    return (word >> np.uint32(22)) ^ word


def _unit(values):
    return (_hash_u32(values) >> np.uint32(8)).astype(np.float64) * (1.0 / 16777216.0)


def _cell_hash(ix, iy, salt):
    values = (ix.astype(np.uint32) * np.uint32(2654435761)
              + iy.astype(np.uint32) * np.uint32(2246822519)
              + np.uint32(salt * 3266489917 % (1 << 32))).astype(np.uint32)
    return _hash_u32(values)


def _rain_falling(px, py, height, time_s, dry_time, cells, rows, radius_div, density, speed, salt):
    """One falling layer: a drop per cell, sliding down with a thin trail above it."""
    cell_w = height / cells
    cell_h = height / rows
    gx = px / cell_w
    gy = py / cell_h
    ix = np.floor(gx).astype(np.int64)
    iy = np.floor(gy).astype(np.int64)
    lx = gx - ix
    ly = gy - iy
    h0 = _unit(_cell_hash(ix, iy, salt))
    h1 = _unit(_cell_hash(ix, iy, salt + 1))
    h2 = _unit(_cell_hash(ix, iy, salt + 2))
    h3 = _unit(_cell_hash(ix, iy, salt + 3))
    alive = smoothstep(h0, h0 + 0.15, density)
    phase = time_s * speed * (0.75 + 0.5 * h1) + h2
    cyc = np.mod(phase, 1.0)
    # A drying field advances the slide from where it froze but never wraps a drop back to the top.
    dry_cycle = cyc + dry_time * speed * (0.75 + 0.5 * h1) * DROPLET_DRY_SLOWDOWN
    expired = dry_cycle >= 1.0
    cyc = np.minimum(dry_cycle, 1.0)
    centre_x = 0.25 + 0.5 * h3
    centre_y = 0.92 - 0.84 * cyc
    fade = smoothstep(0.0, 0.10, cyc) * (1.0 - smoothstep(0.86, 1.0, cyc))
    dx = (lx - centre_x) * cell_w
    dy = (ly - centre_y) * cell_h
    radius = height / radius_div * (0.7 + 0.6 * h1)
    distance = np.sqrt(dx * dx + dy * dy)
    drop = 1.0 - smoothstep(0.35 * radius, radius, distance)
    above = dy
    width = radius * (0.30 + 0.25 * h3) * (0.35 + 0.65 * np.clip(
        1.0 - above / (radius * DROPLET_TRAIL_LENGTH * 1.5), 0.0, 1.0))
    trail = (smoothstep(width, 0.0, np.abs(dx))
             * smoothstep(0.0, radius * 0.5, above)
             * (1.0 - smoothstep(radius, radius * DROPLET_TRAIL_LENGTH, above))
             * DROPLET_TRAIL)
    return np.maximum(drop, trail) * fade * alive * (~expired)


def _rain_static(px, py, height, time_s, salt):
    """The fine mist: one small, slowly breathing bead per cell."""
    cell = height / DROPLET_STATIC_CELLS
    gx = px / cell
    gy = py / cell
    ix = np.floor(gx).astype(np.int64)
    iy = np.floor(gy).astype(np.int64)
    lx = gx - ix - 0.5
    ly = gy - iy - 0.5
    h0 = _unit(_cell_hash(ix, iy, salt))
    h1 = _unit(_cell_hash(ix, iy, salt + 1))
    h2 = _unit(_cell_hash(ix, iy, salt + 2))
    h3 = _unit(_cell_hash(ix, iy, salt + 3))
    alive = smoothstep(h0, h0 + 0.15, DROPLET_STATIC_DENSITY)
    position = np.stack([(h1 - 0.5) * 0.55, (h2 - 0.5) * 0.55], axis=-1)
    distance = np.sqrt((lx - position[..., 0]) ** 2 + (ly - position[..., 1]) ** 2)
    radius = (0.16 + 0.14 * h1)
    drop = 1.0 - smoothstep(0.3 * radius, radius, distance)
    breathe = 0.6 + 0.4 * np.sin(time_s * (0.2 + 0.4 * h3) + h0 * TWO_PI)
    return drop * breathe * alive


def rain_mask(px, py, height, time_s, strength, dry_time=0.0):
    """Union of both falling layers and the mist; the display pass refracts by its gradient."""
    falling = _rain_falling(px, py, height, time_s, dry_time, DROPLET_LAYER_CELLS,
                            DROPLET_LAYER_ROWS, DROPLET_LAYER_RADIUS,
                            DROPLET_LAYER_DENSITY * strength, DROPLET_LAYER_SPEED, 11)
    fine = _rain_falling(px, py, height, time_s, dry_time, DROPLET_LAYER_CELLS * 1.9,
                         DROPLET_LAYER_ROWS * 1.9, DROPLET_LAYER_RADIUS * 1.9,
                         DROPLET_LAYER2_DENSITY * strength, DROPLET_LAYER2_SPEED, 47)
    mist = _rain_static(px, py, height, time_s, 83)
    return np.maximum(np.maximum(falling, fine), mist * strength)


def _sample_bilinear(scene, px, py):
    height, width = scene.shape[:2]
    x = np.clip(px, 0.0, width - 1.0)
    y = np.clip(py, 0.0, height - 1.0)
    x0 = np.floor(x).astype(np.int64)
    y0 = np.floor(y).astype(np.int64)
    fx = x - x0
    fy = y - y0
    x1 = np.minimum(x0 + 1, width - 1)
    y1 = np.minimum(y0 + 1, height - 1)
    c00 = scene[y0, x0]
    c10 = scene[y0, x1]
    c01 = scene[y1, x0]
    c11 = scene[y1, x1]
    lo = c00 + (c10 - c00) * fx[..., None]
    hi = c01 + (c11 - c01) * fx[..., None]
    return lo + (hi - lo) * fy[..., None]


def apply_droplets(scene, strength, time_s, fade=1.0, dry_time=0.0):
    """`strength` is the field's density, `fade` the drying glass. The host holds both the density and
    `time_s` while a lens dries, so a fade below one dims the drops already on it without new ones."""
    if strength <= 0.0 or fade <= 0.0:
        return scene
    # The display pass writes row 0 at the bottom of the screen; flip around the field so the preview
    # falls the same way the game does.
    return _apply_droplets(scene[::-1], strength, time_s, fade, dry_time)[::-1]


def _apply_droplets(scene, strength, time_s, fade, dry_time):
    height, width = scene.shape[:2]
    yy, xx = np.mgrid[0:height, 0:width]
    px = xx.astype(np.float64)
    py = yy.astype(np.float64)
    edge = height * 0.002
    mask = rain_mask(px, py, height, time_s, strength, dry_time)
    mask_x = rain_mask(px + edge, py, height, time_s, strength, dry_time)
    mask_y = rain_mask(px, py + edge, height, time_s, strength, dry_time)
    offset_x = -(mask_x - mask) / edge * height * DROPLET_WARP
    offset_y = -(mask_y - mask) / edge * height * DROPLET_WARP
    length = np.sqrt(offset_x * offset_x + offset_y * offset_y)
    limit = height * DROPLET_WARP_LIMIT
    shrink = np.where(length > limit, limit / np.maximum(length, 1.0e-6), 1.0)
    offset_x *= shrink
    offset_y *= shrink
    refracted = np.stack([
        _sample_bilinear(scene, px + offset_x * 1.03, py + offset_y * 1.03)[..., 0],
        _sample_bilinear(scene, px + offset_x, py + offset_y)[..., 1],
        _sample_bilinear(scene, px + offset_x * 0.97, py + offset_y * 0.97)[..., 2],
    ], axis=-1)
    # The drop's own surface reflects a little of the scene away; that loss is what makes a head
    # read as water against a smooth sky instead of vanishing into it.
    refracted = refracted * (1.0 - DROPLET_ABSORB * mask)[..., None]
    return scene + (refracted - scene) * fade


# ---- The preview scene: a post-shower sky and a wet dark ground ------------------------------------

def _noise(px, py):
    ix = np.floor(px)
    iy = np.floor(py)
    fx = px - ix
    fy = py - iy
    wx = fx * fx * fx * (fx * (fx * 6.0 - 15.0) + 10.0)
    wy = fy * fy * fy * (fy * (fy * 6.0 - 15.0) + 10.0)

    def cell(cx, cy):
        n = (cx.astype(np.int64) * 1619 + cy.astype(np.int64) * 31337 + 6971) & 0x7FFFFFFF
        n = (n << 13) ^ n
        n = (n * (n * n * 15731 + 789221) + 1376312589) & 0x7FFFFFFF
        return n.astype(np.float64) / 2147483648.0

    a = cell(ix, iy)
    b = cell(ix + 1, iy)
    c = cell(ix, iy + 1)
    d = cell(ix + 1, iy + 1)
    lo = a + (b - a) * wx
    hi = c + (d - c) * wx
    return lo + (hi - lo) * wy


def _fbm(px, py, octaves=3):
    total = 0.0
    amplitude = 0.5
    for _ in range(octaves):
        total = total + amplitude * _noise(px, py)
        px = px * 2.03 + 19.7
        py = py * 2.03 - 7.3
        amplitude *= 0.5
    return total / (0.5 + 0.25 + 0.125)


def post_shower_scene(dirs):
    """A sky still half overcast with a low sun behind the camera, over a dark wet ground."""
    x = dirs[..., 0]
    y = dirs[..., 1]
    z = dirs[..., 2]
    azimuth = np.arctan2(x, -z)
    elevation = np.arcsin(np.clip(y, -1.0, 1.0))

    # Clear-sky gradient: a hazy bright horizon under a blue-grey zenith.
    up = smoothstep(0.0, 0.75, y)
    zenith = np.array([1050.0, 1550.0, 2500.0])
    horizon = np.array([3300.0, 3300.0, 3350.0])
    sky = horizon + (zenith - horizon) * up[..., None]

    # The shower's remnants: dark, patchy cloud sheets crossing the sky.
    sheet = _fbm(azimuth * 2.2 + 4.0, elevation * 5.0 - 1.5, 3)
    coverage = smoothstep(0.34, 0.66, sheet) * smoothstep(-0.02, 0.12, y)
    cloud_luma = 0.22 + 0.22 * _fbm(azimuth * 5.0 - 2.0, elevation * 9.0 + 3.0, 2)
    cloud = np.array([780.0, 800.0, 850.0]) * cloud_luma[..., None]
    sky = sky + (cloud - sky) * coverage[..., None]

    # Wet ground: dark, slightly cool, fading into the horizon haze. A distant tree line stands on it:
    # the drop refraction has nothing to bend against a smooth sky, and a ragged edge is what makes a
    # lens visible on a lens, so the stand-in needs one.
    ridge = math.radians(-1.6) + 0.020 * np.sin(azimuth * 2.1 + 0.7) \
        + 0.008 * np.sin(azimuth * 5.3 + 2.1)
    ground = elevation < ridge
    haze = smoothstep(-0.10, 0.0, y)[..., None]
    ground_radiance = np.array([16.0, 21.0, 17.0]) * (1.0 - 0.5 * haze)
    scene = np.where(ground[..., None], ground_radiance + haze * horizon * 0.25, sky)

    forest_top = ridge + np.radians(1.2 + 1.4 * _fbm(
        azimuth * 7.0 + 2.0, np.full_like(azimuth, 1.3), 2))
    forest = (elevation < forest_top) & (elevation >= ridge)
    canopy = 0.55 + 0.9 * _fbm(azimuth * 60.0 - 3.0, elevation * 90.0 + 5.0, 2)
    forest_radiance = np.array([14.0, 26.0, 15.0]) * canopy[..., None]
    scene = np.where(forest[..., None], forest_radiance, scene)

    below = (y < 0.0) & ~ground
    scene = np.where(below[..., None], horizon * 0.85, scene)
    occluded = ground | forest | below
    return scene, ~occluded


def view_dirs(width, height, fov_deg, pitch_deg):
    aspect = width / height
    tan_half = math.tan(math.radians(fov_deg) * 0.5)
    xs = ((np.arange(width) + 0.5) / width * 2.0 - 1.0) * tan_half * aspect
    ys = (1.0 - (np.arange(height) + 0.5) / height * 2.0) * tan_half
    gx, gy = np.meshgrid(xs, ys)
    pitch = math.radians(pitch_deg)
    forward = np.array([0.0, math.sin(pitch), -math.cos(pitch)])
    right = np.array([1.0, 0.0, 0.0])
    up = np.cross(right, forward)
    dirs = forward + gx[..., None] * right + gy[..., None] * up
    return dirs / np.linalg.norm(dirs, axis=-1, keepdims=True)


def auto_exposure(scene, display, target=0.30):
    """Display gain that puts the background's median linear output at `target`."""
    sample = scene[::4, ::4]
    low, high = -25.0, 8.0
    for _ in range(40):
        mid = 0.5 * (low + high)
        mapped = float(np.median(display(sample, mid)))
        if mapped < target:
            low = mid
        else:
            high = mid
    return 0.5 * (low + high)


# ---- Diagnostics -----------------------------------------------------------------------------------

def measure(image, control, bow_radiance):
    difference = np.abs(image - control).max(axis=-1)
    covered = difference > (2.0 / 255.0)
    lit = bow_radiance.max(axis=-1) > 0.02
    if lit.any():
        values = bow_radiance[lit]
        channel_spread = float(np.mean((values.max(axis=-1) - values.min(axis=-1))
                                       / np.maximum(values.max(axis=-1), 1.0e-6)))
        peak = float(values.max())
    else:
        channel_spread = 0.0
        peak = 0.0
    return dict(covered=float(covered.mean()), lit=float(lit.mean()), peak=peak,
                channel_spread=channel_spread,
                clipped=float((image[lit] >= 0.995).mean()) if lit.any() else 0.0)


def run(args):
    display = Display()
    dirs = view_dirs(args.width, args.height, args.fov, args.pitch)
    background, sky_visible = post_shower_scene(dirs)
    bow = rainbow_radiance(dirs, args.sun_alt, args.strength) * sky_visible[..., None]
    control_scene = background
    bow_scene = background + bow
    exposure = args.exposure_ev
    if exposure is None:
        exposure = auto_exposure(control_scene, display)
    control_image = display(control_scene, exposure)
    bow_image = display(bow_scene, exposure)
    beads_scene = apply_droplets(bow_scene, args.droplets, args.time)
    beads_image = display(beads_scene, exposure)
    return dict(display=display, dirs=dirs, background=background, bow=bow,
                control_scene=control_scene, bow_scene=bow_scene, beads_scene=beads_scene,
                control_image=control_image, bow_image=bow_image, beads_image=beads_image,
                exposure=exposure)


def to_png(image):
    return (np.clip(image, 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--width", type=int, default=1280)
    parser.add_argument("--height", type=int, default=720)
    parser.add_argument("--fov", type=float, default=75.0, help="vertical FOV, degrees")
    parser.add_argument("--pitch", type=float, default=10.0, help="camera pitch, degrees")
    parser.add_argument("--sun-alt", type=float, default=22.0,
                        help="sun elevation in degrees; the camera looks at the anti-solar point")
    parser.add_argument("--strength", type=float, default=0.8, help="the host's after-rain gate 0..1")
    parser.add_argument("--droplets", type=float, default=0.8, help="lens bead coverage 0..1")
    parser.add_argument("--time", type=float, default=12.0, help="bead breathing time, seconds")
    parser.add_argument("--exposure-ev", type=float, default=None,
                        help="display gain; by default the background's median is metered to 0.30")
    parser.add_argument("--out", default=os.path.join(HERE, "rainbow-preview-out"))
    parser.add_argument("--check", action="store_true", help="print verdicts, write no image")
    args = parser.parse_args()

    result = run(args)
    stats = measure(result["bow_image"], result["control_image"], result["bow"])
    droplet_diff = float(np.abs(result["beads_image"] - result["bow_image"]).max())
    print(f"bow pixels {stats['lit'] * 100.0:5.1f}%  display coverage {stats['covered'] * 100.0:5.1f}%  "
          f"radiance peak {stats['peak']:.1f} cd/m2  hue spread {stats['channel_spread']:.2f}  "
          f"clipped {stats['clipped'] * 100.0:4.1f}%  exposure {result['exposure']:.2f} EV  "
          f"droplet delta {droplet_diff:.3f}")

    if args.check:
        ok = True
        if stats["peak"] <= 0.0:
            print("FAIL: a post-shower afternoon produced no bow")
            ok = False
        if stats["covered"] < 0.02:
            print("FAIL: the bow does not reach the display (<2% of pixels)")
            ok = False
        if stats["channel_spread"] < 0.30:
            print("FAIL: the bow has lost its spectrum; bands are reading as one colour")
            ok = False
        if stats["clipped"] > 0.10:
            print("FAIL: more than 10% of the bow clips; RAINBOW_GAIN is too high")
            ok = False
        if float(rainbow_radiance(result["dirs"], -8.0, 1.0).max()) > 0.0:
            print("FAIL: the bow is drawn with the sun below the horizon")
            ok = False
        if float(rainbow_radiance(result["dirs"], 22.0, 0.0).max()) > 0.0:
            print("FAIL: the bow is drawn without the host's after-rain gate")
            ok = False
        if droplet_diff < 0.02:
            print("FAIL: the lens rain did not change the image")
            ok = False
        if float(apply_droplets(result["bow_scene"], 0.0, 0.0).max()
                 - result["bow_scene"].max()) != 0.0:
            print("FAIL: the beads are drawn at zero strength")
            ok = False
        if not ok:
            return 1
        print("ok: the after-rain bow is drawn, sun- and rain-gated, chromatic and inside the display; "
              "the lens rain refracts the frame and vanishes at zero strength")
        return 0

    os.makedirs(args.out, exist_ok=True)
    label_height = 26
    sheet = Image.new("RGB", (args.width, (args.height + label_height) * 3), (10, 12, 18))
    draw = ImageDraw.Draw(sheet)
    rows = [
        ("control: no bow", result["control_image"]),
        (f"after-rain bow  strength {args.strength:g}  sun {args.sun_alt:g} deg", result["bow_image"]),
        (f"+ rain on the lens  {args.droplets:g}", result["beads_image"]),
    ]
    for index, (label, frame) in enumerate(rows):
        top = index * (args.height + label_height)
        sheet.paste(Image.fromarray(to_png(frame)), (0, top + label_height))
        draw.text((8, top + 7),
                  f"{label}   exposure {result['exposure']:.2f} EV   "
                  f"FOV {args.fov:g}  pitch {args.pitch:g}",
                  fill=(220, 228, 240))
    path = os.path.join(args.out, f"rainbow-sun{args.sun_alt:g}-s{args.strength:g}.png")
    sheet.save(path)
    print(f"wrote {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
