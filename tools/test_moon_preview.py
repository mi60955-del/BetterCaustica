"""Checks that the offline moon preview still describes what sky.rmiss.slang draws and look.json authors.

The preview is only useful while it keeps computing what `sky.rmiss.slang` computes and what the look
package pushes to it: the surface is the whole tuning surface, and `moonDiscLuminanceCdM2` is the contract
between the drawn body and the display range it has to fit inside. A value edited on one side and not the
other silently turns the preview's verdict into fiction. These tests pin the shader constants to
`sky.rmiss.slang` and the authored level to `look.json`, and exercise the parts of the port that can be
checked analytically. The fuller behavioural suite lives in the tool itself:
`python tools/moon_preview.py --check`.
"""

import json
import math
import re
import unittest
from pathlib import Path

import numpy as np

from tools import moon_preview as mp

ROOT = Path(__file__).resolve().parent.parent
RMISS = ROOT / "shaders" / "pipelines" / "world" / "sky.rmiss.slang"
LOOK_JSON = ROOT / "src" / "main" / "resources" / "bettercaustica" / "color" / "looks" / "default" / "look.json"

FLOATS = re.compile(r"static const (?:float|float2)\s+([A-Z0-9_]+)\s*=\s*([^;]+);")
LAYER = re.compile(r"moonCraterLayer\(n,\s*([0-9.]+),\s*(\d+)u,\s*float2\(([-0-9.]+),\s*([-0-9.]+)\),"
                   r"\s*([0-9.]+),\s*([0-9.]+)\)")


def shader_values(name: str) -> list[float]:
    for found, body in FLOATS.findall(mp_strip_comments(RMISS.read_text())):
        if found == name:
            # "float2(" itself contains a digit, so drop the constructor before scanning for numbers.
            return [float(value) for value in re.findall(r"-?\d+\.?\d*", body.replace("float2", ""))]
    raise AssertionError(f"{name} is not declared as a float constant in sky.rmiss.slang")


def mp_strip_comments(text: str) -> str:
    return re.sub(r"//[^\n]*", "", text)


class ShaderContract(unittest.TestCase):
    def setUp(self):
        self.source = RMISS.read_text()

    def test_shared_geometry(self):
        self.assertEqual(shader_values("MOON_AXIS_TILT")[0], mp.MOON_AXIS_TILT)
        self.assertEqual(shader_values("MOON_LIMB")[0], mp.MOON_LIMB)

    def test_mare_field(self):
        self.assertEqual(tuple(shader_values("MOON_MARE_BAND")), mp.MOON_MARE_BAND)
        self.assertEqual(shader_values("MOON_MARE_CELLS")[0], mp.MOON_MARE_CELLS)
        self.assertEqual(shader_values("MOON_MARE_WARP")[0], mp.MOON_MARE_WARP)
        self.assertEqual(shader_values("MOON_MARE_DARKEN")[0], mp.MOON_MARE_DARKEN)
        self.assertEqual(shader_values("MOON_GRAIN")[0], mp.MOON_GRAIN)

    def test_crater_shape(self):
        self.assertEqual(shader_values("MOON_CRATER_INSET")[0], mp.MOON_CRATER_INSET)
        self.assertEqual(shader_values("MOON_CRATER_RIM")[0], mp.MOON_CRATER_RIM)
        self.assertEqual(shader_values("MOON_CRATER_FLOOR")[0], mp.MOON_CRATER_FLOOR)
        for name, expected in (("MOON_CRATER_WALL", (0.86, 0.97)), ("MOON_CRATER_HALO", (1.00, 1.30)),
                               ("MOON_CRATER_BOWL", (0.45, 0.80))):
            self.assertEqual(tuple(shader_values(name)), expected, name)

    def test_crater_layers(self):
        calls = [tuple(float(part) for part in groups)
                 for groups in LAYER.findall(mp_strip_comments(self.source))]
        self.assertEqual(len(calls), len(mp.MOON_CRATER_LAYERS))
        for call, (cell, salt, low, high, occupancy, strength) in zip(calls, mp.MOON_CRATER_LAYERS):
            cell_value, salt_value, radius_low, radius_high, occ, amp = call
            self.assertEqual((cell_value, salt_value, radius_low, radius_high, occ, amp),
                             (cell, salt, low, high, occupancy, strength))


class LookContract(unittest.TestCase):
    def test_authored_disc_luminance(self):
        look = json.loads(LOOK_JSON.read_text())
        self.assertEqual(look["lighting"]["moonDiscLuminanceCdM2"], mp.MOON_DISC_LUMINANCE_CDM2)
        self.assertEqual(look["sky"]["moonDiscHalfAngleDegrees"], mp.MOON_DISC_HALF_ANGLE_DEG)
        self.assertEqual(look["lighting"]["moonIlluminanceLux"], mp.MOON_ILLUMINANCE_LUX)
        self.assertEqual(look["sky"]["moonAngularRadiusDegrees"], mp.MOON_ANGULAR_RADIUS_DEG)

    def test_illuminance_anchor_is_what_the_shader_used_to_draw(self):
        # The shipped disc was illuminance over the disc's solid angle; the tool's "current" branch still
        # reconstructs exactly that, so its before/after sheet is an honest A/B.
        derived = mp.MOON_ILLUMINANCE_LUX / (math.pi * math.tan(math.radians(mp.MOON_ANGULAR_RADIUS_DEG)) ** 2)
        self.assertAlmostEqual(derived, 2321.05, delta=1.0)


class PortBehaviour(unittest.TestCase):
    def test_2d_and_3d_lattices_agree_on_the_axis(self):
        # moonCell3 is moonCell plus a third prime and a salt: on a z=0 lattice with salt 0 the two hashes
        # must agree, which is what keeps the port and the shader one function.
        cx = np.arange(-4, 4, dtype=np.float64)
        self.assertTrue(np.array_equal(mp.moon_cell(cx, cx * 0.0), mp.moon_cell3(cx, cx * 0.0, cx * 0.0)))

    def test_salt_decorrelates_layers(self):
        cx = np.arange(-8, 8, dtype=np.float64)
        zeros = cx * 0.0
        for salt in (3.0, 11.0, 29.0):
            self.assertFalse(np.array_equal(mp.moon_cell3(cx, zeros, zeros, 0.0),
                                            mp.moon_cell3(cx, zeros, zeros, salt)))

    def test_noise_stays_in_range_and_is_periodic_per_cell(self):
        x = np.linspace(0.0, 8.0, 200)
        field = mp.moon_noise3(x, x * 0.3 + 1.0, x * 0.7)
        self.assertTrue(np.all(field >= 0.0) and np.all(field <= 1.0))
        # C1: the field must not jump across a cell boundary.
        steps = np.abs(np.diff(field))
        self.assertLess(float(steps.max()), 0.35)

    def test_surface_is_positive_and_bounded(self):
        y = np.linspace(-0.95, 0.95, 120)
        gx, gy = np.meshgrid(y, y)
        inside = gx * gx + gy * gy <= 1.0
        mu = np.sqrt(np.maximum(1.0 - np.minimum(gx * gx + gy * gy, 1.0), 0.0))
        surface = mp.moon_surface(gx[inside], gy[inside], mu[inside])
        self.assertTrue(np.all(surface > 0.0))
        self.assertLess(float(surface.max()), 1.6)
        self.assertGreater(float(surface.max() / np.percentile(surface, 10)), 1.5)


if __name__ == "__main__":
    unittest.main()
