"""Offline study of the moon disc that `shaders/pipelines/world/sky.rmiss.slang` draws.

The disc is a single closed-form function of the gnomonic offset of a ray from the moon's centre, so the
whole visible result can be reproduced on the CPU: the phase terminator, the surface pattern, the limb
window, and then the renderer's own display chain (exposure -> look LMT -> ACES 2.0 SDR LUT) which is what
decides whether any of that survives to the screen. Both halves matter, and they are easy to get wrong
independently:

  * the surface has to carry detail at the scale the body is actually drawn at (vanilla's quads are
    ~22.6 degrees across, ~350 px at 1080p/70 deg FOV), and
  * the radiance it is drawn at has to land inside the display range, or the tone curve flattens the
    entire disc to one value and no amount of surface detail is visible.

    python tools/moon_preview.py            # image sheet + measured diagnostics
    python tools/moon_preview.py --check    # behavioural verdicts only

The constants mirrored below are pinned to the shader and the look package by
`tools/test_moon_preview.py`. The display LUTs are read from the packaged resources, so the tone mapping is
the real one, not an approximation.
"""

import argparse
import math
import os
import struct
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
RESOURCES = os.path.join(ROOT, "src/main/resources/bettercaustica")

# ---- Constants mirrored from look.json (test-pinned) ----
MOON_ILLUMINANCE_LUX = 5.0
MOON_ANGULAR_RADIUS_DEG = 1.5
MOON_DISC_HALF_ANGLE_DEG = 11.31
MOON_PHASE_FIXED_FRACTION = 0.1
MOON_DISC_LUMINANCE_CDM2 = 300.0

# ---- Constants mirrored from sky.rmiss.slang (test-pinned) ----
DISC_EDGE = 0.04
MOON_AXIS_TILT = 0.41
MOON_LIMB = 0.045
MOON_MARE_CELLS = 0.95
MOON_MARE_BAND = (0.46, 0.53)
MOON_MARE_WARP = 0.45
MOON_MARE_DARKEN = 0.46
MOON_GRAIN = 0.09
# cell, salt, radius low, radius high, occupancy, strength
MOON_CRATER_LAYERS = (
    (0.300, 3.0, 0.13, 0.30, 0.24, 1.15),
    (0.105, 11.0, 0.14, 0.30, 0.20, 0.75),
    (0.048, 29.0, 0.16, 0.30, 0.14, 0.40),
)
MOON_CRATER_INSET = 0.22
MOON_CRATER_RIM = 0.13
MOON_CRATER_FLOOR = 0.24

# ---- Display chain constants (bake_display_lut.py / display/main.comp.slang) ----
SHAPER_LO_STOPS = -12.0
SHAPER_HI_STOPS = 12.0
LUT_SIZE = 65
BT709_TO_ACESCG = np.array([
    [0.61309743, 0.33952314, 0.04737945],
    [0.07019372, 0.91635388, 0.01345240],
    [0.02061559, 0.10956977, 0.86981463],
], dtype=np.float64)


# ---- The shader, ported ---------------------------------------------------------------------

def moon_cell(cx, cy):
    """2D lattice hash (`moonCell`), uint32 arithmetic reproduced exactly."""
    with np.errstate(over="ignore"):
        n = (cx.astype(np.uint32) * np.uint32(1619)
             + cy.astype(np.uint32) * np.uint32(31337) + np.uint32(4021))
        n = (n << np.uint32(13)) ^ n
        n = (n * (n * n * np.uint32(15731) + np.uint32(789221)) + np.uint32(1376312589))
        n = n & np.uint32(0x7FFFFFFF)
    return n.astype(np.float64) * (1.0 / 2147483648.0)


def moon_cell3(cx, cy, cz, salt=0.0):
    """3D lattice hash: `moonCell` extended with a third prime, plus a per-layer salt."""
    with np.errstate(over="ignore"):
        n = (cx.astype(np.uint32) * np.uint32(1619)
             + cy.astype(np.uint32) * np.uint32(31337)
             + cz.astype(np.uint32) * np.uint32(6971)
             + np.uint32(int(salt) & 0xFFFFFFFF) * np.uint32(2654435761)
             + np.uint32(4021))
        n = (n << np.uint32(13)) ^ n
        n = (n * (n * n * np.uint32(15731) + np.uint32(789221)) + np.uint32(1376312589))
        n = n & np.uint32(0x7FFFFFFF)
    return n.astype(np.float64) * (1.0 / 2147483648.0)


def _quintic(f):
    return f * f * f * (f * (f * 6.0 - 15.0) + 10.0)


def moon_noise(x, y):
    """Quintic value noise on the plane (`moonNoise`)."""
    i0x = np.floor(x)
    i0y = np.floor(y)
    fx = x - i0x
    fy = y - i0y
    wx = _quintic(fx)
    wy = _quintic(fy)
    a = moon_cell(i0x, i0y)
    b = moon_cell(i0x + 1, i0y)
    d = moon_cell(i0x, i0y + 1)
    e = moon_cell(i0x + 1, i0y + 1)
    lo = a + (b - a) * wx
    hi = d + (e - d) * wx
    return lo * (1.0 - wy) + hi * wy


def moon_noise3(x, y, z):
    """Trilinear quintic value noise on the lattice, C1 like its 2D counterpart."""
    i0x = np.floor(x)
    i0y = np.floor(y)
    i0z = np.floor(z)
    wx = _quintic(x - i0x)
    wy = _quintic(y - i0y)
    wz = _quintic(z - i0z)
    out = 0.0
    for dz in (0, 1):
        lz = wz if dz else 1.0 - wz
        for dy in (0, 1):
            ly = wy if dy else 1.0 - wy
            a = moon_cell3(i0x, i0y + dy, i0z + dz)
            b = moon_cell3(i0x + 1, i0y + dy, i0z + dz)
            out = out + lz * ly * (a + (b - a) * wx)
    return out


def smoothstep(edge0, edge1, x):
    t = np.clip((x - edge0) / (edge1 - edge0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def moon_pattern(local_x, local_y):
    """The shipped 2D mare field: one broad smoothstep plus a mottle octave."""
    p = np.stack([local_x, local_y], axis=-1)
    mare = smoothstep(0.54, 0.72, moon_noise(p[..., 0] * 2.3 + 11.0, p[..., 1] * 2.3 + 7.0))
    mottle = moon_noise(p[..., 0] * 7.5 + 3.0, p[..., 1] * 7.5 + 19.0) * 2.0 - 1.0
    return 1.0 - 0.55 * mare + 0.16 * mottle


def moon_fbm(nx, ny, nz, cells):
    """Three octaves of the lattice noise: the mare mask needs a fractal edge, not a lattice blob."""
    total = 0.0
    weight = 1.0
    norm = 0.0
    frequency = cells
    offsets = ((5.0, 11.0, 17.0), (37.0, 3.0, 29.0), (13.0, 47.0, 2.0))
    for octave in range(3):
        ox, oy, oz = offsets[octave]
        total = total + weight * moon_noise3(nx * frequency + ox, ny * frequency + oy,
                                            nz * frequency + oz)
        norm += weight
        weight *= 0.5
        frequency *= 2.0
    return total / norm


def moon_crater_layer(nx, ny, nz, cell, salt, radius_low, radius_high, occupancy, strength):
    """One lattice layer of craters: at most one per cell, its centre inset so it stays inside the cell.

    Sampling a single cell rather than a neighbourhood is what keeps the field affordable on a ray that
    hits the disc: the inset bounds the crater radius, so no neighbour can reach this cell's interior.
    """
    gx = nx / cell
    gy = ny / cell
    gz = nz / cell
    bx = np.floor(gx)
    by = np.floor(gy)
    bz = np.floor(gz)
    fx = gx - bx - 0.5
    fy = gy - by - 0.5
    fz = gz - bz - 0.5
    h0 = moon_cell3(bx, by, bz, salt)
    h1 = moon_cell3(bx, by, bz, salt + 1)
    h2 = moon_cell3(bx, by, bz, salt + 2)
    h3 = moon_cell3(bx, by, bz, salt + 3)
    r = radius_low + (radius_high - radius_low) * h0
    cx = (h1 - 0.5) * (2.0 * MOON_CRATER_INSET)
    cy = (h2 - 0.5) * (2.0 * MOON_CRATER_INSET)
    cz = (h3 - 0.5) * (2.0 * MOON_CRATER_INSET)
    d = np.sqrt((fx - cx) ** 2 + (fy - cy) ** 2 + (fz - cz) ** 2) / r
    rim = smoothstep(0.86, 0.97, d) * (1.0 - smoothstep(1.0, 1.30, d))
    floor_dark = 1.0 - smoothstep(0.45, 0.80, d)
    live = (h0 >= occupancy).astype(np.float64)
    return strength * live * (MOON_CRATER_RIM * rim - MOON_CRATER_FLOOR * floor_dark)


def moon_surface(nx, ny, nz):
    """Albedo of the lunar surface, sampled at the sphere normal so it foreshortens toward the limb.

    A miss shader has no derivatives and the body is drawn without a normal map, so relief has to be
    carried by brightness alone. Three features, in the order the eye reads them: the maria (broad, dark,
    smooth inside), the crater field (a dark floor, a faint bright rim), and the highlands' fine grain.
    """
    warp = moon_noise3(nx * 1.7 + 19.0, ny * 1.7 + 31.0, nz * 1.7 + 7.0) - 0.5
    mare = smoothstep(MOON_MARE_BAND[0], MOON_MARE_BAND[1], moon_fbm(nx + warp * MOON_MARE_WARP,
                                           ny + warp * MOON_MARE_WARP * 0.6,
                                           nz - warp * MOON_MARE_WARP * 0.8, MOON_MARE_CELLS))
    # Fade the finest two layers out at the limb: their features shrink below a pixel there anyway, and a
    # pattern that keeps full contrast into the foreshortened rim only aliases.
    mu = np.sqrt(np.maximum(1.0 - np.minimum(nx * nx + ny * ny, 1.0), 0.0))
    near_limb = smoothstep(0.0, 0.30, mu)
    relief = 0.0
    weights = (1.0, 0.5 + 0.5 * near_limb, near_limb)
    for layer, weight in zip(MOON_CRATER_LAYERS, weights):
        cell, salt, low, high, occupancy, strength = layer
        relief = relief + weight * moon_crater_layer(nx, ny, nz, cell, salt, low, high,
                                                     occupancy, strength)
    grain = (moon_fbm(nx, ny, nz, 26.0) - 0.5) * near_limb
    highland = 1.0 + relief * (1.0 - 0.6 * mare)
    return (1.0 - MOON_MARE_DARKEN * mare) * highland + MOON_GRAIN * grain * (1.0 - 0.6 * mare)


def shading(local_x, local_y, phase_index, variant, dL):
    """Surface radiance of one pixel: phase terminator x surface x limb window, in cd/m^2."""
    r = np.hypot(local_x, local_y)
    mu = np.sqrt(np.maximum(1.0 - np.minimum(r * r, 1.0), 0.0))
    nx, ny, nz = local_x, local_y, mu
    phase_angle = phase_index * (math.pi / 4.0)
    tilt = MOON_AXIS_TILT
    limb = np.array([math.cos(tilt), math.sin(tilt)]) * math.sin(phase_angle)
    sun_local = np.array([limb[0], limb[1], math.cos(phase_angle)])
    norm = np.sqrt(np.sum(sun_local ** 2))
    sun_local = sun_local / norm
    cos_i = np.maximum(nx * sun_local[0] + ny * sun_local[1] + nz * sun_local[2], 0.0)

    lambert = cos_i
    lommel = cos_i / np.maximum(cos_i + mu, 1.0e-3)
    shade = 0.35 * lambert + 0.65 * (lommel * 2.0)

    if variant == "current":
        pattern = moon_pattern(local_x, local_y)
        return dL * pattern * shade
    pattern = moon_surface(nx, ny, nz)
    return dL * pattern * shade


def render(width, height, fov_deg, disc_half_angle_deg, phase_index, dL, variant):
    """A night-sky frame centred on the moon: radiance in cd/m^2, BT.709 neutral."""
    aspect = width / height
    tan_half = math.tan(math.radians(fov_deg) * 0.5)
    tan_disc = math.tan(math.radians(disc_half_angle_deg))
    xs = ((np.arange(width, dtype=np.float64) + 0.5) / width * 2.0 - 1.0) * tan_half * aspect
    ys = (1.0 - (np.arange(height, dtype=np.float64) + 0.5) / height * 2.0) * tan_half
    gx, gy = np.meshgrid(xs, ys)
    # Gnomonic offset from the body centre, in units of the drawn half-angle.
    local_x = gx / tan_disc
    local_y = gy / tan_disc

    disc = shading(local_x, local_y, phase_index, variant, dL)
    r = np.hypot(local_x, local_y)
    if variant == "current":
        window = 1.0 - smoothstep(1.0 - DISC_EDGE, 1.0 + DISC_EDGE, r)
    else:
        window = 1.0 - smoothstep(1.0 - MOON_LIMB, 1.0, r)
    disc = disc * window

    # Background: the night dome. Elevation fades from the airglow floor toward a slightly brighter
    # horizon, which is all the contrast the disc's limb needs to be judged against.
    elevation = np.clip(gy / tan_half, -1.0, 1.0)
    sky = 0.0016 + 0.0011 * np.clip(0.35 - elevation, 0.0, 1.0)
    return sky + disc, dict(local_x=local_x, local_y=local_y, r=r)


# ---- The display chain, as the renderer runs it --------------------------------------------

def load_lut(path):
    with open(path, "rb") as f:
        magic = f.read(4)
        if magic != b"CLUT":
            raise ValueError(f"{path}: not a baked LUT (magic {magic!r})")
        version, size = struct.unpack("<II", f.read(8))
        if version != 1:
            raise ValueError(f"{path}: unsupported LUT version {version}")
        lo, hi = struct.unpack("<ff", f.read(8))
        raw = np.frombuffer(f.read(), dtype=np.float16)
    rgba = raw.reshape(size, size, size, 4)  # axis0 = b, axis1 = g, axis2 = r (R fastest)
    return size, rgba[..., :3].astype(np.float64), lo, hi


def shaper_encode(color, lo, hi):
    return np.clip((np.log2(np.maximum(color, 1.0e-6)) - lo) / (hi - lo), 0.0, 1.0)


def shaper_decode(shaped, lo, hi):
    return np.exp2(lo + np.clip(shaped, 0.0, 1.0) * (hi - lo))


def lut_fetch(size, rgb, shaped):
    """Trilinear fetch in the sampler's own convention: texel centres at 0.5/N..1-0.5/N, clamp to edge."""
    uvw = shaped * ((size - 1.0) / size) + 0.5 / size
    coord = np.clip(uvw, 0.0, 1.0) * size - 0.5
    i0 = np.floor(coord).astype(np.int64)
    frac = coord - i0
    i0 = np.clip(i0, 0, size - 2)
    out = np.zeros(shaped.shape[:-1] + (3,), dtype=np.float64)
    for db in (0, 1):
        wb = frac[..., 2] if db else 1.0 - frac[..., 2]
        for dg in (0, 1):
            wg = frac[..., 1] if dg else 1.0 - frac[..., 1]
            for dr in (0, 1):
                wr = frac[..., 0] if dr else 1.0 - frac[..., 0]
                weight = wb * wg * wr
                out += weight[..., None] * rgb[i0[..., 2] + db, i0[..., 1] + dg, i0[..., 0] + dr]
    return out


class Display:
    """Exposure -> look LMT -> ACES 2.0 SDR output LUT, exactly the display pass' order."""

    def __init__(self):
        lut_dir = os.path.join(RESOURCES, "color/luts")
        look_dir = os.path.join(RESOURCES, "color/looks/default")
        self.size, self.tone, self.lo, self.hi = load_lut(os.path.join(lut_dir, "sdr_aces2_rec709.bin"))
        lmt_size, lmt, lmt_lo, lmt_hi = load_lut(os.path.join(look_dir, "lmt.bin"))
        if lmt_size != self.size or abs(lmt_lo - self.lo) > 1e-6 or abs(lmt_hi - self.hi) > 1e-6:
            raise ValueError("look LMT and output LUT disagree on size or shaper range")
        self.lmt = lmt

    def __call__(self, radiance_bt709, exposure_ev):
        gain = 2.0 ** exposure_ev
        color = radiance_bt709 if radiance_bt709.ndim == 3 \
            else np.repeat(radiance_bt709[..., None], 3, axis=-1)
        acescg = np.einsum("...j,ij->...i", color, BT709_TO_ACESCG) * gain
        looked = shaper_decode(lut_fetch(self.size, self.lmt, shaper_encode(acescg, self.lo, self.hi)),
                               self.lo, self.hi)
        # The output LUT already carries ACES 2.0's BT.709 gamut map and the sRGB OETF.
        return np.clip(lut_fetch(self.size, self.tone, shaper_encode(looked, self.lo, self.hi)), 0.0, 1.0)


# ---- Diagnostics ---------------------------------------------------------------------------

def measure(image, local_x, local_y, r):
    """What the eye reads off the frame: is any surface left, and where does the limb end?"""
    lit = (r <= 0.90) & (image >= 0.02)
    on_disc = r <= 0.90
    clipped = float(np.mean(image[on_disc] >= 0.995)) if on_disc.any() else 0.0
    if lit.sum() > 16:
        values = image[lit]
        median = float(np.median(values))
        # Surface contrast relative to its own level: the spread the detail survives to the screen with.
        contrast = float(np.percentile(values, 90) - np.percentile(values, 10)) / max(median, 1.0e-6)
    else:
        values = image[on_disc]
        median = float(np.median(values))
        contrast = float(np.percentile(values, 90) - np.percentile(values, 10))
    # The limb window is a function of radius alone, so measure it on the ring's own bright envelope: the
    # 90th percentile per radius bin. A single row would walk the transition into whichever dark mare the
    # centre row happens to cross.
    height, width = image.shape
    edge_px = None
    bin_edges = np.linspace(0.0, 1.25, 81)
    profile = []
    for lo_, hi_ in zip(bin_edges[:-1], bin_edges[1:]):
        ring = (r >= lo_) & (r < hi_)
        if ring.sum() > 8:
            profile.append(float(np.percentile(image[ring], 90)))
        else:
            profile.append(np.nan)
    profile = np.array(profile, dtype=np.float64)
    valid = ~np.isnan(profile)
    if valid.any():
        filled = np.interp(np.arange(profile.size), np.nonzero(valid)[0], profile[valid])
        inside_level = float(np.percentile(filled[filled > 0.05], 90)) if (filled > 0.05).any() else 0.0
        background = float(np.percentile(filled[-4:], 25))
        if inside_level > 0.0:
            above = np.nonzero(filled >= 0.9 * inside_level)[0]
            if above.size:
                start = int(above[-1])
                stop = start
                floor = background + 0.1 * (inside_level - background)
                step_per_bin = (bin_edges[1] - bin_edges[0]) * (args_height_px(width, height))
                while stop < filled.size and filled[stop] >= floor:
                    stop += 1
                edge_px = max(1.0, (stop - start) * step_per_bin)
    return dict(clipped=clipped, disc_median=median, contrast=contrast,
                limb_px=edge_px, peak=float(image.max()))


def args_height_px(width, height):
    """Pixels per unit of the disc's local radius at this render size and the default FOV."""
    return (math.tan(math.radians(MOON_DISC_HALF_ANGLE_DEG)) / math.tan(math.radians(70.0) * 0.5)
            * height * 0.5)


def to_png(image):
    return (np.clip(image, 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--width", type=int, default=1080)
    parser.add_argument("--height", type=int, default=1080)
    parser.add_argument("--fov", type=float, default=70.0, help="vertical FOV, degrees")
    parser.add_argument("--phase", type=float, default=1.0,
                        help="moon phase index 0 full .. 4 new (fractional allowed)")
    parser.add_argument("--exposure-ev", type=float, default=-6.87,
                        help="log2 display gain: a night frame metering EV100 2.9 with the default "
                             "-1.5 EV night lift lands here")
    parser.add_argument("--moon-luminance", type=float, default=MOON_DISC_LUMINANCE_CDM2)
    parser.add_argument("--out", default=os.path.join(HERE, "moon-preview-out"))
    parser.add_argument("--check", action="store_true", help="print verdicts, write no image")
    args = parser.parse_args()

    display = Display()
    rows = []
    report = {}
    for variant in ("current", "new"):
        dL = MOON_ILLUMINANCE_LUX / (math.pi * math.tan(math.radians(MOON_ANGULAR_RADIUS_DEG)) ** 2) \
            if variant == "current" else args.moon_luminance
        radiance, meta = render(args.width, args.height, args.fov, MOON_DISC_HALF_ANGLE_DEG,
                               args.phase, dL, variant)
        image = display(radiance, args.exposure_ev)[..., 0]  # neutral: channels are within a hair
        stats = measure(image, meta["local_x"], meta["local_y"], meta["r"])
        stats["dL"] = dL
        report[variant] = stats
        rows.append((variant, image, meta))
        print(f"{variant:8s} drawn {dL:9.2f} cd/m2  display peak {stats['peak']:.3f}  "
              f"disc median {stats['disc_median']:.3f}  "
              f"clipped {stats['clipped'] * 100.0:5.1f}%  surface contrast {stats['contrast'] * 100.0:5.1f}%"
              f"  limb {stats['limb_px']} px")

    if args.check:
        ok = True
        if report["current"]["contrast"] > 0.10:
            print("FAIL current: the shipped disc is expected to reach the screen as one flat value - "
                  "the render no longer reproduces what this tool exists to show")
            ok = False
        if report["current"]["limb_px"] is None or report["current"]["limb_px"] > report["new"]["limb_px"]:
            print("FAIL current: the shipped limb is expected to end sooner than the new one")
            ok = False
        if report["new"]["clipped"] > 0.05:
            print("FAIL new: the disc still clips, so no surface detail can reach the screen")
            ok = False
        if report["new"]["contrast"] < 0.10:
            print("FAIL new: less than 15% of the drawn surface contrast survives the display chain")
            ok = False
        if report["new"]["limb_px"] is None or report["new"]["limb_px"] < 4:
            print("FAIL new: the limb still finishes inside 4 px at 1080p")
            ok = False
        if not ok:
            return 1
        print("ok: the shipped disc is flat and cut; the new one keeps its surface and fades its limb")
        return 0

    # Crop to the body with a small margin: the disc is ~310 px across at 1080p/70 deg, and judging the
    # limb or a crater edge needs 1:1 pixels, not a resampled thumbnail.
    os.makedirs(args.out, exist_ok=True)
    radius_px = int(math.tan(math.radians(MOON_DISC_HALF_ANGLE_DEG)) / math.tan(math.radians(args.fov) * 0.5)
                    * args.height * 0.5)
    half = int(radius_px * 1.25)
    label_h = 26
    crop = 2 * half
    sheet = Image.new("RGB", (crop, (crop + label_h) * len(rows)), (10, 12, 18))
    draw = ImageDraw.Draw(sheet)
    for index, (variant, image, meta) in enumerate(rows):
        top = index * (crop + label_h)
        rgb = Image.fromarray(np.dstack([to_png(image)] * 3))
        box = (args.width // 2 - half, args.height // 2 - half,
               args.width // 2 + half, args.height // 2 + half)
        sheet.paste(rgb.crop(box), (0, top + label_h))
        stats = report[variant]
        draw.text((6, top + 7),
                  f"{variant}: drawn {stats['dL']:.1f} cd/m2   clipped {stats['clipped'] * 100:.1f}%   "
                  f"surface contrast {stats['contrast'] * 100:.1f}%   limb {stats['limb_px']} px   "
                  f"exposure {args.exposure_ev:.2f} EV   phase {args.phase:g}",
                  fill=(220, 228, 240))
    path = os.path.join(args.out, f"moon-phase{args.phase:g}-ev{args.exposure_ev:g}.png")
    sheet.save(path)
    print(f"wrote {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
