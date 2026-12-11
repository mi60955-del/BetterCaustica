"""Checks that the offline rainbow/bead preview still describes the shaders it borrows.

`tools/rainbow_preview.py` is only useful while it computes the same bow as sky.slang and the same
bead field as the display pass. These tests pin both sets of constants, check that the WorldPush,
config and settings lanes still exist, and exercise the gates and the spectrum of the port. The
fuller behavioural suite lives in the tool itself: `python tools/rainbow_preview.py --check`.
"""

import math
import re
import unittest
from pathlib import Path

import numpy as np

from tools import rainbow_preview as rp

ROOT = Path(__file__).resolve().parent.parent
SKY = ROOT / "shaders" / "pipelines" / "world" / "sky.slang"
RMISS = ROOT / "shaders" / "pipelines" / "world" / "sky.rmiss.slang"
WORLD_COMMON = ROOT / "shaders" / "pipelines" / "world" / "world_common.slang"
DISPLAY = ROOT / "shaders" / "pipelines" / "display" / "main.comp.slang"
CONFIG = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "CausticaConfig.java"
SETTINGS = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "client" / "CausticaSettings.java"
LOOK_JSON = ROOT / "src" / "main" / "resources" / "bettercaustica" / "color" / "looks" / "default" / "look.json"

SHADER_FLOATS = re.compile(r"public static const (?:float|float3)\s+([A-Z0-9_]+)\s*=\s*([^;]+);")
STATIC_FLOATS = re.compile(r"static const float\s+([A-Z0-9_]+)\s*=\s*([^;]+);")


def strip_comments(text):
    return re.sub(r"//[^\n]*", "", text)


def declared_values(path, pattern, name):
    for found, body in pattern.findall(strip_comments(path.read_text(encoding="utf-8"))):
        if found == name:
            return [float(value) for value in re.findall(r"-?\d+\.?\d*", body.replace("float3", ""))]
    raise AssertionError(f"{name} is not declared in {path}")


class ShaderContract(unittest.TestCase):
    def test_bow_geometry_and_gain(self):
        self.assertEqual(declared_values(SKY, SHADER_FLOATS, "RAINBOW_GAIN")[0], rp.RAINBOW_GAIN)
        self.assertEqual(declared_values(SKY, SHADER_FLOATS, "RAINBOW_PRIMARY_IN")[0],
                         rp.RAINBOW_PRIMARY_IN)
        self.assertEqual(declared_values(SKY, SHADER_FLOATS, "RAINBOW_PRIMARY_OUT")[0],
                         rp.RAINBOW_PRIMARY_OUT)
        self.assertEqual(declared_values(SKY, SHADER_FLOATS, "RAINBOW_SECONDARY_IN")[0],
                         rp.RAINBOW_SECONDARY_IN)
        self.assertEqual(declared_values(SKY, SHADER_FLOATS, "RAINBOW_SECONDARY_OUT")[0],
                         rp.RAINBOW_SECONDARY_OUT)
        self.assertEqual(declared_values(SKY, SHADER_FLOATS, "RAINBOW_SECONDARY_GAIN")[0],
                         rp.RAINBOW_SECONDARY_GAIN)

    def test_bow_colours(self):
        for name, expected in (("RAINBOW_VIOLET", rp.RAINBOW_VIOLET),
                               ("RAINBOW_BLUE", rp.RAINBOW_BLUE),
                               ("RAINBOW_GREEN", rp.RAINBOW_GREEN),
                               ("RAINBOW_YELLOW", rp.RAINBOW_YELLOW),
                               ("RAINBOW_RED", rp.RAINBOW_RED)):
            self.assertEqual(tuple(declared_values(SKY, SHADER_FLOATS, name)), expected, name)

    def test_droplet_field(self):
        for name in ("DROPLET_LAYER_CELLS", "DROPLET_LAYER_ROWS", "DROPLET_LAYER_RADIUS",
                     "DROPLET_LAYER_DENSITY", "DROPLET_LAYER2_DENSITY",
                     "DROPLET_STATIC_CELLS", "DROPLET_STATIC_DENSITY",
                     "DROPLET_WARP", "DROPLET_WARP_LIMIT",
                     "DROPLET_TRAIL", "DROPLET_TRAIL_LENGTH", "DROPLET_ABSORB",
                     "DROPLET_LAYER_SPEED", "DROPLET_LAYER2_SPEED", "DROPLET_DRY_SLOWDOWN"):
            self.assertEqual(declared_values(DISPLAY, STATIC_FLOATS, name)[0], getattr(rp, name), name)


class DataContract(unittest.TestCase):
    def test_world_push_lane_exists(self):
        source = WORLD_COMMON.read_text(encoding="utf-8")
        self.assertRegex(source, r"public float4\s+rainbow;")

    def test_miss_shader_draws_the_bow(self):
        source = RMISS.read_text(encoding="utf-8")
        self.assertIn("rainbowRadiance(dir, state)", source)

    def test_display_pass_reads_the_beads(self):
        source = DISPLAY.read_text(encoding="utf-8")
        self.assertIn("pc.dropletStrength", source)
        self.assertIn("pc.dropletTime", source)

    def test_config_switches_exist_and_default_on(self):
        source = CONFIG.read_text(encoding="utf-8")
        self.assertRegex(source, r'bool\("caustica\.rt\.rainbow", "sky\.rainbow", true\)')
        self.assertRegex(source, r'bool\("caustica\.rt\.screenDroplets", "sky\.screen-droplets", true\)')

    def test_settings_publish_both_rows(self):
        source = SETTINGS.read_text(encoding="utf-8")
        self.assertIn('"sky.rainbow"', source)
        self.assertIn('"sky.screen-droplets"', source)

    def test_sun_illuminance_matches_the_look(self):
        import json
        look = json.loads(LOOK_JSON.read_text(encoding="utf-8"))
        self.assertEqual(look["lighting"]["sunIlluminanceLux"], rp.SUN_ILLUMINANCE_LUX)


class PortBehaviour(unittest.TestCase):
    @staticmethod
    def bow_dir(angle_from_anti_deg, sun_alt_deg=22.0):
        """A direction `angle_from_anti_deg` from the anti-solar point, in the vertical plane."""
        elevation = math.radians(-sun_alt_deg + angle_from_anti_deg)
        return np.array([0.0, math.sin(elevation), -math.cos(elevation)])

    def test_spectrum_ends(self):
        violet = rp.rainbow_spectrum(np.array(0.0))
        red = rp.rainbow_spectrum(np.array(1.0))
        self.assertGreater(violet[2], violet[0])
        self.assertGreater(red[0], red[2])

    def test_primary_and_secondary_exist_and_secondary_is_fainter(self):
        primary = float(rp.rainbow_radiance(self.bow_dir(41.6)[None, :], 22.0, 1.0).max())
        secondary = float(rp.rainbow_radiance(self.bow_dir(51.9)[None, :], 22.0, 1.0).max())
        self.assertGreater(primary, 0.0)
        self.assertGreater(secondary, 0.0)
        self.assertLess(secondary, primary)

    def test_the_gap_between_the_bows_is_dark(self):
        gap = float(rp.rainbow_radiance(self.bow_dir(47.0)[None, :], 22.0, 1.0).max())
        self.assertEqual(gap, 0.0)

    def test_sun_rain_and_horizon_gates(self):
        dirs = self.bow_dir(41.6)[None, :]
        self.assertEqual(float(rp.rainbow_radiance(dirs, -8.0, 1.0).max()), 0.0)
        self.assertEqual(float(rp.rainbow_radiance(dirs, 22.0, 0.0).max()), 0.0)
        below = dirs.copy()
        below[0, 1] = -0.1
        below /= np.linalg.norm(below, axis=-1, keepdims=True)
        self.assertEqual(float(rp.rainbow_radiance(below, 22.0, 1.0).max()), 0.0)

    def test_drops_are_a_no_op_at_zero_strength_or_fade(self):
        image = np.linspace(0.0, 1.0, 12 * 16 * 3).reshape(12, 16, 3)
        np.testing.assert_array_equal(rp.apply_droplets(image, 0.0, 3.0), image)
        np.testing.assert_array_equal(rp.apply_droplets(image, 1.0, 3.0, 0.0), image)

    def test_drying_only_dims_the_drops_already_present(self):
        # The host freezes both the density and the clock while the lens dries, so a lower fade is a
        # blend of the same field toward the clear image -- never a different set of drops.
        yy, xx = np.mgrid[0:120, 0:180]
        scene = np.stack([xx / 179.0, yy / 119.0, 0.4 + 0.2 * np.sin(xx * 0.1)], axis=-1)
        wet = rp.apply_droplets(scene, 1.0, 3.0, 1.0)
        half = rp.apply_droplets(scene, 1.0, 3.0, 0.5)
        np.testing.assert_allclose(half, scene + (wet - scene) * 0.5, atol=1.0e-12)

    def test_drop_mask_is_bounded_and_moves_with_time(self):
        yy, xx = np.mgrid[0:96, 0:160]
        px = xx.astype(np.float64)
        py = yy.astype(np.float64)
        mask = rp.rain_mask(px, py, 96.0, 0.0, 1.0)
        self.assertTrue(np.all(mask >= 0.0) and np.all(mask <= 1.0))
        self.assertGreater(float(mask.mean()), 0.002)
        self.assertEqual(float(rp.rain_mask(px, py, 96.0, 0.0, 0.0).max()), 0.0)
        later = rp.rain_mask(px, py, 96.0, 1.7, 1.0)
        self.assertGreater(float(np.abs(mask - later).max()), 1.0e-3)

    def test_drying_never_seeds_new_drops(self):
        # One cell, so the wrap behaviour is isolated: the drop slides while the glass dries and is
        # gone once it reaches the end of its cell -- it must never reappear at the top.
        yy, xx = np.mgrid[0:120, 0:120]
        px = xx.astype(np.float64)
        py = yy.astype(np.float64)
        start = rp._rain_falling(px, py, 120.0, 0.0, 0.0, 1.0, 1.0, 20.0, 1.0,
                                 rp.DROPLET_LAYER_SPEED, 11)
        later = rp._rain_falling(px, py, 120.0, 0.0, 1.0, 1.0, 1.0, 20.0, 1.0,
                                 rp.DROPLET_LAYER_SPEED, 11)
        self.assertGreater(float(np.abs(start - later).max()), 1.0e-3)
        drained = rp._rain_falling(px, py, 120.0, 0.0, 60.0, 1.0, 1.0, 20.0, 1.0,
                                   rp.DROPLET_LAYER_SPEED, 11)
        self.assertEqual(float(drained.max()), 0.0)

    def test_the_refraction_offset_is_radial_not_swirled(self):
        # The mask gradient has to vanish on a head's centre: a displacement that kept its length there
        # would rotate with the angle and read as a spiral, which is the artifact this field replaced.
        height = 96.0
        yy, xx = np.mgrid[0:48, 0:96]
        px = xx.astype(np.float64)
        py = yy.astype(np.float64)
        strength, time_s = 1.0, 0.0
        mask = rp.rain_mask(px, py, height, time_s, strength)
        mask_x = rp.rain_mask(px + 0.2, py, height, time_s, strength)
        mask_y = rp.rain_mask(px, py + 0.2, height, time_s, strength)
        gx = (mask_x - mask) / 0.2
        gy = (mask_y - mask) / 0.2
        gradient = np.sqrt(gx * gx + gy * gy)
        centre = (mask > 0.98) & (gradient < 0.5)
        self.assertTrue(centre.any(), "no drop centre found to check")


if __name__ == "__main__":
    unittest.main()
