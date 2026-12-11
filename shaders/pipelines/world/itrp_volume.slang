// Clouds and air fog.
//
// Two pieces, each replacing the path tracer's previous procedural cloud/fog integrators:
//   * a marched cumulus deck (itrpVolumeClouds) in the Nubis style — a Perlin-Worley shape volume
//     eroded by Worley detail, a low-frequency coverage map, a height profile, Beer transmittance
//     toward the sun and multiple scattering by phase-lobe octaves — following Caustica-Horizon's
//     volumetric deck, re-expressed on this renderer's two procedural 3D noise volumes and lit in
//     ITRP's reference units,
//   * the air itself: an analytic ground shadow from that deck (itrpCloudShadow) read by every NEE
//     site, a uniform height fog with one stochastic scatter point per segment (itrpTransportMedium)
//     and a patchy band of drifting wisps (itrpFogLayer), both ported from Caustica-Horizon's
//     ITRP-style volume stack.
//
// The deck has a cheaper second face, itrpFlatClouds: vanilla's cloud layer, traced as the boxes it
// is drawn from — 12-block cells, 4 blocks tall, shaded per face. It shares the deck's noise, weather
// and ground shadow, and one ray meets its cell after one or two tests instead of a march, which is
// what makes the mode the single biggest lever on what clouds add to a frame.
//
// Units. The cloud model was written in ITRP's arbitrary reference scale, where the sky and the
// clouds share one number line. This renderer works in absolute photometric radiance (cd/m²) and
// its sky is a different atmosphere model, so the deck's radiance is converted per frame by the
// ratio of the two zenith skies (itrpCloudUnitScale). That keeps a cloud tied to the sky it sits
// in — it darkens at sunset, dims in rain — instead of pinning either model's absolute level.
// The fog needs no such bridge: its extinction is per block and its in-scatter is
// (1 - T) * sky, so it inherits whatever units the sky already uses.

import world_common;
import world_core;
import math;
import sky;
import bindings;

// Cloud shadow is a look switch: 0 = the deck shadows the sun, 1 = it does not.
bool itrpCloudShadowOff(WorldPush w) { return w.cloudParams.z > 0.5; }

// Which layer this frame draws, out of the frame flags. Every reader asks the same way, so the sky
// miss, the shadow field and the volume debug image cannot disagree about the mode.
public uint itrpCloudMode(WorldPush w) {
    return (w.flags >> WORLD_CLOUD_MODE_SHIFT) & WORLD_CLOUD_MODE_MASK;
}

// The trace runs in rebased coordinates; the cloud and fog fields are pinned to ABSOLUTE height
// (their altitude is a world height, not a camera offset), while their XZ lattices are re-anchored to
// the world every frame by the fractional offsets in cloudAnchor / cloudField. Those offsets are what
// keep a rebase (the terrain origin jumping when the player walks far enough) from dragging the whole
// sky pattern sideways with it.
public float3 itrpAirSpace(WorldPush w, float3 p) {
    return float3(p.x, p.y + (w.cloudWorld.y - w.camOffset.y), p.z);
}

// The deck's lighting model is reference-unit maths; the flat layer never enters it, and its
// closed-form atmosphere is what the flat module leaves out.
#ifndef CAUSTICA_FLAT_CLOUD_PATH
// ---- ITRP reference atmosphere ---------------------------------------------------------------
//
// Closed-form exponential-atmosphere transfer used only to light the cloud deck: the deck's ambient
// term is the reference sky, and the unit bridge above is the ratio to this renderer's own sky.
// Cornette-Shanks phase plus exponential density integrals, evaluated directly.

float itrpExpm1(float x) { return abs(x) < 0.001 ? x * (1.0 + x * (0.5 + x / 6.0)) : exp(clamp(x, -80.0, 80.0)) - 1.0; }
float3 itrpExpm1(float3 x) { return float3(itrpExpm1(x.x), itrpExpm1(x.y), itrpExpm1(x.z)); }
float itrpExprel(float x) { return abs(x) < 0.001 ? 1.0 + x * (0.5 + x / 6.0) : itrpExpm1(x) / x; }
float3 itrpExprel(float3 x) { return float3(itrpExprel(x.x), itrpExprel(x.y), itrpExprel(x.z)); }
float itrpSoftMin(float a, float b, float width) {
    float h = saturate(0.5 + 0.5 * (b - a) / width);
    return lerp(b, a, h) - width * h * (1.0 - h);
}
float itrpPhase(float g, float cosine) {
    float g2 = g * g;
    float denom = max(1.0 + g2 - 2.0 * g * cosine, 1e-6);
    return 1.5 * (1.0 - g2) * (1.0 + cosine * cosine) / ((2.0 + g2) * denom * sqrt(denom));
}
float itrpSignedGuard(float value, float epsilon) { return abs(value) < epsilon ? (value < 0.0 ? -epsilon : epsilon) : value; }

float3 itrpReferenceAtmosphere(float3 view, float3 light, float rain, float lengthLimit) {
    // At this elevation the source's energy factors are below 2.1e-9. Avoid overflow in an invisible lobe.
    if (light.y < -0.2) return float3(0.0);
    float c = clamp(dot(view, light), -1.0, 1.0);
    float elevation = -itrpSoftMin(-0.01, -light.y, 0.07);
    float v = sign(view.y) * pow(abs(view.y), 1.0 + saturate(0.5 - 0.5 * c) * 0.0005 / (elevation + 0.0005));
    float falloff = 0.5 - (0.5 - 0.5 * c) * max(0.0, 0.01 - light.y) * 4.0;
    float k = itrpSignedGuard(falloff * itrpSignedGuard(v, 0.0001), 0.000001);
    float distance = view.y < 0.0 ? min(lengthLimit, 0.4 / (0.0118 - view.y)) : lengthLimit;
    float3 molecular = float3(0.17, 0.40, 0.99);
    float aerosol = 0.05 + rain * 0.5 + 0.005 / (saturate(view.y) + 0.05);
    float3 extinction = molecular + aerosol;
    float ratio = (elevation + itrpExpm1(-1000.0 * falloff * elevation) * itrpSignedGuard(v, 0.0001)) / elevation;
    float3 a = extinction * (0.14 / k) * (ratio - 1.0);
    float3 difference = extinction * (0.14 / k) * ratio * itrpExpm1(-k * distance);
    float column = 0.14 * (-itrpExpm1(-k * distance)) / k;
    float3 single = exp(clamp(a, float3(-80.0), float3(80.0))) * column * itrpExprel(difference);
    float rainEnergy = lerp(1.0, 0.25, rain * rain);
    single *= exp(min(light.y, 0.0) * 100.0) * pow(molecular, float3(0.005 / (saturate(light.y) + 0.009))) * rainEnergy;
    float3 radiance = single * (molecular * itrpPhase(0.0, c)
            + aerosol * (0.25 * itrpPhase(0.9 - rain * 0.5, c) + 0.75 * itrpPhase(0.6 - rain * 0.5, c)));
    float3 multiple = (-itrpExpm1(-extinction * column)) / extinction;
    radiance += max(multiple, float3(0.0)) * extinction * rainEnergy * exp(itrpSoftMin(0.0, light.y, 0.03) * 200.0) * 0.05;
    radiance = max(radiance, float3(0.0)) * 6.6;
    if (view.y < 0.0 && lengthLimit > 5.0) {
        radiance += float3(0.2, 0.65, 1.0) * exp(-extinction * distance * 0.1) * 0.5
                * exp(-extinction * (0.2 / (saturate(light.y) + 0.001)));
    }
    return min(radiance, float3(65504.0));
}

public float3 itrpReferenceSky(float3 view, float3 sun, float rain) {
    return itrpReferenceAtmosphere(view, sun, rain, 80.0)
            + itrpReferenceAtmosphere(view, -sun, rain, 80.0) * 0.002;
}

// The cloud model's radiance, in reference units, is converted to this frame's sky units by the
// ratio of the two zenith skies. The miss shader composites clouds over a BT.709 sky, so both sides
// are measured with BT.709 luma.
//
// The reference sky collapses toward zero at night while this renderer's keeps its airglow floor,
// so the denominator carries a floor: below it the ratio stops growing and the deck's own night
// amplitude is the only thing that decides how dark a night cloud is. Without it a moonless deck
// would be scaled by an ever-larger number as its own light source vanished.
public float itrpCloudUnitScale(SkyState state, float3 sunDir, float rain) {
    float3 ours = skyDome(skyViewLut, float3(0.0, 1.0, 0.0), state);
    float3 reference = itrpReferenceSky(float3(0.0, 1.0, 0.0), sunDir, rain);
    float oursLuma = dot(max(ours, float3(0.0)), float3(0.2126, 0.7152, 0.0722));
    float referenceLuma = dot(max(reference, float3(0.0)), float3(0.2126, 0.7152, 0.0722));
    return clamp(oursLuma / max(referenceLuma, 0.05), 1.0e-3, 1.0e5);
}

public float3 itrpCloudBeam(float3 activeLight, float altitude, float nightAmplitude) {
    float elevation = max(activeLight.y, 1e-6);
    float column = 0.28 * exp(-0.5 * altitude) / elevation;
    float horizonTail = column * exp(-500.0 * elevation);
    return exp(-(float3(0.17, 0.40, 0.99) + 0.05) * column - horizonTail)
            * saturate(activeLight.y * 40.0) * nightAmplitude;
}
#endif // CAUSTICA_FLAT_CLOUD_PATH
// ---- Cloud deck ----------------------------------------------------------------------------------
//
// A cumulus deck in the Nubis style: a Perlin-Worley shape volume eroded by a Worley detail volume,
// thresholded by a low-frequency coverage map, shaped by a height profile that peaks low in the deck
// and tapers to its top, marched at a fixed step count, and lit by a Beer transmittance toward the
// sun whose octaves stand in for multiple scattering. The two 3D noise volumes are generated
// procedurally at load time (ItrpVolumeNoise). Rendered in ITRP's reference units and mapped to
// scene radiance per frame by itrpCloudUnitScale.

static const float VOLUME_PLANET_RADIUS = 6360000.0;
// Extinction per block at density 1, and the fraction of it the light march applies: the sun leg is
// deliberately far thinner than the view leg, so the inside of a thick puff stays lit instead of
// going black.
static const float VOLUME_VIEW_EXTINCTION = 0.416;
static const float VOLUME_LIGHT_EXTINCTION = 0.08;
// How fast the far field melts into the sky behind it, per block of mean scattering distance.
static const float VOLUME_DECK_AERIAL_FADE = 8.0e-5;

public struct VolumeParams {
    public float bottom;
    public float thickness;
    public float coverage;
    public float density;
    public float scale;
    public float sunlight;
    public float skylight;
    public float baseScale;
    public float detailScale;
    public float detailStrength;
    public float coverageOffset;
    public float quality;
    public float rain;
    // Shared cloud/fog clock, read only by the per-ray march jitter; the drift lanes below carry the
    // advection, which the host integrates so a speed change cannot rephase it.
    public float time;
    // Frame-cost budgets (WorldPush.volumeCost / cloudParams.w), floored on the CPU: a march distance,
    // an empty-space step multiplier and the secondary rays' step count.
    public float maxMarch;
    public float emptyStep;
    public int bounceSteps;
    // Wind displacement of the two layers (blocks, see WorldPush.cloudMotion), the tower lean rotated
    // to that wind, and the fractional world anchors of the three procedural fields plus the flat
    // layer's grid phase. See WorldPush.cloudAnchor / cloudField.
    public float2 deckDrift;
    public float2 flatDrift;
    public float2 lean;
    public float2 anchorShape;
    public float2 anchorDetail;
    public float2 anchorMap;
    public float2 flatFrac;
    // Shape evolution: tiles of the shape/detail volumes' height axis scrolled so far (see
    // WorldPush.cloudEvolve). Zero leaves the noise field frozen and only its drift moves.
    public float evolve;
};

public VolumeParams itrpVolumeParams(WorldPush w) {
    VolumeParams p;
    float rain = saturate(w.cloudWorld.w * w.cloudParams.y);
    p.bottom = w.cloudVolume0.x;
    p.thickness = max(w.cloudVolume0.y, 1.0);
    p.coverage = lerp(w.cloudVolume0.z, w.cloudVolume0.w, rain);
    p.density = lerp(w.cloudVolume1.x, w.cloudVolume3.z > 0.0 ? w.cloudVolume3.z : w.cloudVolume1.x, rain);
    p.scale = max(lerp(w.cloudVolume1.y, w.cloudVolume3.w > 0.0 ? w.cloudVolume3.w : w.cloudVolume1.y, rain), 1e-3);
    p.sunlight = lerp(w.cloudVolume1.z, w.cloudVolume1.w, rain);
    p.skylight = w.cloudVolume2.x;
    p.baseScale = w.cloudVolume2.y;
    p.detailScale = w.cloudVolume2.z;
    p.detailStrength = w.cloudVolume2.w;
    p.coverageOffset = w.cloudVolume3.x;
    p.quality = max(w.cloudVolume3.y, 0.25);
    p.rain = rain;
    p.time = w.waterParams.w * w.cloudParams.x;
    // Each of these ends a loop or a walk, so a zero would collapse the deck rather than cheapen it; the
    // floors are the same ones the config's own ranges carry, restated here so a frame that never went
    // through the settings screen cannot produce them either.
    p.maxMarch = max(w.volumeCost.x, 100.0);
    p.emptyStep = max(w.volumeCost.y, 1.0);
    p.bounceSteps = clamp(int(w.cloudParams.w), 4, 48);
    p.deckDrift = w.cloudMotion.xy;
    p.flatDrift = w.cloudMotion.zw;
    p.lean = w.cloudLean;
    p.anchorShape = w.cloudAnchor.xy;
    p.anchorDetail = w.cloudAnchor.zw;
    p.anchorMap = w.cloudField.xy;
    p.flatFrac = w.cloudField.zw;
    p.evolve = w.cloudEvolve;
    return p;
}

float volumeRemap01(float v, float lo, float hi) {
    return saturate((v - lo) / max(hi - lo, 1e-5));
}

#ifndef CAUSTICA_FLAT_CLOUD_PATH
// Height of a point above the deck base, as a fraction of the deck's thickness. The deck is a
// spherical shell, so a point far downrange sits lower than its own y: the drop is the sagitta of the
// arc between it and the camera, which is what curves the deck down toward the horizon. Unclamped;
// the density treats anything outside [0,1] as clear air.
float volumeHeight(float3 worldPos, float3 camera, VolumeParams p) {
    float2 dxz = worldPos.xz - camera.xz;
    float drop = dot(dxz, dxz) / (2.0 * VOLUME_PLANET_RADIUS);
    return (worldPos.y + drop - p.bottom) / p.thickness;
}

// x = shape density (no erosion), y = eroded density. h is the height fraction in the deck. `detail`
// adds the Worley erosion (camera rays only); the shape field alone is what the ground shadow and the
// light march read.
float2 volumeDensity(float3 worldPos, float h, bool detail, VolumeParams p) {
    if (h <= 0.0 || h >= 1.0) return float2(0.0, 0.0);

    // The host's accumulated wind displacement and the tower lean rotated to the same wind. The
    // displacement is integrated on the CPU, so changing the speed slider moves no cloud: it only
    // changes how fast the field keeps travelling.
    float3 wind = float3(p.deckDrift, 0.0);
    float3 q = (worldPos + wind) * p.scale + float3(p.lean.x, 0.0, p.lean.y) * h;

    // The evolution scroll rides the volumes' height axis: a translating field never changes shape,
    // but cutting the same horizontal slice from a different height does. Shape and detail share the
    // scroll in tile units, so their features morph on the same timescale.
    float4 n = itrpVolumeShapeNoise.SampleLevel(
            q * p.baseScale + float3(p.anchorShape.x, p.evolve, p.anchorShape.y), 0.0);
    // Perlin-Worley: the billowy Perlin carved by a .4/.4/.2 Worley fBm.
    float cells = dot(n.gba, float3(0.4, 0.4, 0.2));
    float shape = volumeRemap01(n.r, cells - 1.0, 1.0);

    // Vertical shape: a hump that peaks low in the deck, a long taper to the top, and a base squared
    // by rain.
    float top1 = 1.0 - h; top1 = 1.0 - (top1 - 1.0) * (top1 - 1.0);
    float lower = saturate(1.15 - h * 1.43); lower = lower * lower * (3.0 - 2.0 * lower);
    shape *= top1 * 0.5 + lower * 0.5;
    shape *= sqrt(saturate(h * 2.5)) * 0.2 + 0.8;
    float rb = saturate(h * 3.0); rb = 1.0 - (rb - 1.0) * (rb - 1.0);
    shape *= lerp(1.0, rb, p.rain);

    // Low-frequency coverage map: where it is high, the threshold drops and more of the shape
    // survives. The map is the same volume read at a very coarse scale, so the deck needs no weather
    // asset of its own.
    float map = itrpVolumeShapeNoise.SampleLevel(q * float3(8.5e-5, 1e-5, 8.5e-5) + p.coverageOffset
            + float3(p.anchorMap, 0.0), 0.0).r;
    float threshold = volumeRemap01(1.0 - map, p.coverage * 0.2, max(p.coverage, 1e-3));
    float d = volumeRemap01(shape, threshold, 1.0);
    // Denser tops, soft bottoms.
    float upper = saturate(h * 1.8 - 0.8); upper = upper * upper * (3.0 - 2.0 * upper);
    float base = saturate(h * 1.8); base = 1.0 - (base - 1.0) * (base - 1.0);
    d *= (upper * 2.0 + 1.0) * base;
    d = saturate(d);

    // Detail erosion: the inverted Worley fBm is the threshold the shape must clear, so it eats into
    // cloud edges and leaves the cores. The dial scales that threshold, so zero leaves the shape
    // untouched and higher settings carve toward a dissolved deck. Its own anchor keeps the erosion
    // pattern world-anchored across a rebase.
    float eroded = d;
    if (detail && d > 1e-4) {
        float3 dq = q * p.detailScale + wind * p.scale * p.detailScale * 6.0
                + float3(p.anchorDetail.x, p.evolve, p.anchorDetail.y);
        float3 dn = itrpVolumeDetailNoise.SampleLevel(dq, 0.0).rgb;
        float wisps = 1.0 - dot(dn, float3(0.625, 0.25, 0.125));
        float erosion = wisps * (0.21 - 0.11 * p.rain) * p.detailStrength;
        eroded = volumeRemap01(d, erosion, 1.0);
    }
    return float2(d, eroded);
}
#endif // CAUSTICA_FLAT_CLOUD_PATH

float volumeHash(float3 p) {
    float3 p3 = frac(p * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return frac((p3.x + p3.y) * p3.z);
}

#ifndef CAUSTICA_FLAT_CLOUD_PATH
// Ray against the deck shell: returns [t0, t1] (t1 < t0 = miss), camera at absolute height camY.
float2 volumeSpan(float camY, float3 dir, VolumeParams p) {
    float r0 = VOLUME_PLANET_RADIUS + camY;
    float rb = VOLUME_PLANET_RADIUS + p.bottom;
    float rt = rb + p.thickness;
    float b = r0 * dir.y;
    float discT = b * b - (r0 * r0 - rt * rt);
    if (discT < 0.0) return float2(1.0, 0.0);
    float tTopFar = -b + sqrt(discT);
    float tTopNear = -b - sqrt(discT);
    float discB = b * b - (r0 * r0 - rb * rb);
    if (camY < p.bottom) {
        if (discB < 0.0) return float2(1.0, 0.0);
        float tBase = -b + sqrt(discB);
        return float2(max(tBase, 0.0), tTopFar);
    }
    if (camY > p.bottom + p.thickness) {
        if (tTopNear < 0.0) return float2(1.0, 0.0);
        float tEnd = discB >= 0.0 ? -b - sqrt(discB) : tTopFar;
        return float2(tTopNear, tEnd);
    }
    float tEnd = (discB >= 0.0 && dir.y < 0.0) ? -b - sqrt(discB) : tTopFar;
    return float2(0.0, min(tEnd, p.maxMarch));
}

// Sun visibility through the deck from a point inside it, plus the multiple-scattering octaves. A
// handful of taps along the light, each step 1.6x the last, accumulating the density the light has to
// cross; the first two taps take the eroded field, the rest the shape alone.
float volumeSunScatter(float3 pos, float3 camera, float3 light, float cosTheta, float d, float h,
                       VolumeParams p, bool detail) {
    float optical = 0.0;
    float stepLen = 0.06 * p.thickness;
    float3 s = pos;
    int taps = detail ? 5 : 3;
    for (int i = 0; i < taps; i++) {
        float3 q = s + light * stepLen * 0.5;
        optical += volumeDensity(q, volumeHeight(q, camera, p), detail && i < 2, p).y * stepLen;
        s += light * stepLen;
        stepLen *= 1.6;
    }
    float tau = optical * VOLUME_LIGHT_EXTINCTION;
    // Deep in-cloud light: sunlight that has scattered many times decays far slower than single
    // scatter, which keeps thick cumulus and overcast bases grey-white instead of black.
    float deep = 0.35 / (1.0 + 0.03 * tau * 10.0);
    // Multiple scattering: each octave sees less extinction and a broader phase lobe (Wrenninge-style).
    float scatter = 0.0, a = 1.0, b = 1.0, c = 1.0;
    for (int o = 0; o < 3; o++) {
        float phase = lerp(itrpPhase(-0.25 * c, cosTheta), itrpPhase(0.75 * c, cosTheta), 0.65);
        scatter += b * exp(-tau * a) * phase;
        a *= 0.35; b *= 0.55; c *= 0.5;
    }
    scatter += deep;
    // Powder: the sunlit rims of thick puffs read darker than their cores, like real cumulus edges.
    float powder = 1.0 - exp(-d * 12.0);
    scatter *= lerp(1.0, powder * 1.6, 0.5);
    // Bases sit in their own shadow; tops catch more light.
    return scatter * lerp(0.35, 1.0, smoothstep(0.0, 0.7, h)) * (1.0 - 0.6 * p.rain);
}

// Composites the deck over `background`. Camera rays march with detail erosion and a full light
// march; secondary rays take the cheap height estimate and no light march, since the reconstruction
// averages them. `scale` is the reference-unit bridge (itrpCloudUnitScale).
//
// `skyLow` / `skyHigh` are the two halves of this frame's own sky — irradiance on a downward- and an
// upward-facing surface, divided by pi so they are mean radiances, and divided by `scale` so they come
// out in the reference units the rest of this function works in. They are what lights the deck: a
// sample low in it sees the hemisphere below and a sample at the top sees the one above, so at dusk the
// bases take the warm horizon glow while the tops keep the cold zenith. A single zenith sample cannot
// express that split, and the reference atmosphere it used to come from dies below the horizon.
public float3 itrpVolumeClouds(float3 background, float3 dir, float3 light, float3 sunBeam,
                               float3 skyLow, float3 skyHigh,
                               float3 camera, bool cameraRay, VolumeParams p, float scale,
                               out float3 radiance, out float transmittance, out float rawTransmittance) {
    radiance = float3(0.0, 0.0, 0.0);
    transmittance = 1.0;
    rawTransmittance = 1.0;
    float2 span = volumeSpan(camera.y, dir, p);
    if (span.y <= span.x) return background;
    // The march distance is a frame-cost dial: a ray that would cross more deck than this stops there
    // and takes the aerial fade at its own end instead of paying the rest of the traversal.
    span.y = min(span.y, span.x + p.maxMarch);

    // Step budget: the deck is sampled this many times across the span, fewer near the zenith where a
    // steep ray already resolves the deck's height finely. Bounce rays are averaged by the
    // reconstruction, so they take their own budget.
    float vertical = sqrt(abs(dir.y));
    int steps = cameraRay
            ? clamp(int(floor(lerp(20.0, 12.0, saturate(vertical * 1.4 - 0.4)) * p.quality)), 8, 64)
            : p.bounceSteps;
    float rayLength = span.y - span.x;
    float dt = rayLength / float(steps);
    float jitter = volumeHash(dir * 4099.0 + p.time * 13.7);
    float cosTheta = dot(dir, light);
    // Optical depth per step scales with the deck THICKNESS, not with the distance the ray travels in
    // it: a near-horizontal ray crosses tens of thousands of blocks of deck, and per-block extinction
    // stacked that into a solid wall that hid the whole sky at the horizon. Clouds then read the same
    // at any angle, and the step count only decides how finely the field is resolved.
    float extinction = VOLUME_VIEW_EXTINCTION * p.density * p.thickness / float(steps);
    float sunGain = 1.2 * p.sunlight;
    float skyGain = 0.9 * p.skylight;

    float3 accum = float3(0.0);
    float T = 1.0;
    float weightedT = 0.0;
    float weightSum = 0.0;
    // Clear air is crossed in emptyStep-long strides and a sample inside the deck costs a full dt; the
    // iteration cap leaves room for a ray that alternates between the two.
    float travelled = jitter * dt;
    for (int i = 0; i < steps + 32; i++) {
        if (travelled >= rayLength) break;
        float3 pos = camera + dir * (span.x + travelled);
        float h = volumeHeight(pos, camera, p);
        float2 d = volumeDensity(pos, h, cameraRay, p);
        if (d.y <= 1e-4) {
            travelled += dt * p.emptyStep;
            continue;
        }
        float sigma = d.y * extinction;
        float stepT = exp(-sigma);
        // The light march only runs where this step visibly contributes: a step adding under 0.1% of
        // the pixel, or one behind 95% opacity (all later steps together add under 5%), takes the
        // cheap estimate.
        float sun = cameraRay && T > 0.05 && T * (1.0 - stepT) > 0.001
                ? volumeSunScatter(pos, camera, light, cosTheta, d.y, h, p, true)
                : lerp(0.35, 1.0, h) * 0.6 * (1.0 - 0.6 * p.rain);
        // A sample low in the deck is lit by the sky below it and one at the top by the sky above, so
        // the deck reads warm at its base and cold at its crown whenever those two differ — which is
        // exactly what a sunset does, and what no single zenith sample could show. The colour is
        // pulled a little toward its own luma because a body's shaded side is lit as much by light the
        // cloud already scattered as by the sky, and an ambient that keeps the dome's full chroma
        // turns an overcast deck sky-blue.
        float3 ambientColor = lerp(skyLow, skyHigh, saturate(h));
        ambientColor = ambientColor * 0.45 + luminance(ambientColor) * 0.55;
        float ambient = 1.0 - 0.5 * d.x;
        float3 lit = sunBeam * (sun * sunGain) + ambientColor * (ambient * skyGain);
        accum += T * (1.0 - stepT) * lit;
        weightedT += (span.x + travelled) * T * (1.0 - stepT);
        weightSum += T * (1.0 - stepT);
        T *= stepT;
        if (T < 0.003) break;
        travelled += dt;
    }
    if (weightSum <= 0.0) return background;
    // Aerial fade: far clouds melt into the sky behind them instead of ending in a hard wall at the
    // march's own cutoff.
    float hitDistance = weightedT / weightSum;
    float fade = exp2(-hitDistance * VOLUME_DECK_AERIAL_FADE);
    transmittance = lerp(1.0, T, fade);
    rawTransmittance = T;
    radiance = accum * fade * scale;
    return background * transmittance + radiance;
}
#endif // CAUSTICA_FLAT_CLOUD_PATH

// ---- Vanilla cloud layer -------------------------------------------------------------------------
//
// Vanilla's clouds are boxes: a 12-block cell is either empty or a 4-block-high cuboid, shaded per
// face like a block, with hard edges. This section traces exactly that. The ray crosses the layer's
// 4-block slab, then walks the cell grid until it meets a full cell; the face that was crossed picks
// the shade. There is no medium, no step budget and no light march: a typical ray tests one or two
// cells, and a ray that meets nothing leaves the slab and is sky.
//
// The field is the same Perlin-Worley volume the deck is cut from, and the same coarse weather slice
// picks its gaps, so the two modes never disagree about the day's weather. What changes is only how
// the field is read: one sample per cell, thresholded, instead of a march through its column.

// Vanilla's cell is 12 blocks square and 4 blocks tall, and the layer stands at vanilla's own height:
// the flat mode is that layer, so it does not follow the deck's altitude dial.
static const float FLAT_CELL = 12.0;
static const float FLAT_BOX = 4.0;
static const float FLAT_BASE = 192.0;
// Vanilla's block-face shading, the same ordering a cube gets, held close to one: vanilla draws its
// clouds unlit, so a face only has to be darker enough to read the box, not dark enough to shade it.
static const float FLAT_SHADE_UP = 1.0;
static const float FLAT_SHADE_NS = 0.94;
static const float FLAT_SHADE_EW = 0.88;
static const float FLAT_SHADE_DOWN = 0.86;
// Cells one ray may walk. A ray's path inside the 4-block slab is only 4/|dir.y| blocks long, so this
// binds only within a degree of the horizon, where the fade has already taken the layer into the sky.
static const int FLAT_MAX_CELLS = 48;
// How far the layer is drawn before it melts into the sky, in blocks. The deck's reach is a frame-cost
// dial because every step of it is paid; crossing one slab costs nothing, so this stays fixed.
static const float FLAT_REACH = 12000.0;
// How fast the layer melts into the sky behind it, per block of path length.
static const float FLAT_AERIAL_FADE = 2.2e-4;

// Coverage of one cell, 0..1. The ramp is narrow: a cell is either there or not, unless its shape
// lands on the threshold, which is what gives the hard cell edges vanilla draws.
//
// `centre` is the cell's REBASED-world XZ centre. The flat layer's accumulated wind displacement is
// folded into the sample here rather than into the cell position: the grid slides with the wind (see
// itrpFlatClouds), so a box keeps its identity while it travels. Its slice through the shape volume
// is scrolled by the evolution clock, which is what turns the travel into a change of shape rather
// than a rigid move.
float flatCellDensity(float2 centre, VolumeParams p) {
    float2 drift = (centre + p.flatDrift) * p.scale;
    float4 shapeNoise = itrpVolumeShapeNoise.SampleLevel(
            float3(drift * p.baseScale + p.anchorShape, 0.37 + p.evolve), 0.0);
    float worleyFbm = dot(shapeNoise.gba, float3(0.625, 0.25, 0.125));
    float shape = volumeRemap01(shapeNoise.r, worleyFbm - 1.0, 1.0);

    // The regional slice that carries the deck's weather: one field decides where both layers have
    // gaps, so a weather system cannot be a tower in one mode and a hole in the other.
    float3 weather = itrpVolumeShapeNoise.SampleLevel(
            float3(drift * 8.5e-5 + p.coverageOffset + p.anchorMap, 0.5), 0.0).rgb;
    float regional = saturate(0.5 + (weather.r - 0.69) * 2.6);
    // The field's values sit around 0.77 with a spread near 0.09, so it is stretched to a rank-like
    // 0..1 first. Coverage then reads as the fraction of cells that clear it — what the dial says —
    // instead of as an offset into a field that never fills its range.
    float rank = saturate((shape - 0.55) * 2.4);
    float threshold = 1.0 - saturate(p.coverage * lerp(0.85, 1.10, regional));
    return smoothstep(threshold - 0.02, threshold + 0.02, rank);
}

// The layer's ground shadow: the cell the sun leg crosses, read from the same field the visible layer
// draws. A box blocks its own column outright, so the shadow is that cell's coverage and nothing else.
public float itrpFlatShadow(float3 worldPos, float3 light, VolumeParams p) {
    if (light.y <= 0.001) return 1.0;
    float t = (FLAT_BASE - worldPos.y) / light.y;
    if (t <= 0.0) return 1.0;
    float3 q = worldPos + light * t;
    float2 centre = (floor((q.xz + p.flatFrac) / FLAT_CELL) + 0.5) * FLAT_CELL - p.flatFrac;
    return lerp(1.0, 0.12, flatCellDensity(centre, p));
}

// Composites the layer over `background`. `camera` is in air space (its Y is absolute, see
// itrpAirSpace), and its light is the dome's average, which the fog section below owns.
public float3 itrpFlatClouds(float3 background, float3 dir, SkyState state, CelestialLight light,
                             float3 camera, VolumeParams p) {
    // The slab the boxes stand in, in absolute height.
    float baseY = FLAT_BASE;
    float topY = baseY + FLAT_BOX;
    if (abs(dir.y) < 1.0e-4) return background;
    bool fromBelow = dir.y > 0.0;
    // A ray looking up meets the slab's underside, one looking down its top; both cross it between the
    // same two heights. An eye already inside the slab starts at its own position instead of a face.
    float tStart = ((fromBelow ? baseY : topY) - camera.y) / dir.y;
    if (tStart <= 0.0) tStart = 0.0;
    float tExit = ((fromBelow ? topY : baseY) - camera.y) / dir.y;
    if (tExit <= tStart) return background;

    // Cell walk in XZ: the slab is infinite, so only the horizontal grid needs stepping. `cross` is the
    // ray parameter at which the walk leaves the current cell along each axis, `stride` the constant
    // between two crossings of the same axis. Both are absolute t, like `tStart` and `tExit`, so the
    // slab's far face ends the walk. An axis the ray does not move along never advances.
    //
    // The grid is the world grid slid by the layer's accumulated wind displacement: flatFrac is that
    // offset's phase within one cell, so a boundary sits at `k * FLAT_CELL - flatFrac` in world XZ. The
    // walk runs in the phase-shifted frame where those boundaries are plain multiples of the cell.
    float3 entry = camera + dir * tStart;
    float2 entryShifted = entry.xz + p.flatFrac;
    int2 cell = int2(floor(entryShifted / FLAT_CELL));
    int2 stepAxis = int2(sign(dir.xz));
    int2 nextCell = cell + int2(stepAxis.x > 0 ? 1 : 0, stepAxis.y > 0 ? 1 : 0);
    float2 cross = float2(
            dir.x == 0.0 ? 1.0e30 : tStart + (float(nextCell.x) * FLAT_CELL - entryShifted.x) / dir.x,
            dir.z == 0.0 ? 1.0e30 : tStart + (float(nextCell.y) * FLAT_CELL - entryShifted.y) / dir.z);
    float2 stride = float2(
            dir.x == 0.0 ? 1.0e30 : FLAT_CELL / abs(dir.x),
            dir.z == 0.0 ? 1.0e30 : FLAT_CELL / abs(dir.z));

    bool hit = false;
    bool crossedX = false;
    float tCell = tStart;
    float hitT = tStart;
    float coverage = 0.0;
    float shade = FLAT_SHADE_UP;
    for (int i = 0; i < FLAT_MAX_CELLS; i++) {
        float2 centre = (float2(cell) + 0.5) * FLAT_CELL - p.flatFrac;
        coverage = flatCellDensity(centre, p);
        if (coverage > 0.05) {
            hit = true;
            hitT = tCell;
            // The first cell is met through the slab's own face; every later one through a side, and
            // which side is the axis whose boundary the ray just crossed.
            shade = i == 0 ? (fromBelow ? FLAT_SHADE_DOWN : FLAT_SHADE_UP)
                    : (crossedX ? FLAT_SHADE_EW : FLAT_SHADE_NS);
            break;
        }
        bool alongX = cross.x < cross.y;
        crossedX = alongX;
        if (alongX) {
            tCell = cross.x;
            cell.x += stepAxis.x;
            cross.x += stride.x;
        } else {
            tCell = cross.y;
            cell.y += stepAxis.y;
            cross.y += stride.y;
        }
        if (tCell >= tExit) break;
    }
    if (!hit) return background;

    // Lit as a matte body under this sky: the dome's average is the light, the sun adds a flat lift,
    // and vanilla's own face multipliers do the rest. The dome gain sits above one because a white
    // body under a blue dome is brighter than the dome, and painting it at the dome's own level is
    // what makes a traced cloud read as grey fog instead.
    float3 sky = itrpFlatAmbient(state) * 1.9;
    float3 sun = light.illuminance * (INV_PI * saturate(light.dir.y) * 0.30);
    float3 colour = (sky + sun) * (shade * float3(1.0, 1.0, 1.01));
    // Melt into the sky at the reach instead of ending on a straight edge.
    float fade = exp2(-hitT * FLAT_AERIAL_FADE)
            * (1.0 - smoothstep(0.75 * FLAT_REACH, FLAT_REACH, hitT));
    return lerp(background, colour, coverage * fade);
}

// ---- Ground shadow from the cloud ---- ---------------------------------------------------------
//
// The deck reads two shape samples along the light through the SAME field its march walks, so a lit
// floor and the clouds above it agree without a screen-space pass or an extra geometry ray. No erosion
// (soft penumbrae), and every NEE site reads it, the fog band's and the air's sun legs included.
#ifndef CAUSTICA_FLAT_CLOUD_PATH
public float itrpVolumeShadow(WorldPush w, float3 worldPos, float3 camera, float3 light) {
    VolumeParams p = itrpVolumeParams(w);
    if (light.y <= 0.001) return 1.0;
    float d = 0.0;
    for (int i = 0; i < 2; i++) {
        float y = p.bottom + p.thickness * (0.25 + 0.25 * float(i));
        float t = (y - worldPos.y) / light.y;
        if (t <= 0.0) continue;
        float3 q = worldPos + light * t;
        d = max(d, volumeDensity(q, volumeHeight(q, camera, p), false, p).y);
    }
    return lerp(0.06, 1.0, exp2(-d * 20.0 * max(p.density, 0.05)));
}
#endif // CAUSTICA_FLAT_CLOUD_PATH

// Density at the midpoint of the ray's slab crossing, for the volume debug view. The flat layer has
// no slab to walk, so it reports the coverage of the cell the ray crosses instead: the same lane,
// read from the layer the frame actually draws.
public float itrpVolumeDensityAt(WorldPush w, float3 rayOrigin, float3 dir) {
    VolumeParams p = itrpVolumeParams(w);
    float3 air = itrpAirSpace(w, rayOrigin);
#ifndef CAUSTICA_FLAT_CLOUD_PATH
    if (itrpCloudMode(w) != WORLD_CLOUD_MODE_FLAT) {
        float2 span = volumeSpan(air.y, dir, p);
        if (span.y <= span.x) return 0.0;
        float3 q = air + dir * (0.5 * (span.x + span.y));
        return volumeDensity(q, volumeHeight(q, air, p), true, p).y;
    }
#endif
    if (abs(dir.y) < 1.0e-4) return 0.0;
    float t = (p.bottom - air.y) / dir.y;
    if (t <= 0.0) return 0.0;
    float3 q = air + dir * t;
    float2 centre = (floor((q.xz + p.flatFrac) / FLAT_CELL) + 0.5) * FLAT_CELL - p.flatFrac;
    return flatCellDensity(centre, p);
}

// Entry point for NEE: the receiver is in rebased world space, the layer lives in absolute height.
public float itrpCloudShadow(WorldPush w, float3 receiver, float3 light) {
#ifdef CAUSTICA_FLAT_CLOUD_PATH
    // This record draws the flat layer only, so the deck's shadow field is not compiled into it.
    if (light.y <= 0.001) return 1.0;
    return itrpFlatShadow(itrpAirSpace(w, receiver), light, itrpVolumeParams(w));
#else
    uint mode = itrpCloudMode(w);
    if (mode == WORLD_CLOUD_MODE_OFF || light.y <= 0.001) return 1.0;
    float3 air = itrpAirSpace(w, receiver);
    return mode == WORLD_CLOUD_MODE_FLAT
            ? itrpFlatShadow(air, light, itrpVolumeParams(w))
            : itrpVolumeShadow(w, air, w.cloudWorld.xyz, light);
#endif
}

// ---- Air fog ---------------------------------------------------------------------------------
//
// Two layers, both camera-line-of-sight only and both gated by the camera's own sky access so a
// cave stays clear:
//   * a uniform height fog whose single scatter point is drawn from a truncated exponential
//     (variance-free for homogeneous transmittance, and cheap: one light probe per segment),
//   * a patchy band of drifting wisps between two heights ("sea of clouds"): exponentially spaced
//     steps whose density is thresholded out of value noise, lit by the sky ambient and a
//     forward-scattering sun lobe with its own self-shadow.

float fogLatticeHash(float3 c) {
    c = frac(c * float3(0.1031, 0.1030, 0.0973));
    c += dot(c, c.yxz + 33.33);
    return frac((c.x + c.y) * c.z);
}
float fogValueNoise(float3 p) {
    float3 i = floor(p), f = p - i;
    f = f * f * (3.0 - 2.0 * f);
    float a = lerp(fogLatticeHash(i), fogLatticeHash(i + float3(1, 0, 0)), f.x);
    float b = lerp(fogLatticeHash(i + float3(0, 1, 0)), fogLatticeHash(i + float3(1, 1, 0)), f.x);
    float c = lerp(fogLatticeHash(i + float3(0, 0, 1)), fogLatticeHash(i + float3(1, 0, 1)), f.x);
    float d = lerp(fogLatticeHash(i + float3(0, 1, 1)), fogLatticeHash(i + float3(1, 1, 1)), f.x);
    return lerp(lerp(a, b, f.y), lerp(c, d, f.y), f.z);
}

// Average sky light for fog in-scatter: horizon ring plus zenith, from this frame's sky LUT so the
// fog melts into the sky behind it instead of reading a different, warmer dome.
// The dome the flat layer is lit by, in two taps instead of the fog's five. The fog averages the whole
// horizon ring because every segment of a long march re-reads it; a flat sheet is shaded once per ray
// that meets a cell, so it takes the pair that carries the colour: overhead, and the horizon on the
// sun's side, where a low sun puts the light a cloud actually catches.
float3 itrpFlatAmbient(SkyState state) {
    float3 up = skyDome(skyViewLut, float3(0.0, 1.0, 0.0), state);
    float2 side = state.sunDir.xz;
    float reach = length(side);
    side = reach > 1.0e-4 ? side / reach : float2(1.0, 0.0);
    float3 low = skyDome(skyViewLut, float3(side.x * 0.96, 0.28, side.y * 0.96), state);
    return max(up * 0.55 + low * 0.45, float3(0.0));
}

float3 itrpFogAmbientSky(SkyState state, float rain) {
    float3 sky = float3(0.0);
    for (uint i = 0u; i < 4u; i++) {
        float a = float(i) * 1.5707963 + 0.39;
        float3 d = normalize(float3(cos(a), 0.2, sin(a)));
        sky += skyDome(skyViewLut, d, state) * 0.125;
    }
    sky += skyDome(skyViewLut, float3(0.0, 1.0, 0.0), state) * 0.5;
    return max(sky, float3(0.0));
}

// The sky's contribution to a fog segment: the horizon average, so distant terrain fades toward the
// sky instead of turning dark grey. The sun's own in-scatter stays in itrpTransportMedium. The ring's
// sample count is a frame-cost dial (volumeCost.z): the taps are spread over the full turn and weighted
// by 1/count, so fewer of them keep the average's brightness and only coarsen its colour.
float3 itrpFogHaze(SkyState state, float3 rd) {
    float cameraSky = saturate(worldPush.fogGate.x);
    int samples = clamp(int(worldPush.volumeCost.z), 2, 16);
    float turn = 6.2831853 / float(samples);
    float3 haze = float3(0.0);
    for (int i = 0; i < samples; i++) {
        float a = float(i) * turn;
        haze += skyDome(skyViewLut, normalize(float3(cos(a), 0.12, sin(a))), state);
    }
    return max(haze * (1.0 / float(samples)), float3(0.0))
            * (cameraSky * cameraSky * cameraSky * worldPush.fogControl.z);
}

// One point-light sample of air single scattering. Bounded visual approximation, not a multiple-
// scattering integrator: the sun dominates and the ambient arrives through (1 - T) in the caller.
float3 itrpAirLighting(float3 position, float3 viewRay, float g, inout uint seed) {
    float3 lightDir = celestialLight.dir;
    float phase = hg(dot(viewRay, lightDir), g);
    float3 radiance = celestialLight.illuminance * phase;
    // The cloud deck's own shadow, so a sun leg under overcast loses its beam with everything else.
    if (!itrpCloudShadowOff(worldPush)) {
        radiance *= itrpCloudShadow(worldPush, position, lightDir);
    }
    return radiance;
}

// The uniform height fog over one segment. `distance` is the stretch that scatters; sky rays pass 0
// and take only the fog layer below. Transmittance multiplies the caller's throughput.
public void itrpTransportMedium(float3 ro, float3 rd, float distance, inout float3 throughput,
                                inout float3 radiance, inout uint seed) {
    if (distance <= 0.0 || worldPush.fogGate.y <= 0.0) return;
    float cameraSky = saturate(worldPush.fogGate.x);
    if (cameraSky <= 0.001) return;
    float rain = saturate(worldPush.cloudWorld.w);
    float3 air = itrpAirSpace(worldPush, ro);
    float absoluteY = air.y + rd.y * distance * 0.5;
    float height = exp(-max(absoluteY - worldPush.fogGate.w, 0.0) / max(worldPush.fogControl.x, 1.0));
    float sigma = worldPush.fogGate.y * (0.0006 + 0.002 * rain * worldPush.fogControl.y)
            * (0.25 + 0.75 * height) * cameraSky;
    if (sigma <= 0.0) return;
    float3 extinction = float3(sigma, sigma, sigma);
    float3 transmit = exp(-extinction * distance);
    // Truncated exponential distance sampling cancels homogeneous transmittance variance. Thin
    // segments use a uniform proposal with its own exact PDF, avoiding cancellation near zero.
    float rate = sigma;
    float u = rndf(seed), t = u * distance, pdf = 1.0 / distance;
    if (rate * distance >= 0.001) {
        float norm = 1.0 - exp(-rate * distance);
        t = -log(max(1.0 - u * norm, 1e-20)) / rate;
        pdf = rate * exp(-rate * t) / norm;
    }
    float3 source = itrpAirLighting(itrpAirSpace(worldPush, ro + rd * t), rd, 0.65, seed);
    // Sunlit-fog slider shapes the sun term only; the clamp keeps one randomly placed point from
    // reading as a white dot in rain, where the air is four times thicker.
    source *= worldPush.fogControl.w;
    float amount = luminance(source);
    float limit = luminance(celestialLight.illuminance) * 0.015 * max(worldPush.fogControl.w, 1.0e-3);
    if (amount > limit) source *= limit / amount;
    float3 mediumLight = exp(-extinction * t) * source * (sigma / max(pdf, 1.0e-20));
    radiance += throughput * mediumLight;
    radiance += throughput * (1.0 - transmit) * itrpFogHaze(skyState(worldPush), rd);
    throughput *= transmit;
}

// Transmittance of the uniform fog alone, without drawing a scatter point or tracing a light probe.
// This is what a resample of an already-integrated segment needs: its in-scatter is in the prefix,
// its throughput is not.
public float3 itrpFogTransmittance(float3 ro, float3 rd, float distance) {
    if (distance <= 0.0 || worldPush.fogGate.y <= 0.0) return float3(1.0);
    float cameraSky = saturate(worldPush.fogGate.x);
    if (cameraSky <= 0.001) return float3(1.0);
    float rain = saturate(worldPush.cloudWorld.w);
    float absoluteY = itrpAirSpace(worldPush, ro).y + rd.y * distance * 0.5;
    float height = exp(-max(absoluteY - worldPush.fogGate.w, 0.0) / max(worldPush.fogControl.x, 1.0));
    float sigma = worldPush.fogGate.y * (0.0006 + 0.002 * rain * worldPush.fogControl.y)
            * (0.25 + 0.75 * height) * cameraSky;
    return exp(-sigma * distance);
}

// The patchy band. Steps grow with distance (near wisps resolved, far band averaged), jittered per
// pixel. A segment ending inside the clear bubble around the player adds nothing and returns early.
public void itrpFogLayer(float3 roRebased, float3 rd, float distance, inout float3 throughput,
                         inout float3 radiance, inout uint seed) {
    // The no-march twin compiles the band's march out entirely, so a frame that selects that
    // record does not pay its registers. The uniform fog still applies — it is one sample, not a march —
    // so the record is a fog-only tier rather than a fog-free one.
#if !defined(CAUSTICA_NO_MARCH_PATH)
    float strength = worldPush.fogLayer0.w;
    if (strength <= 0.0 || distance <= 0.0) return;
    float cameraSky = saturate(worldPush.fogGate.x);
    float gate = cameraSky * cameraSky * cameraSky;
    if (gate <= 0.001) return;
    float3 ro = itrpAirSpace(worldPush, roRebased);
    float bottom = worldPush.fogLayer0.x, centre = worldPush.fogLayer0.y;
    float falloff = max(worldPush.fogLayer0.z, 1.0);
    float rate = 2.5 / falloff;
    float reach = 6.6 / rate;
    float lo = max(centre - reach, bottom - 8.0), hi = centre + reach;
    if (hi <= lo) return;
    float t0 = 0.0, t1 = min(distance, 6000.0);
    if (abs(rd.y) > 1e-5) {
        float ta = (lo - ro.y) / rd.y, tb = (hi - ro.y) / rd.y;
        t0 = max(t0, min(ta, tb));
        t1 = min(t1, max(ta, tb));
    } else if (ro.y < lo || ro.y > hi) return;
    // The profile is zero closer than 24 blocks along the ray (clear air around the player), so a
    // segment ending there adds nothing: skip its noise steps and the cloud-shadow lookup.
    if (t1 <= t0 || t1 <= 24.0) return;

    float rain = saturate(worldPush.cloudWorld.w * worldPush.cloudParams.y);
    float sigmaPeak = 0.01 * strength * gate
            * lerp(1.0, 1.0 + max(worldPush.fogControl.y, 0.0), rain);
    float coverage = clamp(worldPush.fogLayer1.x, 0.05, 1.0);
    float absorb = max(worldPush.fogLayer1.w, 0.0);
    float time = worldPush.waterParams.w * worldPush.cloudParams.x;
    float3 wind = float3(0.6, -0.05, -1.0) * (0.1 * time);

    SkyState state = skyState(worldPush);
    float3 sky = itrpFogAmbientSky(state, rain);
    float3 ambient = max(sky, float3(0.0)) * (0.3 * max(worldPush.fogLayer1.y, 0.0))
            + celestialLight.illuminance * (0.03 * 0.3 * max(worldPush.fogLayer1.y, 0.0) * (1.0 - 0.5 * rain));
    float cosT = dot(rd, celestialLight.dir);
    float phase = hg(cosT, 0.65) * 0.7 + 0.035 * 0.0795775;
    float3 sun = celestialLight.illuminance * (1.2 * max(worldPush.fogLayer1.z, 0.0) * phase);
    if (!itrpCloudShadowOff(worldPush)) {
        sun *= itrpCloudShadow(worldPush, ro + rd * (0.5 * (t0 + t1)), celestialLight.dir);
    }

    // The band's step budget is a frame-cost dial (volumeCost.w). The spacing below is normalized to the
    // count, so changing it moves how finely the band is resolved and not how thick it reads.
    int steps = clamp(int(worldPush.volumeCost.w), 2, 32);
    float jitter = rndf(seed);
    float span = t1 - t0;
    float3 T = float3(1.0);
    float prevT = 0.0;
    float invC = 1.0 / coverage;
    for (int i = 0; i < steps; i++) {
        float u = (float(i) + jitter) / float(steps);
        float tt = span * (exp2(u * 3.46) - 1.0) * 0.1; // 0..span along an exponential spacing
        float dt = tt - prevT;
        prevT = tt;
        float3 p = ro + rd * (t0 + tt);
        float profile = exp2(-abs(p.y - centre) * rate) * saturate((p.y - bottom) * 0.125 + 1.0);
        profile *= smoothstep(24.0, 112.0, t0 + tt);
        if (profile < 1e-3) continue;
        // Distribution matched to ITRP's noise texture (mean .654, std .109): uniform lattice noise
        // has mean .5 / std .185, which gave half the target average fog and lost the far haze.
        // Mostly broad banks (32-block cells) with a quarter of the 5-block wisps on top.
        float broad = fogValueNoise(p * float3(0.03125, 0.0833, 0.03125) + wind * 0.3);
        float n = 0.654 + ((0.75 * broad + 0.25 * fogValueNoise(p * float3(0.2, 0.05, 0.2) + wind)) - 0.5) * 0.5;
        float d = saturate(n * 1.2 * invC - (invC - 1.0));
        d *= d;
        d *= d * 1.2;
        // Thin even veil inside the band: blends a distant background into the haze.
        d += max(worldPush.fogGate.z, 0.0);
        float sigma = sigmaPeak * profile * d;
        if (sigma < 1e-7) continue;
        float stepT = exp(-sigma * dt);
        float3 source = ambient + sun * exp2(-sigma * absorb * 40.0);
        radiance += throughput * T * (1.0 - stepT) * source;
        T *= stepT;
    }
    throughput *= T;
#endif
}
