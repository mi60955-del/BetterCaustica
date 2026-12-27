// Shared constants and optical formulas for the Glare chain. Clean-room implementation of lens
// scattering, diffraction and coating physics; constants mirrored in tools/glare_preview.py and
// pinned by tools/test_glare_preview.py.

static const float GLARE_PI = 3.14159265359;
static const float GLARE_TAU = 6.28318530718;
static const float3 GLARE_ACESCG_LUMA = float3(0.2722287168, 0.6740817658, 0.0536895174);
static const float GLARE_SKY_DEPTH = 1.0e-6;
static const float GLARE_POINT_SPREAD_WHITE = 1.0;

// Energy-conserving band mixes (all lerp toward unthresholded PSF band averages).
static const float BLOOM_BASE_MIX = 0.08f;
static const float SOFT_FOCUS_BASE = 0.3f;
static const float FOG_BASE_MIX = 0.3f;
static const float BLOOM_FOG_DISTANCE = 110.0;
static const float VEIL_HAZE_BASE = 0.04f;

// Point spread: fraction of a highlight's above-white energy redistributed into mip tail and core.
static const float POINT_SPREAD_BASE = 0.32f;
static const float POINT_SPREAD_PER_VEIL = 0.05;
static const float POINT_SPREAD_CORE_SHARE = 0.28;
static const float POINT_CORE_RADIUS_PX = 1.1;

// Film halation (red-orange base-to-emulsion reflection around strong lights, soft-ceilinged).
static const float HALATION_THRESHOLD = 0.45f;
static const float HALATION_KNEE_FRAC = 0.5;
static const float HALATION_BASE = 1.0f;
static const float HALATION_SOFT_CAP = 1.6f;
static const float3 HALATION_TINT = float3(1.0, 0.2, 0.04);

// Thin-film coating interference parameters (single-layer Airy formula; mirrored in Python).
static const float COAT_MULTI_NF = 1.42;
static const float COAT_MULTI_LAM0 = 505.0;
static const float COAT_SINGLE_NF = 1.38;
static const float COAT_SINGLE_LAM0 = 480.0;
static const float COAT_GAIN_UNCOATED = 2.2;
static const float COAT_GAIN_SINGLE = 1.3;
static const float COAT_GAIN_MULTI = 1.0;

// Fraunhofer-style analytic sun starburst (sinc^2 angular profile, wavelength-dependent reach and
// gentle outward cone spread so far rays stay soft tapered wedges rather than needle-thin lines).
static const float STAR_ANGULAR_WIDTH = 0.0075f;
static const float STAR_RAY_SPREAD = 4.0f;
static const float STAR_AIRY_TAN = 0.04f;
static const float STAR_RADIAL_POWER = 2.1f;
static const float STAR_MAX_RADIUS = 0.95f;
static const float SUN_STAR_GAIN = 4.666667f;
static const float REF_TAN_HALF_FOV = 0.7f;
static const float REF_F_NUMBER = 2.8f;

// Sun wide-PSF veil, horizontal anamorphic streak and sun brightness response.
static const float SUN_VEIL_SIGMA = 0.26f;
static const float SUN_VEIL_GAIN = 0.09f;
static const float SUN_STREAK_LEN = 0.55f;
static const float SUN_STREAK_WIDTH = 0.0030f;
static const float SUN_STREAK_GAIN = 1.075652f;
static const float3 STREAK_TINT = float3(0.36, 0.62, 1.0);
static const float SUN_FLARE_SOFT_KNEE = 45.0f;

// Sun parametric paraxial ghost evaluation (positions and RMS spot radii from our lens trace).
static const float GHOST_RIM_GAIN = 1.3f;
static const float GHOST_SUN_SATURATION = 0.88f;
static const float GHOST_SUN_BASE = 1.2f;
static const float GHOST_REF_AREA_TAN2 = 0.0016f;
static const float GHOST_MAX_AREA_GAIN = 1.6f;
static const float GHOST_CATEYE_SHIFT = 0.42f;
static const float GHOST_BARE_REF = 0.0035f;

// Bright-pixel screen starburst / ghost / streak parameters (screen_flare.comp.slang). Sources are
// local-contrast excess over surround bands (Weber-style excess with soft ceiling), so flat sky and
// walls never flare and large light plates emit from their compact cores rather than solid blobs.
static const float SCREEN_STAR_LENGTH = 0.1f;
static const float SCREEN_STAR_SPACING_PX = 4.0f;
static const int SCREEN_STAR_TAPS_MIN = 14;
static const int SCREEN_STAR_TAPS_MAX = 32;
static const float SCREEN_STAR_DECAY = 4.5f;
static const float STAR_CONTRAST_BASE = 1.18f;
static const float STAR_LUMA_GATE = 0.0f;
static const float STAR_KNEE_HALF = 0.4f;
static const float STAR_SOURCE_CEIL = 3.0f;
static const float SCREEN_STAR_GAIN = 0.3f;

static const float GHOST_CONTRAST_BASE = 1.06f;
static const float GHOST_LUMA_GATE = 0.65f;
static const float GHOST_KNEE_HALF = 0.25f;
static const float GHOST_SOURCE_CEIL = 3.0f;
static const float GHOST_SCREEN_SATURATION = 0.58f;
static const float GHOST_GATHER_CAP = 1.2f;
static const float GHOST_DISPERSION = 0.016f;
static const float GHOST_SCREEN_GAIN = 0.027684f;

static const float STREAK_HALF_LENGTH = 0.22f;
static const int STREAK_TAPS_HALF = 32;
static const float STREAK_DECAY_FRAC = 0.14f;
static const float STREAK_CONTRAST_BASE = 1.15f;
static const float STREAK_LUMA_GATE = 0.0f;
static const float STREAK_KNEE_HALF = 0.3f;
static const float STREAK_SOURCE_CEIL = 2.5f;
static const float SCREEN_STREAK_GAIN = 0.65f;

float glareLuminance(float3 c) {
    return dot(c, GLARE_ACESCG_LUMA);
}

float3 softKneeHighlight(float3 color, float threshold, float knee) {
    color = max(color, float3(0.0));
    float luma = glareLuminance(color);
    float k = max(knee, 1.0e-5);
    float x = clamp(luma - threshold + k, 0.0, 2.0 * k);
    float over = max(luma - threshold, x * x / (4.0 * k));
    return color * (max(over, 0.0) / max(luma, 1.0e-5));
}

// Local-contrast excess source: excess of `local` over `contrastBase * surround`, compressed by a
// Michaelis-Menten ceiling so strong lamps and dim bulbs land in a comparable range, and optionally
// gated by absolute local luminance (`lumaGate <= 0` disables the gate for pure contrast sources).
float3 contrastExcessSource(float3 local, float3 surround, float contrastBase, float lumaGate, float kneeHalf, float ceiling) {
    float gate = lumaGate <= 0.0 ? 1.0 : smoothstep(lumaGate * 0.65, lumaGate, glareLuminance(local));
    float3 d = max(local - surround * contrastBase, float3(0.0));
    float l = glareLuminance(d);
    float comp = ceiling * (l / (l + kneeHalf)) * gate;
    return d * (comp / max(l, 1.0e-5));
}

float coatingSurfaceR(float glassN, float lambdaNm, int mode, float cosInc) {
    float c0 = clamp(cosInc, 0.2, 1.0);
    if (mode == 2) {
        float sin2T = (1.0 - c0 * c0) / (glassN * glassN);
        float ct = sqrt(max(0.0, 1.0 - sin2T));
        float rs = (c0 - glassN * ct) / (c0 + glassN * ct);
        float rp = (glassN * c0 - ct) / (glassN * c0 + ct);
        return 0.5 * (rs * rs + rp * rp);
    }
    float filmN = mode == 0 ? COAT_MULTI_NF : COAT_SINGLE_NF;
    float lambda0 = mode == 0 ? COAT_MULTI_LAM0 : COAT_SINGLE_LAM0;
    float cosFilm = sqrt(max(0.0, 1.0 - (1.0 - c0 * c0) / (filmN * filmN)));
    float delta = GLARE_PI * (lambda0 / lambdaNm) * cosFilm;
    float r1 = (1.0 - filmN) / (1.0 + filmN);
    float r2 = (filmN - glassN) / (filmN + glassN);
    float c = cos(delta);
    float num = r1 * r1 + r2 * r2 + 2.0 * r1 * r2 * c;
    float den = 1.0 + r1 * r1 * r2 * r2 + 2.0 * r1 * r2 * c;
    return saturate(num / max(den, 1.0e-12));
}

float coatingRelativeGain(int mode) {
    if (mode == 2) {
        return COAT_GAIN_UNCOATED;
    }
    if (mode == 1) {
        return COAT_GAIN_SINGLE;
    }
    return COAT_GAIN_MULTI;
}

float3 coatingGhostTint(float glassN, float cosInc, int mode, float saturation) {
    float rr = coatingSurfaceR(glassN, 650.0, mode, cosInc);
    float rg = coatingSurfaceR(glassN, 550.0, mode, cosInc);
    float rb = coatingSurfaceR(glassN, 450.0, mode, cosInc);
    float3 r2 = float3(rr * rr, rg * rg, rb * rb);
    float meanR = (r2.r + r2.g + r2.b) * (1.0 / 3.0);
    float3 tint = lerp(float3(1.0), r2 / max(meanR, 1.0e-12), saturation);
    return tint / max(glareLuminance(tint), 1.0e-5);
}

// Regular polygon boundary radius in units of circumradius at polar angle `angle`.
float polygonApertureRadius(float angle, int blades, float rotation) {
    int n = max(blades, 3);
    float stepAngle = GLARE_TAU / float(n);
    float local = angle - rotation - 0.5 * stepAngle;
    local -= stepAngle * floor((local + 0.5 * stepAngle) / stepAngle);
    return cos(GLARE_PI / float(n)) / max(cos(local), 1.0e-4);
}

// Unit-integral 2D Lorentzian-squared wide PSF: 1 / (2 pi sigma^2 (1 + (d/sigma)^2)^1.5).
float wideLorentzPsf(float d, float sigma) {
    float s = max(sigma, 1.0e-5);
    float t = 1.0 + (d * d) / (s * s);
    return 1.0 / (2.0 * GLARE_PI * s * s * t * sqrt(t));
}

float sincPi(float x) {
    float px = GLARE_PI * x;
    if (abs(px) < 1.0e-3) {
        return 1.0 - (px * px) * (1.0 / 6.0);
    }
    return sin(px) / px;
}

float sinc2Pi(float x) {
    float s = sincPi(x);
    return s * s;
}

float edgeMinUv(float2 uv) {
    float2 m = min(uv, 1.0 - uv);
    return min(m.x, m.y);
}
