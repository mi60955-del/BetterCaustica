"""The undulatus round: gravity-wave corrugation on the chosen shape/density.

The crests stand perpendicular to the deck's wind, which is world-fixed at (9,0,3.5). The camera
heading is therefore chosen along the wave vector, so the crests run left-to-right across the frame
the way they do in the reference photograph — at most headings they would cross the sky diagonally,
which is correct but not what the picture shows. The sun keeps its 82-degree offset from the view so
the lighting and the sky gradient are identical to the earlier rounds.

    ./.venv/Scripts/python.exe tools/cloud_tune/run_band.py
"""

import os

import numpy as np
from PIL import Image

import deck
import render

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out")
W, H = 900, 400

BASE = dict(bottom=2000.0, thickness=180.0, coverage=0.40, density=1.36,
            detailStrength=2.6, maxMarch=20000.0)

# Banding eats the troughs, so it removes sky cover on its own: at these strengths the coverage dial
# has to go up to keep the same apparent amount. Each variant carries its own value for that reason.
COVER_WITH_BANDS = 0.52

# Sorted by wave axis (0.9322, 0.3625): the crest direction is (-0.3625, 0.9322), azimuth -21.2
# degrees, so a camera yaw of -111.2 puts that direction along +right.
CAM = dict(pitch=20.0, yaw=-111.2, fov=55.0, sun_az=-29.2)

# bandThr is the threshold bias at a trough crest distance: how far the body edge is pushed back in
# the troughs. bandDen is the shallow density relief inside the bodies that survived. The ladder
# steps the threshold term, since that is the part a camera actually sees.
VARIANTS = [
    ("0", "no bands  cov 0.44", 0.0, 0.0, 0.0, 0.44),
    ("1", "lam 600  thr 0.08  cov 0.44", 600.0, 0.20, 0.08, 0.44),
    ("2", "lam 600  thr 0.18  cov 0.48", 600.0, 0.25, 0.18, 0.48),
    ("3", "lam 600  thr 0.30  cov 0.55", 600.0, 0.30, 0.30, 0.55),
]


def main():
    tiles = [("REFERENCE  Bing_20261205", render.reference_tile(560))]
    for tag, label, lam, strength, bias, cov in VARIANTS:
        p = deck.Params(bandWavelength=lam, bandStrength=strength, bandThreshold=bias,
                        **dict(BASE, coverage=cov))
        img, cov, dirs = render.dusk_scene(p, W, H, unit_scale=1.45, glow=0.040, **CAM)
        render.save(img, os.path.join(OUT, "band_%s.png" % tag))
        print("%s  %-16s cloud %5.1f%%" % (tag, label, render.stats(cov, dirs)[0] * 100))
        tiles.append(("%s  %s" % (tag, label), img))

    small = []
    for lab, img in tiles:
        if not isinstance(img, Image.Image):
            img = Image.fromarray((np.clip(img, 0, 1) * 255).astype(np.uint8))
        small.append((lab, img.resize((560, max(1, img.height * 560 // img.width)),
                                      Image.LANCZOS)))
    render.sheet(small, os.path.join(OUT, "cmp_band.png"), 3, 560)


if __name__ == "__main__":
    main()
