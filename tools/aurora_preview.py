"""Offline study of the aurora that `shaders/pipelines/world/sky.slang` draws on a snowy night.

The aurora is a closed-form emission layer over the view direction, so the whole visible result can be
reproduced on the CPU: the curtain field, the night gate, the weather dimming, and then the renderer's
own display chain (exposure -> look LMT -> ACES 2.0 SDR LUT). The display chain is what decides whether
any of that survives to the screen, and the LUTs are read from the packaged resources, not approximated.

The scene around it is a stand-in: a snow plane under a moon that the preview also uses to place its
glow and cast the field's light. What is faithful is the aurora itself, the starfield (ported from
sky.rmiss.slang), and the display transform.

    python tools/aurora_preview.py                 # control + aurora, one sheet
    python tools/aurora_preview.py --check         # behavioural verdicts only
    python tools/aurora_preview.py --time 420 --exposure-ev -5.0

The constants mirrored below are pinned to `sky.slang` and `look.json` by
`tools/test_aurora_preview.py`. Both sides must change together: a value edited on one side and not the
other silently turns the preview's verdict into fiction.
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
except ImportError:  # running as `python tools/aurora_preview.py`
    from moon_preview import Display

# ---- Constants mirrored from sky.slang (test-pinned) ----
AURORA_SHELL = 3.0
AURORA_HEIGHT_SCALE = 2.0
AURORA_DRIFT = 0.012
AURORA_GREEN = (0.00, 0.82, 0.16)
AURORA_TEAL = (0.00, 0.55, 0.38)
AURORA_VIOLET = (0.32, 0.02, 0.55)
AURORA_NIGHT_LOW = -0.10
AURORA_NIGHT_HIGH = 0.02

# ---- Constants mirrored from look.json (test-pinned) ----
AURORA_LUMINANCE_CDM2 = 30.0
NIGHT_AIRGLOW_CDM2 = 0.002
STAR_LUMINANCE_CDM2 = 10.0
MOON_ILLUMINANCE_LUX = 5.0
MOON_ANGULAR_RADIUS_DEG = 1.5
SUN_NOON_SOUTH_TILT_DEG = 30.0

# Preview-only stand-ins, deliberately not shader values. The snow's lighting is a Lambert stand-in;
# the display chain is the real one.
MOON_DIR = np.array([0.36, 0.46, -0.81])
MOON_DIR /= np.linalg.norm(MOON_DIR)


def smoothstep(edge0, edge1, x):
    t = np.clip((x - edge0) / (edge1 - edge0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def _frac(x):
    return x - np.floor(x)


# ---- The shader, ported ---------------------------------------------------------------------------

def aurora_hash(px, py):
    """Hoskins hash, identical to auroraHash() in sky.slang."""
    vx = _frac(px * 0.1031)
    vy = _frac(py * 0.1031)
    vz = _frac(px * 0.1031)
    d = vx * (vy + 33.33) + vy * (vz + 33.33) + vz * (vx + 33.33)
    vx = vx + d
    vy = vy + d
    vz = vz + d
    return _frac((vx + vy) * vz)


def aurora_noise(px, py):
    ix = np.floor(px)
    iy = np.floor(py)
    fx = px - ix
    fy = py - iy
    wx = fx * fx * fx * (fx * (fx * 6.0 - 15.0) + 10.0)
    wy = fy * fy * fy * (fy * (fy * 6.0 - 15.0) + 10.0)
    a = aurora_hash(ix, iy)
    b = aurora_hash(ix + 1.0, iy)
    c = aurora_hash(ix, iy + 1.0)
    d = aurora_hash(ix + 1.0, iy + 1.0)
    lo = a + (b - a) * wx
    hi = c + (d - c) * wx
    return lo * (1.0 - wy) + hi * wy


def aurora_fbm(px, py):
    total = 0.0
    amp = 0.5
    for _ in range(4):
        total = total + amp * aurora_noise(px, py)
        px = px * 2.03 + 19.7
        py = py * 2.03 - 7.3
        amp *= 0.5
    return total * (1.0 / 0.9375)


def aurora_radiance(dirs, sun_y, time_s, luminance):
    """Port of sky.slang auroraRadiance(). `luminance` is already the host's snow/weather-scaled level."""
    x = dirs[..., 0]
    y = dirs[..., 1]
    z = dirs[..., 2]
    out = np.zeros(dirs.shape[:-1] + (3,), dtype=np.float64)
    night = 1.0 - smoothstep(AURORA_NIGHT_LOW, AURORA_NIGHT_HIGH, sun_y)
    if luminance <= 0.0 or night <= 0.0:
        return out

    visible = y > 0.0
    if not visible.any():
        return out

    azimuth = np.arctan2(x, -z)
    horizontal = np.maximum(np.sqrt(x * x + z * z), 0.02)
    u = azimuth * AURORA_SHELL
    h = AURORA_SHELL * AURORA_HEIGHT_SCALE * y / horizontal
    drift = time_s * AURORA_DRIFT
    north = smoothstep(-0.85, 0.95, np.cos(azimuth))

    un = u * 0.9
    warp = aurora_fbm(un * 0.42 + drift * 0.5, h * 0.16 + 2.3)
    warp2 = aurora_fbm(un * 0.13 + 17.0 - drift * 0.2, h * 0.08 + 5.5)
    coord = un + warp * 2.4 + warp2 * 3.6 + 0.55 * np.sin(h * 0.35 + drift * 0.7)
    f = coord - np.floor(coord)
    sheet = smoothstep(0.02, 0.16, f) * (1.0 - smoothstep(0.45, 0.98, f))
    patch = smoothstep(0.36, 0.58, aurora_fbm(un * 0.26 + 5.1 + drift * 0.15, np.full_like(un, 1.7)))
    patch = patch * (0.55 + 0.45 * smoothstep(0.32, 0.58,
                                              aurora_fbm(un * 0.11 - 7.3, h * 0.05 + 2.2)))
    bottom = (0.02 + 0.75 * aurora_fbm(un * 1.35 + 9.2 + drift * 0.3, np.full_like(un, 3.7))
              + 0.25 * np.sin(un * 0.9 + 1.3))
    height = 0.8 + 3.4 * aurora_fbm(un * 0.62 + 13.0, np.full_like(un, 7.3))
    vertical = (smoothstep(bottom, bottom + 0.06, h)
                * (1.0 - smoothstep(bottom + height * 0.55, bottom + height, h)))
    rays = aurora_fbm(un * 5.2 + drift * 0.8, h * 0.13 + 4.0)
    rays = 0.30 + 0.70 * smoothstep(0.22, 0.78, rays)
    fine = aurora_fbm(un * 24.0 + drift * 2.0, h * 0.55 + 8.0)
    rays = rays * (0.65 + 0.35 * smoothstep(0.25, 0.75, fine))
    main = sheet * patch * vertical * rays * north

    u2 = u * 0.62 + 11.0
    h2 = h * 1.15 + 0.4 * AURORA_HEIGHT_SCALE
    coord2 = (u2 * 0.85
              + aurora_fbm(u2 * 0.35 - drift * 0.3, h2 * 0.14 + 6.2) * 2.2
              + 0.4 * np.sin(h2 * 0.3))
    f2 = coord2 - np.floor(coord2)
    sheet2 = smoothstep(0.04, 0.20, f2) * (1.0 - smoothstep(0.50, 1.0, f2))
    patch2 = smoothstep(0.40, 0.62, aurora_fbm(u2 * 0.22 - 3.3, np.full_like(u2, 2.6 + drift * 0.1)))
    bottom2 = 0.25 + 0.70 * aurora_fbm(u2 * 1.1 + 2.9, np.full_like(u2, 8.1))
    height2 = 0.8 + 2.4 * aurora_fbm(u2 * 0.55 + 6.4, np.full_like(u2, 1.2))
    vertical2 = (smoothstep(bottom2, bottom2 + 0.08, h2)
                 * (1.0 - smoothstep(bottom2 + height2 * 0.5, bottom2 + height2, h2)))
    main2 = sheet2 * patch2 * vertical2 * rays * north

    rel = np.clip((h - bottom) / np.maximum(height, 0.3), 0.0, 1.0)
    rel2 = np.clip((h2 - bottom2) / np.maximum(height2, 0.3), 0.0, 1.0)
    green = np.array(AURORA_GREEN)
    teal = np.array(AURORA_TEAL)
    violet = np.array(AURORA_VIOLET)
    color = (green * (1.0 - smoothstep(0.0, 0.35, rel))[..., None]
             + teal * (smoothstep(0.0, 0.35, rel) * (1.0 - smoothstep(0.35, 0.8, rel)))[..., None]
             + violet * (smoothstep(0.35, 0.85, rel) * 0.85)[..., None])
    violet2 = violet * (0.35 + 0.65 * smoothstep(0.1, 0.8, rel2))[..., None]
    horizon_fade = smoothstep(-0.005, 0.03, y)
    radiance = (color * main[..., None] * (1.0 - 0.55 * rel)[..., None]
                + violet2 * main2[..., None] * (1.0 - 0.5 * rel2)[..., None] * 0.30)
    radiance = radiance * (luminance * night * horizon_fade)[..., None]
    out[visible] = radiance[visible]
    return out


# ---- The stars, ported from sky.rmiss.slang -------------------------------------------------------

def _hash13(px, py, pz):
    px = _frac(px * 0.1031)
    py = _frac(py * 0.1031)
    pz = _frac(pz * 0.1031)
    d = px * (pz + 31.32) + py * (py + 31.32) + pz * (px + 31.32)
    px = px + d
    py = py + d
    pz = pz + d
    return _frac((px + py) * pz)


def stars(dirs, star_angle, star_luminance):
    """Cube-map grid of square stars, the same geometry as stars() in sky.rmiss.slang."""
    if star_luminance <= 0.0:
        return np.zeros(dirs.shape[:-1] + (3,), dtype=np.float64)
    noon_tilt = math.radians(SUN_NOON_SOUTH_TILT_DEG)
    axis = np.array([0.0, -math.sin(noon_tilt), math.cos(noon_tilt)])
    angle = -star_angle
    c, s = math.cos(angle), math.sin(angle)
    sdir = (dirs * c + np.cross(axis, dirs) * s
            + axis[None, None, :] * (dirs @ axis)[..., None] * (1.0 - c))
    a = np.abs(sdir)
    ax, ay, az = a[..., 0], a[..., 1], a[..., 2]
    use_x = (ax >= ay) & (ax >= az)
    use_y = (~use_x) & (ay >= az)
    rest = ~(use_x | use_y)
    uv = np.zeros(dirs.shape[:-1] + (2,))
    face = np.zeros(dirs.shape[:-1])
    uv[use_x] = sdir[use_x][:, [1, 2]] / ax[use_x][:, None]
    face[use_x] = np.where(sdir[use_x][:, 0] > 0.0, 0.0, 1.0)
    uv[use_y] = sdir[use_y][:, [0, 2]] / ay[use_y][:, None]
    face[use_y] = 2.0 + (sdir[use_y][:, 1] > 0.0)
    uv[rest] = sdir[rest][:, [0, 1]] / az[rest][:, None]
    face[rest] = 4.0 + (sdir[rest][:, 2] > 0.0)
    cells = 21.0
    gx = uv[..., 0] * cells
    gy = uv[..., 1] * cells
    ix = np.floor(gx)
    iy = np.floor(gy)
    h0 = _hash13(ix, iy, face)
    live = h0 >= 0.86
    sz = 0.045 * (0.6 + 0.8 * _hash13(ix + 53.0, iy + 53.0, face + 53.0))
    inset = sz * 1.5
    cx = inset + (1.0 - 2.0 * inset) * _hash13(ix + 11.0, iy + 11.0, face + 11.0)
    cy = inset + (1.0 - 2.0 * inset) * _hash13(ix + 23.0, iy + 23.0, face + 23.0)
    qx = (gx - np.floor(gx)) - cx
    qy = (gy - np.floor(gy)) - cy
    ang = _hash13(ix + 91.0, iy + 91.0, face + 91.0) * 6.2831853
    cs, sn = np.cos(ang), np.sin(ang)
    rx = cs * qx - sn * qy
    ry = sn * qx + cs * qy
    box = np.maximum(np.abs(rx), np.abs(ry))
    star = (1.0 - smoothstep(sz * 0.6, sz, box)) * live * (dirs[..., 1] > 0.0)
    bright = 0.55 + 0.45 * _hash13(ix + 71.0, iy + 71.0, face + 71.0)
    warm = _hash13(ix + 137.0, iy + 137.0, face + 137.0)[..., None]
    color = (np.array([0.78, 0.60, 0.42]) * (1.0 - warm)
             + np.array([0.50, 0.62, 0.95]) * warm)
    # Stand-in for the atmosphere's transmittance LUT: stars redden and dim toward the horizon.
    extinction = smoothstep(-0.01, 0.16, dirs[..., 1])[..., None]
    return (star * bright * star_luminance)[..., None] * color * extinction


# ---- The preview scene ----------------------------------------------------------------------------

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


def snow_scene(dirs, aurora_radiance_field):
    """Moonlit snow with a low ridge, plus the sky behind it. A stand-in for the traced world."""
    y = dirs[..., 1]
    azimuth = np.arctan2(dirs[..., 0], -dirs[..., 2])
    # A dark night dome: the airglow floor plus a faint moon-scattering glow.
    moon_cos = np.clip(dirs @ MOON_DIR, 0.0, 1.0)
    sky = NIGHT_AIRGLOW_CDM2 * (1.0 + 0.8 * smoothstep(0.3, -0.05, y))
    sky = sky + (0.020 * moon_cos ** 24.0 + 0.006 * moon_cos ** 4.0) * smoothstep(-0.1, 0.2, y)
    ridge = math.radians(-1.2) + 0.030 * (0.5 + 0.5 * np.sin(azimuth * 2.3 + 1.1)) \
        + 0.012 * np.sin(azimuth * 5.1 + 0.4)
    ground = y < ridge
    plane_t = 1.7 / np.maximum(-y, 1.0e-3)
    px = dirs[..., 0] * plane_t
    pz = dirs[..., 2] * plane_t
    grain = 0.5 + 0.5 * aurora_fbm(px * 0.35 + 3.0, pz * 0.35 - 7.0)
    albedo = 0.82 * (0.90 + 0.20 * (grain - 0.5))
    # Snow scatters most of what reaches it back out, so the Lambert stand-in gets a multiple-scattering
    # boost; the point is only that the field reads as moonlit snow, not that this is a measured albedo.
    ndl = max(MOON_DIR[1], 0.0) * (0.85 + 0.30 * grain)
    moon_luminance = MOON_ILLUMINANCE_LUX * ndl * albedo / math.pi * 4.0
    # Aurora ambient: the shader feeds the SH bake with the same layer; this stand-in uses a small
    # share of the peak so the snow under the curtains picks up a green tint.
    aurora_ambient = aurora_radiance_field.max(axis=(0, 1)) * 0.04
    hill = np.array([0.30, 0.38, 0.55]) * 0.010
    ground_radiance = (np.array([0.72, 0.82, 1.0]) * moon_luminance[..., None]
                       + aurora_ambient * np.array([0.15, 0.80, 0.35]))
    # Distance haze toward the sky's own blue at the horizon.
    haze = np.exp(-plane_t * 0.03)
    ground_radiance = ground_radiance * haze[..., None] + (1.0 - haze[..., None]) * np.array(
        [0.010, 0.014, 0.022])
    ground_radiance = ground_radiance * ground[..., None]
    # A dim farther ridge between the plane and the skyline.
    far = (y >= ridge) & (y < ridge + 0.006)
    ground_radiance = ground_radiance + hill * far[..., None]
    return sky[..., None] + ground_radiance


def render(width, height, fov, pitch, exposure_ev, time_s, sun_y, aurora_on, snow=True):
    dirs = view_dirs(width, height, fov, pitch)
    luminance = AURORA_LUMINANCE_CDM2 if (aurora_on and snow) else 0.0
    aurora = aurora_radiance(dirs, sun_y, time_s, luminance)
    scene = (snow_scene(dirs, aurora)
             + stars(dirs, 0.9, STAR_LUMINANCE_CDM2)
             + aurora)
    image = Display()(scene, exposure_ev)
    return scene, np.clip(image, 0.0, 1.0), dirs


# ---- Diagnostics ----------------------------------------------------------------------------------

def measure(image, control_image, radiance):
    """What the eye reads off the frame: coverage, brightness and whether the hue survived ACES."""
    difference = np.abs(image - control_image).max(axis=-1)
    covered = difference > (2.0 / 255.0)
    aurora_pixels = radiance[..., 1] > 0.02
    if aurora_pixels.any():
        values = radiance[aurora_pixels]
        green_dominance = float(np.mean(values[:, 1] / np.maximum(values[:, 0] + values[:, 2], 1.0e-6)))
        peak = float(values.max())
        mean = float(values.mean())
    else:
        green_dominance = 0.0
        peak = 0.0
        mean = 0.0
    return dict(covered=float(covered.mean()), aurora_pixels=float(aurora_pixels.mean()),
                peak=peak, mean=mean, green_dominance=green_dominance,
                clipped=float((image >= 0.995).mean()))


def to_png(image):
    return (np.clip(image, 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--width", type=int, default=1280)
    parser.add_argument("--height", type=int, default=720)
    parser.add_argument("--fov", type=float, default=75.0, help="vertical FOV, degrees")
    parser.add_argument("--pitch", type=float, default=14.0, help="camera pitch, degrees")
    parser.add_argument("--time", type=float, default=0.0, help="aurora pattern time, seconds")
    parser.add_argument("--exposure-ev", type=float, default=-5.0,
                        help="log2 display gain: a snow night meters near -5.8, a sky-only night "
                             "near -6.9")
    parser.add_argument("--sun-y", type=float, default=-0.45,
                        help="sun elevation sine; -0.45 is deep night, 0.2 is day")
    parser.add_argument("--out", default=os.path.join(HERE, "aurora-preview-out"))
    parser.add_argument("--check", action="store_true", help="print verdicts, write no image")
    args = parser.parse_args()

    control_scene, control_image, _ = render(args.width, args.height, args.fov, args.pitch,
                                             args.exposure_ev, args.time, args.sun_y, False)
    scene, image, dirs = render(args.width, args.height, args.fov, args.pitch,
                                args.exposure_ev, args.time, args.sun_y, True)
    stats = measure(image, control_image, scene - control_scene)
    stats["control_peak"] = float(control_image.max())
    stats["peak_display"] = float(image.max())
    print(f"aurora pixels {stats['aurora_pixels'] * 100.0:5.1f}%  display coverage "
          f"{stats['covered'] * 100.0:5.1f}%  radiance peak {stats['peak']:.1f} cd/m2  "
          f"mean {stats['mean']:.2f}  green dominance {stats['green_dominance']:.2f}  "
          f"clipped {stats['clipped'] * 100.0:4.1f}%  display peak {stats['peak_display']:.3f}")

    if args.check:
        ok = True
        small = view_dirs(args.width // 2, args.height // 2, args.fov, args.pitch)
        day = aurora_radiance(small, 0.25, args.time, AURORA_LUMINANCE_CDM2)
        no_snow = aurora_radiance(small, args.sun_y, args.time, 0.0)
        if stats["peak"] <= 0.0:
            print("FAIL: a snowy night produced no aurora at all")
            ok = False
        if float(day.max()) > 0.0:
            print("FAIL: the aurora is still drawn with the sun above the horizon")
            ok = False
        if float(no_snow.max()) > 0.0:
            print("FAIL: the aurora is drawn without the snow gate")
            ok = False
        if stats["covered"] < 0.08:
            print("FAIL: the aurora barely reaches the display (<8% of pixels)")
            ok = False
        if stats["green_dominance"] < 1.2:
            print("FAIL: the green channel does not dominate; the curtains lost their hue")
            ok = False
        if stats["clipped"] > 0.10:
            print("FAIL: more than 10% of the frame clips; the authored level is too high")
            ok = False
        if not ok:
            return 1
        print("ok: snowy-night aurora is drawn, night-gated, snow-gated, green and inside the display")
        return 0

    os.makedirs(args.out, exist_ok=True)
    label_h = 26
    sheet = Image.new("RGB", (args.width, (args.height + label_h) * 3), (10, 12, 18))
    draw = ImageDraw.Draw(sheet)
    rows = [
        ("control: no aurora", control_image),
        (f"aurora t={args.time:g}s", image),
        (f"aurora t={args.time + 420:g}s", render(args.width, args.height, args.fov, args.pitch,
                                                  args.exposure_ev, args.time + 420, args.sun_y,
                                                  True)[1]),
    ]
    for index, (label, frame) in enumerate(rows):
        top = index * (args.height + label_h)
        sheet.paste(Image.fromarray(to_png(frame)), (0, top + label_h))
        draw.text((8, top + 7),
                  f"{label}   exposure {args.exposure_ev:.2f} EV   "
                  f"sun y {args.sun_y:.2f}   FOV {args.fov:g}",
                  fill=(220, 228, 240))
    path = os.path.join(args.out, f"aurora-ev{args.exposure_ev:g}-t{args.time:g}.png")
    sheet.save(path)
    print(f"wrote {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
