"""Offscreen renderer for the cloud deck: camera, sky, tone curve, comparison sheets.

Framing is deliberately the reference photograph's — a wide frame, sky filling all but a sliver of
ground, deck receding to the horizon — because "does this look like that" is a question about the
field's texture at every elevation, not about one hero puff.

Color caveat that decides how these images must be read. The deck's ambient light in the shader is
itrpReferenceSky(up) and its direct term is itrpCloudBeam(**cloudLight**.dir), so at a sunset the
model paints *orange* sunlit clouds over a *grey-blue* ambient — its reference atmosphere has no
violet sky. This preview reproduces that faithfully, which is why the shape rounds are rendered at a
higher sun (clouds lit warm-white, gaps blue, bodies legible) and the dusk mood is a separate row.
Color is a stage-2 dial (sunlight / skylight), not a shape dial.
"""

import math
import os

import numpy as np
from PIL import Image, ImageDraw

import deck

REFERENCE = r"C:\Users\mi609\Pictures\Bing_20261205_hp.jpg"

EYE = np.array([0.0, 64.0, 0.0])


def sun_dir(el_deg, az_deg):
    el, az = math.radians(el_deg), math.radians(az_deg)
    d = np.array([math.cos(el) * math.sin(az), math.sin(el), math.cos(el) * math.cos(az)])
    return d / np.linalg.norm(d)


def _dirs(w, h, pitch_deg, yaw_deg, fov_deg):
    fov = math.radians(fov_deg)
    pitch, yaw = math.radians(pitch_deg), math.radians(yaw_deg)
    fwd = np.array([math.cos(pitch) * math.sin(yaw), math.sin(pitch), math.cos(pitch) * math.cos(yaw)])
    right = np.array([math.cos(yaw), 0.0, -math.sin(yaw)])
    up = np.cross(right, fwd)
    u = ((np.arange(w, dtype=np.float32) + 0.5) / w * 2.0 - 1.0) * math.tan(fov / 2) * (w / h)
    v = ((np.arange(h, dtype=np.float32) + 0.5) / h * 2.0 - 1.0) * math.tan(fov / 2)
    d = fwd[None, None, :] + right[None, None, :] * u[None, :, None] + up[None, None, :] * v[:, None, None]
    d = d / np.linalg.norm(d, axis=-1, keepdims=True)
    return [d[..., 0], d[..., 1], d[..., 2]]


def sky_up(light):
    z = np.zeros((1, 1), np.float32)
    return deck.reference_sky((z, z + 1.0, z), tuple(light))[0, 0]


def ground(dx, dy, dz):
    """A flat plain and a soft treeline. Deliberately plain: it only anchors the horizon."""
    haze = np.clip(-dy * 5.0, 0.0, 1.0)
    col = np.array([0.055, 0.062, 0.048]) + np.array([0.10, 0.085, 0.10]) * haze[..., None]
    az = np.arctan2(dx, dz)
    ridge = -0.008 + 0.005 * np.sin(az * 23.0) + 0.003 * np.sin(az * 61.0 + 1.1) + 0.0015 * np.sin(az * 137.0)
    trees = dy < ridge
    return col, trees


def tone(linear, exposure):
    x = np.maximum(linear * exposure, 0.0)
    v = 1.0 - np.exp(-x)
    return np.clip(v, 0.0, 1.0) ** (1.0 / 2.2)


def auto_exposure(sky, dy):
    lum = sky.mean(axis=-1)
    above = dy > 0.02
    if not above.any():
        return 1.0
    # Target: the sky lands where the reference photograph's open sky sits (~0.5 encoded), not at
    # white. The photo's own sky is a dim blue-violet; a preview three stops hot hides every edge.
    return 0.30 / max(float(np.median(lum[above])), 1.0e-6)


def render(p, w, h, pitch=17.0, yaw=-46.0, fov=45.0, sun_el=7.0, sun_az=36.0,
           exposure=None, sun_scale=1.0):
    dirs = _dirs(w, h, pitch, yaw, fov)
    light = sun_dir(sun_el, sun_az)
    sky = deck.reference_sky(tuple(dirs), tuple(light))
    if exposure is None:
        exposure = auto_exposure(sky, dirs[1])
    beam = deck.cloud_beam(tuple(light), 1.0, 1.0 if sun_el >= 0.0 else 0.002) * sun_scale
    out, coverage, coverage_faded = deck.clouds(sky, dirs, EYE, p, tuple(light), beam, sky_up(light))
    return out, coverage, dirs, sky, exposure


def compose(out, dirs, exposure):
    img = tone(out, exposure)
    col, trees = ground(*dirs)
    mask = (dirs[1] <= 0.0) | trees
    return np.where(mask[..., None], col, img)


def stats(coverage, dirs):
    above = dirs[1] > 0.0
    if not above.any():
        return 0.0, 0.0
    c = np.clip(coverage, 0.0, 1.0)[above]
    return float((c > 0.5).mean()), float(c.mean())


def save(arr, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    Image.fromarray((np.clip(arr, 0.0, 1.0) * 255).astype(np.uint8)).save(path)
    print("wrote", path)


def reference_tile(width):
    im = Image.open(REFERENCE).convert("RGB")
    scale = width / im.width
    return im.resize((width, max(1, round(im.height * scale))), Image.LANCZOS)


def sheet(tiles, path, cols, tile_w, bar=24, pad=8, ref_width=None):
    """tiles: (label, float RGB). Tile 0 may be the reference photo instead (PIL image)."""
    tile_h = max(t[1].height if isinstance(t[1], Image.Image) else t[1].shape[0] for t in tiles)
    rows = (len(tiles) + cols - 1) // cols
    W = cols * tile_w + (cols + 1) * pad
    H = rows * (tile_h + bar) + (rows + 1) * pad
    canvas = Image.new("RGB", (W, H), (18, 18, 20))
    draw = ImageDraw.Draw(canvas)
    for i, (label, item) in enumerate(tiles):
        r, c = divmod(i, cols)
        x = pad + c * (tile_w + pad)
        y = pad + r * (tile_h + bar + pad)
        if isinstance(item, Image.Image):
            canvas.paste(item, (x, y + bar))
        else:
            canvas.paste(Image.fromarray((np.clip(item, 0, 1) * 255).astype(np.uint8)), (x, y + bar))
        draw.text((x + 3, y + 5), label, fill=(238, 238, 238))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    canvas.save(path)
    print("wrote", path, canvas.size)
    return canvas

# ---- Twilight stand-in ---------------------------------------------------------------------------
#
# Why this exists. The deck's shader lighting is a daylight model: its ambient sample is
# itrpReferenceSky(up, sunDir), whose whole term is multiplied by exp(min(sunDir.y, 0) * 100), and its
# direct term is itrpCloudBeam(cloudLight.dir) * saturate(cloudLight.dir.y * 40). At t=12800 the sun
# is 12 degrees BELOW the horizon, so the first factor is ~exp(-20.8) and the second is exactly zero:
# measured here, the zenith ambient falls from 0.036 (sunset) to 0.0005 (t=12800) and the beam to 0.
# The deck therefore renders as a grey silhouette no matter what density or sunlight says, and no
# config value can reach the reference picture.
#
# What a fire cloud actually is: the deck sits in the Earth's shadow but the atmosphere BELOW it is
# still lit, so the deck's underside glows warm and its top stays cold violet. The stand-in models
# exactly that split, with no invented texture: the sky is the reference photograph's own measured
# gradient (gaps (0.36,0.38,0.62) overhead to (0.64,0.57,0.77) at the horizon, clouds ~2.4x the sky
# in linear luminance), and the deck's two hemispheres are sampled from that same gradient.
#
# This is a PREVIEW-ONLY model. It is also the specification for the shader fix: replace the zenith
# reference sample with a two-hemisphere query of this renderer's own sky (skyIrradianceLut's up and
# down halves) and the same numbers reproduce in game.

SKY_ZENITH = np.array([0.36, 0.38, 0.62])      # measured, top of the reference frame
SKY_HORIZON = np.array([0.64, 0.57, 0.77])     # measured, just above the treeline
# The sun-side addition, not a colour: the horizon itself is already (0.64,0.57,0.77), and the peach
# band only has to lift it to the brightness of the clouds sitting in it (~0.84,0.70,0.82 measured).
SKY_GLOW = np.array([0.18, 0.11, 0.04])
GROUND_DUSK = np.array([0.045, 0.038, 0.030])


def srgb_to_linear(c):
    c = np.clip(c, 0.0, 1.0)
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def linear_to_srgb(c):
    c = np.clip(c, 0.0, 1.0)
    return np.where(c <= 0.0031308, c * 12.92, 1.055 * c ** (1.0 / 2.4) - 0.055)


def sky_srgb(dirs, sun_az_deg):
    """The reference photograph's sky as a function of elevation and azimuth. Encoded sRGB.

    The measured bands (0.36 overhead, 0.46 at 26 deg, 0.55 at 10 deg, 0.64 at 2 deg) fit an
    exponential in elevation with a 20-degree scale: the brightening is packed into the last few
    degrees above the treeline, which is what makes the upper sky read deep blue.
    """
    dx, dy, dz = dirs
    elev = np.degrees(np.arcsin(np.clip(dy, -1.0, 1.0)))
    t = np.exp(-np.maximum(elev, 0.0) / 20.0)
    col = SKY_ZENITH[None, None, :] + (SKY_HORIZON - SKY_ZENITH)[None, None, :] * t[..., None]
    az = np.arctan2(dx, dz)
    sun_side = np.clip(np.cos(az - math.radians(sun_az_deg)), 0.0, 1.0) ** 2.0
    band = np.exp(-np.maximum(elev, 0.0) / 9.0)
    col = col + SKY_GLOW[None, None, :] * ((0.15 + 0.85 * sun_side) * band)[..., None]
    return np.clip(col, 0.0, 1.0)


def hemisphere_avg(sun_az_deg, up=True, el_steps=14, az_steps=24):
    """Cosine-weighted mean radiance of one half of the sky, in linear units.

    This is the quantity a prefiltered irradiance LUT returns, and it is the only defensible way to
    turn "the sky" into "light on a cloud body": the horizon glow is a narrow bright ring, so a single
    zenith sample sees almost none of it while the deck's underside sits in all of it.
    """
    el = np.linspace(0.0, 85.0, el_steps)
    az = np.linspace(0.0, 360.0, az_steps, endpoint=False)
    sign = 1.0 if up else -1.0
    e = np.deg2rad(el)[:, None] * np.ones((1, az_steps))
    a = np.deg2rad(az)[None, :] * np.ones((el_steps, 1))
    dy = sign * np.sin(e)
    dx = np.cos(e) * np.sin(a)
    dz = np.cos(e) * np.cos(a)
    lin = srgb_to_linear(sky_srgb((dx, dy, dz), sun_az_deg))
    # Solid angle of a band is cos(el) d(el) d(az); the Lambert weight is another cos(el).
    w = np.cos(e) ** 2 * np.sin(e)
    w = w / w.sum()
    return (lin * w[..., None]).sum(axis=(0, 1))


# The deck's two ambient colours ARE the reference photograph's own cloud colours, converted to
# linear: (0.90,0.72,0.84) at the horizon band, (0.66,0.52,0.70) high up. Calibrating the stand-in to
# the target's cloud brightness is the point of a comparison light — the question it must answer is
# "with the deck lit the way the picture's deck is lit, does this FIELD match", not "can I predict the
# absolute radiance of a twilight cloud".
DUSK_LOW = srgb_to_linear(np.array([0.95, 0.72, 0.86]))
DUSK_HIGH = srgb_to_linear(np.array([0.55, 0.44, 0.62]))


# The twilight's directional source. At -12 degrees the sun is in the Earth's shadow for this deck,
# but the air BELOW the deck is still lit, so the deck is backlit from the horizon at the sun's
# azimuth — light arrives from below, near-horizontally. Pointing the model's direct term there
# reproduces three things a two-hemisphere ambient cannot: the bright bases, the shaded tops, and the
# luminous rims (volumeSunScatter's powder term is what lights a thin edge and darkens a thick core).
GLOW_TILT = 0.80           # downward component of the glow direction
GLOW_COLOR = np.array([1.00, 0.60, 0.52])   # linear, the peach band seen through the air below


def glow_dir(sun_az_deg, tilt=GLOW_TILT):
    az = math.radians(sun_az_deg)
    d = np.array([math.sin(az) * math.sqrt(max(0.0, 1.0 - tilt * tilt)), -tilt,
                  math.cos(az) * math.sqrt(max(0.0, 1.0 - tilt * tilt))])
    return d / np.linalg.norm(d)


def dusk_scene(p, w, h, pitch=20.0, yaw=-46.0, fov=55.0, sun_az=36.0, unit_scale=1.45,
               glow=0.040):
    """Render one dusk frame: sky = the reference gradient, deck = two-hemisphere twilight light."""
    dirs = _dirs(w, h, pitch, yaw, fov)
    sky = sky_srgb(dirs, sun_az)
    background = srgb_to_linear(sky)

    dy = dirs[1]
    amb_low = DUSK_LOW * unit_scale
    amb_high = DUSK_HIGH * unit_scale

    az = np.arctan2(dirs[0], dirs[2])
    az_gain = 1.0 + 1.20 * np.clip(np.cos(az - math.radians(sun_az)), 0.0, 1.0) ** 2.0

    light = glow_dir(sun_az)
    beam = srgb_to_linear(GLOW_COLOR) * glow
    out, cov, cov_faded = deck.clouds(background, dirs, EYE, p, tuple(light), beam,
                                      amb_low, ambient_high=amb_high, az_gain=az_gain)

    img = linear_to_srgb(out)
    col, trees = ground(*dirs)
    mask = (dy <= 0.0) | trees
    img = np.where(mask[..., None], GROUND_DUSK * (1.0 + 0.6 * np.clip(-dy, 0, 1))[..., None], img)
    return img, cov, dirs
