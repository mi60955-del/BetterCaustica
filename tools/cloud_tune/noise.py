"""Numpy port of ItrpVolumeNoise (the two procedural volumes the marched deck reads).

Faithful to src/main/java/dev/comfyfluffy/caustica/rt/ItrpVolumeNoise.java: same hash, same
gradients, same fBm weights, same Perlin-Worley mix, same 8-bit quantisation. Cached to cache/ so
a sweep only pays the ~30 s generation once.

Keeping this byte-faithful matters: the deck's whole look is the statistics of these two volumes
(mean / std / spectral frequency), so a "close enough" noise would tune a field the game never has.
"""

import os

import numpy as np

CACHE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "cache")
SHAPE_SIZE = 64
DETAIL_SIZE = 32

M32 = 0xFFFFFFFF


def ihash(x, y, z, seed):
    """Mirror of ItrpVolumeNoise.hash, including its 32-bit wrap and unsigned shifts."""
    h = (x * 374761393 + y * 668265263 + z * 1274126177 + seed * 1442695041) & M32
    h = ((h ^ (h >> 13)) * 1274126177) & M32
    return h ^ (h >> 16)


def hash_float(x, y, z, seed):
    return (ihash(x, y, z, seed) & 0xFFFFFF) * (1.0 / 0x1000000)


_GRAD_X = np.array([1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, -1, 0, 0], np.float32)
_GRAD_Y = np.array([1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, 1, -1, -1], np.float32)
_GRAD_Z = np.array([0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 0, 1, -1], np.float32)


def _grad(h, x, y, z):
    k = h & 15
    return _GRAD_X[k] * x + _GRAD_Y[k] * y + _GRAD_Z[k] * z


def fade(t):
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0)


def worley(u, v, w, cells, seed):
    """Inverted cellular noise, periodic over the unit cube."""
    px, py, pz = (a.astype(np.float64) for a in np.broadcast_arrays(u * cells, v * cells, w * cells))
    cx, cy, cz = np.floor(px).astype(np.int64), np.floor(py).astype(np.int64), np.floor(pz).astype(np.int64)
    best = np.full(px.shape, 1.0e9, np.float64)
    for dz in (-1, 0, 1):
        for dy in (-1, 0, 1):
            for dx in (-1, 0, 1):
                gx, gy, gz = cx + dx, cy + dy, cz + dz
                wx, wy, wz = gx % cells, gy % cells, gz % cells
                fx = gx + hash_float(wx, wy, wz, seed)
                fy = gy + hash_float(wx, wy, wz, seed + 17)
                fz = gz + hash_float(wx, wy, wz, seed + 31)
                ex, ey, ez = fx - px, fy - py, fz - pz
                best = np.minimum(best, ex * ex + ey * ey + ez * ez)
    return 1.0 - np.minimum(np.sqrt(best), 1.0)


def worley_fbm(u, v, w, cells, seed):
    return (worley(u, v, w, cells, seed) * 0.625
            + worley(u, v, w, cells * 2, seed + 1) * 0.25
            + worley(u, v, w, cells * 4, seed + 2) * 0.125)


def perlin(u, v, w, period, seed):
    px, py, pz = (a.astype(np.float64) for a in np.broadcast_arrays(u * period, v * period, w * period))
    x0, y0, z0 = np.floor(px).astype(np.int64), np.floor(py).astype(np.int64), np.floor(pz).astype(np.int64)
    fx, fy, fz = px - x0, py - y0, pz - z0
    ux, uy, uz = fade(fx), fade(fy), fade(fz)
    acc = np.zeros(px.shape, np.float64)
    for ox in (0, 1):
        for oy in (0, 1):
            for oz in (0, 1):
                h = ihash((x0 + ox) % period, (y0 + oy) % period, (z0 + oz) % period, seed)
                g = _grad(h, fx - ox, fy - oy, fz - oz)
                acc += g * ((ux if ox else 1.0 - ux)
                            * (uy if oy else 1.0 - uy)
                            * (uz if oz else 1.0 - uz))
    return acc


def perlin_fbm(u, v, w, period, octaves):
    total, amp, norm, p = 0.0, 1.0, 0.0, period
    for o in range(octaves):
        total = total + perlin(u, v, w, p, 7 + o) * amp
        norm += amp
        amp *= 0.5
        p *= 2
    return np.clip(total / norm * 0.5 + 0.5, 0.0, 1.0)


def unorm(v):
    return np.round(np.clip(v, 0.0, 1.0) * 255.0).astype(np.uint8)


def _coords(n):
    a = (np.arange(n, dtype=np.float32) + 0.5) / n
    return a[:, None, None], a[None, :, None], a[None, None, :]


def shape_volume(n=SHAPE_SIZE):
    u, v, w = _coords(n)
    perlin = np.clip((perlin_fbm(u, v, w, 9, 4) - 0.5) * 2.4 + 0.5, 0.0, 1.0)
    w4 = np.clip(worley_fbm(u, v, w, 5, 101) + 0.09, 0.0, 1.0)
    w8 = np.clip(worley_fbm(u, v, w, 10, 202) + 0.09, 0.0, 1.0)
    w16 = np.clip(worley_fbm(u, v, w, 20, 303) + 0.09, 0.0, 1.0)
    floor = w4 * 0.6
    pw = floor + perlin * (1.0 - floor)
    return np.stack([unorm(pw), unorm(w4), unorm(w8), unorm(w16)], axis=-1)


def detail_volume(n=DETAIL_SIZE):
    u, v, w = _coords(n)
    d4 = unorm(worley_fbm(u, v, w, 4, 404) + 0.08)
    d8 = unorm(worley_fbm(u, v, w, 8, 505) + 0.08)
    d16 = unorm(worley_fbm(u, v, w, 16, 606) + 0.08)
    ones = np.full(d4.shape, 255, np.uint8)
    return np.stack([d4, d8, d16, ones], axis=-1)


def load():
    """shape, detail volumes as float32 in 0..1 (quantised exactly like the uploaded RGBA8)."""
    os.makedirs(CACHE, exist_ok=True)
    path = os.path.join(CACHE, "volumes.npz")
    if os.path.exists(path):
        z = np.load(path)
        return z["shape"].astype(np.float32), z["detail"].astype(np.float32)
    print("generating cloud noise volumes (one-off, ~30 s) ...")
    shape = shape_volume().astype(np.float32) / 255.0
    detail = detail_volume().astype(np.float32) / 255.0
    np.savez_compressed(path, shape=shape, detail=detail)
    return shape, detail


def stats():
    shape, detail = load()
    print("shape  perlin-worley mean %.3f std %.3f" % (shape[..., 0].mean(), shape[..., 0].std()))
    for i, name in enumerate("gba"):
        print("shape  worley%-2s      mean %.3f std %.3f" % (name, shape[..., i + 1].mean(), shape[..., i + 1].std()))
    for i, name in enumerate("rgb"):
        print("detail worley %s      mean %.3f std %.3f" % (name, detail[..., i].mean(), detail[..., i].std()))


if __name__ == "__main__":
    stats()
