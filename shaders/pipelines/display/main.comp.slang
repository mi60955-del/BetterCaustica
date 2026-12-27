// Maps the display-res scene-linear ACEScg RT image to sRGB SDR and, when enabled, PQ/BT.2020 HDR.
// Tonemap seam: the path tracer and DLSS-RR use scene-linear ACEScg, and exposure is applied from the
// compositor-owned 1x1 image right here. pc.advancedGrading then selects the display chain: by default
// the image goes through the look package's scene-referred ACES look (LMT) and the baked ACES 2.0
// output-transform LUTs (see tools/bake_display_lut.py); with advanced grading on it goes through AgX
// instead, which needs no look package. Before that selection, pc.purkinjeEnabled re-weights the
// exposed image by the CIE mesopic response, so the dark-adaptation shift reaches every display path
// rather than being duplicated per grading (see applyPurkinje).

import display_common;
import bindings;

[[vk::push_constant]] DisplayPush pc;

// MUST exactly match SHAPER_LO_STOPS/SHAPER_HI_STOPS in tools/bake_display_lut.py -- these are the two
// halves of one shaper function, one run at bake time (Python), one at sample time (here); if they
// drift the LUT fetch reads the wrong shelf of the LUT everywhere, silently.
static const float LUT_SHAPER_LO_STOPS = -12.0;
static const float LUT_SHAPER_HI_STOPS = 12.0;

float3 shaperEncode(float3 linearColor) {
    float3 stops = log2(max(linearColor, float3(1.0e-6)));
    return clamp((stops - LUT_SHAPER_LO_STOPS) / (LUT_SHAPER_HI_STOPS - LUT_SHAPER_LO_STOPS), 0.0, 1.0);
}

// Edge-aligned LUT: texel 0's centre is uvw=0.0 and texel (lutSize-1)'s centre is uvw=1.0, but a
// sampler's normalized [0,1] domain spans texel *centres* at 0.5/N .. 1-0.5/N by default. Remap into
// that convention; RtToneLut's CLAMP_TO_EDGE then holds the boundary texel for any exposed value
// outside the shaper's +/-12 EV range instead of wrapping. toneLut/hdrToneLut share pc.lutSize;
// the independently sized lookLut passes pc.lookLutSize.
float3 lutTexCoord(float3 uvw, float size) {
    return uvw * ((size - 1.0) / size) + float3(0.5 / size);
}

float3 shaperDecode(float3 shaped) {
    return exp2(lerp(
            float3(LUT_SHAPER_LO_STOPS),
            float3(LUT_SHAPER_HI_STOPS),
            clamp(shaped, 0.0, 1.0)));
}

float3 applyLook(float3 exposedAcesCg) {
    if (pc.lookEnabled == 0) {
        return exposedAcesCg;
    }
    float3 uvw = shaperEncode(exposedAcesCg);
    float3 shaped = lookLut.SampleLevel(lutTexCoord(uvw, pc.lookLutSize), 0.0).rgb;
    return shaperDecode(shaped);
}

float3 sampleBloom(int2 outputPixel, uint outputWidth, uint outputHeight) {
    float2 uv = (float2(outputPixel) + 0.5) / float2(outputWidth, outputHeight);
    return bloomImage.SampleLevel(uv, 0.0).rgb;
}

// The lens chain's flare image, already summed from its three artifacts and scene-referred like the bloom.
// Skipped entirely, not scaled by zero, when the effect is off: the image is only written while the lens
// pass runs, so its contents are undefined whenever it has not.
float3 sampleLensFlare(int2 outputPixel, uint outputWidth, uint outputHeight) {
    if (pc.lensStrength <= 0.0) {
        return float3(0.0);
    }
    float2 uv = (float2(outputPixel) + 0.5) / float2(outputWidth, outputHeight);
    return max(flareImage.SampleLevel(uv, 0.0).rgb, float3(0.0)) * pc.lensStrength;
}

// The screen-space god rays: the sun's light scattered by the air, gathered by its own pass. Same rule
// as the flare: 0 strength means the pass was skipped, so the image must not be read at all.
float3 sampleGodRays(int2 outputPixel, uint outputWidth, uint outputHeight) {
    if (pc.godRayStrength <= 0.0) {
        return float3(0.0);
    }
    float2 uv = (float2(outputPixel) + 0.5) / float2(outputWidth, outputHeight);
    return max(godRayImage.SampleLevel(uv, 0.0).rgb, float3(0.0)) * pc.godRayStrength;
}

static const float3 BT709_LUMA = float3(0.2126, 0.7152, 0.0722);

// ---- Rain on the camera ---------------------------------------------------------------------------
//
// The eye is standing in the weather, so the nearest water is the film on its lens. Two falling layers
// and a static mist make a drop mask in screen pixels: each falling cell owns one drop sliding down
// with a thin trail where it came from, and each mist cell owns a small bead that breathes slowly.
// The scene is then refract sampling the image through the mask's gradient -- the drop head's centre
// has no gradient (so it shows the scene straight through), the rim bends hardest, and a trail pulls
// the image along the fall direction. That gradient is why a head cannot spiral: every displacement
// points radially away from the point where the mask peaks, and vanishes on it. The displaced samples
// are pre-exposure scene-linear, so the refracted light is exposed and tone-mapped with the frame.

static const float DROPLET_LAYER_CELLS = 12.0;    // falling lattice: columns per frame height
static const float DROPLET_LAYER_ROWS = 2.2;      // rows per frame height
static const float DROPLET_LAYER_RADIUS = 52.0;   // head radius = frameHeight / this
static const float DROPLET_LAYER_DENSITY = 0.45;  // share of falling cells carrying a drop at full weather
static const float DROPLET_LAYER2_DENSITY = 0.28;
static const float DROPLET_STATIC_CELLS = 26.0;   // mist lattice: cells per frame height
static const float DROPLET_STATIC_DENSITY = 0.12;
static const float DROPLET_WARP = 0.055;          // frameHeight fraction the mask gradient may move a sample
static const float DROPLET_WARP_LIMIT = 0.012;
static const float DROPLET_TRAIL = 0.35;          // trail mask amplitude, relative to the head
static const float DROPLET_TRAIL_LENGTH = 2.6;    // trail length in head radii
static const float DROPLET_ABSORB = 0.10;         // share of the scene a drop's own water removes
static const float DROPLET_LAYER_SPEED = 0.104;   // cycles per second; the field's whole pace
static const float DROPLET_LAYER2_SPEED = 0.195;
static const float DROPLET_DRY_SLOWDOWN = 0.65;   // drying drops slide 35% slower

uint dropletHash(uint value) {
    value = value * 747796405u + 2891336453u;
    uint word = ((value >> ((value >> 28u) + 4u)) ^ value) * 277803737u;
    return (word >> 22u) ^ word;
}

float dropletUnit(uint value) {
    return float(dropletHash(value) >> 8u) * (1.0 / 16777216.0);
}

/**
 * One falling layer: a drop per cell, cycling down the cell with a fade at each end, plus a tapering
 * trail above it. {@code radiusDiv} is the head radius as a divisor of the frame height, so the field
 * scales with the resolution rather than with the cell.
 */
float dropletFalling(float2 pixel, float frameHeight, float time, float dryTime, float cells,
                     float rows, float radiusDiv, float density, float speed, uint salt) {
    float cellW = frameHeight / cells;
    float cellH = frameHeight / rows;
    float2 grid = pixel / float2(cellW, cellH);
    int2 cellId = int2(floor(grid));
    float2 local = grid - float2(cellId);
    uint h = uint(cellId.x) * 2654435761u + uint(cellId.y) * 2246822519u + salt * 3266489917u;
    float h0 = dropletUnit(h + 1u);
    float h1 = dropletUnit(h + 2u);
    float h2 = dropletUnit(h + 3u);
    float h3 = dropletUnit(h + 4u);
    float alive = smoothstep(h0, h0 + 0.15, density);
    float phase = time * speed * (0.75 + 0.5 * h1) + h2;
    float rawCycle = frac(phase);
    // The drying glass advances the slide from where it froze, but a drop that reaches the bottom
    // of its cell leaves instead of wrapping around: a lens that is drying must not seed new drops.
    float cycle = rawCycle + dryTime * speed * (0.75 + 0.5 * h1) * DROPLET_DRY_SLOWDOWN;
    float expired = cycle >= 1.0 ? 0.0 : 1.0;
    cycle = min(cycle, 1.0);
    float2 centre = float2(0.25 + 0.5 * h3, 0.92 - 0.84 * cycle);
    float fade = smoothstep(0.0, 0.10, cycle) * (1.0 - smoothstep(0.86, 1.0, cycle));
    float2 d = (local - centre) * float2(cellW, cellH);
    float radius = frameHeight / radiusDiv * (0.7 + 0.6 * h1);
    float drop = 1.0 - smoothstep(0.35 * radius, radius, length(d));
    float above = d.y;
    float width = radius * (0.30 + 0.25 * h3) * (0.35 + 0.65 * saturate(
            1.0 - above / (radius * DROPLET_TRAIL_LENGTH * 1.5)));
    float trail = smoothstep(width, 0.0, abs(d.x))
            * smoothstep(0.0, radius * 0.5, above)
            * (1.0 - smoothstep(radius, radius * DROPLET_TRAIL_LENGTH, above))
            * DROPLET_TRAIL;
    return max(drop, trail) * fade * alive * expired;
}

/** The fine mist: one small, slowly breathing bead per cell. */
float dropletStatic(float2 pixel, float frameHeight, float time) {
    float cell = frameHeight / DROPLET_STATIC_CELLS;
    float2 grid = pixel / cell;
    int2 cellId = int2(floor(grid));
    float2 local = grid - float2(cellId) - 0.5;
    uint h = uint(cellId.x) * 2654435761u + uint(cellId.y) * 2246822519u + 83u * 3266489917u;
    float h0 = dropletUnit(h + 1u);
    float h1 = dropletUnit(h + 2u);
    float h2 = dropletUnit(h + 3u);
    float h3 = dropletUnit(h + 4u);
    float alive = smoothstep(h0, h0 + 0.15, DROPLET_STATIC_DENSITY);
    float2 position = float2((h1 - 0.5) * 0.55, (h2 - 0.5) * 0.55);
    float radius = 0.16 + 0.14 * h1;
    float drop = 1.0 - smoothstep(0.3 * radius, radius, length(local - position));
    float breathe = 0.6 + 0.4 * sin(time * (0.2 + 0.4 * h3) + h0 * 6.2831853);
    return drop * breathe * alive;
}

/** Union of both falling layers and the mist, 0..1. */
float rainDropMask(float2 pixel, float frameHeight, float time, float dryTime, float strength) {
    float falling = dropletFalling(pixel, frameHeight, time, dryTime, DROPLET_LAYER_CELLS,
            DROPLET_LAYER_ROWS, DROPLET_LAYER_RADIUS, DROPLET_LAYER_DENSITY * strength,
            DROPLET_LAYER_SPEED, 11u);
    float fine = dropletFalling(pixel, frameHeight, time, dryTime, DROPLET_LAYER_CELLS * 1.9,
            DROPLET_LAYER_ROWS * 1.9, DROPLET_LAYER_RADIUS * 1.9,
            DROPLET_LAYER2_DENSITY * strength, DROPLET_LAYER2_SPEED, 47u);
    float mist = dropletStatic(pixel, frameHeight, time);
    return max(max(falling, fine), mist * strength);
}

/** Bilinear fetch of the scene-linear image at a pixel offset; clamped, since a drop can look outside. */
float3 sampleSceneOffset(int2 pixel, int2 size, float2 offset) {
    float2 p = float2(pixel) + offset;
    float2 base = floor(p);
    float2 f = p - base;
    int2 lo = clamp(int2(base), int2(0), size - 1);
    int2 hi = clamp(int2(base) + 1, int2(0), size - 1);
    float3 c00 = rtImage[int2(lo.x, lo.y)].rgb;
    float3 c10 = rtImage[int2(hi.x, lo.y)].rgb;
    float3 c01 = rtImage[int2(lo.x, hi.y)].rgb;
    float3 c11 = rtImage[int2(hi.x, hi.y)].rgb;
    return lerp(lerp(c00, c10, f.x), lerp(c01, c11, f.x), f.y);
}

/** The scene refracted through the drop mask's gradient, with a slight chromatic fringe. */
float3 rainRefracted(int2 pixel, int2 size, float2 offset) {
    return float3(
            sampleSceneOffset(pixel, size, offset * 1.03).r,
            sampleSceneOffset(pixel, size, offset).g,
            sampleSceneOffset(pixel, size, offset * 0.97).b);
}

// Artistic gamma after the view/display transform. Apply the curve to display luminance and scale
// RGB uniformly instead of exponentiating each channel: this lifts shadows/midtones without pulling
// chromaticities toward white. The uniform scale is limited at the display boundary so saturated
// colors preserve their channel ratios instead of clipping individual channels.
static const float3 BT2020_LUMA = float3(0.2627, 0.6780, 0.0593);

float3 luminanceGamma(float3 linearDisplayColor, float3 lumaCoefficients) {
    float3 color = clamp(linearDisplayColor, 0.0, 1.0);
    float luminance = dot(color, lumaCoefficients);
    if (luminance <= 0.0) {
        return color;
    }

    float adjustedLuminance = pow(luminance, clamp(pc.gamma, 0.1, 5.0));
    float scale = adjustedLuminance / luminance;
    float maxChannel = max(color.r, max(color.g, color.b));
    float gamutLimitedScale = 1.0 / max(maxChannel, 1.0e-8);
    return color * min(scale, gamutLimitedScale);
}

float srgbDecodeChannel(float code) {
    return code <= 0.04045 ? code / 12.92 : pow((code + 0.055) / 1.055, 2.4);
}

float srgbEncodeChannel(float linearValue) {
    return linearValue <= 0.0031308
            ? 12.92 * linearValue
            : 1.055 * pow(linearValue, 1.0 / 2.4) - 0.055;
}

float3 srgbDecode(float3 code) {
    return float3(srgbDecodeChannel(code.r), srgbDecodeChannel(code.g), srgbDecodeChannel(code.b));
}

float3 srgbEncode(float3 linearColor) {
    return float3(
            srgbEncodeChannel(linearColor.r),
            srgbEncodeChannel(linearColor.g),
            srgbEncodeChannel(linearColor.b));
}

float3 displayGammaSdr(float3 displayColor) {
    float3 code = clamp(displayColor, 0.0, 1.0);
    if (abs(pc.gamma - 1.0) < 1.0e-6) {
        return code;
    }
    return clamp(srgbEncode(luminanceGamma(srgbDecode(code), BT709_LUMA)), 0.0, 1.0);
}

static const float PQ_M1 = 0.1593017578125;
static const float PQ_M2 = 78.84375;
static const float PQ_C1 = 0.8359375;
static const float PQ_C2 = 18.8515625;
static const float PQ_C3 = 18.6875;

float3 pqDecode(float3 code) {
    float3 p = pow(clamp(code, 0.0, 1.0), float3(1.0 / PQ_M2));
    float3 y = max((p - PQ_C1) / max(PQ_C2 - PQ_C3 * p, float3(1.0e-6)), float3(0.0));
    return pow(y, float3(1.0 / PQ_M1)) * 10000.0;
}

float3 pqEncode(float3 nits) {
    float3 y = pow(max(nits, float3(0.0)) / 10000.0, float3(PQ_M1));
    return pow((PQ_C1 + PQ_C2 * y) / (1.0 + PQ_C3 * y), float3(PQ_M2));
}

float3 displayGammaHdr(float3 pqColor) {
    if (abs(pc.gamma - 1.0) < 1.0e-6) {
        return clamp(pqColor, 0.0, 1.0);
    }
    float peak = max(pc.hdrPeakNits, 1.0);
    float3 normalizedNits = clamp(pqDecode(pqColor) / peak, 0.0, 1.0);
    float3 adjustedNits = peak * luminanceGamma(normalizedNits, BT2020_LUMA);
    return clamp(pqEncode(adjustedNits), 0.0, 1.0);
}

// Exposure -> log2 shaper -> trilinear LUT fetch. The LUT already bakes in ACES 2.0's gamut mapping to
// BT.709 and the sRGB OETF, so its output goes straight to outputImage. Single mip (RtToneLut), so an
// explicit level-0 SampleLevel is exact, not an approximation.
float3 tonemap(float3 lookedAcesCg) {
    float3 uvw = shaperEncode(lookedAcesCg);
    return displayGammaSdr(toneLut.SampleLevel(lutTexCoord(uvw, pc.lutSize), 0.0).rgb);
}

// Same shaper as tonemap() but sampling the HDR LUT, whose range is already PQ-encoded BT.2020 -- no
// separate encode or UI-brightness mapping needed.
float3 tonemapHdr(float3 lookedAcesCg) {
    float3 uvw = shaperEncode(lookedAcesCg);
    return displayGammaHdr(hdrToneLut.SampleLevel(lutTexCoord(uvw, pc.lutSize), 0.0).rgb);
}

// AgX display transform: an analytic alternative to the baked ACES 2.0 output LUT, used for the advanced
// grading. Its signature is a slow highlight rolloff that keeps bright colors legible instead of clipping
// them, and it needs no look package to be authored.
//
// The matrices are pre-composed for this pipeline's ACEScg input: OCIO's ACES 2.0 ACEScg/AP1/D60 ->
// linear BT.709/D65 rows (shared with debug_present) followed by AgX's BT.709 -> APM input transform
// with the Abney correction folded in, and APM -> linear BT.709 on the way out. They are stored as rows
// and applied with dot() so the build's column-major matrix layout can't transpose them.
static const float AGX_MID_GREY = 0.18;

static const float3 AGX_FROM_ACESCG_R = float3( 1.42335736, -0.44430356,  0.02108223);
static const float3 AGX_FROM_ACESCG_G = float3(-0.04514778,  0.96591471,  0.07919589);
static const float3 AGX_FROM_ACESCG_B = float3( 0.02990423, -0.04710990,  1.01715782);

static const float3 AGX_TO_BT709_R = float3( 1.19687901, -0.09802088, -0.09902974);
static const float3 AGX_TO_BT709_G = float3(-0.05289685,  1.15190313, -0.09896118);
static const float3 AGX_TO_BT709_B = float3(-0.05297164, -0.09804345,  1.15107367);

// APM has imaginary primaries, and the APM -> BT.709 output matrix can go negative the same way, so both
// ends need a fit: AgX encodes with log2, where a negative channel becomes NaN and renders as a black hole
// in exactly the wide-gamut foliage and sky colors this transform is here to preserve. Scaling chroma about
// the brightest channel keeps neutrals exact and is continuous at the switch-off point (lo == 0 leaves the
// color untouched), so no contour appears at the gamut boundary.
float3 fitToPositiveGamut(float3 color) {
    float hi = max(color.r, max(color.g, color.b));
    float lo = min(color.r, min(color.g, color.b));
    if (lo >= 0.0) {
        return color;
    }
    float scale = hi / max(hi - lo, 1.0e-7);
    return hi + scale * (color - hi);
}

// AgX's published default contrast curve, as the 6th-order polynomial fit used by the real-time versions.
float3 agxContrast(float3 x) {
    return (((((15.5 * x - 40.14) * x + 31.96) * x - 6.868) * x + 0.4298) * x + 0.1191) * x - 0.00232;
}

float3 agxDisplayLinear(float3 exposedAcesCg) {
    float3 scaled = max(exposedAcesCg, float3(0.0)) * max(pc.agxGain, 1.0e-3);
    float3 apm = fitToPositiveGamut(float3(
            dot(scaled, AGX_FROM_ACESCG_R),
            dot(scaled, AGX_FROM_ACESCG_G),
            dot(scaled, AGX_FROM_ACESCG_B)));

    // The encoding window is a control, not a constant: the published 14 stops is only the default
    // width of the log2 domain the contrast curve then works on. Clamped here rather than trusting
    // the config layer alone, because a degenerate range (<= 0 stops) would divide by zero below.
    float range = clamp(pc.agxRange, 4.0, 24.0);
    float halfRange = range * 0.5;
    float3 stops = clamp(log2(max(apm, float3(1.0e-7)) / AGX_MID_GREY), -halfRange, halfRange);
    float3 encoded = (stops + halfRange) / range;
    // Blend the published curve against the identity on the log-encoded value. The blend is
    // extrapolated above 1, so the S-curve's deviation doubles at 2; clamped because that
    // extrapolation can leave the [0,1] domain the rest of the transform assumes.
    float blend = clamp(pc.agxContrast, 0.0, 2.0);
    float3 bt709 = clamp(lerp(encoded, agxContrast(encoded), blend), 0.0, 1.0);

    return fitToPositiveGamut(float3(
            dot(bt709, AGX_TO_BT709_R),
            dot(bt709, AGX_TO_BT709_G),
            dot(bt709, AGX_TO_BT709_B)));
}

// AgX ends at linear BT.709, so the sRGB OETF is applied here before the display-gamma stage, which -- like
// tonemap() -- works on display code values. Without it the Gamma slider would exponentiate linear light.
//
// Saturation scales chroma about BT.709 luminance in linear light, before the OETF, so it preserves hue and
// the luminance the exposure was matched to. Below 1 it is a desaturate; above 1, negative channels are
// floored rather than allowed through, since log-domain negatives would encode as NaN.
float3 agxTonemap(float3 exposedAcesCg) {
    float3 linearBt709 = agxDisplayLinear(exposedAcesCg);
    float luminance = dot(max(linearBt709, float3(0.0)), BT709_LUMA);
    float3 saturated = max(lerp(float3(luminance), linearBt709, pc.agxSaturation), float3(0.0));
    return displayGammaSdr(srgbEncode(saturated));
}

// Purkinje shift: rods peak near 507 nm while cones peak at 555 nm, so as the eye adapts to dim
// light a colour's apparent brightness moves from its photopic toward its scotopic luminance.
// Saturated red loses nearly everything while blue-green holds, which is why red flowers and
// torchlight go pale and drab at night while water and sky stay luminous.
//
// Applied to the exposed scene-linear triple as a UNIFORM scale, so the channel ratios survive: a
// poppy becomes a dark poppy rather than a cyan one. Both display paths read the result -- AgX and
// the look-plus-ACES-LUT chain on the SDR side, the PQ LUT on the HDR side -- and it runs before the
// tone curve, so a boosted blue enters the shoulder exactly as a brighter pixel of that colour
// would instead of clipping past it.
//
// The three colourimetric constants are baked by tools/bake_scotopic_basis.py from CIE 018:2019
// Tables 2 and 6 and MUST match its output: a drifted coefficient re-tints the night silently
// rather than failing. V'(lambda) is not in the span of the CIE 1931 colour-matching functions, so
// the scotopic row is a colourimetric approximation that cannot know the spectrum behind an RGB
// triple; the metamerism limits and the measured error are in that script's header.
static const float3 ACESCG_LUMA = float3(0.27222872, 0.67408177, 0.05368952);
static const float3 ACESCG_SCOTOPIC_LUMA = float3(-0.18596501, 0.60931744, 0.38383450);
static const float PURKINJE_NEUTRAL_RATIO = 0.80718694;

// CIE 191:2010's photopic weight of the mesopic blend, m = 0.7670 + 0.3334 * log10(L) (BIPM
// 'Principles Governing Photometry' 2nd ed., Metrologia 56 G1-2019, eq 11), restated on the EV100
// scale that ExposureState.evScene is already reported on (RtSceneUnits: EV100 = log2(8 L), with a
// scene value of 1.0 being 1 cd/m2). m reaches 1 at the standard's own 5 cd/m2 photopic limit and 0
// at its 0.005 cd/m2 scotopic limit, so a sunlit scene is left exactly as it was and only dim ones
// shift.
static const float MESOPIC_EV_INTERCEPT = 0.46590980;
static const float MESOPIC_EV_SLOPE = 0.10036340;

float3 applyPurkinje(float3 exposedAcesCg) {
    float photopicWeight = clamp(MESOPIC_EV_INTERCEPT
            + MESOPIC_EV_SLOPE * exposureState[0].evScene, 0.0, 1.0);
    float photopic = dot(exposedAcesCg, ACESCG_LUMA);
    // The fit extrapolates saturated red to a NEGATIVE rod response. Rods do not see deep red at
    // all, so zero is the honest value there, and falling to it is most of what the effect looks
    // like.
    float scotopic = max(dot(exposedAcesCg, ACESCG_SCOTOPIC_LUMA), 0.0);
    // Scale-free by construction: both rows are linear in the triple, so the auto-exposure
    // multiplier the image already carries cancels and this ratio needs no absolute units.
    float ratio = scotopic / max(photopic, 1.0e-6);
    float scotopicWeight = 1.0 - photopicWeight;
    // Divided by the same expression at the working-space neutral, which therefore keeps its
    // brightness exactly: the shift redistributes brightness between colours without moving the
    // overall level that auto-exposure was matched to.
    float gain = (photopicWeight + scotopicWeight * ratio)
            / (photopicWeight + scotopicWeight * PURKINJE_NEUTRAL_RATIO);
    // 1 is the CIE response; the control scales the deviation from the neutral, and a pixel cannot
    // go below black however far it is pushed.
    return exposedAcesCg * max(1.0 + (gain - 1.0) * max(pc.purkinjeStrength, 0.0), 0.0);
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    int2 pix = int2(dispatchId.xy);
    uint w, h;
    outputImage.GetDimensions(w, h);
    if (pix.x >= int(w) || pix.y >= int(h)) {
        return;
    }

    float4 rt = rtImage[pix];
    // Rain on the lens refracts the scene before exposure: the drop mask's gradient moves the sample,
    // not the mapping, so the refracted light is scene light like the pixels around it.
    if (pc.dropletStrength > 0.0 && pc.dropletFade > 0.0) {
        float frameHeight = float(h);
        float edge = frameHeight * 0.002;
        float2 pixel = float2(pix);
        float mask = rainDropMask(pixel, frameHeight, pc.dropletTime, pc.dropletDryTime,
                pc.dropletStrength);
        float maskX = rainDropMask(pixel + float2(edge, 0.0), frameHeight, pc.dropletTime,
                pc.dropletDryTime, pc.dropletStrength);
        float maskY = rainDropMask(pixel + float2(0.0, edge), frameHeight, pc.dropletTime,
                pc.dropletDryTime, pc.dropletStrength);
        float2 offset = -float2(maskX - mask, maskY - mask) / edge * frameHeight * DROPLET_WARP;
        float limit = frameHeight * DROPLET_WARP_LIMIT;
        float magnitude = length(offset);
        offset *= magnitude > limit ? limit / max(magnitude, 1.0e-6) : 1.0;
        // The drop's own surface reflects a little of the scene away; that loss is what makes a head
        // read as water against a smooth sky instead of vanishing into it. The fade is the drying
        // glass: with the field's clock frozen, the beads left on it dim in place and nothing new
        // arrives to replace them.
        float3 refracted = rainRefracted(pix, int2(int(w), int(h)), offset)
                * (1.0 - DROPLET_ABSORB * mask);
        rt.rgb = lerp(rt.rgb, refracted, pc.dropletFade);
    }
    float exposure = max(exposureImage[int2(0, 0)], 0.0);
    float3 exposedAcesCg = max(rt.rgb * exposure, float3(0.0));
    exposedAcesCg += sampleBloom(pix, w, h) * max(pc.bloomStrength, 0.0);
    // Same place in the chain as the bloom: the flare is light the lens added to the scene, so it has to
    // meet the tonemap together with the image it belongs to.
    exposedAcesCg += sampleLensFlare(pix, w, h);
    // The air's own scattering, gathered from the frame around the sun. Added before the tone curve with
    // the other scene-referred light, so both grading paths and the PQ image carry it.
    exposedAcesCg += sampleGodRays(pix, w, h);
    // Before either display transform, so all three grading paths and the PQ image shift together.
    if (pc.purkinjeEnabled != 0) {
        exposedAcesCg = applyPurkinje(exposedAcesCg);
    }

    if (pc.advancedGrading != 0) {
        outputImage[pix] = float4(agxTonemap(exposedAcesCg), 1.0);
        // The PQ HDR image has no AgX path; unlooked ACES 2.0 is the closest equivalent there.
        if (pc.hdrEnabled != 0) {
            hdrImage[pix] = float4(tonemapHdr(exposedAcesCg), 1.0);
        }
    } else {
        float3 lookedAcesCg = applyLook(exposedAcesCg);
        outputImage[pix] = float4(tonemap(lookedAcesCg), 1.0);
        if (pc.hdrEnabled != 0) {
            hdrImage[pix] = float4(tonemapHdr(lookedAcesCg), 1.0);
        }
    }
}
