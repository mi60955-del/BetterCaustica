"""Checks that the offline parallax preview still describes the march it mirrors.

The preview is only useful while it keeps computing what
`shaders/pipelines/world/closest_hit.rchit.slang` computes: the constants are the whole tuning
surface, so a value changed on one side and not the other silently turns the preview's verdict
into fiction. These tests pin the constants to the shader source, pin the tool's defaults to
`CausticaConfig`'s, and exercise the parts of the port that can be checked without a GPU
(sampler linearity, layer budgeting, wall gating, shadow directionality). The fuller behavioural
suite lives in the tool itself: `python tools/parallax_preview.py --check`.
"""

import re
import unittest
from pathlib import Path

import numpy as np

from tools import parallax_preview as pp

ROOT = Path(__file__).resolve().parent.parent
HIT_SHADER = ROOT / "shaders" / "pipelines" / "world" / "closest_hit.rchit.slang"
WORLD_COMMON = ROOT / "shaders" / "pipelines" / "world" / "world_common.slang"
CONFIG = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "CausticaConfig.java"
COMPOSITE = ROOT / "src" / "main" / "java" / "dev" / "comfyfluffy" / "caustica" / "rt" / "RtComposite.java"

DECLARATION = re.compile(r"(?:public\s+)?static\s+const\s+(?:float|int|uint) ([A-Z0-9_]+) = ([^;]+);")


def shader_constants(path: Path) -> dict[str, float]:
    """Every `static const` declared as a plain numeric literal; expressions are skipped."""
    found = {}
    for name, value in DECLARATION.findall(path.read_text(encoding="utf-8")):
        literal = value.strip().rstrip("uf").strip()
        try:
            found[name] = float(int(literal, 16)) if literal.lower().startswith("0x") else float(literal)
        except ValueError:
            continue
    return found


def config_float(source: str, toml_key: str) -> tuple[float, float, float]:
    """The (default, min, max) of a clampedFloat setting, read out of CausticaConfig."""
    m = re.search(r'clampedFloat\("[^"]+", "' + re.escape(toml_key) + r'",\s*'
                  r"(-?[\d.]+)f?,\s*(-?[\d.]+)f?,\s*(-?[\d.]+)f?", source)
    assert m, f"clampedFloat for {toml_key} not found"
    return float(m.group(1)), float(m.group(2)), float(m.group(3))


def config_int(source: str, toml_key: str) -> tuple[int, int, int]:
    """The (default, min, max) of a clampedInt setting, read out of CausticaConfig."""
    m = re.search(r'clampedInt\("[^"]+", "' + re.escape(toml_key) + r'",\s*'
                  r"(-?\d+),\s*(-?\d+),\s*(-?\d+)", source)
    assert m, f"clampedInt for {toml_key} not found"
    return int(m.group(1)), int(m.group(2)), int(m.group(3))


class ShaderConstantTest(unittest.TestCase):
    """The preview's SHADER_ constants are the shader's constants, not a copy that drifted."""

    def test_march_constants_match_shader(self):
        constants = shader_constants(HIT_SHADER)
        mirrored = {
            "PARALLAX_MIN_LAYERS": pp.SHADER_MIN_LAYERS,
            "PARALLAX_MAX_LAYERS": pp.SHADER_MAX_LAYERS,
            "PARALLAX_MIN_VIEW_Z": pp.SHADER_MIN_VIEW_Z,
            "PARALLAX_MAX_LOD": pp.SHADER_MAX_LOD,
            "PARALLAX_WALL_GRADIENT": pp.SHADER_WALL_GRADIENT,
            "PARALLAX_SMOOTH_MIP_BIAS": pp.SHADER_SMOOTH_MIP_BIAS,
            "PARALLAX_SMOOTH_WALL": pp.SHADER_SMOOTH_WALL,
            "PARALLAX_SHADOW_STEPS": pp.SHADER_SHADOW_STEPS,
            "PARALLAX_SHADOW_MIN_ELEVATION": pp.SHADER_SHADOW_MIN_ELEVATION,
            "PARALLAX_SHADOW_FULL_ELEVATION": pp.SHADER_SHADOW_FULL_ELEVATION,
            "PARALLAX_SHADOW_REACH_SCALE": pp.SHADER_SHADOW_REACH_SCALE,
            "PARALLAX_SHADOW_SMOOTH_SOFTNESS": pp.SHADER_SHADOW_SMOOTH_SOFTNESS,
            "PARALLAX_SHADOW_SMOOTH_BIAS": pp.SHADER_SHADOW_SMOOTH_BIAS,
            "PARALLAX_SHADOW_SHARP_SOFTNESS": pp.SHADER_SHADOW_SHARP_SOFTNESS,
            "PARALLAX_SHADOW_SHARP_BIAS": pp.SHADER_SHADOW_SHARP_BIAS,
            "NORMAL_AO_STRENGTH": pp.NORMAL_AO_STRENGTH,
        }
        for name, ours in mirrored.items():
            self.assertIn(name, constants, f"{name} disappeared from the hit shader")
            self.assertEqual(constants[name], ours, f"{name} drifted between shader and preview")

    def test_style_constants_match_shader(self):
        constants = shader_constants(WORLD_COMMON)
        self.assertEqual(constants["PARALLAX_STYLE_SMOOTH"], pp.STYLE_SMOOTH)
        self.assertEqual(constants["PARALLAX_STYLE_SHARP"], pp.STYLE_SHARP)
        sharp = pp.resolve_style(pp.STYLE_SHARP)
        smooth = pp.resolve_style(pp.STYLE_SMOOTH)
        self.assertEqual(sharp["mip_bias"], 0.0)
        self.assertEqual(sharp["wall_scale"], 1.0)
        self.assertEqual(sharp["shadow_softness"], pp.SHADER_SHADOW_SHARP_SOFTNESS)
        self.assertEqual(sharp["shadow_bias"], pp.SHADER_SHADOW_SHARP_BIAS)
        self.assertEqual(smooth["mip_bias"], pp.SHADER_SMOOTH_MIP_BIAS)
        self.assertEqual(smooth["wall_scale"], pp.SHADER_SMOOTH_WALL)
        self.assertEqual(smooth["shadow_softness"], pp.SHADER_SHADOW_SMOOTH_SOFTNESS)
        self.assertEqual(smooth["shadow_bias"], pp.SHADER_SHADOW_SMOOTH_BIAS)


class ConfigDefaultTest(unittest.TestCase):
    """The preview's defaults are the settings the game actually ships with."""

    def setUp(self):
        self.source = CONFIG.read_text(encoding="utf-8")

    def test_parallax_depth_default(self):
        default, lo, hi = config_float(self.source, "composite.parallax-depth")
        self.assertEqual(pp.CONFIG_DEFAULT_DEPTH_SCALE, default)
        self.assertGreaterEqual(pp.DEFAULT_DEPTH_SCALE, lo)
        self.assertLessEqual(pp.DEFAULT_DEPTH_SCALE, hi)

    def test_parallax_layers_default(self):
        default, lo, hi = config_int(self.source, "materials.parallax-layers")
        self.assertEqual(pp.CONFIG_DEFAULT_LAYERS_CAP, default)
        self.assertEqual(pp.DEFAULT_LAYERS_CAP, default)
        self.assertGreaterEqual(pp.DEFAULT_LAYERS_CAP, lo)
        self.assertLessEqual(pp.DEFAULT_LAYERS_CAP, hi)
        self.assertGreaterEqual(pp.SHADER_MIN_LAYERS, lo)
        self.assertLessEqual(pp.SHADER_MAX_LAYERS, hi)

    def test_style_and_shadow_defaults(self):
        self.assertIn('clampedInt("caustica.rt.materials.parallaxStyle", "materials.parallax-style",\n'
                      "                            Materials.PARALLAX_STYLE_SHARP", self.source)
        self.assertIn('bool("caustica.rt.materials.parallaxShadow", "materials.parallax-shadow", false)',
                      self.source)
        self.assertFalse(pp.CONFIG_DEFAULT_SHADOW)
        self.assertTrue(pp.DEFAULT_SHADOW)  # preview inspects the shadow switched on

    def test_relief_shadow_travels_on_flags_not_albedo(self):
        """Directional relief visibility must modulate the celestial NEE transmittance on raygen, never
        albedo — otherwise block lights, sky irradiance and RR's albedo guide inherit the sun's shadow."""
        hit_src = HIT_SHADER.read_text(encoding="utf-8")
        nee_src = (ROOT / "shaders" / "pipelines" / "world" / "indirect.rgen.slang").read_text(
            encoding="utf-8")
        common_src = (ROOT / "shaders" / "pipelines" / "world" / "world_common.slang").read_text(
            encoding="utf-8")
        for line in hit_src.splitlines():
            if "packAlbedo(" in line or "opticalColor709 * glassSurface.ao" in line \
                    or "albedo709 * surface.ao" in line:
                self.assertNotIn("shadow", line.lower(), line)
        self.assertIn("vis *= payloadReliefShadow();", nee_src)
        # The payload never grew and flags bit 14 does not collide with any other payload flag.
        self.assertIn("PAYLOAD_RELIEF_SHADOW = 16384u", common_src)
        for other in ("PAYLOAD_CLOUD_EXTERNAL = 8192u", "PAYLOAD_LOD = 4096u",
                      "PAYLOAD_GLINT_OVERLAY = 2048u", "PAYLOAD_DIELECTRIC_THIN = 1024u"):
            self.assertIn(other, common_src)
        # packReliefShadow must be called after payloadSetPacked (which resets flags) in every branch.
        self.assertEqual(hit_src.count("packReliefShadow("), 3)
        for block in hit_src.split("payloadSetPacked(")[1:]:
            if "packReliefShadow(" in block:
                self.assertLess(block.index("packReliefShadow("),
                                block.find("return;") if "return;" in block else len(block))

    def test_depth_rides_the_push_constants(self):
        push = COMPOSITE.read_text(encoding="utf-8")
        self.assertIn("CausticaConfig.Rt.Composite.PARALLAX_DEPTH.value()", push)
        self.assertIn("CausticaConfig.Rt.Materials.PARALLAX_LAYERS.value()", push)
        self.assertIn("CausticaConfig.Rt.Materials.PARALLAX_STYLE.value()", push)


class SamplerTest(unittest.TestCase):
    """The trilinear sampler has to reproduce the fields the march scores against."""

    def test_bilinear_at_lod0_hits_texel_centres(self):
        tex = np.arange(16, dtype=np.float32).reshape(4, 4)
        mips = pp.make_mips(tex)
        centres = [(i + 0.5) / 4 for i in range(4)]
        uv = np.stack(np.meshgrid(centres, centres), axis=-1)  # uv[...,0]=x across columns
        got = pp.sample(mips, np.ascontiguousarray(uv), 0.0)
        np.testing.assert_allclose(got, tex, atol=1e-6)

    def test_linear_field_survives_mips_and_trilinear(self):
        """A field linear in x must sample exactly at any lod: box averages and bilinear of a
        linear ramp are the same ramp, which is what makes the analytic answer exact. The claim
        holds only half a mip texel inside the borders, where clamped addressing takes over."""
        x = np.linspace(0.0, 1.0, 16, endpoint=False)[None, :] + 1.0 / 32
        field = np.repeat(1.0 - x, 16, axis=0)
        mips = pp.make_mips(field)
        u = np.linspace(0.15, 0.85, 48)
        uv = np.stack(np.meshgrid(u, u), axis=-1)
        for lod in (0.0, 0.75, 2.0):
            got = pp.sample(mips, np.ascontiguousarray(uv), lod)
            np.testing.assert_allclose(got, 1.0 - uv[..., 0], atol=1e-5)

    def test_sample_wraps_addressing(self):
        """A sample pulled past the border reads the opposite edge — the tiled continuation the
        neighbouring face shows — which is the wrapSpriteUv semantics the hit shader marches with."""
        tex = np.tile(np.linspace(0.0, 1.0, 16)[None, :], (16, 1))
        mips = pp.make_mips(tex)
        uv = np.array([[[-0.02, 0.5], [1.02, 0.5]]], np.float32)
        got = pp.sample(mips, uv, 0.0)
        self.assertGreater(float(got[0, 0]), 0.9)   # x=-0.02 wraps to ~0.98: the far end of the ramp
        self.assertLess(float(got[0, 1]), 0.1)      # x=1.02 wraps to ~0.02: the near end


class MarchBehaviourTest(unittest.TestCase):
    """Invariants of the ported walk that do not need a full check-suite run."""

    def test_layer_budget_is_the_quality_cap(self):
        """The DDA's column budget is the quality setting itself; the walk never exceeds it."""
        uv0, vts, valid, lod = pp.camera_rays("tilt45", 96)
        mips = pp.make_mips(np.tile(np.linspace(1.0, 0.0, 16)[None, :], (16, 1)))
        res = pp.march(mips, uv0, vts, lod, layers_cap=64)
        sel = valid & res["crossed"]
        self.assertTrue((res["steps_used"][sel] <= res["layers"][sel]).all())
        self.assertTrue((res["layers"][sel] == 64).all())

    def test_displaced_uv_stays_on_the_sprite(self):
        for material in pp.MATERIALS:
            c = pp.run_case(material, "grazing", res_px=128)
            self.assertGreaterEqual(float(c["res"]["uv"][c["valid"]].min()), 0.0)
            self.assertLessEqual(float(c["res"]["uv"][c["valid"]].max()), 1.0)

    def test_wall_is_axis_aligned_and_needs_a_step(self):
        """DDA walls face along the crossed boundary's own axis, and only where a height step
        cleared the wall ramp — never on a flat landing or an untouched pixel."""
        c = pp.run_case("stair4", "tilt45", res_px=128)
        w = c["res"]["wall_amount"] > 0.0
        w &= c["valid"]
        self.assertTrue(w.any())
        wd = c["res"]["wall_dir"][w]
        norms = np.linalg.norm(wd, axis=-1)
        np.testing.assert_allclose(norms, 1.0, atol=1.0e-6)          # unit
        self.assertTrue(np.all((np.abs(wd[:, 0]) < 0.5) | (np.abs(wd[:, 1]) < 0.5)))  # one axis
        self.assertTrue((c["res"]["crossed"][w]).all())
        flat = c["valid"] & ~w
        land = flat & c["res"]["crossed"]
        # flat landings (the ray settled on a column's ceiling) carry no wall
        self.assertTrue(np.all(np.linalg.norm(c["res"]["wall_dir"][land], axis=-1) == 0.0))

    def test_shadow_needs_a_lit_elevation(self):
        uv0, vts, valid, lod = pp.camera_rays("tilt30", 96)
        mips = pp.make_mips(pp.MATERIALS["groove"]()["alpha"])
        below = pp.march(mips, uv0, vts, lod, light_ts=pp.sun_tangent(1.0, 0.0))
        self.assertEqual(float(below["shadow"].min()), 1.0)
        lit = pp.march(mips, uv0, vts, lod, light_ts=pp.sun_tangent(40.0, 0.0))
        self.assertLess(float(lit["shadow"][valid].min()), 1.0)

    def test_shadow_reach_scale_lengthens_contact_shadow(self):
        """Half-plane ledge (left half field 0 flush, right half field 0.5) lit from the left at
        face-on view: a short lateral shadow span climbs out before reaching the left flush wall,
        while a wider span reaches the wall before climbing out and darkens more of the ledge."""
        alpha = np.ones((16, 16), np.float32)
        alpha[:, 8:] = 0.5
        mips = pp.make_mips(alpha)
        h, w = 128, 128
        u, v = np.meshgrid((np.arange(w) + 0.5) / w, (np.arange(h) + 0.5) / h)
        uv0 = np.stack([u, v], axis=-1)
        vts = np.broadcast_to(np.array([0.0, 0.0, 1.0], np.float32), (h, w, 3))
        light = pp.sun_tangent(35.0, 180.0)
        s_short = pp.march(mips, uv0, vts, 0.0, depth_scale=0.25, light_ts=light,
                           shadow_reach_scale=0.2)["shadow"]
        s_wide = pp.march(mips, uv0, vts, 0.0, depth_scale=0.25, light_ts=light,
                          shadow_reach_scale=2.0)["shadow"]
        self.assertLess(float(s_wide.mean()), float(s_short.mean()) - 0.02)

    def test_shadow_rotates_with_light_azimuth(self):
        """Half-plane step: left half flush (field 0), right half a ledge at field 0.5. Light from the
        flush side (az=180°, -u) puts contact shadow on the lower ledge; light from the open low side
        (az=0°, +u) reaches it unblocked. Same law on the transposed axis at az=90°/270°."""
        alpha = np.ones((16, 16), np.float32)
        alpha[:, 8:] = 0.5  # right half ledge at depth field = 0.5
        mips = pp.make_mips(alpha)
        h, w = 256, 256
        u, v = np.meshgrid((np.arange(w) + 0.5) / w, (np.arange(h) + 0.5) / h)
        uv0 = np.stack([u, v], axis=-1)
        vts = np.broadcast_to(np.array([0.0, 0.0, 1.0], np.float32), (h, w, 3))

        s_high_side = pp.march(mips, uv0, vts, 0.0, depth_scale=0.25,
                               light_ts=pp.sun_tangent(25.0, 180.0))["shadow"]
        s_low_side = pp.march(mips, uv0, vts, 0.0, depth_scale=0.25,
                              light_ts=pp.sun_tangent(25.0, 0.0))["shadow"]
        ledge = u > 0.55  # skip the step's own transition columns
        self.assertLess(float(s_high_side[ledge].min()), 0.05)
        self.assertGreater(float(np.mean(s_high_side[ledge] < 0.5)), 0.2)
        # Tiling wraps: a=0 lights from +u, so the NEXT tile's flush half (u in [1.0, 1.5]) casts onto
        # the ledge strip just left of u=1.0, leaving the middle of the ledge (u in 0.6..0.72) unshaded.
        mid = (u > 0.60) & (u < 0.72)
        self.assertGreater(float(s_low_side[mid].min()), 0.99)
        shaded_u_low_light = float(np.mod(u[s_low_side < 0.5] - 0.5, 1.0).mean()) + 0.5
        shaded_u = float(u[s_high_side < 0.5].mean())
        self.assertLess(shaded_u, 0.68)          # lit from left: shadow hugs u = 0.5 seam
        self.assertGreater(shaded_u_low_light, 0.82)  # lit from right: shadow hugs u = 1.0 seam

        # Transpose the ledge and light along +-v: pass uv = (u, v) in the transposed field's frame.
        mips_t = pp.make_mips(alpha.T.copy())
        st_high = pp.march(mips_t, uv0, vts, 0.0, depth_scale=0.25,
                           light_ts=pp.sun_tangent(25.0, 270.0))["shadow"]
        st_low = pp.march(mips_t, uv0, vts, 0.0, depth_scale=0.25,
                          light_ts=pp.sun_tangent(25.0, 90.0))["shadow"]
        ledge_t = v > 0.55
        self.assertGreater(float(np.mean(st_high[ledge_t] < 0.5)), 0.2)
        mid_t = (v > 0.60) & (v < 0.72)
        self.assertGreater(float(st_low[mid_t].min()), 0.99)

    def test_per_pixel_point_light_directions_accepted(self):
        uv0, vts, valid, lod = pp.camera_rays("tilt45", 64)
        mips = pp.make_mips(pp.MATERIALS["pit"]()["alpha"])
        # Two halves of the face lit from opposite tangent directions: shadow means differ in the
        # expected opposite sense from a single directional light.
        lts = np.zeros((64, 64, 3), np.float32)
        lts[:, :, 0] = np.where(np.arange(64)[None, :] < 32, 1.0, -1.0)
        lts[:, :, 2] = 1.0
        lts /= np.linalg.norm(lts, axis=-1, keepdims=True)
        r = pp.march(mips, uv0, vts, lod, depth_scale=0.25, light_ts=lts)
        self.assertTrue(np.all(np.isfinite(r["shadow"])))
        self.assertGreaterEqual(float(r["shadow"].min()), 0.0)

    def test_case_metrics_shape(self):
        c = pp.run_case("stair4", "tilt30", res_px=128)
        m = pp.case_metrics(c)
        for key in ("displaced_fraction", "mean_steps", "max_steps", "mean_offset_texels",
                    "wall_fraction", "min_shadow"):
            self.assertIn(key, m)
        self.assertTrue(0.0 <= m["displaced_fraction"] <= 1.0)

    def test_tool_checks_pass(self):
        """The agent-facing verdicts: all ten must hold against this exact port."""
        for record in pp.run_checks():
            self.assertTrue(record["pass"], f"{record['name']}: {record['detail']}")


if __name__ == "__main__":
    unittest.main()
