"""Stage 1 — the cloud SHAPE round.

Renders the delivered configuration plus a small bracket of shape candidates against the reference
photograph, through the same field math the shader runs. Every candidate holds lighting, camera and
exposure fixed; only the shape dials move, so the differences are the dials' and nothing else.

    ./.venv/Scripts/python.exe tools/cloud_tune/run.py            # cmp sheet + per-variant tiles
    ./.venv/Scripts/python.exe tools/cloud_tune/run.py --only B   # one candidate

Shape dials under test (all volume.* keys, no source change):
    cloud-vol-altitude   deck base height: the single biggest lever on apparent cell size
    cloud-vol-thickness  how much of a body stands above the base
    cloud-vol-coverage   how much of the low-frequency map clears the threshold
    cloud-vol-detail-strength  how hard the Worley erosion eats the rims
"""

import argparse
import os

import numpy as np
from PIL import Image

import deck
import render

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "out")

# One lighting for every tile: late-afternoon sun off to the right, so bodies are lit from the side
# and the gaps between them stay blue. Fixed across candidates, so the only variable is the shape.
CAM = dict(pitch=20.0, yaw=-46.0, fov=55.0, sun_el=15.0, sun_az=36.0)

# The delivered configuration, so the sheet shows where the deck stands today as well as where it
# could go. cloud-mode is 2 (the flat box layer) in the player's file; these are the marched deck's
# own numbers, which is what the volumetric mode would use the moment it is switched on.
NOW = dict(bottom=550.0, thickness=400.0, coverage=0.15, density=1.36, scale=1.7)

VARIANTS = [
    ("A", "cov 0.40   lean", dict(bottom=2000.0, thickness=180.0, coverage=0.40,
                                 detailStrength=1.6)),
    ("B", "cov 0.48   balanced", dict(bottom=2000.0, thickness=180.0, coverage=0.48,
                                     detailStrength=1.6)),
    ("C", "cov 0.58   full", dict(bottom=2000.0, thickness=180.0, coverage=0.58,
                                  detailStrength=1.6)),
    # Same coverage as B, noise frequency raised 1.7x: the single-axis test of "cells should be
    # smaller and more numerous", which is the reference's most obvious structural difference.
    # Matched to B's apparent coverage (48%): the single-axis test of "cells should be smaller and
    # more numerous", the reference's most obvious structural difference from the fields above.
    ("D", "cov 0.42   fine grain", dict(bottom=2000.0, thickness=180.0, coverage=0.42,
                                        detailStrength=1.6, baseScale=1.2e-3)),
]

W, H = 900, 400


def shoot(params, w=W, h=H):
    p = deck.Params(maxMarch=20000.0, **params)
    out, cov, dirs, sky, expo = render.render(p, w, h, **CAM)
    frac, mean = render.stats(cov, dirs)
    return render.compose(out, dirs, expo), frac, mean


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="")
    ap.add_argument("--w", type=int, default=W)
    ap.add_argument("--h", type=int, default=H)
    args = ap.parse_args()
    os.makedirs(OUT, exist_ok=True)

    picks = [v for v in VARIANTS if not args.only or v[0] in args.only]
    tiles = [("REFERENCE  Bing 20261205", render.reference_tile(args.w))]

    now_img, f, _ = shoot(NOW, args.w, args.h)
    render.save(now_img, os.path.join(OUT, "shape_now.png"))
    tiles.append(("NOW  cov 0.15 alt 550 th 400  (%.0f%%)" % (f * 100), now_img))
    print("NOW cloud fraction %.1f%%" % (f * 100))

    for tag, label, params in picks:
        img, f, _ = shoot(params, args.w, args.h)
        render.save(img, os.path.join(OUT, "shape_%s.png" % tag))
        tiles.append(("%s  %s  (%.0f%%)" % (tag, label, f * 100), img))
        print("%s cloud fraction %.1f%%  %s" % (tag, f * 100, params))

    # The sheet always shows the whole set, even on an --only run: a partial comparison sheet is a
    # worse artifact than a stale one.
    labels = dict([("now", "NOW  cov 0.15  alt 550  th 400")] +
                  [(t, "%s  %s" % (t, lab)) for t, lab, _ in VARIANTS])
    small = []
    ref = render.reference_tile(560)
    small.append(("REFERENCE  Bing_20261205", ref))
    for tag in ["now"] + [v[0] for v in VARIANTS]:
        path = os.path.join(OUT, "shape_%s.png" % tag)
        if not os.path.exists(path):
            continue
        im = Image.open(path)
        small.append((labels[tag], im.resize((560, max(1, im.height * 560 // im.width)),
                                             Image.LANCZOS)))
    render.sheet(small, os.path.join(OUT, "cmp_shape.png"), 3, 560)


if __name__ == "__main__":
    main()
