"""Checks that the offline aurora preview still describes what sky.slang draws and look.json authors.

The preview is only useful while it computes the same curtain field as `sky.slang` and the same authored
luminance the look package pushes to it. These tests pin the shader constants and the look value, check
that the WorldPush and config lanes still exist, and exercise the behaviour of the port (night gate,
snow gate, horizon, motion, hue). The fuller behavioural suite lives in the tool itself:
`python tools/aurora_preview.py --check`.
"""

import json
import re
import unittest
from pathlib import Path

import numpy as np

from tools import aurora_preview as ap

ROOT = Path(__file__).resolve().parent.parent
SKY = ROOT / "shaders" / "pipelines" / "world" / "sky.slang"
WORLD_COMMON = ROOT / "shaders" / "pipelines" / "world" / "world_common.slang"
CONFIG = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "CausticaConfig.java"
LOOK_JSON = ROOT / "src" / "main" / "resources" / "bettercaustica" / "color" / "looks" / "default" / "look.json"

FLOATS = re.compile(r"public static const (?:float|float3)\s+([A-Z0-9_]+)\s*=\s*([^;]+);")


def strip_comments(text: str) -> str:
    return re.sub(r"//[^\n]*", "", text)


def shader_values(name: str) -> list[float]:
    for found, body in FLOATS.findall(strip_comments(SKY.read_text(encoding="utf-8"))):
        if found == name:
            return [float(value) for value in re.findall(r"-?\d+\.?\d*", body.replace("float3", ""))]
    raise AssertionError(f"{name} is not declared as a static constant in sky.slang")


class ShaderContract(unittest.TestCase):
    def test_shell_and_drift(self):
        self.assertEqual(shader_values("AURORA_SHELL")[0], ap.AURORA_SHELL)
        self.assertEqual(shader_values("AURORA_HEIGHT_SCALE")[0], ap.AURORA_HEIGHT_SCALE)
        self.assertEqual(shader_values("AURORA_DRIFT")[0], ap.AURORA_DRIFT)

    def test_night_gate(self):
        self.assertEqual(shader_values("AURORA_NIGHT_LOW")[0], ap.AURORA_NIGHT_LOW)
        self.assertEqual(shader_values("AURORA_NIGHT_HIGH")[0], ap.AURORA_NIGHT_HIGH)

    def test_chromaticities(self):
        for name, expected in (("AURORA_GREEN", ap.AURORA_GREEN),
                               ("AURORA_TEAL", ap.AURORA_TEAL),
                               ("AURORA_VIOLET", ap.AURORA_VIOLET)):
            self.assertEqual(tuple(shader_values(name)), expected, name)


class DataContract(unittest.TestCase):
    def test_world_push_lane_exists(self):
        source = WORLD_COMMON.read_text(encoding="utf-8")
        self.assertRegex(source, r"public float4\s+aurora;")

    def test_both_consumers_call_the_layer(self):
        rmiss = (SKY.parent / "sky.rmiss.slang").read_text(encoding="utf-8")
        self.assertIn("auroraRadiance(dir, state)", rmiss)
        irradiance = (SKY.parent.parent / "sky_lut" / "irradiance.comp.slang").read_text(
            encoding="utf-8")
        self.assertIn("auroraRadiance(dir, sky)", irradiance)

    def test_config_switch_exists_and_defaults_on(self):
        source = CONFIG.read_text(encoding="utf-8")
        self.assertRegex(source, r'bool\("caustica\.rt\.aurora", "sky\.aurora", true\)')

    def test_authored_luminance(self):
        look = json.loads(LOOK_JSON.read_text(encoding="utf-8"))
        self.assertEqual(look["lighting"]["auroraLuminanceCdM2"], ap.AURORA_LUMINANCE_CDM2)
        self.assertEqual(look["lighting"]["starLuminanceCdM2"], ap.STAR_LUMINANCE_CDM2)
        self.assertEqual(look["lighting"]["nightAirglowLuminanceCdM2"], ap.NIGHT_AIRGLOW_CDM2)
        self.assertEqual(look["sky"]["sunNoonSouthTiltDegrees"], ap.SUN_NOON_SOUTH_TILT_DEG)


class PortBehaviour(unittest.TestCase):
    @staticmethod
    def grid(width=96, height=48):
        return ap.view_dirs(width, height, 80.0, 12.0)

    def test_noise_stays_in_range_and_is_continuous(self):
        x = np.linspace(-6.0, 6.0, 300)
        y = x * 0.37 + 1.0
        noise = ap.aurora_noise(x, y)
        self.assertTrue(np.all(noise >= 0.0) and np.all(noise <= 1.0))
        self.assertLess(float(np.abs(np.diff(noise)).max()), 0.5)
        fbm = ap.aurora_fbm(x * 0.3, y * 0.3)
        self.assertTrue(np.all(fbm >= 0.0) and np.all(fbm <= 1.0))
        self.assertLess(float(np.abs(np.diff(fbm)).max()), 0.35)

    def test_hash_is_decorrelated(self):
        x = np.arange(-8.0, 8.0)
        self.assertFalse(np.array_equal(ap.aurora_hash(x, x * 0.0), ap.aurora_hash(x * 0.0, x)))

    def test_night_and_snow_gates(self):
        dirs = self.grid()
        self.assertGreater(float(ap.aurora_radiance(dirs, -0.45, 0.0, ap.AURORA_LUMINANCE_CDM2).max()),
                           0.0)
        self.assertEqual(float(ap.aurora_radiance(dirs, 0.25, 0.0, ap.AURORA_LUMINANCE_CDM2).max()),
                         0.0)
        self.assertEqual(float(ap.aurora_radiance(dirs, -0.45, 0.0, 0.0).max()), 0.0)

    def test_below_horizon_is_empty(self):
        dirs = self.grid()
        below = dirs.copy()
        below[..., 1] = -np.abs(below[..., 1]) - 0.01
        below /= np.linalg.norm(below, axis=-1, keepdims=True)
        self.assertEqual(float(ap.aurora_radiance(below, -0.45, 0.0, ap.AURORA_LUMINANCE_CDM2).max()),
                         0.0)

    def test_pattern_moves_with_time_and_keeps_green(self):
        dirs = self.grid()
        first = ap.aurora_radiance(dirs, -0.45, 0.0, ap.AURORA_LUMINANCE_CDM2)
        later = ap.aurora_radiance(dirs, -0.45, 420.0, ap.AURORA_LUMINANCE_CDM2)
        self.assertGreater(float(np.abs(first - later).max()), 0.1)
        lit = first[first[..., 1] > 0.05]
        self.assertGreater(len(lit), 0)
        self.assertGreater(float(np.mean(lit[:, 1] / np.maximum(lit[:, 0] + lit[:, 2], 1.0e-6))), 1.2)


if __name__ == "__main__":
    unittest.main()
