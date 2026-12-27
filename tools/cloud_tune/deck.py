"""Numpy port of the marched cloud deck in shaders/pipelines/world/itrp_volume.slang.

Ported 1:1 from the source so a parameter sweep in this folder means the same thing as the same
numbers in the toml:

    volumeHeight        -> height()
    volumeDensity       -> density()          (shape field + coverage map + detail erosion)
    volumeSpan          -> span()
    volumeSunScatter    -> sun_scatter()
    itrpVolumeClouds    -> clouds()           (the march, the aerial fade, the unit bridge)
    itrpReferenceAtmosphere / itrpCloudBeam -> reference_atmosphere() / cloud_beam()

What is deliberately NOT reproduced:
  * the empty-space stride (emptyStep). Every ray walks a uniform dt, so the field is sampled
    FINER than the game does. Bodies stand where they stand; edges are slightly softer. That is
    the right trade for a shape jury and is why the preview must not be used to judge step counts.
  * the renderer's sky LUT. The preview lights the deck and draws the background in ITRP's own
    reference atmosphere, the number line the deck was authored on, so clouds and sky stay
    consistent with each other even though neither matches the LUT exactly.
"""

import numpy as np

from noise import load as load_noise

PLANET_RADIUS = 6360000.0

# Gravity-wave banding. BAND_AXIS is the deck's wind direction (9,0,3.5) normalised in XZ: the crests
# stand perpendicular to it.
#
# A single cosine at one wavelength rules an even comb across the sky, so three things break it up —
# all of them what a real wave field does: the phase is bent by the noise scales the field already
# fetches (the coarse map wanders over kilometres, the Worley octaves over a hundred blocks and less),
# the crests lean with height because the waves are rolls and not lines, and a weaker second train at
# an angle and an incommensurate wavelength interferes with the first.
BAND_TWO_PI = 6.283185307179586
BAND_AXIS = (0.9322, 0.3625)
BAND_WARP_COARSE = 6.0
BAND_WARP_MID = 7.0
BAND_WARP_FINE = 3.0
BAND_TILT = 2.2
BAND_SECOND_ANGLE = 0.55
BAND_SECOND_RATIO = 2.3
BAND_SECOND_WEIGHT = 0.3
VIEW_EXTINCTION = 0.416
LIGHT_EXTINCTION = 0.08
DECK_AERIAL_FADE = 8.0e-5


class Volume:
    """Trilinear, repeat-addressed fetch of one RGBA8 volume (axis order z, y, x)."""

    def __init__(self, data):
        self.vol = data
        self.n = data.shape[0]

    def fetch(self, ch, u, v, w):
        n = self.n
        x = u * n - 0.5
        y = v * n - 0.5
        z = w * n - 0.5
        x0 = np.floor(x)
        y0 = np.floor(y)
        z0 = np.floor(z)
        fx = (x - x0).astype(np.float32)
        fy = (y - y0).astype(np.float32)
        fz = (z - z0).astype(np.float32)
        x0 = x0.astype(np.int64) % n
        y0 = y0.astype(np.int64) % n
        z0 = z0.astype(np.int64) % n
        x1 = (x0 + 1) % n
        y1 = (y0 + 1) % n
        z1 = (z0 + 1) % n
        c = self.vol[..., ch]
        c00 = c[z0, y0, x0] * (1 - fx) + c[z0, y0, x1] * fx
        c01 = c[z0, y1, x0] * (1 - fx) + c[z0, y1, x1] * fx
        c10 = c[z1, y0, x0] * (1 - fx) + c[z1, y0, x1] * fx
        c11 = c[z1, y1, x0] * (1 - fx) + c[z1, y1, x1] * fx
        return (c00 * (1 - fy) + c01 * fy) * (1 - fz) + (c10 * (1 - fy) + c11 * fy) * fz


_SHAPE = _DETAIL = None


def volumes():
    global _SHAPE, _DETAIL
    if _SHAPE is None:
        s, d = load_noise()
        # ItrpVolumeNoise writes [z][y][x]; the numpy grid was built [x][y][z].
        _SHAPE = Volume(np.ascontiguousarray(s.transpose(2, 1, 0, 3)))
        _DETAIL = Volume(np.ascontiguousarray(d.transpose(2, 1, 0, 3)))
    return _SHAPE, _DETAIL


class Params:
    """Field of VolumeParams (itrpVolumeParams) — the toml's cloud-vol-* keys."""

    def __init__(self, bottom=550.0, thickness=400.0, coverage=0.15, density=1.36, scale=1.7,
                 sunlight=8.0, skylight=1.0, baseScale=7.0e-4, detailScale=0.007,
                 detailStrength=1.0, coverageOffset=0.68, quality=1.0, rain=0.0, time=0.0,
                 maxMarch=8000.0, bounceSteps=4, bandWavelength=0.0, bandStrength=0.0,
                 bandThreshold=0.0):
        self.bottom = bottom
        self.thickness = max(thickness, 1.0)
        self.coverage = coverage
        self.density = density
        self.scale = max(scale, 1.0e-3)
        self.sunlight = sunlight
        self.skylight = skylight
        self.baseScale = baseScale
        self.detailScale = detailScale
        self.detailStrength = detailStrength
        self.coverageOffset = coverageOffset
        self.quality = max(quality, 0.25)
        self.rain = rain
        self.time = time
        self.maxMarch = max(maxMarch, 100.0)
        self.bounceSteps = bounceSteps
        self.bandWavelength = bandWavelength
        self.bandStrength = bandStrength
        self.bandThreshold = bandThreshold

    def label(self):
        return ("cov %.2f  scale %.2f  thick %.0f  dens %.2f" %
                (self.coverage, self.scale, self.thickness, self.density))


def remap01(v, lo, hi):
    """volumeRemap01, with the shader's 1e-5 floor on the span (arrays allowed for lo/hi)."""
    return np.clip((v - lo) / np.maximum(hi - lo, 1.0e-5), 0.0, 1.0)


def height(world_y, dxz2, p):
    """Deck height fraction; dxz2 is the squared horizontal distance from the camera."""
    drop = dxz2 / (2.0 * PLANET_RADIUS)
    return (world_y + drop - p.bottom) / p.thickness


def density(px, py, pz, h, detail, p):
    """Returns (shape density, eroded density) — the shader's float2 volumeDensity."""
    shape, det = volumes()
    zero = np.zeros_like(h, dtype=np.float32)
    inside = (h > 0.0) & (h < 1.0)

    wind = (9.0 * p.time, 0.0, 3.5 * p.time)
    qx = (px + wind[0]) * p.scale + 30.0 * h
    qy = (py + wind[1]) * p.scale
    qz = (pz + wind[2]) * p.scale - 12.0 * h

    pw = shape.fetch(0, qx * p.baseScale, qy * p.baseScale, qz * p.baseScale)
    w4 = shape.fetch(1, qx * p.baseScale, qy * p.baseScale, qz * p.baseScale)
    w8 = shape.fetch(2, qx * p.baseScale, qy * p.baseScale, qz * p.baseScale)
    w16 = shape.fetch(3, qx * p.baseScale, qy * p.baseScale, qz * p.baseScale)
    cells = 0.4 * w4 + 0.4 * w8 + 0.2 * w16
    s = remap01(pw, cells - 1.0, 1.0)

    top1 = 1.0 - h
    top1 = 1.0 - (top1 - 1.0) ** 2
    lower = np.clip(1.15 - h * 1.43, 0.0, 1.0)
    lower = lower * lower * (3.0 - 2.0 * lower)
    s = s * (top1 * 0.5 + lower * 0.5)
    s = s * (np.sqrt(np.clip(h * 2.5, 0.0, 1.0)) * 0.2 + 0.8)
    rb = np.clip(h * 3.0, 0.0, 1.0)
    rb = 1.0 - (rb - 1.0) ** 2
    s = s * (1.0 + (rb - 1.0) * p.rain)

    m = shape.fetch(0, qx * 8.5e-5 + p.coverageOffset, qy * 1.0e-5, qz * 8.5e-5)

    # Undulatus, part one: the wave bends the COVERAGE THRESHOLD. Density alone cannot carry the
    # bands — once a body clears the threshold its cores are already optically thick, so scaling them
    # by a third changes nothing a camera can see. What a corrugation actually does is move the body
    # EDGE in and out along the wave, which is a threshold, not a density.
    ridges = None
    if p.bandWavelength > 0.0 and (p.bandStrength > 0.0 or p.bandThreshold > 0.0):
        # q is already multiplied by scale; dividing it back keeps bandWavelength in world blocks.
        k = BAND_TWO_PI / (p.bandWavelength * p.scale)
        # Bending the phase at three scales is what stops the crests reading as a ruled comb: the
        # coarse map wanders over kilometres, the Worley octaves over a hundred blocks and less.
        warp = (BAND_WARP_COARSE * (m - 0.5) + BAND_WARP_MID * (w4 - 0.567)
                + BAND_WARP_FINE * (w16 - 0.570))
        band_phase = k * (qx * BAND_AXIS[0] + qz * BAND_AXIS[1]) + warp + BAND_TILT * h
        ca, sa = np.cos(BAND_SECOND_ANGLE), np.sin(BAND_SECOND_ANGLE)
        ax2 = (BAND_AXIS[0] * ca - BAND_AXIS[1] * sa, BAND_AXIS[0] * sa + BAND_AXIS[1] * ca)
        phase2 = (k / BAND_SECOND_RATIO) * (qx * ax2[0] + qz * ax2[1]) - 1.4 * warp
        ridges = (0.5 + 0.5 * np.cos(band_phase)) * (1.0 - BAND_SECOND_WEIGHT)             + (0.5 + 0.5 * np.cos(phase2)) * BAND_SECOND_WEIGHT

    threshold = remap01(1.0 - m, p.coverage * 0.2, max(p.coverage, 1.0e-3))
    if ridges is not None and p.bandThreshold > 0.0:
        threshold = threshold + p.bandThreshold * (1.0 - ridges)
    d = remap01(s, threshold, 1.0)

    upper = np.clip(h * 1.8 - 0.8, 0.0, 1.0)
    upper = upper * upper * (3.0 - 2.0 * upper)
    base = np.clip(h * 1.8, 0.0, 1.0)
    base = 1.0 - (base - 1.0) ** 2
    d = np.clip(d * (upper * 2.0 + 1.0) * base, 0.0, 1.0)

    # Undulatus: gravity waves standing in the deck corrugate the sheet into broad, shallow ridges.
    # The wave vector runs along the deck's own wind, so the crests stand across it.
    #
    # This modulates the DENSITY, downstream of the coverage threshold, on purpose. The sheet keeps
    # its ordinary cloud bodies and only gains a rolling relief. Applied to the shape field instead,
    # the threshold slices the deck into separate ribbons: the bands become thin strips and the
    # ordinary cloud is gone.
    if p.bandWavelength > 0.0 and p.bandStrength > 0.0:
        # q is already multiplied by scale; dividing it back keeps bandWavelength in world blocks.
        k = BAND_TWO_PI / (p.bandWavelength * p.scale)
        # Bending the phase at three scales is what stops the crests reading as a ruled comb: the
        # coarse map wanders over kilometres, the Worley octaves over a hundred blocks and less.
        warp = (BAND_WARP_COARSE * (m - 0.5) + BAND_WARP_MID * (w4 - 0.567)
                + BAND_WARP_FINE * (w16 - 0.570))
        band_phase = k * (qx * BAND_AXIS[0] + qz * BAND_AXIS[1]) + warp + BAND_TILT * h
        ca, sa = np.cos(BAND_SECOND_ANGLE), np.sin(BAND_SECOND_ANGLE)
        ax2 = (BAND_AXIS[0] * ca - BAND_AXIS[1] * sa, BAND_AXIS[0] * sa + BAND_AXIS[1] * ca)
        phase2 = (k / BAND_SECOND_RATIO) * (qx * ax2[0] + qz * ax2[1]) - 1.4 * warp
        ridges = (0.5 + 0.5 * np.cos(band_phase)) * (1.0 - BAND_SECOND_WEIGHT) \
            + (0.5 + 0.5 * np.cos(phase2)) * BAND_SECOND_WEIGHT
        # Shallow: a trough loses a fraction of its density rather than emptying, so the deck still
        # reads as cloud everywhere it read as cloud before.
        d = np.clip(d * (1.0 - p.bandStrength * (1.0 - ridges)), 0.0, 1.0)

    eroded = d
    if detail:
        ds = p.detailScale
        dqx = qx * ds + 9.0 * p.time * p.scale * ds * 6.0
        dqy = qy * ds
        dqz = qz * ds + 3.5 * p.time * p.scale * ds * 6.0
        dn = (0.625 * det.fetch(0, dqx, dqy, dqz)
              + 0.25 * det.fetch(1, dqx, dqy, dqz)
              + 0.125 * det.fetch(2, dqx, dqy, dqz))
        wisps = 1.0 - dn
        erosion = wisps * (0.21 - 0.11 * p.rain) * p.detailStrength
        eroded = remap01(d, erosion, 1.0)
        eroded = np.where(d > 1.0e-4, eroded, d)
    return np.where(inside, d, 0.0), np.where(inside, eroded, 0.0)


def span(camY, dir_y, p):
    """Ray against the deck shell, [t0, t1]; t1 < t0 means a miss."""
    r0 = PLANET_RADIUS + camY
    rb = PLANET_RADIUS + p.bottom
    rt = rb + p.thickness
    b = r0 * dir_y
    discT = b * b - (r0 * r0 - rt * rt)
    t0 = np.ones_like(dir_y)
    t1 = np.zeros_like(dir_y)
    miss = discT < 0.0
    tTopFar = -b + np.sqrt(np.maximum(discT, 0.0))
    tTopNear = -b - np.sqrt(np.maximum(discT, 0.0))
    discB = b * b - (r0 * r0 - rb * rb)
    tBase = -b + np.sqrt(np.maximum(discB, 0.0))

    below = camY < p.bottom
    above = camY > p.bottom + p.thickness
    t0 = np.where(below & ~miss, np.maximum(tBase, 0.0), t0)
    t1 = np.where(below & ~miss, tTopFar, t1)
    miss = miss | (below & (discB < 0.0))
    end = np.where((discB >= 0.0) & (dir_y < 0.0), -b - np.sqrt(np.maximum(discB, 0.0)), tTopFar)
    t0 = np.where(above & ~miss & (tTopNear >= 0.0), tTopNear, t0)
    t1 = np.where(above & ~miss & (tTopNear >= 0.0), end, t1)
    inside = ~above & ~below & ~miss
    t0 = np.where(inside, 0.0, t0)
    t1 = np.where(inside, np.minimum(end, p.maxMarch), t1)
    t1 = np.where(miss, 0.0, t1)
    return t0, t1


def hg_phase(g, cos_theta):
    g2 = g * g
    denom = np.maximum(1.0 + g2 - 2.0 * g * cos_theta, 1.0e-6)
    return 1.5 * (1.0 - g2) * (1.0 + cos_theta * cos_theta) / ((2.0 + g2) * denom * np.sqrt(denom))


def sun_scatter(px, py, pz, camera, dxz2, light, cos_theta, d, h, p, detail):
    """volumeSunScatter: taps along the light, Beer transmittance, three multiple-scatter octaves."""
    optical = np.zeros_like(d)
    step = 0.06 * p.thickness
    sx, sy, sz = px.copy(), py.copy(), pz.copy()
    taps = 5 if detail else 3
    for i in range(taps):
        qx = sx + light[0] * step * 0.5
        qy = sy + light[1] * step * 0.5
        qz = sz + light[2] * step * 0.5
        qdxz2 = (qx - camera[0]) ** 2 + (qz - camera[2]) ** 2
        hh = height(qy, qdxz2, p)
        _, e = density(qx, qy, qz, hh, detail and i < 2, p)
        optical = optical + e * step
        sx += light[0] * step
        sy += light[1] * step
        sz += light[2] * step
        step *= 1.6
    tau = optical * LIGHT_EXTINCTION
    deep = 0.35 / (1.0 + 0.03 * tau * 10.0)
    scatter = np.zeros_like(tau)
    a = b = c = 1.0
    for _ in range(3):
        phase = (1.0 - 0.65) * hg_phase(-0.25 * c, cos_theta) + 0.65 * hg_phase(0.75 * c, cos_theta)
        scatter = scatter + b * np.exp(-tau * a) * phase
        a *= 0.35
        b *= 0.55
        c *= 0.5
    scatter = scatter + deep
    powder = 1.0 - np.exp(-d * 12.0)
    scatter = scatter * (1.0 + (powder * 1.6 - 1.0) * 0.5)
    prof = np.clip(h / 0.7, 0.0, 1.0)
    prof = prof * prof * (3.0 - 2.0 * prof)
    return scatter * (0.35 + 0.65 * prof) * (1.0 - 0.6 * p.rain)


def volume_hash(x, y, z):
    p3 = np.stack([x, y, z], axis=0) * 0.1031
    p3 = p3 - np.floor(p3)
    s = p3[0] * (p3[2] + 31.32) + p3[1] * (p3[1] + 31.32) + p3[2] * (p3[0] + 31.32)
    p3 = p3 + s
    v = (p3[0] + p3[1]) * p3[2]
    return v - np.floor(v)


def clouds(background, dirs, camera, p, light, beam, ambient, ambient_high=None, az_gain=None):
    """itrpVolumeClouds over an image. dirs is (3, h, w) unit vectors.

    ambient_high turns the single ambient color into a two-hemisphere pair: the deck's underside
    (h low) is lit by the sky BELOW it and its top by the sky above, so at twilight the same field
    gets a warm pink bottom and a cold violet top. That split is what the shader's one zenith sample
    cannot express — see render.dusk_scene for why the preview needs it.
    """
    dx, dy, dz = dirs
    t0, t1 = span(camera[1], dy, p)
    active = (t1 - t0) > 0.0
    t1 = np.minimum(t1, t0 + p.maxMarch)

    vertical = np.sqrt(np.abs(dy))
    steps = np.clip(np.floor((20.0 + (12.0 - 20.0) * np.clip(vertical * 1.4 - 0.4, 0.0, 1.0))
                             * p.quality), 8, 64).astype(np.int64)
    ray_len = np.maximum(t1 - t0, 0.0)
    dt = np.where(active, ray_len / np.maximum(steps, 1), 0.0)
    jitter = volume_hash(dx * 4099.0 + p.time * 13.7, dy * 4099.0, dz * 4099.0)
    cos_theta = dx * light[0] + dy * light[1] + dz * light[2]

    extinction = VIEW_EXTINCTION * p.density * p.thickness / np.maximum(steps, 1)
    sun_gain = 1.2 * p.sunlight
    sky_gain = 0.9 * p.skylight
    two_hemi = ambient_high is not None
    if not two_hemi:
        sky_lum = 0.2126 * ambient[0] + 0.7152 * ambient[1] + 0.0722 * ambient[2]
        amb_color = ambient * 0.45 + sky_lum * 0.55
    direct = float(np.max(np.abs(beam))) > 0.0

    travelled = jitter * dt
    accum = np.zeros(dx.shape + (3,), np.float32)
    T = np.ones_like(dx)
    weighted = np.zeros_like(dx)
    wsum = np.zeros_like(dx)
    max_steps = int(steps.max())
    for i in range(max_steps):
        live = active & (i < steps) & (T > 0.003)
        if not live.any():
            break
        s = t0 + travelled
        px = camera[0] + dx * s
        py = camera[1] + dy * s
        pz = camera[2] + dz * s
        dxz2 = (px - camera[0]) ** 2 + (pz - camera[2]) ** 2
        h = height(py, dxz2, p)
        shape_d, d = density(px, py, pz, h, True, p)
        # Empty samples still advance: the ray is walking the deck's span, not stopping at the first
        # gap it crosses. (Treating "nothing here" as "not live" freezes the march in the first hole
        # and turns every body into dust.)
        solid = live & (d > 1.0e-4)
        d = np.where(solid, d, 0.0)

        cheap = 0.35 + 0.65 * np.clip(h, 0.0, 1.0)
        sun = cheap * 0.6 * (1.0 - 0.6 * p.rain)
        full = solid & (T > 0.05) if direct else solid & False
        if full.any():
            sub = lambda a: a[full]
            sun[full] = sun_scatter(sub(px), sub(py), sub(pz), camera,
                                    sub(dxz2), light, sub(cos_theta), sub(d), sub(h), p, True)
        # Daytime occlusion: a sample higher in the deck sees more sky, so tops are brighter. At
        # twilight that inverts — the bright hemisphere is BELOW the deck, so the visible sky falls
        # off with height and the bases are the lit side.
        if two_hemi:
            amb = (1.0 - 0.55 * np.clip(h, 0.0, 1.0)) * (1.0 - 0.5 * shape_d)
        else:
            amb = (0.3 + 0.7 * np.sqrt(np.clip(h, 0.0, 1.0))) * (1.0 - 0.5 * shape_d)
        step_t = np.exp(-d * extinction)
        contrib = np.where(solid, T * (1.0 - step_t), 0.0)
        if two_hemi:
            hc = np.clip(h, 0.0, 1.0)[..., None]
            amb_color_h = ambient[None, None, :] * (1.0 - hc) + ambient_high[None, None, :] * hc
            if az_gain is not None:
                amb_color_h = amb_color_h * az_gain[..., None]
        else:
            amb_color_h = amb_color[None, None, :]
        lit = (beam[None, None, :] * (sun * sun_gain)[..., None]
               + amb_color_h * (amb * sky_gain)[..., None])
        accum += contrib[..., None] * lit
        weighted += s * contrib
        wsum += contrib
        T = np.where(solid, T * step_t, T)
        travelled = travelled + np.where(live, dt, 0.0)

    out_T = np.ones_like(dx)
    rad = np.zeros(dx.shape + (3,), np.float32)
    ok = wsum > 0.0
    if ok.any():
        hit = weighted[ok] / wsum[ok]
        fade = np.exp2(-hit * DECK_AERIAL_FADE)
        out_T[ok] = 1.0 + (T[ok] - 1.0) * fade
        rad[ok] = accum[ok] * fade[:, None]
    # coverage is reported from the RAW transmittance: the aerial fade dims a far body toward the
    # sky, which would otherwise cap the metric below 1 for optically opaque clouds.
    return background * out_T[..., None] + rad, 1.0 - T, 1.0 - out_T


# ---- reference atmosphere (the deck's own lighting model) -----------------------------------------

def _softmin(a, b, width):
    h = np.clip(0.5 + 0.5 * (b - a) / width, 0.0, 1.0)
    return b + (a - b) * h - width * h * (1.0 - h)


def _expm1(x):
    return np.where(np.abs(x) < 0.001, x * (1.0 + x * (0.5 + x / 6.0)),
                    np.exp(np.clip(x, -80.0, 80.0)) - 1.0)


def _exprel(x):
    return np.where(np.abs(x) < 0.001, 1.0 + x * (0.5 + x / 6.0), _expm1(x) / np.where(np.abs(x) < 0.001, 1.0, x))


def _guard(v, eps):
    return np.where(np.abs(v) < eps, np.where(v < 0.0, -eps, eps), v)


def reference_atmosphere(view, light, rain, length_limit):
    """itrpReferenceAtmosphere: closed-form exponential atmosphere, per-ray."""
    if light[1] < -0.2:
        return np.zeros(view[0].shape + (3,))
    c = np.clip(view[0] * light[0] + view[1] * light[1] + view[2] * light[2], -1.0, 1.0)
    elevation = -_softmin(-0.01, -light[1], 0.07)
    v = np.sign(view[1]) * np.abs(view[1]) ** (1.0 + np.clip(0.5 - 0.5 * c, 0.0, 1.0) * 0.0005 / (elevation + 0.0005))
    falloff = 0.5 - (0.5 - 0.5 * c) * max(0.0, 0.01 - light[1]) * 4.0
    k = _guard(falloff * _guard(v, 0.0001), 0.000001)
    level = 0.0118 - view[1]
    level = np.where(level > 1.0e-6, level, 1.0e-6)
    distance = np.where(view[1] < 0.0, np.minimum(length_limit, 0.4 / level), length_limit)
    molecular = np.array([0.17, 0.40, 0.99])
    aerosol = 0.05 + rain * 0.5 + 0.005 / (np.clip(view[1], 0.0, 1.0) + 0.05)
    extinction = molecular[None, :] * np.ones_like(v)[..., None] + aerosol[..., None]
    ratio = (elevation + _expm1(-1000.0 * falloff * elevation) * _guard(v, 0.0001)) / elevation
    a = extinction * (0.14 / k)[..., None] * (ratio - 1.0)[..., None]
    difference = extinction * (0.14 / k)[..., None] * ratio[..., None] * _expm1(-k * distance)[..., None]
    column = 0.14 * (-_expm1(-k * distance)) / k
    single = (np.exp(np.clip(a, -80.0, 80.0)) * column[..., None] * _exprel(difference))
    rain_energy = 1.0 + (0.25 - 1.0) * rain * rain
    single = single * np.exp(min(light[1], 0.0) * 100.0) \
        * molecular[None, None, :] ** (np.ones_like(column)[..., None] * (0.005 / (np.clip(light[1], 0.0, 1.0) + 0.009)))
    single = single * rain_energy
    phase_m = _phase(0.0, c)[..., None]
    phase_a = (0.25 * _phase(0.9 - rain * 0.5, c) + 0.75 * _phase(0.6 - rain * 0.5, c))[..., None]
    radiance = single * (molecular[None, None, :] * phase_m + aerosol[..., None] * phase_a)
    multiple = (-_expm1(-extinction * column[..., None])) / extinction
    radiance = radiance + np.maximum(multiple, 0.0) * extinction * rain_energy \
        * np.exp(_softmin(0.0, light[1], 0.03) * 200.0) * 0.05
    radiance = np.maximum(radiance, 0.0) * 6.6
    below = (view[1] < 0.0) & (length_limit > 5.0)
    if np.any(below):
        extra = np.array([0.2, 0.65, 1.0]) * (np.exp(-extinction * distance[..., None] * 0.1)
                                               * 0.5
                                               * np.exp(-extinction * (0.2 / (np.clip(light[1], 0.0, 1.0) + 0.001))))
        radiance = np.where(below[..., None], radiance + extra, radiance)
    return np.minimum(radiance, 65504.0)


def _phase(g, c):
    g2 = g * g
    denom = np.maximum(1.0 + g2 - 2.0 * g * c, 1.0e-6)
    return 1.5 * (1.0 - g2) * (1.0 + c * c) / ((2.0 + g2) * denom * np.sqrt(denom))


def reference_sky(view, sun, rain=0.0):
    return (reference_atmosphere(view, sun, rain, 80.0)
            + reference_atmosphere(view, -np.asarray(sun, float), rain, 80.0) * 0.002)


def cloud_beam(active_light, altitude, night_amplitude=1.0):
    elevation = max(active_light[1], 1.0e-6)
    column = 0.28 * np.exp(-0.5 * altitude) / elevation
    horizon_tail = column * np.exp(-500.0 * elevation)
    molecular = np.array([0.17, 0.40, 0.99]) + 0.05
    return np.exp(-molecular * column - horizon_tail) * np.clip(active_light[1] * 40.0, 0.0, 1.0) * night_amplitude
