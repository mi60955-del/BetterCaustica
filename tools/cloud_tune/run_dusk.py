"""Dusk rounds at t=12800, on the twilight stand-in light in render.dusk_scene.

Two rows, because the shape was picked under daylight and the deck's own sunset light does not exist
at this hour:

  shape confirm  reference / the delivered config / A (the stage-1 pick, now under dusk light)
  density        A's field at four density x skylight settings

At t=12800 the deck has no direct term at all (sun 12 degrees below the horizon), so `sunlight` is
inert here and the two dials that matter are `density` (how solid a body is, how much sky shows
through its rim) and `skylight` (how bright the ambient that lights it is).

    ./.venv/Scripts/python.exe tools/cloud_tune/run_dusk.py
"""

import os

import numpy as np
from PIL import Image

import deck
import render
import run

OUT = run.OUT
W, H = 900, 400
UNIT_SCALE = 1.45

SHAPE = dict(bottom=2000.0, thickness=180.0, coverage=0.40, detailStrength=1.6)
NOW = dict(bottom=550.0, thickness=400.0, coverage=0.15)

# density sets how solid a body is; glow sets how hard the twilight backlights it (the same slot the
# shader's cloud-vol-sunlight drives). The pair is what decides whether a rim reads at all.
DENSITY = [
    ("I", "dens 0.60  glow 1x", dict(density=0.60), 0.040),
    ("J", "dens 1.36  glow 1x", dict(density=1.36), 0.040),
    ("K", "dens 2.80  glow 1x", dict(density=2.80), 0.040),
    ("L", "dens 1.36  glow 2.5x", dict(density=1.36), 0.100),
]


def shoot(params, name, glow=None):
    p = deck.Params(maxMarch=20000.0, **params)
    kw = {} if glow is None else dict(glow=glow)
    img, cov, dirs = render.dusk_scene(p, W, H, unit_scale=UNIT_SCALE, **kw)
    render.save(img, os.path.join(OUT, "dusk_%s.png" % name))
    f, m = render.stats(cov, dirs)
    print("%-4s %-22s apparent cloud %5.1f%%  mean opacity %.2f" % (name, params, f * 100, m))
    return img, f


def tile(label, img):
    if not isinstance(img, Image.Image):
        img = Image.fromarray((np.clip(img, 0, 1) * 255).astype(np.uint8))
    return (label, img.resize((560, max(1, img.height * 560 // img.width)), Image.LANCZOS))


def main():
    ref = render.reference_tile(560)

    now_img, f_now = shoot(NOW, "now")
    a_img, f_a = shoot(SHAPE, "A")
    render.sheet([tile("REFERENCE  Bing_20261205", ref),
                  tile("NOW  cov 0.15  alt 550  th 400  (%.0f%%)" % (f_now * 100), now_img),
                  tile("A  cov 0.40  alt 2000  th 180  (%.0f%%)" % (f_a * 100), a_img)],
                 os.path.join(OUT, "cmp_shape_dusk.png"), 3, 560)

    tiles = [tile("REFERENCE  Bing_20261205", ref)]
    for tag, label, kw, glow in DENSITY:
        img, f = shoot(dict(SHAPE, **kw), tag, glow)
        tiles.append(tile("%s  %s  (%.0f%%)" % (tag, label, f * 100), img))
    render.sheet(tiles, os.path.join(OUT, "cmp_density_dusk.png"), 3, 560)


if __name__ == "__main__":
    main()
