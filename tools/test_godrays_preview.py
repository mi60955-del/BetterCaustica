"""Checks that the screen-space god rays preview still describes the code it mirrors.

The preview exists to judge one thing without launching the game: the gather turns occlusion
structure into beams, and nothing else. That claim is easy to lose touch with. The constants are the
tuning surface, so they are pinned here against both source sides, and the behaviour tests then
exercise the claim itself: a below-threshold sky launches nothing, a non-sky tap launches nothing,
an occluder carves a dimmer wedge than the open side, the gathered light is bounded by the ceiling,
and a zero strength is exactly zero. The source audits read the display binding, the display fetch
gate and the frame wiring, because drop one and the pass runs but nothing reaches the screen.

Run: python -m unittest tools.test_godrays_preview
"""

import re
import unittest
from pathlib import Path

import numpy as np

from tools import godrays_preview as rays

ROOT = Path(__file__).resolve().parent.parent
SHADER = ROOT / "shaders" / "pipelines" / "god_rays" / "main.comp.slang"
DISPLAY_MAIN = ROOT / "shaders" / "pipelines" / "display" / "main.comp.slang"
DISPLAY_BINDINGS = ROOT / "shaders" / "pipelines" / "display" / "bindings.slang"
COMMON = ROOT / "shaders" / "common" / "display_common.slang"
COMPOSITE = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "rt" / "RtComposite.java"
CONFIG = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "CausticaConfig.java"
EXPOSURE_HIST = ROOT / "shaders" / "pipelines" / "exposure_hist" / "main.comp.slang"
RT_BINDINGS = (ROOT / "buildSrc" / "src" / "main" / "groovy" / "dev" / "comfyfluffy" / "caustica"
               / "build" / "GenerateRtBindings.groovy")

DECLARATION = re.compile(r"static const float ([A-Z0-9_]+) = ([^;]+);")


def shader_constants() -> dict[str, float]:
    text = SHADER.read_text(encoding="utf-8")
    found = {}
    for name, value in DECLARATION.findall(text):
        literal = value.strip()
        if literal.endswith("f"):
            literal = literal[:-1]
        found[name] = float(literal)
    return found


def god_ray_config() -> dict[str, float | bool]:
    text = CONFIG.read_text(encoding="utf-8")
    start = text.index("public static final class GodRays")
    end = text.index("private GodRays()", start)
    section = text[start:end]
    values: dict[str, float | bool] = {}
    for name, default, lo, hi in re.findall(
            r'clampedFloat\("caustica\.rt\.godRays\.[A-Za-z]+",\s*"god-rays\.([a-z-]+)",\s*'
            r'(-?[0-9.]+)f,\s*(-?[0-9.]+)f,\s*(-?[0-9.]+)f\)', section):
        values[name] = float(default)
    for name, default in re.findall(
            r'clampedInt\("caustica\.rt\.godRays\.[A-Za-z]+",\s*"god-rays\.([a-z-]+)",\s*(\d+)', section):
        values[name] = int(default)
    for name, default in re.findall(
            r'bool\("caustica\.rt\.godRays\.[A-Za-z]+",\s*"god-rays\.([a-z-]+)",\s*(true|false)\)', section):
        values[name] = default == "true"
    return values


class ConstantsTest(unittest.TestCase):
    def test_shader_constants_match_preview(self):
        constants = shader_constants()
        self.assertAlmostEqual(constants["HOT_THRESHOLD"], rays.SHADER_HOT_THRESHOLD, places=6)
        self.assertAlmostEqual(constants["HOT_CEILING"], rays.SHADER_HOT_CEILING, places=6)
        self.assertAlmostEqual(constants["SHAFT_GAIN"], rays.SHADER_SHAFT_GAIN, places=6)
        self.assertAlmostEqual(constants["SKY_DEPTH"], rays.SHADER_SKY_DEPTH, places=9)

    def test_config_defaults_match_preview(self):
        config = god_ray_config()
        self.assertEqual(config["enabled"], rays.DEFAULT_ENABLED)
        self.assertAlmostEqual(config["strength"], rays.DEFAULT_STRENGTH, places=6)
        self.assertAlmostEqual(config["density"], rays.DEFAULT_DENSITY, places=6)
        self.assertAlmostEqual(config["decay"], rays.DEFAULT_DECAY, places=6)
        self.assertEqual(config["resolution"], rays.DEFAULT_RESOLUTION)
        self.assertEqual(config["samples"], rays.DEFAULT_SAMPLES)

    def test_sky_depth_matches_exposure_histogram(self):
        """One sky test for both passes, or the exposure meter and the gather disagree about the sky."""
        text = EXPOSURE_HIST.read_text(encoding="utf-8")
        match = re.search(r"depthImage\[guidePix\]\s*<=\s*([0-9.eE+-]+)", text)
        self.assertIsNotNone(match)
        self.assertAlmostEqual(float(match.group(1)), rays.SHADER_SKY_DEPTH, places=9)


class BehaviourTest(unittest.TestCase):
    def test_control_strength_zero_is_exactly_zero(self):
        scene = np.full((36, 64, 3), 8.0, dtype=np.float32)
        depth = np.zeros((36, 64), dtype=np.float32)
        result = rays.god_rays(scene, depth, (0.5, 0.2), strength=0.0, samples=16, divisor=4)
        self.assertFalse(np.any(result))

    def test_below_threshold_sky_launches_nothing(self):
        scene = np.full((36, 64, 3), rays.SHADER_HOT_THRESHOLD * 0.5, dtype=np.float32)
        depth = np.zeros((36, 64), dtype=np.float32)
        result = rays.god_rays(scene, depth, (0.5, 0.2), strength=1.0, samples=16, divisor=4)
        self.assertFalse(np.any(result))

    def test_non_sky_taps_launch_nothing(self):
        """A blown-out wall is not a sun: the depth gate, not brightness, decides what may scatter."""
        scene = np.full((36, 64, 3), 50.0, dtype=np.float32)
        depth = np.full((36, 64), 0.3, dtype=np.float32)
        result = rays.god_rays(scene, depth, (0.5, 0.2), strength=1.0, samples=16, divisor=4)
        self.assertFalse(np.any(result))

    def test_gather_is_bounded_by_the_soft_ceiling(self):
        scene = np.full((36, 64, 3), 500.0, dtype=np.float32)
        depth = np.zeros((36, 64), dtype=np.float32)
        result = rays.god_rays(scene, depth, (0.5, 0.2), strength=1.0, density=1.0,
                               decay=1.0, samples=16, divisor=4)
        bound = rays.SHADER_HOT_CEILING * rays.SHADER_SHAFT_GAIN
        self.assertGreater(float(result.max()), 0.0)
        self.assertLessEqual(float(result.max()), bound + 1.0e-3)

    def test_occluder_carves_a_darker_wedge(self):
        """The core claim: the same sky, the same sun, less light behind geometry."""
        height, width = 90, 160
        scene = np.full((height, width, 3), 8.0, dtype=np.float32)
        depth = np.zeros((height, width), dtype=np.float32)
        # A vertical depth bar left of the sun, so the probe below it marches through it and the mirrored
        # probe on the open side does not.
        bar = (np.abs((np.arange(width) + 0.5) / width - 0.40) < 0.06)
        band = (np.arange(height) + 0.5) / height
        occluder = bar[None, :] & ((band > 0.30) & (band < 0.70))[:, None]
        depth[occluder] = 0.4
        scene[occluder] = 0.01
        sun = (0.50, 0.10)
        result = rays.god_rays(scene, depth, sun, strength=1.0, density=1.0, decay=0.94,
                               samples=48, divisor=2)
        probe_row = int(0.85 * height)
        shadow_x = int(0.40 * width)   # below the bar, on the line to the sun
        open_x = int(0.80 * width)     # open sky on the other side
        shadow = float(result[probe_row, shadow_x].max())
        open_ = float(result[probe_row, open_x].max())
        self.assertGreater(open_, shadow * 1.5,
                           f"open {open_} should clearly exceed shadowed {shadow}")

    def test_same_input_same_output(self):
        scene = np.full((36, 64, 3), 3.0, dtype=np.float32)
        depth = np.zeros((36, 64), dtype=np.float32)
        first = rays.god_rays(scene, depth, (0.7, 0.2), samples=32, divisor=4)
        second = rays.god_rays(scene, depth, (0.7, 0.2), samples=32, divisor=4)
        np.testing.assert_array_equal(first, second)


class SourceWiringTest(unittest.TestCase):
    def test_display_binding_declares_the_rays_image(self):
        text = DISPLAY_BINDINGS.read_text(encoding="utf-8")
        self.assertRegex(text, r'\[\[vk::binding\(10, 0\)\]\] public Sampler2D godRayImage;')

    def test_display_fetch_is_gated_by_strength(self):
        text = DISPLAY_MAIN.read_text(encoding="utf-8")
        self.assertIn("if (pc.godRayStrength <= 0.0)", text)
        self.assertIn("sampleGodRays(pix, w, h)", text)

    def test_push_struct_exists_for_the_build_probe(self):
        text = COMMON.read_text(encoding="utf-8")
        self.assertIn("public struct GodRaysPush", text)
        for field in ("sunUv", "renderTexels", "sunStrength", "density", "decay", "samples"):
            self.assertRegex(text, r"public (?:float2|float|int)\s+%s;" % field)

    def test_composite_dispatches_and_gates_the_pass(self):
        text = COMPOSITE.read_text(encoding="utf-8")
        self.assertIn("godRaysPipeline.dispatch(cmd, godRaysImage", text)
        self.assertIn("godRayStrength", text)
        self.assertIn("float godRayStrength = godRaysOn", text)
        self.assertIn("godRaysOn ? CausticaConfig.Rt.GodRays.STRENGTH.value() : 0f", text)

    def test_binding_generator_registers_the_resources(self):
        text = RT_BINDINGS.read_text(encoding="utf-8")
        self.assertIn('[prefix: "GOD_RAYS"', text)
        for resource in ('OUTPUT: "godRayImage"', 'SOURCE: "sceneImage"',
                         'DEPTH: "depthImage"', 'EXPOSURE: "exposureImage"'):
            self.assertIn(resource, text)
        self.assertIn('GOD_RAYS: "godRayImage"', text)


if __name__ == "__main__":
    unittest.main()
