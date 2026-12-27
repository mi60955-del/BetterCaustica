"""Offline verifier and multi-light-angle A/B renderer for sharp-style parallax self-shadow.

No game launch. Three layers of verification:

1. Offline shader compilation: compiles closest_hit.rchit and the raygen passes that consume
   payloadReliefShadow with slangc and validates SPIR-V with spirv-val (skipped with --no-compile).
2. Numeric behavioural checks comparing the pre-change shader (ported here as `march_legacy`)
   against the current shader port (`parallax_preview.march`, constant-pinned to the slang source):
   - night torch lighting invariant to sun azimuth (legacy folds sun shadow into albedo, so torch-lit
     texels wrongly darken along the sun's direction even with sun_gain = 0);
   - back-facing texels (ndl_sun <= 0) lit by sky + torches unaffected by relief shadow in the new
     pipeline, but strongly modulated by it in legacy;
   - low-angle raking shadow retention below the legacy 0.10 sin-elevation cutoff;
   - sharp-style edge crispness (fewer half-tone transition texels than legacy's soft bilinear walk);
   - azimuth symmetry / direction of cast shadow and 3x3 tiled seam continuity.
3. Rendered comparison sheets on synthetic relief and real LabPBR textures from a resource pack
   (SPBR-21 in the game directory by default, override with --pack or disable with --no-pack):
   - parallel light azimuth orbit (8 azimuths at 30° elevation);
   - parallel light elevation sweep (2°..60°);
   - oblique camera views paired with raking light angles;
   - point-light (torch) positions around the relief under night lighting (legacy vs new, plus a
     reference panel where point lights also trace the relief field along their own direction);
   - shadow reach-scale A/B (SHADOW_REACH_SCALE candidates) to choose contact-shadow length.

Run from the repo root:
    .venv/Scripts/python.exe tools/verify_parallax_shadow.py --out build/parallax-shadow-verify
"""

from __future__ import annotations

import argparse
import io
import json
import math
import os
import pathlib
import subprocess
import sys
import zipfile

import numpy as np
from PIL import Image, ImageDraw, ImageFont

ROOT = pathlib.Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from tools import parallax_preview as pp
HIT_SHADER = ROOT / "shaders" / "pipelines" / "world" / "closest_hit.rchit.slang"
INDIRECT_SHADER = ROOT / "shaders" / "pipelines" / "world" / "indirect.rgen.slang"
MONOLITHIC_SHADER = ROOT / "shaders" / "pipelines" / "world" / "monolithic.rgen.slang"

DEFAULT_PACK = r"E:\Minecraft\26.2\resourcepacks\SPBR-21.zip"
PACK_TEXTURES = ["stone_bricks", "bricks", "sandstone", "oak_planks"]

# Pre-change constants (kept here only to reproduce the legacy A/B baseline, never pinned to slang).
LEGACY_SHADOW_STEPS = 16
LEGACY_SHADOW_STRETCH = 1.0
LEGACY_SHADOW_MIN_ELEVATION = 0.10
LEGACY_SHADOW_SOFTNESS = 0.15
LEGACY_SHADOW_BIAS = 0.02


# ---- Colour helpers --------------------------------------------------------------------------
def srgb_to_linear(c: np.ndarray) -> np.ndarray:
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def linear_to_srgb(c: np.ndarray) -> np.ndarray:
    c = np.maximum(c, 0.0)
    return np.where(c <= 0.0031308, c * 12.92, 1.055 * np.power(c, 1.0 / 2.4) - 0.055)


def to_u8(img: np.ndarray) -> np.ndarray:
    return (np.clip(img, 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)


# ---- Materials -------------------------------------------------------------------------------
def load_pack_material(zf: zipfile.ZipFile, name: str) -> dict:
    base = "assets/minecraft/textures/block/" + name
    im_c = np.array(Image.open(io.BytesIO(zf.read(base + ".png"))).convert("RGBA"), np.float32) / 255.0
    im_n = np.array(Image.open(io.BytesIO(zf.read(base + "_n.png"))).convert("RGBA"), np.float32) / 255.0
    albedo = srgb_to_linear(im_c[..., :3])
    mat = pp._labpbr(im_n[..., 3], im_n[..., :2], im_n[..., 2], albedo)
    mat["name"] = name
    return mat


def load_materials(no_pack: bool, pack_path: str) -> dict[str, dict]:
    mats: dict[str, dict] = {}
    for key in ("brickwall", "stair4", "groove"):
        m = pp.MATERIALS[key]()
        m["name"] = key
        mats[key] = m
    if not no_pack and os.path.isfile(pack_path):
        with zipfile.ZipFile(pack_path) as zf:
            for name in PACK_TEXTURES:
                try:
                    mats[name] = load_pack_material(zf, name)
                except KeyError:
                    print(f"  (pack lacks {name}, skipped)")
    elif not no_pack:
        print(f"  (resource pack {pack_path} not found; using synthetic materials only)")
    return mats


# ---- Legacy port (pre-change shader) ----------------------------------------------------------
def march_legacy(amips: list[np.ndarray], uv0: np.ndarray, vts: np.ndarray, lod: float,
                 depth_scale: float, layers_cap: int, light_ts: np.ndarray,
                 shadow_on: bool = True) -> tuple[dict, np.ndarray]:
    """Pre-change sampleParallax + parallaxShadow: the DDA march is unchanged, but walls start the
    shadow walk at the wall's ceiling `field` from the column centre (`displaced`), lateral reach uses
    STRETCH = 1.0 sprite width per depth unit (decoupled from parallaxDepth), field samples are
    continuous bilinear fetches with SOFTNESS = 0.15, and the walk fades out over lz in [0.10, 0.20].
    Returns (march_result_without_new_shadow, legacy_shadow)."""
    r = pp.march(amips, uv0, vts, lod, depth_scale, layers_cap, style=pp.STYLE_SHARP, light_ts=None)
    sh = np.ones(uv0.shape[:2], np.float32)
    lz = float(light_ts[2])
    landed = r["landed"]
    start_depth = np.where(landed, r["depth_exit"], 0.0)
    start_uv = r["uv"]  # displaced for landed-moved, localUv for face-on
    if shadow_on and lz > LEGACY_SHADOW_MIN_ELEVATION and depth_scale > 1.0e-5:
        lat = np.stack([light_ts[0] / lz * LEGACY_SHADOW_STRETCH,
                        light_ts[1] / lz * LEGACY_SHADOW_STRETCH], axis=-1)
        active = landed & (start_depth > 1.0e-4)
        acc = np.ones_like(start_depth)
        step_d = start_depth / float(LEGACY_SHADOW_STEPS)
        for i in range(1, LEGACY_SHADOW_STEPS + 1):
            climbed = step_d * float(i)
            suv = np.mod(start_uv + lat[None, None, :] * climbed[..., None], 1.0)
            fld = 1.0 - pp.sample(amips, suv, 0.0)  # sharp mipBias = 0, lod 0 in these views
            blocked = (start_depth - climbed - fld - LEGACY_SHADOW_BIAS) / LEGACY_SHADOW_SOFTNESS
            acc = np.minimum(acc, 1.0 - np.clip(blocked, 0.0, 1.0))
        ramp = pp.smoothstep(LEGACY_SHADOW_MIN_ELEVATION, LEGACY_SHADOW_MIN_ELEVATION * 2.0, lz)
        sh = np.where(active, pp.lerp(1.0, acc, ramp), 1.0).astype(np.float32)
    return r, sh


# ---- Lighting pipelines ----------------------------------------------------------------------
def shading_normal(mips: dict, res: dict, vts: np.ndarray, lod: float) -> np.ndarray:
    nxy = np.stack([pp.sample(mips["normal_x"], res["uv"], lod),
                    pp.sample(mips["normal_y"], res["uv"], lod)], axis=-1) * 2.0 - 1.0
    nz = np.sqrt(np.maximum(0.0, 1.0 - np.sum(nxy * nxy, axis=-1)))
    nm = np.concatenate([nxy, nz[..., None]], axis=-1)
    nm /= np.maximum(np.linalg.norm(nm, axis=-1, keepdims=True), 1.0e-9)
    wall = res["wall_amount"][..., None]
    wn = np.concatenate([res["wall_dir"], np.zeros((*res["wall_dir"].shape[:2], 1))], axis=-1)
    wn /= np.maximum(np.linalg.norm(wn, axis=-1, keepdims=True), 1.0e-9)
    nm = nm * (1.0 - wall) + wn * wall
    nm /= np.maximum(np.linalg.norm(nm, axis=-1, keepdims=True), 1.0e-9)
    nov = np.sum(nm * vts, axis=-1)
    flip = nov < 0.02
    if flip.any():
        nm[flip] = nm[flip] + vts[flip] * (0.02 - nov[flip])[:, None]
        nm[flip] /= np.linalg.norm(nm[flip], axis=-1, keepdims=True)
    return nm


def shade_scene(mips: dict, res: dict, shadow: np.ndarray, uv0: np.ndarray, vts: np.ndarray,
                lod: float, sun_ts: np.ndarray | None, sun_gain: float, sky_gain: float,
                torches: list | None = None, mode: str = "celestial_nee",
                exposure: float = 1.0, point_shadow: np.ndarray | None = None) -> np.ndarray:
    """Linear-to-sRGB surface render.

    mode='legacy_albedo' : albedo_eff = albedo * ao * shadow (what packAlbedo did), then every light
                           — sun NEE, sky/ambient and point torches — multiplies albedo_eff.
    mode='celestial_nee' : albedo_eff = albedo * ao (clean), shadow multiplies only the celestial
                           NEE term (gated by ndl > 0 like indirect.rgen.slang); sky and torches
                           never see it. When `point_shadow` is given (reference render), torches
                           additionally multiply their own relief visibility field.
    """
    nm = shading_normal(mips, res, vts, lod)
    albedo = pp.sample(mips["albedo"], res["uv"], lod)
    ao = pp.lerp(1.0, pp.sample(mips["ao"], res["uv"], lod), pp.NORMAL_AO_STRENGTH)
    legacy = mode == "legacy_albedo"
    albedo_eff = albedo * (ao * (shadow if legacy else 1.0))[..., None]
    light = albedo_eff * sky_gain

    if sun_ts is not None and sun_gain > 0.0:
        ndl = np.maximum(np.sum(nm * np.asarray(sun_ts, np.float32)[None, None, :], axis=-1), 0.0)
        sun_vis = 1.0 if legacy else shadow
        light += albedo_eff * (ndl * sun_gain * sun_vis)[..., None]

    if torches:
        surf = np.stack([uv0[..., 0] - 0.5, uv0[..., 1] - 0.5, np.zeros_like(uv0[..., 0])], axis=-1)
        for pos, color, intensity in torches:
            dvec = np.asarray(pos, np.float64)[None, None, :] - surf
            dist2 = np.sum(dvec * dvec, axis=-1) + 0.04
            ldir = (dvec / np.sqrt(dist2)[..., None]).astype(np.float32)
            ndl_t = np.maximum(np.sum(nm * ldir, axis=-1), 0.0)
            pv = point_shadow if point_shadow is not None else 1.0
            light += albedo_eff * (intensity * ndl_t * pv / dist2)[..., None] \
                * np.asarray(color, np.float32)[None, None, :]

    return linear_to_srgb(np.clip(light * exposure, 0.0, 4.0))


# ---- Labelling / sheets -----------------------------------------------------------------------
def get_font(size: int):
    for cand in (r"C:\Windows\Fonts\msyhbd.ttc", r"C:\Windows\Fonts\msyh.ttc",
                 r"C:\Windows\Fonts\arial.ttf"):
        if os.path.isfile(cand):
            return ImageFont.truetype(cand, size)
    return ImageFont.load_default()


def panel(img: np.ndarray, title: str, sub: str = "") -> Image.Image:
    u8 = to_u8(img)
    im = Image.fromarray(u8)
    pad_top = 46 if sub else 28
    canvas = Image.new("RGB", (im.width + 4, im.height + pad_top + 4), (22, 24, 28))
    canvas.paste(im, (2, pad_top + 2))
    d = ImageDraw.Draw(canvas)
    f1 = get_font(14)
    f2 = get_font(11)
    d.text((6, 3), title, font=f1, fill=(240, 240, 245))
    if sub:
        d.text((6, 23), sub, font=f2, fill=(175, 185, 200))
    return canvas


def grid_sheet(panels: list[Image.Image], cols: int, pad: int = 6) -> Image.Image:
    rows = math.ceil(len(panels) / cols)
    pw = max(p.width for p in panels) + pad
    ph = max(p.height for p in panels) + pad
    out = Image.new("RGB", (cols * pw + pad, rows * ph + pad), (12, 14, 18))
    for i, p in enumerate(panels):
        out.paste(p, (pad + (i % cols) * pw, pad + (i // cols) * ph))
    return out


# ---- Camera ------------------------------------------------------------------------------------
def camera_at(tilt_deg: float, az_deg: float, dist: float, res: int) -> tuple:
    th, ph = math.radians(tilt_deg), math.radians(az_deg)
    eye = dist * np.array([math.sin(th) * math.cos(ph), math.sin(th) * math.sin(ph), math.cos(th)])
    fwd = -eye / np.linalg.norm(eye)
    right = np.cross(fwd, np.array([0.0, 1.0, 0.0]))
    right /= np.linalg.norm(right)
    up = np.cross(right, fwd)
    corners = np.array([[x, y, 0.0] for x in (-0.5, 0.5) for y in (-0.5, 0.5)])
    rel = corners - eye
    depth_c = rel @ fwd
    px = (rel @ right) / depth_c
    py = (rel @ up) / depth_c
    span = 1.04 * max(px.max() - px.min(), py.max() - py.min())
    center = np.array([(px.max() + px.min()) / 2.0, (py.max() + py.min()) / 2.0])
    t = (np.arange(res) + 0.5) / res
    u, v = np.meshgrid(t, t)
    ray = fwd[None, None] + (center[0] + (u - 0.5) * span)[..., None] * right \
        + (center[1] + (v - 0.5) * span)[..., None] * up
    with np.errstate(divide="ignore", invalid="ignore"):
        tt = -eye[2] / ray[..., 2]
        hit = eye[None, None] + tt[..., None] * ray
        valid = np.isfinite(tt) & (tt > 0) & (np.abs(hit[..., 0]) <= 0.5) & (np.abs(hit[..., 1]) <= 0.5)
    uv0 = np.stack([hit[..., 0] + 0.5, hit[..., 1] + 0.5], axis=-1)
    vts = eye[None, None] - hit
    vts /= np.maximum(np.linalg.norm(vts, axis=-1, keepdims=True), 1.0e-9)
    return uv0, vts, valid


# ---- Offline shader compilation ---------------------------------------------------------------
def compile_shaders() -> list[dict]:
    out = []
    sdk = os.environ.get("VULKAN_SDK", r"C:\VulkanSDK\1.4.357.0")
    slangc = os.path.join(sdk, "Bin", "slangc.exe")
    sval = os.path.join(sdk, "Bin", "spirv-val.exe")
    if not (os.path.isfile(slangc) and os.path.isfile(sval)):
        return [{"name": "shader-compile", "pass": False,
                 "detail": f"slangc or spirv-val not found under {sdk}"}]
    shaders_dir = ROOT / "shaders"
    incs = sorted({p.parent for p in shaders_dir.rglob("*.slang")}, key=lambda p: str(p))
    rtx = next((p / "Include" for p in (ROOT / "third_party").glob("RTXDI-Library*")
                if (p / "Include").is_dir()), None)
    if rtx:
        incs.append(rtx)
    inc_args = sum([["-I", str(d)] for d in incs], [])
    odir = ROOT / "build" / "parallax-shader-compile"
    odir.mkdir(parents=True, exist_ok=True)
    cases = [
        (HIT_SHADER, "closest_hit.rchit.slang", []),
        (HIT_SHADER, "closest_hit.rchit (lean hit)", ["-DCAUSTICA_LEAN_HIT"]),
        (INDIRECT_SHADER, "indirect.rgen.slang", []),
        (INDIRECT_SHADER, "indirect.rgen SER", ["-DCAUSTICA_ENABLE_EXT_SER",
                                               "-capability", "spvShaderInvocationReorderEXT"]),
        (MONOLITHIC_SHADER, "monolithic.rgen.slang", []),
        (MONOLITHIC_SHADER, "monolithic.rgen flat-fast", ["-DCAUSTICA_FLAT_CLOUD_PATH",
                                                         "-DCAUSTICA_NO_MARCH_PATH",
                                                         "-DCAUSTICA_NO_PROBE_PATH",
                                                         "-DCAUSTICA_NO_RIS_PATH",
                                                         "-DCAUSTICA_NO_VOLUME_PATH"]),
    ]
    for src, label, extra in cases:
        spv = odir / (label.replace(" ", "_").replace("/", "_") + ".spv")
        cmd = [slangc, str(src), "-target", "spirv", "-profile", "spirv_1_5",
               "-matrix-layout-column-major", "-warnings-as-errors", "all",
               "-warnings-disable", "41012", "-g"] + extra + inc_args + ["-o", str(spv)]
        r = subprocess.run(cmd, capture_output=True, text=True)
        ok = r.returncode == 0
        detail = ""
        if ok:
            v = subprocess.run([sval, "--target-env", "vulkan1.2", str(spv)],
                               capture_output=True, text=True)
            ok = v.returncode == 0
            detail = f"slangc + spirv-val ok ({spv.stat().st_size // 1024} KiB)" if ok else \
                (v.stderr or v.stdout)[-300:]
        else:
            detail = (r.stderr or r.stdout)[-400:]
        out.append({"name": f"compile: {label}", "pass": bool(ok), "detail": detail})
    return out


# ---- Numeric checks ----------------------------------------------------------------------------
def run_numeric_checks(mats: dict[str, dict]) -> list[dict]:
    records = []

    def record(name, passed, detail):
        records.append({"name": name, "pass": bool(passed), "detail": detail})
        print(("PASS " if passed else "FAIL ") + name + "  " + detail)

    for r in pp.run_checks():
        records.append({"name": f"preview-check/{r['name']}", "pass": r["pass"],
                        "detail": r["detail"]})

    depth = 0.25
    # 1. Night torch scene (sun_gain = 0): changing ONLY the sun's direction must not change a
    #    torch-lit render in the new pipeline, whereas legacy folds sun shadow into albedo and shifts.
    uv0, vts, valid = camera_at(28.0, 15.0, 2.4, 192)
    torches = [((0.42, 0.15, 0.55), (1.0, 0.72, 0.38), 1.6),
               ((-0.38, -0.30, 0.45), (1.0, 0.68, 0.34), 1.3)]
    torch_delta = {}
    for key in ("stone_bricks", "bricks", "brickwall"):
        if key not in mats:
            continue
        mat = mats[key]
        mips = pp.material_mips(mat)
        l0, l1 = pp.sun_tangent(28.0, 0.0), pp.sun_tangent(12.0, 130.0)
        rl0, sl0 = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 8, l0)
        _, sl1 = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 8, l1)
        im_leg = (shade_scene(mips, rl0, sl0, uv0, vts, 0.0, None, 0.0, 0.06, torches,
                              mode="legacy_albedo"),
                  shade_scene(mips, rl0, sl1, uv0, vts, 0.0, None, 0.0, 0.06, torches,
                              mode="legacy_albedo"))
        rn0 = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=l0)
        rn1 = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=l1)
        im_new = (shade_scene(mips, rn0, rn0["shadow"], uv0, vts, 0.0, None, 0.0, 0.06, torches),
                  shade_scene(mips, rn1, rn1["shadow"], uv0, vts, 0.0, None, 0.0, 0.06, torches))
        leg_diff = float(np.max(np.abs(im_leg[0][valid] - im_leg[1][valid])))
        new_diff = float(np.max(np.abs(im_new[0][valid] - im_new[1][valid])))
        torch_delta[key] = (leg_diff, new_diff)
    worst_leg = min(v[0] for v in torch_delta.values())
    worst_new = max(v[1] for v in torch_delta.values())
    detail = ", ".join(f"{k}: legacy {v[0]:.3f} / new {v[1]:.2e}" for k, v in torch_delta.items())
    record("night-torch-ignores-sun-direction", worst_leg > 0.08 and worst_new < 1e-6, detail)

    # 2. Sky / ambient-only lighting (no sun NEE, no torches): toggling relief shadow must leave sky
    #    irradiance untouched in the new pipeline, whereas legacy darkens it through albedo.
    sun_ts = pp.sun_tangent(35.0, 0.0)
    back_stats = []
    for key in ("stone_bricks", "bricks", "brickwall"):
        if key not in mats:
            continue
        mips = pp.material_mips(mats[key])
        rn = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=sun_ts)
        _, sl = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 8, sun_ts)
        ones = np.ones_like(rn["shadow"])
        img_leg_on = shade_scene(mips, rn, sl, uv0, vts, 0.0, None, 0.0, 0.8, None, "legacy_albedo")
        img_leg_off = shade_scene(mips, rn, ones, uv0, vts, 0.0, None, 0.0, 0.8, None, "legacy_albedo")
        img_new_on = shade_scene(mips, rn, rn["shadow"], uv0, vts, 0.0, None, 0.0, 0.8, None, "celestial_nee")
        img_new_off = shade_scene(mips, rn, ones, uv0, vts, 0.0, None, 0.0, 0.8, None, "celestial_nee")
        ld = float(np.max(np.abs(img_leg_on[valid] - img_leg_off[valid])))
        nd = float(np.max(np.abs(img_new_on[valid] - img_new_off[valid])))
        back_stats.append((key, ld, nd))
    record("sky-ambient-ignores-relief-shadow",
           len(back_stats) > 0 and all(ld > 0.05 and nd < 1e-6 for _, ld, nd in back_stats),
           ", ".join(f"{k}: legacy max px delta {ld:.3f} / new {nd:.1e}" for k, ld, nd in back_stats))

    # 3. Low-angle raking light: below legacy's sin=0.10 (5.74°) cutoff legacy has no relief shadow,
    #    while the new walk retains a smooth low-elevation shadow and fades to 1 right at the horizon.
    if "stone_bricks" in mats or "sandstone" in mats:
        key = "stone_bricks" if "stone_bricks" in mats else "sandstone"
        amips = pp.material_mips(mats[key])["alpha"]
        uv0, vts, valid = camera_at(45.0, 0.0, 2.6, 192)
        low_new, low_leg = {}, {}
        for el in (4.0, 8.0, 1.0):
            lts = pp.sun_tangent(el, 0.0)
            rn = pp.march(amips, uv0, vts, 0.0, depth, 8, light_ts=lts)
            _, sl = march_legacy(amips, uv0, vts, 0.0, depth, 8, lts)
            low_new[el] = float(1.0 - rn["shadow"][valid].mean())
            low_leg[el] = float(1.0 - sl[valid].mean())
        record("low-angle-raking-shadow",
               low_leg[4.0] < 0.01 and low_new[4.0] > 0.03 and low_new[8.0] > 0.03
               and low_new[1.0] < 0.01,
               ", ".join(f"el {el:g}° mean occlusion legacy {low_leg[el]:.3f} / new {low_new[el]:.3f}"
                         for el in (1.0, 4.0, 8.0)))

    # 4. Sharp crispness: fraction of pixels stuck in mid-tone transition (0.05 < s < 0.95).
    crisp = []
    for key in ("bricks", "stone_bricks", "brickwall"):
        if key not in mats:
            continue
        amips = pp.material_mips(mats[key])["alpha"]
        uv0, vts, valid = camera_at(35.0, 10.0, 2.4, 192)
        lts = pp.sun_tangent(30.0, 0.0)
        rn = pp.march(amips, uv0, vts, 0.0, depth, 8, light_ts=lts)
        _, sl = march_legacy(amips, uv0, vts, 0.0, depth, 8, lts)
        sl_mid = float(np.mean((sl[valid] > 0.05) & (sl[valid] < 0.95)))
        sn_mid = float(np.mean((rn["shadow"][valid] > 0.05) & (rn["shadow"][valid] < 0.95)))
        crisp.append((key, sl_mid, sn_mid))
    record("sharp-edge-crispness",
           len(crisp) > 0 and all(sn < 0.04 for _, _, sn in crisp)
           and sum(sn for _, _, sn in crisp) < 0.5 * sum(sl for _, sl, _ in crisp),
           ", ".join(f"{k}: mid-tone legacy {sl:.3f} -> new {sn:.3f}" for k, sl, sn in crisp))

    # 5. Lateral reach coupling on parallaxShadow directly (no view-march displacement mixed in):
    #    on a half-plane ledge lit from the flush side, doubling reach doubles the shadow band width
    #    in UV, whereas legacy's fixed STRETCH ignores parallaxDepth for its lateral slope.
    alpha = np.ones((16, 16), np.float32)
    alpha[:, 8:] = 0.0  # left half flush (field 0), right half deep ledge (field 1)
    amips = pp.make_mips(alpha)
    st = pp.resolve_style(pp.STYLE_SHARP)
    lts = pp.sun_tangent(45.0, 180.0)  # light from -u (left, flush side) -> shadow cast into u > 0.5
    widths = []
    u_cols = (np.arange(512) + 0.5) / 512
    uu, vv = np.meshgrid(u_cols, np.full(8, 0.5))
    suv = np.stack([uu, vv], axis=-1)
    sdep = np.full(uu.shape, 1.0, np.float64) * 0.5
    for reach in (0.15, 0.30):
        sh = pp.parallax_shadow(amips, suv, sdep, 0.0, reach, st, lts)
        shaded_cols = np.where((sh < 0.5).mean(axis=0) > 0.5)[0]
        ledge_shaded = shaded_cols[shaded_cols >= 256]
        widths.append(float(len(ledge_shaded)) / 512.0)
    ratio = widths[1] / max(widths[0], 1e-6)
    # Softness band has fixed width in depth, so doubling geometric span slightly more than doubles
    # the <0.5 contour width while staying well clear of a non-coupled shadow (ratio ~ 1).
    record("shadow-lateral-width-scales-with-reach",
           widths[0] > 0.01 and 1.6 < ratio < 3.2,
           f"shadow band UV width at reach 0.15 / 0.30: {widths[0]:.4f} / {widths[1]:.4f} (ratio {ratio:.2f})")

    return records


# ---- Render sheets -----------------------------------------------------------------------------
def render_all_sheets(mats: dict[str, dict], out: str, res: int = 320) -> list[str]:
    os.makedirs(out, exist_ok=True)
    written = []

    def save(img: Image.Image, name: str):
        p = os.path.join(out, name)
        img.save(p)
        written.append(p)
        print("wrote", p)

    depth = 0.25

    # A. Azimuth orbit (8 azimuths at 30° elevation) — new vs legacy on two representative textures.
    orbit_keys = [k for k in ("stone_bricks", "brickwall", "sandstone", "bricks") if k in mats][:2]
    for key in orbit_keys:
        mips = pp.material_mips(mats[key])
        uv0, vts, valid = camera_at(25.0, 0.0, 2.6, res)
        panels_new, panels_leg = [], []
        for az in range(0, 360, 45):
            lts = pp.sun_tangent(30.0, float(az))
            rn = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=lts)
            img_n = shade_scene(mips, rn, rn["shadow"], uv0, vts, 0.0, lts, 2.4, 0.32)
            _, sl = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 8, lts)
            rl = rn
            img_l = shade_scene(mips, rl, sl, uv0, vts, 0.0, lts, 2.4, 0.32, mode="legacy_albedo")
            panels_new.append(panel(img_n, f"光源方位角 az = {az}°", "仰角 30° · 新实现（锐利模式）"))
            panels_leg.append(panel(img_l, f"光源方位角 az = {az}°", "仰角 30° · 旧实现（锐利模式）"))
        save(grid_sheet(panels_leg + panels_new, 4), f"orbit-azimuth-{key}.png")

        # Shadow mask sheet (grayscale of the relief visibility itself) new vs legacy side by side.
        s_panels = []
        for az in (0, 45, 90, 135):
            lts = pp.sun_tangent(30.0, float(az))
            rn = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=lts)
            _, sl = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 8, lts)
            sh_pair = np.concatenate([np.repeat(sl[..., None], 3, -1),
                                      np.repeat(rn["shadow"][..., None], 3, -1)], axis=1)
            s_panels.append(panel(sh_pair, f"阴影透射率 az={az}°（左旧 / 右新）",
                                  "纯黑=完全被遮，灰边越窄越锐利"))
        save(grid_sheet(s_panels, 2), f"shadow-mask-{key}.png")

    # B. Elevation sweep (2, 5, 8, 14, 25, 45, 60°) at azimuth 35°.
    el_key = "stone_bricks" if "stone_bricks" in mats else ("brickwall" if "brickwall" in mats else None)
    if el_key:
        mips = pp.material_mips(mats[el_key])
        uv0, vts, valid = camera_at(30.0, 0.0, 2.6, res)
        panels = []
        for el in (2, 5, 8, 14, 25, 45):
            lts = pp.sun_tangent(float(el), 35.0)
            rn = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=lts)
            _, sl = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 8, lts)
            pair = np.concatenate([shade_scene(mips, rn, sl, uv0, vts, 0.0, lts, 2.4, 0.32, mode="legacy_albedo"),
                                   shade_scene(mips, rn, rn["shadow"], uv0, vts, 0.0, lts, 2.4, 0.32)], axis=1)
            panels.append(panel(pair, f"仰角 {el}° / 方位 35°（左旧 · 右新）", "测试低角度长阴影保留与淡入平滑度"))
        save(grid_sheet(panels, 2), f"elevation-sweep-{el_key}.png")

    # C. Oblique camera views (0°, 35°, 60° tilt) with raking light from two directions.
    ob_key = "sandstone" if "sandstone" in mats else el_key
    if ob_key:
        mips = pp.material_mips(mats[ob_key])
        panels = []
        for tilt in (0.0, 35.0, 60.0):
            uv0, vts, _ = camera_at(tilt, 20.0, 2.4, res)
            for elev, az in ((22.0, 15.0), (35.0, 120.0)):
                lts = pp.sun_tangent(elev, az)
                rn = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 16, light_ts=lts)
                _, sl = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 16, lts)
                pair = np.concatenate([shade_scene(mips, rn, sl, uv0, vts, 0.0, lts, 2.4, 0.32, mode="legacy_albedo"),
                                       shade_scene(mips, rn, rn["shadow"], uv0, vts, 0.0, lts, 2.4, 0.32)], axis=1)
                panels.append(panel(pair, f"视角倾角 {int(tilt)}° · 光仰角 {int(elev)}° 方位 {int(az)}°",
                                   "左：旧实现  |  右：新实现"))
        save(grid_sheet(panels, 3), f"oblique-views-{ob_key}.png")

    # D. Point-light (torch) night scenes at 4 positions around the face — legacy vs new vs point-relief.
    torch_keys = [k for k in ("stone_bricks", "oak_planks", "bricks") if k in mats][:2]
    torch_positions = [
        ("火把在东 (+u, 近光)", (0.46, 0.0, 0.42)),
        ("火把在西 (-u, 近光)", (-0.46, 0.0, 0.42)),
        ("火把在东南斜角 (+u,+v)", (0.36, 0.36, 0.38)),
        ("火把在西北斜角 (-u,-v)", (-0.36, -0.36, 0.38)),
    ]
    for key in torch_keys:
        mat = mats[key]
        mips = pp.material_mips(mat)
        amips = mips["alpha"]
        uv0, vts, _ = camera_at(30.0, 0.0, 2.6, res)
        # Sun sits at a raking angle (evening az=35°, elev=20°) — its height-field self-shadow is
        # non-trivial, but at night (sun_gain = 0) torches must never inherit that direction.
        sun_ts = pp.sun_tangent(20.0, 35.0)
        rn = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 16, light_ts=sun_ts)
        _, sl = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 16, sun_ts)
        p_l, p_n, p_ref = [], [], []
        for label, pos in torch_positions:
            tcol = (1.0, 0.74, 0.42)
            torches = [(pos, tcol, 1.8)]
            im_l = shade_scene(mips, rn, sl, uv0, vts, 0.0, None, 0.0, 0.045, torches, mode="legacy_albedo")
            im_n = shade_scene(mips, rn, rn["shadow"], uv0, vts, 0.0, None, 0.0, 0.045, torches, mode="celestial_nee")
            # Per-pixel tangent-space direction toward this torch for the relief-shadow reference.
            dvec = np.asarray(pos, np.float64)[None, None, :] - np.stack(
                [uv0[..., 0] - 0.5, uv0[..., 1] - 0.5, np.zeros_like(uv0[..., 0])], axis=-1)
            ldir = (dvec / np.linalg.norm(dvec, axis=-1, keepdims=True)).astype(np.float32)
            r_pt = pp.march(amips, uv0, vts, 0.0, depth, 16, light_ts=ldir, shadow_on=True)
            im_ref = shade_scene(mips, rn, rn["shadow"], uv0, vts, 0.0, None, 0.0, 0.045, torches,
                                 mode="celestial_nee", point_shadow=r_pt["shadow"])
            sub = f"火把位置 ({pos[0]:+.2f}, {pos[1]:+.2f}, z={pos[2]:.2f}) · 夜晚无阳光"
            p_l.append(panel(im_l, label + " · 旧实现", sub + "（夕阳方向阴影污染火把）"))
            p_n.append(panel(im_n, label + " · 新实现", sub + "（火把照明干净、方向随火把）"))
            p_ref.append(panel(im_ref, label + " · 参考：火把也投视差阴影", sub + "（按火把方向自阴影，扩展参考）"))
        save(grid_sheet(p_l + p_n + p_ref, 4), f"point-light-night-{key}.png")

    # E. Shadow reach-scale A/B for choosing contact-shadow length (1x, 2x, 3x, 4x) on shallow fields.
    scale_keys = [k for k in ("oak_planks", "stone_bricks", "bricks", "sandstone") if k in mats]
    for key in scale_keys[:3]:
        mips = pp.material_mips(mats[key])
        uv0, vts, _ = camera_at(22.0, 10.0, 2.4, res)
        panels = []
        lts = pp.sun_tangent(28.0, 25.0)
        for sc in (1.0, 2.0, 3.0, 4.0):
            r = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=lts, shadow_reach_scale=sc)
            img = shade_scene(mips, r, r["shadow"], uv0, vts, 0.0, lts, 2.4, 0.32)
            label = f"横向尺度 ×{sc:g}" + ("（严格物理匹配）" if sc == 1.0 else "")
            panels.append(panel(img, label, f"{key} · 仰角 28° 方位 25° · 锐利模式"))
        save(grid_sheet(panels, 2), f"reach-scale-ab-{key}.png")

    # F. Master comparison sheet: legacy vs new x1 vs new x2 across four representative light setups.
    master_keys = [k for k in ("stone_bricks", "oak_planks", "sandstone", "bricks") if k in mats][:2]
    # Build one row per light setup with 3 columns (legacy / new x1 / new x2).
    rows_imgs = []
    setups = [
        ("平行光 仰角30° 方位0°", "sun", 30.0, 0.0, None),
        ("平行光 仰角25° 方位45°", "sun", 25.0, 45.0, None),
        ("掠射低角光 仰角8° 方位35°", "sun", 8.0, 35.0, None),
        ("夜晚火把（东南近光）", "torch", None, None, ((0.36, 0.36, 0.38), (1.0, 0.74, 0.42), 1.8)),
    ]
    for key in master_keys:
        mat = mats[key]
        mips = pp.material_mips(mat)
        uv0, vts, _ = camera_at(26.0, 10.0, 2.5, res)
        rows_imgs = []
        for s_label, kind, el, az, torch_spec in setups:
            row_p = []
            lts = pp.sun_tangent(el, az) if kind == "sun" else pp.sun_tangent(20.0, 35.0)
            rn1 = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=lts, shadow_reach_scale=1.0)
            _, sl = march_legacy(mips["alpha"], uv0, vts, 0.0, depth, 8, lts)
            torches = [torch_spec] if kind == "torch" else None
            s_gain = 2.4 if kind == "sun" else 0.0
            s_dir = lts if kind == "sun" else None
            im_l = shade_scene(mips, rn1, sl, uv0, vts, 0.0, s_dir, s_gain, 0.32 if kind == "sun" else 0.045,
                               torches, "legacy_albedo")
            im_1 = shade_scene(mips, rn1, rn1["shadow"], uv0, vts, 0.0, s_dir, s_gain,
                               0.32 if kind == "sun" else 0.045, torches, "celestial_nee")
            rn2 = pp.march(mips["alpha"], uv0, vts, 0.0, depth, 8, light_ts=lts, shadow_reach_scale=2.0)
            im_2 = shade_scene(mips, rn2, rn2["shadow"], uv0, vts, 0.0, s_dir, s_gain,
                               0.32 if kind == "sun" else 0.045, torches, "celestial_nee")
            row_p.append(panel(im_l, f"旧实现 · {s_label}", f"{key} · 锐利模式"))
            row_p.append(panel(im_1, f"新 ×1 · {s_label}", f"{key} · 严格随视差几何尺度"))
            row_p.append(panel(im_2, f"新 ×2 · {s_label}", f"{key} · 接触阴影长度加倍"))
            rows_imgs.extend(row_p)
        save(grid_sheet(rows_imgs, 3), f"overview-cmp-{key}.png")
    stale = os.path.join(out, "overview-cmp.png")
    if os.path.isfile(stale):
        os.remove(stale)

    return written


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", default=os.path.join(str(ROOT), "build", "parallax-shadow-verify"))
    ap.add_argument("--pack", default=DEFAULT_PACK, help="resource pack zip carrying LabPBR _n textures")
    ap.add_argument("--no-pack", action="store_true")
    ap.add_argument("--no-compile", action="store_true", help="skip slangc + spirv-val offline compile")
    ap.add_argument("--no-render", action="store_true", help="run numeric checks only, write no sheets")
    ap.add_argument("--res", type=int, default=320)
    args = ap.parse_args()

    records = []
    if not args.no_compile:
        print("== Offline shader compile (slangc + spirv-val) ==")
        comp = compile_shaders()
        for c in comp:
            print(("PASS " if c["pass"] else "FAIL ") + c["name"] + "  " + c["detail"])
        records.extend(comp)

    print("\n== Numeric behavioural checks ==")
    mats = load_materials(args.no_pack, args.pack)
    print("materials loaded:", ", ".join(mats.keys()))
    records.extend(run_numeric_checks(mats))

    os.makedirs(args.out, exist_ok=True)
    files = []
    if not args.no_render:
        print("\n== Rendering multi-light-angle sheets ==")
        files = render_all_sheets(mats, args.out, args.res)

    summary = {
        "pass": all(r["pass"] for r in records),
        "passed": sum(1 for r in records if r["pass"]),
        "total": len(records),
        "checks": records,
        "sheets": [os.path.abspath(p) for p in files],
    }
    report_path = os.path.join(args.out, "report.json")
    with open(report_path, "w", encoding="utf-8") as f:
        json.dump(summary, f, ensure_ascii=False, indent=2)
    print(f"\nsummary: {summary['passed']}/{summary['total']} passed; report -> {report_path}")
    return 0 if summary["pass"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
