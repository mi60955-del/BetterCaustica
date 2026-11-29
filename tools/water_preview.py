"""Offline study of the water wave field that `shaders/pipelines/world/water.slang` evaluates.

The field is a sum of band-limited plane waves whose phase carries a low-frequency noise warp, and two of
its properties can only be judged by looking at it: whether the far sea is still smooth once a pixel
spans several wavelengths, and whether the pattern belongs to the world rather than to the terrain rebase
origin. Both depend on the host as much as on the shader — the footprint that drives the level-of-detail
fade, the per-heading anchor phases, the clock phases and the noise-lattice shift all come from
`RtWaterWaves` — so this tool ports both sides and measures them.

    python tools/water_preview.py            # image sheet
    python tools/water_preview.py --check    # behavioural verdicts

The constants mirrored below are pinned to the shader and to `RtWaterWaves` by
`tools/test_water_preview.py`.
"""

import argparse
import json
import math
import os

import numpy as np
from PIL import Image, ImageDraw

# ---- Constants mirrored from water.slang (test-pinned) ----
WAVE_BANDS = 7
WAVE_PER_BAND = 3
WAVE_SLOPE = 0.055
WAVE_WARP = 4.0
WAVE_WARP_CELLS = 3.0
WAVE_INV_SQRT_PER_BAND = 0.5773503
WAVE_RELIEF_CAP = 0.25
WAVE_BAND_LAMBDA = np.array([1.25, 2.44, 4.75, 9.27, 18.07, 35.3, 68.8], np.float32)
WAVE_BAND_DIR = np.array([
    (0.825336, 0.564642), (-0.989987, 0.141156), (0.634636, -0.772811),
    (0.054066, 0.998537), (-0.714369, -0.699770), (0.999441, 0.033439),
    (-0.759544, 0.650455)], np.float32)
WAVE_BAND_WARP_DIR = np.array([
    (-0.801144, 0.598472), (0.186476, -0.982459), (0.526140, 0.850398),
    (-0.962395, -0.271654), (0.893140, -0.449779), (-0.354752, 0.934960),
    (-0.369973, -0.929042)], np.float32)
WAVE_HEADING_ROT = np.array([
    (0.540302, -0.841471), (1.000000, 0.000000), (0.540302, 0.841471)], np.float32)
WAVE_PHASE = np.array([
    0.807830, 3.137055, 3.779326, 0.180258, 0.929447, 5.832122, 0.442466, 0.815394,
    5.958523, 3.907410, 2.318452, 3.213158, 4.164765, 1.729816, 0.866879, 4.951399,
    4.212000, 3.219393, 5.131706, 3.449942, 6.163262], np.float32)
WATER_FOOTPRINT_MIN_COS = 1.0 / 64.0
WATER_LOD_INNER = 0.25
WATER_LOD_OUTER = 0.5
WATER_REFLECT_MIN_Y = 0.02

# ---- Host-side numbers mirrored from RtWaterWaves (test-pinned) ----
WAVE_G = 9.81
WAVE_SPEED = 0.8

# The rules this change replaced, kept so the checks can measure them side by side.
LEGACY_FOOTPRINT_MIN_COS = 0.2
LEGACY_ANCHOR_MASK = 4095
LEGACY_CLOCK_WRAP = 3600.0

PI = np.float32(math.pi)
F32 = np.float32


# ---------------------------------------------------------------- shader mirror

def _smoothstep(edge0, edge1, x):
    t = np.clip((np.asarray(x, np.float32) - F32(edge0)) / F32(edge1 - edge0), 0.0, 1.0)
    return t * t * (F32(3.0) - F32(2.0) * t)


def wave_lod_weight(wavelength, footprint):
    """One while a wavelength spans four pixels, zero once it spans two."""
    cycles = np.maximum(np.asarray(footprint, np.float32), F32(0.0)) / max(float(wavelength), 1.0e-4)
    return F32(1.0) - _smoothstep(WATER_LOD_INNER, WATER_LOD_OUTER, cycles)


def water_projected_footprint(cone_width, cos_to_normal, min_cos=WATER_FOOTPRINT_MIN_COS):
    """Pixel footprint on a horizontal surface: `cone / |cos|`, floored so the horizon stays finite."""
    return np.maximum(np.asarray(cone_width, np.float32), F32(0.0)) / np.maximum(
        np.abs(np.asarray(cos_to_normal, np.float32)), F32(min_cos))


def _cells(cx, cy, channel):
    """water.slang waveCell: a wrapping 32-bit integer hash, then a signed unit value."""
    n = (cx.astype(np.uint32) * np.uint32(1619) + cy.astype(np.uint32) * np.uint32(31337)
         + np.uint32(channel * 6971))
    n = (n << np.uint32(13)) ^ n
    n = n * (n * n * np.uint32(15731) + np.uint32(789221)) + np.uint32(1376312589)
    n = n & np.uint32(0x7FFFFFFF)
    return n.astype(np.float32) * F32(2.0 / 2147483648.0) - F32(1.0)


def wave_noise(coord, channel, cell_offset):
    """Quintic value noise and its gradient with respect to `coord`, in lattice cells."""
    coord = np.asarray(coord, np.float32)
    i0 = np.floor(coord)
    f = coord - i0
    w = f * f * f * (f * (f * F32(6.0) - F32(15.0)) + F32(10.0))
    dw = F32(30.0) * f * f * (f - F32(1.0)) * (f - F32(1.0))
    c = i0.astype(np.int64) + np.asarray(cell_offset, np.int64)
    v00 = _cells(c[..., 0], c[..., 1], channel)
    v10 = _cells(c[..., 0] + 1, c[..., 1], channel)
    v01 = _cells(c[..., 0], c[..., 1] + 1, channel)
    v11 = _cells(c[..., 0] + 1, c[..., 1] + 1, channel)
    value = (v00 + (v10 - v00) * w[..., 0]) * (F32(1.0) - w[..., 1]) \
        + (v01 + (v11 - v01) * w[..., 0]) * w[..., 1]
    grad_x = dw[..., 0] * ((v10 - v00) * (F32(1.0) - w[..., 1]) + (v11 - v01) * w[..., 1])
    grad_y = dw[..., 1] * ((v01 - v00) * (F32(1.0) - w[..., 0]) + (v11 - v10) * w[..., 0])
    return value, np.stack([grad_x, grad_y], axis=-1)


class Push:
    """The three per-band arrays the host writes into `WorldPush`."""

    def __init__(self, phase, previous, cell):
        self.phase = phase
        self.previous = previous
        self.cell = cell


def _wrap(phase):
    """Reduce to [0, 2pi), the way RtWaterWaves stores a pushed phase."""
    wrapped = phase - math.floor(phase / (2.0 * math.pi)) * 2.0 * math.pi
    if wrapped < 0.0:
        wrapped += 2.0 * math.pi
    return 0.0 if wrapped >= 2.0 * math.pi else wrapped


def wave_frame(origin, clock, previous_clock, scale=1.0, rate=1.0):
    """Port of `RtWaterWaves.frame`: fold the rebase origin into per-band phases and lattice shifts."""
    block_x, block_y, block_z = (int(v) for v in origin)
    scale = max(float(scale), 0.01)
    rate = max(float(rate), 0.0)
    # The shader's domain is (worldXZ - originXZ) - (worldY - originY), so the origin reaches the field
    # as the single vector (originX - originY, originZ - originY).
    origin_x = float(block_x) - float(block_y)
    origin_z = float(block_z) - float(block_y)
    phase = np.zeros((WAVE_BANDS, 4), np.float32)
    previous = np.zeros((WAVE_BANDS, 4), np.float32)
    cell = np.zeros((WAVE_BANDS, 2), np.int32)
    for b in range(WAVE_BANDS):
        lam = float(WAVE_BAND_LAMBDA[b]) * scale
        k = 2.0 * math.pi / lam
        cell_blocks = lam * WAVE_WARP_CELLS
        omega = math.sqrt(WAVE_G * k)
        band_clock = rate * omega * WAVE_SPEED
        anchors = []
        for j in range(WAVE_PER_BAND):
            cs = WAVE_HEADING_ROT[j]
            dx = float(cs[0]) * float(WAVE_BAND_DIR[b][0]) - float(cs[1]) * float(WAVE_BAND_DIR[b][1])
            dz = float(cs[1]) * float(WAVE_BAND_DIR[b][0]) + float(cs[0]) * float(WAVE_BAND_DIR[b][1])
            anchors.append(_wrap(k * (dx * origin_x + dz * origin_z)))
        cell_x = origin_x / cell_blocks
        cell_z = origin_z / cell_blocks
        base_x = math.floor(cell_x)
        base_z = math.floor(cell_z)
        phase[b] = (anchors[0], anchors[1], anchors[2], _wrap(-band_clock * clock))
        previous[b] = (_wrap(-band_clock * previous_clock), cell_x - base_x, cell_z - base_z, 0.0)
        cell[b] = (base_x, base_z)
    return Push(phase, previous, cell)


def _band_terms(b, scale, footprint):
    """Per-band values the shader derives once: wavelength, wavenumber, noise cell, LOD weight."""
    lam = F32(float(WAVE_BAND_LAMBDA[b]) * scale)
    return lam, F32(2.0) * PI / lam, lam * F32(WAVE_WARP_CELLS), wave_lod_weight(float(lam), footprint)


def wave_field(local_xz, local_y, push, footprint, previous=False, scale=1.0):
    """Port of `waveField`: height and gradient of the whole field at one rebased position."""
    xz = np.asarray(local_xz, np.float32)
    y = np.asarray(local_y, np.float32)
    q = xz - y[..., None]
    shape = q.shape[:-1]
    q = q.reshape(-1, 2)
    n = q.shape[0]
    height = np.zeros(n, np.float32)
    grad = np.zeros((n, 2), np.float32)
    for b in range(WAVE_BANDS):
        lam, k, cell, lod = _band_terms(b, scale, footprint)
        if np.all(np.asarray(lod) <= 0.0):
            continue
        clock = F32(push.previous[b, 0]) if previous else F32(push.phase[b, 3])
        coord = q / cell + WAVE_BAND_WARP_DIR[b] * F32(3.7 * b) + push.previous[b, 1:3]
        value, wgrad = wave_noise(coord, b + 1, push.cell[b])
        warp = F32(WAVE_WARP) * value
        gwarp = (F32(WAVE_WARP) / cell) * wgrad
        amp = np.broadcast_to(F32(WAVE_SLOPE) / k * F32(WAVE_INV_SQRT_PER_BAND)
                              * np.asarray(lod, np.float32), (n,))
        for j in range(WAVE_PER_BAND):
            cs = WAVE_HEADING_ROT[j]
            d = np.array([cs[0] * WAVE_BAND_DIR[b][0] - cs[1] * WAVE_BAND_DIR[b][1],
                          cs[1] * WAVE_BAND_DIR[b][0] + cs[0] * WAVE_BAND_DIR[b][1]], np.float32)
            psi = k * (q @ d) + clock + F32(push.phase[b, j]) \
                + WAVE_PHASE[b * WAVE_PER_BAND + j] + warp
            height += amp * np.sin(psi)
            grad += (amp * np.cos(psi))[:, None] * (k * d[None, :] + gwarp)
    return height.reshape(shape), grad.reshape(shape + (2,))


def apply_water_waves(local_xz, local_y, ray_dir, push, footprint, scale=1.0):
    """Port of `applyWaterWaves`: the perturbed normal of a horizontal water surface."""
    xz = np.asarray(local_xz, np.float32)
    ray_y = np.asarray(ray_dir[..., 1], np.float32)
    height, _ = wave_field(xz, local_y, push, footprint, scale=scale)
    travel = np.clip(height * F32(scale) / np.maximum(-ray_y, F32(0.25)),
                     -F32(WAVE_RELIEF_CAP), F32(WAVE_RELIEF_CAP))
    domain = xz - np.asarray(ray_dir[..., :2], np.float32) * travel[..., None]
    _, tilt = wave_field(domain, local_y, push, footprint, scale=scale)
    tilt = tilt * F32(scale)
    up = np.stack([-tilt[..., 0], np.ones_like(tilt[..., 0]), -tilt[..., 1]], axis=-1)
    return up / np.linalg.norm(up, axis=-1, keepdims=True)


def legacy_field(world_xz, world_y, block, clock, footprint, scale=1.0):
    """The field as it was anchored: `hitPos.xz + (block & 4095)` as domain, a wrapped clock, no lattice
    shift. Kept only to measure what the two fixes change."""
    xz = np.asarray(world_xz, np.float32) - np.array(block[:2], np.float32)
    surface_y = np.asarray(world_y, np.float32) - F32(block[1])
    anchor = np.array([block[0] & LEGACY_ANCHOR_MASK, block[2] & LEGACY_ANCHOR_MASK], np.float32)
    q = (xz + anchor) - surface_y[..., None]
    shape = q.shape[:-1]
    q = q.reshape(-1, 2)
    n = q.shape[0]
    height = np.zeros(n, np.float32)
    grad = np.zeros((n, 2), np.float32)
    for b in range(WAVE_BANDS):
        lam, k, cell, lod = _band_terms(b, scale, footprint)
        if np.all(np.asarray(lod) <= 0.0):
            continue
        clock_phase = -F32(math.sqrt(WAVE_G * float(k))) * F32(clock) * F32(WAVE_SPEED)
        coord = q / cell + WAVE_BAND_WARP_DIR[b] * F32(3.7 * b)
        value, wgrad = wave_noise(coord, b + 1, np.zeros(2, np.int64))
        warp = F32(WAVE_WARP) * value
        gwarp = (F32(WAVE_WARP) / cell) * wgrad
        amp = np.broadcast_to(F32(WAVE_SLOPE) / k * F32(WAVE_INV_SQRT_PER_BAND)
                              * np.asarray(lod, np.float32), (n,))
        for j in range(WAVE_PER_BAND):
            cs = WAVE_HEADING_ROT[j]
            d = np.array([cs[0] * WAVE_BAND_DIR[b][0] - cs[1] * WAVE_BAND_DIR[b][1],
                          cs[1] * WAVE_BAND_DIR[b][0] + cs[0] * WAVE_BAND_DIR[b][1]], np.float32)
            psi = k * (q @ d) + clock_phase + WAVE_PHASE[b * WAVE_PER_BAND + j] + warp
            height += amp * np.sin(psi)
            grad += (amp * np.cos(psi))[:, None] * (k * d[None, :] + gwarp)
    return height.reshape(shape), grad.reshape(shape + (2,))


def origin_xz(origin):
    """The horizontal part of a (blockX, blockY, blockZ) rebase origin."""
    return np.array([origin[0], origin[2]], np.float32)


def origin_y(origin):
    return F32(origin[1])


def new_height(world_xz, world_y, origin, clock, footprint, scale=1.0):
    """Height of the current field at an absolute world position seen from one rebase origin."""
    local = np.asarray(world_xz, np.float32) - origin_xz(origin)
    height, _ = wave_field(local, F32(world_y - origin_y(origin)),
                           wave_frame(origin, clock, clock, scale), footprint, scale=scale)
    return height


# ------------------------------------------------------------------ camera and shading

EYE_HEIGHT = 3.0
FOV_DEGREES = 45.0


def camera_rays(res, pitch_deg=-1.2, fov_degrees=FOV_DEGREES, jitter=None):
    """Rays through the sea from an eye at the origin looking at the horizon."""
    width, height = res
    xs = (np.arange(width, dtype=np.float32) + 0.5) / width * 2.0 - 1.0
    ys = 1.0 - (np.arange(height, dtype=np.float32) + 0.5) / height * 2.0
    if jitter is not None:
        xs = xs + F32(jitter[0] * 2.0 / width)
        ys = ys + F32(jitter[1] * 2.0 / height)
    tan_v = math.tan(math.radians(fov_degrees) * 0.5)
    pitch = math.radians(pitch_deg)
    forward = np.array([0.0, math.sin(pitch), -math.cos(pitch)], np.float32)
    right = np.array([1.0, 0.0, 0.0], np.float32)
    up = np.array([0.0, math.cos(pitch), math.sin(pitch)], np.float32)
    dirs = (forward[None, None, :] + right[None, None, :] * (xs * tan_v * width / height)[None, :, None]
            + up[None, None, :] * (ys * tan_v)[:, None, None]).astype(np.float32)
    return dirs / np.linalg.norm(dirs, axis=-1, keepdims=True)


def _sea_view(dirs, res, origin, camera, clock, mode, scale=1.0, footprint=None):
    """Sea hit, footprint, normal and sky mask for every ray, from one camera and one rebase origin.

    `camera` is the world position of the eye and `origin` is the rebase origin the field is evaluated
    from. They are separate so the same water can be rendered from two origins, which is the only way to
    see whether the field moves when the host rebases.
    """
    flatten = dirs.reshape(-1, 3)
    down = flatten[:, 1] < -1.0e-4
    distance = np.where(down, -F32(EYE_HEIGHT) / np.where(down, flatten[:, 1], F32(-1.0)), F32(0.0))
    hit = flatten * distance[:, None] + np.array([0.0, EYE_HEIGHT, 0.0], np.float32)
    if footprint is None:
        pixel_angle = F32(2.0 * math.tan(math.radians(FOV_DEGREES) * 0.5) / res[1])
        min_cos = LEGACY_FOOTPRINT_MIN_COS if mode != "new" else WATER_FOOTPRINT_MIN_COS
        footprint = water_projected_footprint(distance * pixel_angle, -flatten[:, 1], min_cos)
    world = hit + np.array(camera, np.float32)
    if mode == "legacy-field":
        def field(xz, y):
            return legacy_field(xz, y, origin, clock, footprint, scale)
    else:
        push = wave_frame(origin, clock, clock, scale)

        def field(xz, y):
            return wave_field(xz, y, push, footprint, scale=scale)

    local_xz = world[:, :2] - origin_xz(origin)
    local_y = world[:, 1] - origin_y(origin)
    if mode == "legacy-field":
        # The old field addressed world positions itself, so hand it the world domain unchanged.
        local_xz, local_y = world[:, :2], world[:, 1]
    normal = _normal_from_field(field, local_xz, local_y, flatten, scale)
    return flatten, down, footprint, normal


def _normal_from_field(field, xz, y, ray_dir, scale=1.0):
    """Port of `applyWaterWaves`: shorten the domain by the crest the ray crosses, then perturb the normal."""
    ray_y = np.asarray(ray_dir[..., 1], np.float32)
    height, _ = field(xz, y)
    travel = np.clip(height * F32(scale) / np.maximum(-ray_y, F32(0.25)),
                     -F32(WAVE_RELIEF_CAP), F32(WAVE_RELIEF_CAP))
    domain = xz - np.asarray(ray_dir[..., :2], np.float32) * travel[..., None]
    _, tilt = field(domain, y)
    tilt = tilt * F32(scale)
    up = np.stack([-tilt[..., 0], np.ones_like(tilt[..., 0]), -tilt[..., 1]], axis=-1)
    return up / np.linalg.norm(up, axis=-1, keepdims=True)


def _sea_samples(dirs, res, origin, clock, mode, scale=1.0, footprint=None):
    """Tilt, sea mask and footprint for every ray, from the sea hit point."""
    flatten, down, footprint, normal = _sea_view(dirs, res, origin, (0.0, 0.0, 0.0), clock, mode,
                                                 scale, footprint)
    tilt = np.stack([-normal[:, 0] / np.maximum(normal[:, 1], 1.0e-6),
                     -normal[:, 2] / np.maximum(normal[:, 1], 1.0e-6)], axis=-1)
    return tilt, down, footprint


def shade_sea(dirs, res, origin, clock, mode, scale=1.0, camera=(0.0, 0.0, 0.0)):
    """Sky reflection through a Fresnel term, plus a sun glint; sky where a ray misses the sea."""
    flatten, down, footprint, normal = _sea_view(dirs, res, origin, camera, clock, mode, scale)
    cos_theta = np.clip(-np.sum(flatten * normal, axis=-1), 0.0, 1.0)
    fresnel = 0.02 + 0.98 * (1.0 - cos_theta) ** 5.0
    reflected = flatten - 2.0 * np.sum(flatten * normal, axis=-1)[:, None] * normal
    reflected[:, 1] = np.maximum(reflected[:, 1], F32(WATER_REFLECT_MIN_Y))
    reflected /= np.linalg.norm(reflected, axis=-1, keepdims=True)
    elevation = np.clip(reflected[:, 1], 0.0, 1.0) ** 0.55
    sky = (np.array([0.62, 0.70, 0.80], np.float32) * (1.0 - elevation[:, None])
           + np.array([0.16, 0.34, 0.66], np.float32) * elevation[:, None])
    colour = sky * fresnel[:, None] + np.array([0.03, 0.07, 0.09], np.float32) * (1.0 - fresnel[:, None])
    sun = np.array([0.35, 0.55, 1.0], np.float32)
    sun /= np.linalg.norm(sun)
    glint = np.clip(reflected @ sun, 0.0, 1.0) ** 900.0
    colour = colour + 6.0 * glint[:, None]
    sky_gap = (np.array([0.62, 0.70, 0.80], np.float32) * (1.0 - np.clip(flatten[:, 1], 0, 1) ** 0.55)[:, None]
               + np.array([0.16, 0.34, 0.66], np.float32) * np.clip(flatten[:, 1], 0, 1)[:, None] ** 0.55)
    colour = np.where(down[:, None], colour, sky_gap)
    return colour.reshape(res[1], res[0], 3)


def alive_band_map(res, origin, clock, mode, scale=1.0):
    """Colour each sea pixel by which band is still alive there, weighted by its amplitude."""
    dirs = camera_rays(res)
    flatten = dirs.reshape(-1, 3)
    down = flatten[:, 1] < -1.0e-4
    distance = np.where(down, -F32(EYE_HEIGHT) / np.where(down, flatten[:, 1], F32(-1.0)), F32(0.0))
    pixel_angle = F32(2.0 * math.tan(math.radians(FOV_DEGREES) * 0.5) / res[1])
    min_cos = WATER_FOOTPRINT_MIN_COS if mode == "new" else LEGACY_FOOTPRINT_MIN_COS
    footprint = water_projected_footprint(distance * pixel_angle, -flatten[:, 1], min_cos)
    colours = np.array([
        (0.95, 0.35, 0.30), (0.95, 0.62, 0.25), (0.90, 0.88, 0.30), (0.45, 0.85, 0.45),
        (0.35, 0.75, 0.95), (0.45, 0.55, 0.95), (0.85, 0.55, 0.95)], np.float32)
    image = np.zeros((flatten.shape[0], 3), np.float32)
    level = np.zeros(flatten.shape[0], np.float32)
    for b in reversed(range(WAVE_BANDS)):
        lam, _, _, lod = _band_terms(b, scale, footprint)
        lod = np.broadcast_to(np.asarray(lod, np.float32), (flatten.shape[0],))
        alive = lod > 0.05
        # Paint the shortest band still carrying weight, so the colour is the finest detail left in the
        # pixel; the brightness says how many bands are still there.
        image[alive] = colours[b]
        level += alive.astype(np.float32)
    image = image * np.sqrt(level / F32(WAVE_BANDS))[:, None]
    image = np.where(down[:, None], image, np.array([0.10, 0.12, 0.16], np.float32))
    return image.reshape(res[1], res[0], 3)


# ------------------------------------------------------------------------- image sheet

def to_u8(image):
    return (np.clip(np.asarray(image, np.float32), 0.0, 1.0) ** (1.0 / 2.2) * 255.0 + 0.5).astype(np.uint8)


def label_panel(image, text):
    panel = Image.fromarray(to_u8(image)).convert("RGB")
    draw = ImageDraw.Draw(panel)
    box = draw.textbbox((0, 0), text)
    draw.rectangle((0, 0, box[2] + 8, box[3] + 6), fill=(16, 16, 16))
    draw.text((4, 3), text, fill=(235, 235, 235))
    return panel


def sheet(panels, cols, pad=4):
    width = max(panel.width for panel in panels)
    height = max(panel.height for panel in panels)
    rows = (len(panels) + cols - 1) // cols
    out = Image.new("RGB", (cols * width + pad * (cols + 1), rows * height + pad * (rows + 1)),
                    (24, 24, 24))
    for i, panel in enumerate(panels):
        out.paste(panel, (pad + (i % cols) * (width + pad), pad + (i // cols) * (height + pad)))
    return out


# ----------------------------------------------------------------------------- checks

def _span(values):
    """Peak-to-peak of a zero-mean field: the natural scale to report an error against."""
    return float(np.max(np.abs(values)))


def alias_error(mode, res, origin, clock, taps=4, scale=1.0):
    """RMS difference between the point-sampled sea and its own supersampled mean, in slope units.

    A pixel that spans several wavelengths cannot be represented by one sample; the difference between
    that sample and the average over the pixel is exactly the shimmer the level-of-detail fade exists to
    remove, so this is the quantity a footprint that under-reports the grazing stretch leaves behind.
    """
    dirs = camera_rays(res)
    tilt, down, footprint = _sea_samples(dirs, res, origin, clock, mode, scale)
    taps_total = taps * taps
    accumulated = np.zeros_like(tilt)
    for sy in range(taps):
        for sx in range(taps):
            offset = camera_rays(res, jitter=((sx + 0.5) / taps - 0.5, (sy + 0.5) / taps - 0.5))
            sub, _, _ = _sea_samples(offset, res, origin, clock, mode, scale, footprint=footprint)
            accumulated += sub
    reference = accumulated / taps_total
    mask = down & (footprint > 0.0)
    error = np.sqrt(np.mean(np.sum((tilt - reference) ** 2, axis=-1)[mask]))
    magnitude = np.sqrt(np.mean(np.sum(reference ** 2, axis=-1)[mask])) + 1.0e-9
    return float(error), float(error / magnitude), float(np.max(footprint[mask]))


def run_checks(res=(160, 90)):
    """Behavioural verdicts: what the two fixes must hold, measured on the ported field."""
    report = []

    def record(name, passed, detail):
        report.append({"name": name, "pass": bool(passed), "detail": detail})
        print(f"{'PASS ' if passed else 'FAIL '}{name}: {detail}")

    # 1. The footprint keeps its grazing stretch. The old floor capped the stretch at 5x however edge-on
    #    the ray was; the new one still reports 64x, which is where the level-of-detail fade needs it.
    depth = np.array([10.0, 30.0, 100.0, 300.0, 1000.0], np.float32)
    cos = np.array([0.3, 0.1, 0.03, 0.01, 0.003], np.float32)
    cone = depth * np.float32(0.01)
    new_fp = water_projected_footprint(cone, cos)
    old_fp = water_projected_footprint(cone, cos, LEGACY_FOOTPRINT_MIN_COS)
    growth = float(new_fp[-1] / old_fp[-1])
    record("footprint-grazing", growth > 8.0,
           f"at 1000 blocks and a 0.003 cosine the footprint is {growth:.1f}x the floored one "
           f"({new_fp[-1]:.1f} vs {old_fp[-1]:.1f} blocks)")

    # 2. The bands retire in order. Once a pixel spans a wavelength the band must be gone; the old floor
    #    left several of them at full weight over one stretch of sea, the new footprint retires them.
    near = 40.0
    near_cone = np.float32(near * 0.01)
    new_near = float(water_projected_footprint(near_cone, np.float32(0.075)))
    old_near = float(water_projected_footprint(near_cone, np.float32(0.075), LEGACY_FOOTPRINT_MIN_COS))
    keep_new = [float(lam) for lam in WAVE_BAND_LAMBDA
                if float(wave_lod_weight(float(lam), new_near)) > 0.2]
    keep_old = [float(lam) for lam in WAVE_BAND_LAMBDA
                if float(wave_lod_weight(float(lam), old_near)) > 0.2]
    record("lod-band-count", len(keep_new) < len(keep_old) and len(keep_new) >= 1,
           f"at 40 blocks over a 0.075 cosine the footprint is {new_near:.1f} blocks "
           f"(floored: {old_near:.1f}) and {len(keep_new)} bands keep half their amplitude "
           f"(floored footprint: {len(keep_old)}): {[f'{lam:g}' for lam in keep_new]} vs "
           f"{[f'{lam:g}' for lam in keep_old]}")

    # 3. The pattern belongs to the world: the same point, evaluated from different rebase origins
    #    (a plain rebase, a rebase that crosses x=0 and z=0, one 4096 blocks out, and a vertical rebase).
    clock = 1234.5
    world = np.array([[0.0, 0.0], [12.0, -340.0], [-77.0, 55.0], [4000.0, 4000.0]], np.float32)
    world_y = 62.0
    origins = [(0, 62, 0), (4096, 62, 4096), (-8192, 62, 4000), (100, -64, 100), (-40000, 128, 33000)]
    heights = []
    for origin in origins:
        local = world - origin_xz(origin)
        push = wave_frame(origin, clock, clock - 1.0 / 60.0)
        heights.append(wave_field(local, F32(world_y - origin_y(origin)), push, F32(1.0))[0])
    spread = max(_span(h - heights[0]) for h in heights[1:])
    record("origin-invariant", spread < 5.0e-3,
           f"across {len(origins)} origins the same world point differs by {spread:.2e} blocks "
           f"(field span {_span(heights[0]):.3f})")

    # 4. The pattern is still the authored one: for the same world point, the phase rebuilt from the
    #    rebased domain plus the pushed anchor must equal the world-locked `k d . q_world + clock`, and the
    #    pushed lattice shift must land the warp on exactly the world-locked cells.
    local = world - origin_xz(origins[0])
    push = wave_frame(origins[0], clock, clock)
    q_local = local - F32(world_y - origin_y(origins[0]))
    q_world = np.stack([world[:, 0] - world_y, world[:, 1] - world_y], -1).astype(np.float32)
    worst_phase = 0.0
    worst_noise = 0.0
    for b in range(WAVE_BANDS):
        lam, k, cell, _ = _band_terms(b, 1.0, F32(1.0))
        for j in range(WAVE_PER_BAND):
            cs = WAVE_HEADING_ROT[j]
            d = np.array([cs[0] * WAVE_BAND_DIR[b][0] - cs[1] * WAVE_BAND_DIR[b][1],
                          cs[1] * WAVE_BAND_DIR[b][0] + cs[0] * WAVE_BAND_DIR[b][1]], np.float32)
            rebuilt = float(k) * (q_local @ d) + float(push.phase[b, 3]) + float(push.phase[b, j])
            authored = float(k) * (q_world @ d) + float(push.phase[b, 3])
            turns = (rebuilt - authored) / (2.0 * math.pi)
            worst_phase = max(worst_phase, float(np.max(np.abs(turns - np.round(turns)))) * 2.0 * math.pi)
        warp_offset = WAVE_BAND_WARP_DIR[b] * F32(3.7 * b)
        rebuilt, _ = wave_noise(q_local / cell + warp_offset + push.previous[b, 1:3], b + 1,
                               push.cell[b])
        authored, _ = wave_noise(q_world / cell + warp_offset, b + 1, np.zeros(2, np.int64))
        worst_noise = max(worst_noise, float(np.max(np.abs(rebuilt - authored))))
    record("authored-field", worst_phase < 5.0e-2 and worst_noise < 5.0e-3,
           f"the rebuilt phase matches the world-locked phase to {worst_phase:.2e} rad and the shifted "
           f"warp lattice to {worst_noise:.2e}")

    # 5. Crossing x = 4096: the same water, seen from a rebase origin on either side. The legacy anchor
    #    jumps with the origin; the new field does not move.
    point = np.array([[4096.25, 123.0]], np.float32)
    legacy_span = _span(
        legacy_field(point, np.array([62.0, 62.0, 62.0]), (4096, 62, 123), clock, F32(1.0))[0]
        - legacy_field(point, np.array([62.0, 62.0, 62.0]), (4095, 62, 123), clock, F32(1.0))[0])
    new_span = _span(new_height(point, 62.0, (4096, 55, 123), clock, F32(1.0))
                     - new_height(point, 62.0, (4095, 55, 123), clock, F32(1.0)))
    record("world-wrap-continuity", new_span < 5.0e-3 < legacy_span,
           f"the same water seen from an origin 1 block before and after x=4096: the legacy field moves "
           f"{legacy_span:.2f} blocks, the new one {new_span:.2e}")

    # 6. Crossing the old 3600 s clock wrap: the legacy field jumps, the new one keeps moving.
    tag, step = 3599.99, 0.02
    legacy_jump = _span(
        legacy_field(np.array([[10.0, 10.0]], np.float32), np.array([62.0, 62.0, 62.0]), (0, 62, 0),
                     (tag + step) % LEGACY_CLOCK_WRAP, F32(1.0))[0]
        - legacy_field(np.array([[10.0, 10.0]], np.float32), np.array([62.0, 62.0, 62.0]), (0, 62, 0),
                       tag, F32(1.0))[0])
    new_jump = _span(new_height(np.array([[10.0, 10.0]], np.float32), 62.0, (0, 0, 0), tag + step, F32(1.0))
                     - new_height(np.array([[10.0, 10.0]], np.float32), 62.0, (0, 0, 0), tag, F32(1.0)))
    record("clock-continuity", new_jump < 5.0e-3 < legacy_jump,
           f"0.02 s across the old 3600 s wrap the legacy field steps {legacy_jump:.2f} blocks, the new one "
           f"{new_jump:.2e}")

    # 7. The far sea: shimmer a point sample leaves behind, against the same field averaged over the pixel.
    origin = (0, 62, 0)
    legacy_error, legacy_rel, legacy_furthest = alias_error("legacy", res, origin, 900.0)
    new_error, new_rel, new_furthest = alias_error("new", res, origin, 900.0)
    record("far-aliasing", new_error < legacy_error * 0.5,
           f"residual slope noise on the far sea is {new_error:.4f} with the fixed footprint vs "
           f"{legacy_error:.4f} with the floored one ({new_rel:.3f} vs {legacy_rel:.3f} of the local "
           f"slope; the furthest pixel spans {new_furthest:.0f} blocks of water, the floored rule "
           f"{legacy_furthest:.0f})")

    return report


def main():
    parser = argparse.ArgumentParser(description="render and check the water wave field offline")
    parser.add_argument("--check", action="store_true", help="run the behavioural checks and exit")
    parser.add_argument("--report", default=None, help="write the checks as JSON to this path")
    parser.add_argument("--out", default="tools/water-preview-out")
    parser.add_argument("--no-write", action="store_true")
    parser.add_argument("--res", type=int, default=320, help="sheet width in pixels")
    args = parser.parse_args()

    if args.check:
        report = run_checks()
        if args.report:
            with open(args.report, "w", encoding="utf-8") as handle:
                json.dump({"checks": report}, handle, indent=1)
            print(f"wrote {args.report}")
        raise SystemExit(0 if all(check["pass"] for check in report) else 1)

    res = (args.res, args.res * 9 // 16)
    clock = 900.0
    # A camera on the sea near the x = 4096 wrap, and the two rebase origins either side of it: the water
    # under the camera is the same water, only the origin the field is folded onto changes.
    camera = (4096.0, 62.0, 4096.0)
    inside, outside = (4095, 62, 4095), (4096, 62, 4096)
    dirs = camera_rays(res)
    before = shade_sea(dirs, res, (0, 62, 0), clock, "legacy-field", camera=(0.0, 62.0, 0.0))
    after = shade_sea(dirs, res, (0, 62, 0), clock, "new", camera=(0.0, 62.0, 0.0))
    before_wrap = shade_sea(dirs, res, inside, clock, "legacy-field", camera=camera)
    after_wrap = shade_sea(dirs, res, outside, clock, "new", camera=camera)
    panels = [
        label_panel(before, "far sea, floored footprint (before)"),
        label_panel(after, "far sea, true grazing footprint (after)"),
        label_panel(alive_band_map(res, (0, 62, 0), clock, "legacy"), "bands alive, before"),
        label_panel(alive_band_map(res, (0, 62, 0), clock, "new"), "bands alive, after"),
        label_panel(np.abs(before_wrap - shade_sea(dirs, res, outside, clock, "legacy-field",
                                                   camera=camera)) * 20.0,
                    "origin change at x=4096, before (x20)"),
        label_panel(np.abs(after_wrap - shade_sea(dirs, res, inside, clock, "new", camera=camera)) * 20.0,
                    "origin change at x=4096, after (x20)"),
    ]
    image = sheet(panels, 2)
    os.makedirs(args.out, exist_ok=True)
    path = os.path.join(args.out, "water-preview.png")
    if not args.no_write:
        image.save(path)
        print(f"wrote {path}")


if __name__ == "__main__":
    main()
