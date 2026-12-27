"""Stage 2 — density and light, on top of the shape chosen in stage 1.

Shape is frozen at the stage-1 pick, so every tile below differs only by how much medium the bodies
hold and how hard the sun drives them:

    cloud-vol-density   extinction per unit shape density: how solid a body reads
    cloud-vol-sunlight  weight of the direct term: rim brightness and core contrast
    cloud-vol-skylight  weight of the ambient term: how much the shaded side is lifted

    ./.venv/Scripts/python.exe tools/cloud_tune/run_density.py
"""

import os

import numpy as np
from PIL import Image

import deck
import render
import run

OUT = run.OUT

SHAPE = dict(bottom=2000.0, thickness=180.0, coverage=0.40, detailStrength=1.6)

VARIANTS = [
    ("E", "dens 0.70  sun 8", dict(density=0.70, sunlight=8.0, skylight=1.0)),
    ("F", "dens 1.36  sun 8", dict(density=1.36, sunlight=8.0, skylight=1.0)),
    ("G", "dens 2.20  sun 8", dict(density=2.20, sunlight=8.0, skylight=1.0)),
    ("H", "dens 1.36  sun 3", dict(density=1.36, sunlight=3.0, skylight=1.0)),
]


def main():
    tiles = [("REFERENCE  Bing_20261205", render.reference_tile(560))]
    for tag, label, kw in VARIANTS:
        p = deck.Params(maxMarch=20000.0, **SHAPE, **kw)
        out, cov, dirs, sky, expo = render.render(p, 900, 400, **run.CAM)
        img = render.compose(out, dirs, expo)
        render.save(img, os.path.join(OUT, "dens_%s.png" % tag))
        f, m = render.stats(cov, dirs)
        print("%s  %-18s apparent cloud %5.1f%%  mean opacity %.2f  expo %.3f"
              % (tag, label, f * 100, m, expo))
        tiles.append(("%s  %s" % (tag, label), img))

    small = []
    for lab, img in tiles:
        if not isinstance(img, Image.Image):
            img = Image.fromarray((np.clip(img, 0, 1) * 255).astype(np.uint8))
        small.append((lab, img.resize((560, max(1, img.height * 560 // img.width)), Image.LANCZOS)))
    render.sheet(small, os.path.join(OUT, "cmp_density.png"), 3, 560)


if __name__ == "__main__":
    main()
