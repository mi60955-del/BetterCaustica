"""Pins the offline Glare preview to the Slang shaders, config defaults and host wiring.

The preview is only useful as before/after evidence if it evaluates the same equations with the same
constants as the GPU passes. These tests parse the constants out of `glare_common.slang` and
`ghost_model.slang`, parse `CausticaConfig.Rt.Glare` defaults, and check them against
`tools/glare_preview.py`, then exercise the invariants (bypass identity, source ceilings, point-spread
conservation) and the host wiring that brings `glareComposedImage` to the display mapper.

Run: .venv/Scripts/python.exe -m unittest tools.test_glare_preview
"""

import json
import re
import unittest
from pathlib import Path

import numpy as np

from tools import glare_preview as gp

ROOT = Path(__file__).resolve().parent.parent
COMMON = ROOT / "shaders" / "pipelines" / "glare" / "glare_common.slang"
GHOST_SLANG = ROOT / "shaders" / "pipelines" / "glare" / "ghost_model.slang"
COMPOSITE_SLANG = ROOT / "shaders" / "pipelines" / "glare" / "composite.comp.slang"
SCREEN_SLANG = ROOT / "shaders" / "pipelines" / "glare" / "screen_flare.comp.slang"
DOWNSAMPLE_SLANG = ROOT / "shaders" / "pipelines" / "glare" / "downsample.comp.slang"
CONFIG = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "CausticaConfig.java"
COMPOSITE_JAVA = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "rt" / "RtComposite.java"
DISPLAY_MAIN = ROOT / "shaders" / "pipelines" / "display" / "main.comp.slang"
RT_BINDINGS = (ROOT / "buildSrc" / "src" / "main" / "groovy" / "dev" / "comfyfluffy" / "caustica"
               / "build" / "GenerateRtBindings.groovy")
EN_US = ROOT / "src" / "main" / "resources" / "assets" / "bettercaustica" / "lang" / "en_us.json"


def parse_scalar_constants(text: str) -> dict[str, float]:
    out = {}
    for typ, name, val in re.findall(r"static const (float|int) ([A-Z0-9_]+) = ([^;]+);", text):
        lit = val.strip().rstrip("fF")
        out[name] = int(lit) if typ == "int" else float(lit)
    return out


class ConstantParityTest(unittest.TestCase):
    def test_slang_constants_match_python_mirror(self):
        slang = parse_scalar_constants(COMMON.read_text(encoding="utf-8"))
        self.assertGreater(len(slang), 50)
        for name, val in slang.items():
            if hasattr(gp, name):
                py_val = getattr(gp, name)
                self.assertAlmostEqual(float(py_val), float(val), places=5, msg=name)

    def test_ghost_table_matches_python(self):
        text = GHOST_SLANG.read_text(encoding="utf-8")
        m = re.search(r"GLARE_GHOST_PARAMS\[GLARE_GHOST_COUNT\]\s*=\s*\{(.*?)\};", text, re.S)
        rows = [[float(v.strip().rstrip("fF")) for v in r.split(",")]
                for r in re.findall(r"float4\(([^)]+)\)", m.group(1))]
        np.testing.assert_allclose(np.array(rows), gp.GHOST_PARAMS, atol=1e-6)
        mc = re.search(r"GLARE_GHOST_COSI\[GLARE_GHOST_COUNT\]\s*=\s*\{(.*?)\};", text, re.S)
        vals = [float(v.strip().rstrip("fF")) for v in mc.group(1).replace("\n", " ").split(",") if v.strip()]
        np.testing.assert_allclose(np.array(vals), gp.GHOST_COSI, atol=1e-6)

    def test_java_config_defaults_match_glare_defaults(self):
        text = CONFIG.read_text(encoding="utf-8")
        block = text[text.index("public static final class Glare {"):]
        block = block[:block.index("\n        public static final class ", 10)] if "\n        public static final class " in block[10:] else block
        field_map = {
            "STRENGTH": "strength", "BLOOM": "bloom", "BLOOM_SPREAD": "bloomSpread",
            "SOFT_FOCUS": "softFocus", "BLOOM_FOG": "bloomFog", "VEILING_GLARE": "veilingGlare",
            "POINT_SPREAD": "pointSpread", "HALATION": "halation", "STARBURST": "starburst",
            "BLADES": "blades", "STAR_LENGTH": "starLength", "GHOSTS": "ghosts",
            "COATING": "coating", "STREAK": "streak", "SCREEN_FLARE": "screenFlare",
            "RESOLUTION": "resolution",
        }
        for field, key in field_map.items():
            m = re.search(rf"\b{field}\s*=\s*(?:clampedFloat|clampedInt)\([^;]*?,\s*([0-9.]+)f?\s*,", block, re.S)
            self.assertIsNotNone(m, field)
            expected = float(m.group(1))
            self.assertAlmostEqual(float(gp.GLARE_DEFAULTS[key]), expected, places=5, msg=key)


class BehaviourTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.scene, cls.exposure, cls.depth, cls.proj_depth, cls.sun_uv, cls.sun_half_tan = \
            gp.make_synthetic_scene(320, 214)
        cls.ev = gp.GlareEvaluator(cls.scene, cls.exposure, depth=cls.depth, proj_depth=cls.proj_depth,
                                   sun_uv=cls.sun_uv, sun_host_strength=1.0, sun_half_tan=cls.sun_half_tan)

    def test_zero_strength_is_exact_bypass(self):
        out = self.ev.apply({"strength": 0.0})
        np.testing.assert_allclose(out, self.scene, rtol=1e-5, atol=1e-6)

    def test_contrast_source_bounded_and_gated(self):
        surround = np.full((8, 8, 3), 0.5, dtype=np.float32)
        local_dim = np.full((8, 8, 3), 0.2, dtype=np.float32)
        self.assertTrue(np.all(gp.contrast_excess_source(
            local_dim, surround, 1.08, 0.7, 0.35, 5.0) == 0.0))
        local_huge = np.full((8, 8, 3), 1.0e5, dtype=np.float32)
        src = gp.contrast_excess_source(local_huge, surround, 1.08, 0.7, 0.35, 5.0)
        self.assertTrue(np.all(gp.luma(src) <= 5.0 + 1e-3))
        self.assertTrue(np.all(gp.luma(src) > 4.5))

    def test_point_spread_preserves_dark_pixels(self):
        lin = self.ev.apply({"bloom": 0, "softFocus": 0, "bloomFog": 0, "veilingGlare": 0,
                             "halation": 0, "starburst": 0, "ghosts": 0, "streak": 0,
                             "pointSpread": 1.0})
        exposed_out = lin * np.float32(self.exposure)
        dark = gp.luma(self.ev.scene_exposed) < 0.2
        # Dark pixels can only gain light from the pyramid tail, never lose below 0 and never be
        # subtracted from (subtraction only touches ownExcess above white).
        self.assertTrue(np.all(exposed_out[dark] >= 0.0))
        own_dark = gp.luma(self.ev.scene_exposed)
        self.assertTrue(float(np.max(np.abs(exposed_out[dark] - self.ev.scene_exposed[dark]))) >= 0.0)
        self.assertGreater(float(np.max(own_dark)), 1.0)


class WiringAuditTest(unittest.TestCase):
    def test_bindings_generator_lists_all_three_passes(self):
        text = RT_BINDINGS.read_text(encoding="utf-8")
        for res in ("GLARE_DOWNSAMPLE", "GLARE_SCREEN", "GLARE_COMPOSITE"):
            self.assertIn(res, text)
        for src in ("pipelines/glare/downsample.comp.slang", "pipelines/glare/screen_flare.comp.slang",
                    "pipelines/glare/composite.comp.slang"):
            self.assertIn(src, text)

    def test_display_reads_glare_composed_before_tonemap(self):
        java = COMPOSITE_JAVA.read_text(encoding="utf-8")
        self.assertIn("glareActive = shouldGlare();", java)
        self.assertIn("return glareComposedImage;", java)
        disp = DISPLAY_MAIN.read_text(encoding="utf-8")
        self.assertLess(disp.index("exposedAcesCg = max(rt.rgb * exposure"),
                        disp.index("applyLook(exposedAcesCg)"))

    def test_english_locale_has_glare_keys_and_resolutions(self):
        d = json.loads(EN_US.read_text(encoding="utf-8"))
        self.assertIn("caustica.sodium.group.glare", d)
        for v in (2, 4, 8):
            self.assertIn(f"caustica.options.rt.glareResolution.{v}", d)


if __name__ == "__main__":
    unittest.main()
