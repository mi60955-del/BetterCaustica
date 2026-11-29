"""Checks that the offline water preview still describes the field the shaders and the host build.

The preview is only useful while it keeps computing what `water.slang` computes and what
`RtWaterWaves` pushes to it: the spectrum, the level-of-detail window and the footprint floor are the whole
tuning surface, and the push layout is the contract between the two. A value edited on one side and not the
other silently turns the preview's verdict into fiction. These tests pin the tables to the shader source and
the layout to `world_common.slang`, and exercise the parts of the port that can be checked analytically.
The fuller behavioural suite lives in the tool itself: `python tools/water_preview.py --check`.
"""

import re
import unittest
from pathlib import Path

import numpy as np

from tools import water_preview as wp

ROOT = Path(__file__).resolve().parent.parent
WATER_SHADER = ROOT / "shaders" / "pipelines" / "world" / "water.slang"
WORLD_COMMON = ROOT / "shaders" / "pipelines" / "world" / "world_common.slang"
WAVES_HOST = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "rt" / "RtWaterWaves.java"

SCALAR = re.compile(r"public static const \w+\s+([A-Z0-9_]+)\s*=\s*([^;]+);")
ARRAY = re.compile(r"public static const \w+\s+([A-Z0-9_]+)\s*\[[^]]*]\s*=\s*\{(.*?)};", re.S)
PAIR = re.compile(r"\(([-\d.]+)\s*,\s*([-\d.]+)\)")


def strip_comments(body: str) -> str:
    return re.sub(r"//[^\n]*", "", body)


def shader_scalars(source: str) -> dict[str, float]:
    """Every `static const` declared as a plain number or a ratio of two numbers."""
    found = {}
    for name, value in SCALAR.findall(source):
        literal = strip_comments(value).strip()
        parts = [part.strip().rstrip("uf") for part in literal.split("/")]
        if len(parts) > 2:
            continue
        try:
            numbers = [float(part) for part in parts]
        except ValueError:
            continue
        found[name] = numbers[0] / numbers[1] if len(numbers) == 2 else numbers[0]
    return found


def shader_array(source: str, name: str) -> list[float]:
    for found, body in ARRAY.findall(source):
        if found == name:
            return [float(value) for value in re.findall(r"-?\d+\.?\d*", strip_comments(body))]
    raise AssertionError(f"{name} is not declared as an array in water.slang")


def shader_pairs(source: str, name: str) -> list[tuple[float, float]]:
    for found, body in ARRAY.findall(source):
        if found == name:
            return [(float(x), float(y)) for x, y in PAIR.findall(strip_comments(body))]
    raise AssertionError(f"{name} is not declared as an array of float2 in water.slang")


class ShaderConstantTest(unittest.TestCase):
    """The preview's SHADER-side constants are the shader's constants, not a copy that drifted."""

    def setUp(self):
        self.source = WATER_SHADER.read_text(encoding="utf-8")

    def test_scalar_constants_match_shader(self):
        constants = shader_scalars(self.source)
        mirrored = {
            "WAVE_BANDS": wp.WAVE_BANDS,
            "WAVE_PER_BAND": wp.WAVE_PER_BAND,
            "WAVE_SLOPE": wp.WAVE_SLOPE,
            "WAVE_WARP": wp.WAVE_WARP,
            "WAVE_WARP_CELLS": wp.WAVE_WARP_CELLS,
            "WAVE_INV_SQRT_PER_BAND": wp.WAVE_INV_SQRT_PER_BAND,
            "WAVE_RELIEF_CAP": wp.WAVE_RELIEF_CAP,
            "WATER_FOOTPRINT_MIN_COS": wp.WATER_FOOTPRINT_MIN_COS,
            "WATER_REFLECT_MIN_Y": wp.WATER_REFLECT_MIN_Y,
        }
        for name, ours in mirrored.items():
            self.assertIn(name, constants, f"{name} disappeared from water.slang")
            self.assertAlmostEqual(constants[name], ours, places=6,
                                   msg=f"{name} drifted between shader and preview")

    def test_spectrum_tables_match_shader(self):
        lambdas = shader_array(self.source, "WAVE_BAND_LAMBDA")
        np.testing.assert_allclose(lambdas, wp.WAVE_BAND_LAMBDA, rtol=0, atol=1e-5)
        directions = shader_pairs(self.source, "WAVE_BAND_DIR")
        np.testing.assert_allclose(directions, wp.WAVE_BAND_DIR, rtol=0, atol=1e-5)
        warps = shader_pairs(self.source, "WAVE_BAND_WARP_DIR")
        np.testing.assert_allclose(warps, wp.WAVE_BAND_WARP_DIR, rtol=0, atol=1e-5)
        rotations = shader_pairs(self.source, "WAVE_HEADING_ROT")
        np.testing.assert_allclose(rotations, wp.WAVE_HEADING_ROT, rtol=0, atol=1e-5)
        phases = shader_array(self.source, "WAVE_PHASE")
        np.testing.assert_allclose(phases, wp.WAVE_PHASE, rtol=0, atol=1e-5)
        self.assertEqual(len(phases), wp.WAVE_BANDS * wp.WAVE_PER_BAND)

    def test_lod_window_matches_shader(self):
        """The fade is the only thing retiring a band, so its window is part of the tuning surface."""
        body = re.search(r"float waterWaveLodWeight\([^)]*\)\s*\{(.*?)\}", self.source, re.S).group(1)
        inner, outer = (float(value) for value in re.search(
            r"smoothstep\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,", body).groups())
        self.assertAlmostEqual(inner, wp.WATER_LOD_INNER)
        self.assertAlmostEqual(outer, wp.WATER_LOD_OUTER)


class HostSideTest(unittest.TestCase):
    """The numbers the host multiplies into each phase are the shader's too."""

    def test_host_numbers_match_shader(self):
        constants = shader_scalars(WATER_SHADER.read_text(encoding="utf-8"))
        self.assertAlmostEqual(constants["WAVE_G"], wp.WAVE_G, places=6)
        self.assertAlmostEqual(constants["WAVE_SPEED"], wp.WAVE_SPEED, places=6)
        self.assertAlmostEqual(constants["WAVE_WARP_CELLS"], wp.WAVE_WARP_CELLS, places=6)

    def test_push_arrays_are_declared_for_every_band(self):
        """`RtWaterWaves` sizes its arrays from the band count; world_common has to agree on the layout."""
        source = WORLD_COMMON.read_text(encoding="utf-8")
        for name in ("wavePhase", "wavePrevious", "waveCellOffset"):
            self.assertRegex(source, rf"public \w+\s+{name}\[\d+];",
                             f"{name} is no longer a fixed-size WorldPush array")
        self.assertNotIn("waterAnchor", source,
                         "the water domain is world-locked; no push anchor is needed")

    def test_host_builds_every_pushed_band(self):
        source = WAVES_HOST.read_text(encoding="utf-8")
        self.assertRegex(source, r"new Float4\[BANDS]")
        self.assertRegex(source, r"new Int4\[BANDS]")


class PortBehaviourTest(unittest.TestCase):
    """Invariants of the ported field that do not need a full check-suite run."""

    def test_rebase_moves_the_pushed_data_not_the_sea(self):
        clock = 321.0
        point = np.array([[120.5, -40.25]], np.float32)
        heights = [float(np.ravel(wp.new_height(point, 63.0, origin, clock, np.float32(1.0)))[0])
                   for origin in ((0, 63, 0), (4096, 63, 4096), (-8192, -64, 3000))]
        np.testing.assert_allclose(heights, heights[0], atol=5e-3)

    def test_retired_bands_carry_no_slope(self):
        """A band whose wavelength is inside the pixel footprint contributes nothing to the gradient."""
        push = wp.wave_frame((0, 62, 0), 10.0, 10.0, 1.0)
        coarse = wp.wave_field(np.array([[3.0, 5.0]], np.float32), np.float32(-59.0), push,
                               np.float32(1000.0))[1]
        np.testing.assert_allclose(coarse, 0.0, atol=1e-6)

    def test_footprint_grows_with_grazing_angle(self):
        cone = np.float32(0.5)
        near = float(wp.water_projected_footprint(cone, np.float32(1.0)))
        grazing = float(wp.water_projected_footprint(cone, np.float32(0.004)))
        self.assertGreater(grazing, near * 50.0)

    def test_tool_checks_pass(self):
        """The agent-facing verdicts: all seven must hold against this exact port."""
        for record in wp.run_checks():
            self.assertTrue(record["pass"], f"{record['name']}: {record['detail']}")


if __name__ == "__main__":
    unittest.main()
