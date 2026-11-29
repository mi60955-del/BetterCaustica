// RTXDI (NVIDIA RTX Direct Illumination) application bridge: the half of the ReSTIR DI pipeline that
// only this renderer can supply — emitter records as area lights, the visible surface, shadow rays and
// the estimator's BRDF terms. The library half is vendored under third_party/RTXDI-Library and is
// included from this module and rtxdi.rgen.slang only, so no other raygen pays for its code.
//
// Two raygens run the four DI stages: rtxdi.rgen.slang does initial and temporal resampling and
// writes this frame's temporal reservoir; rtxdi_spatial.rgen.slang reads that buffer, resamples
// neighbouring pixels and shades the result. The split is required, not stylistic: spatial
// resampling reads its neighbours' output, which is only defined once the preceding dispatch has
// finished, so it cannot share a dispatch with the passes that produce that output.
//
// Two library configurations are disabled on purpose:
//   * RTXDI_ENABLE_PRESAMPLING 0 — the published light buffer holds this frame's emitters, so the
//     uniform selector over it is the whole sampling strategy; light presampling and ReGIR would need
//     their own preprocessing passes.
// Bias correction stays off. Its normalizer re-evaluates the reused sample's density on the surface the
// history came from, and this renderer has no previous G-buffer to describe that surface: the bridge
// reconstructs it from the current depth at the reprojected texel, so the corrected density is not the
// density the sample was actually drawn with and the estimate over-brightens (measured ~1.8x against the
// path tracer's own emitter RIS). The uncorrected merge matches the renderer's W = wSum / (M * phat)
// exactly, so the two estimators stay comparable.
#define RTXDI_ENABLE_PRESAMPLING 0
#define RTXDI_ALLOWED_BIAS_CORRECTION 0

import bindings;
import world_common;
import world_core;
import math;
import lighting;
import trace;

#include "Rtxdi/RtxdiParameters.h"
#include "Rtxdi/Utils/RandomSamplerState.hlsli"

// ---------------------------------------------------------------------------------------------
// Application types. The library only passes these to the callbacks below, so their contents are this
// renderer's business. The sample carries the emitter area and geometric normal because the estimator
// is expressed in area measure: contrib = brdf * le * G * area is the per-(light, uv) estimate of the
// integral, and the light's own pdf over uv is uniform.
// ---------------------------------------------------------------------------------------------

public struct RAB_LightInfo
{
    public float3 position;
    public float3 normal;
    public float3 radiance;
    public float3 halfU;
    public float3 halfV;
    public float area;
};

public struct RAB_LightSample
{
    public float3 position;
    public float3 normal;
    public float3 radiance;
    public float area;
    public float solidAnglePdf;
};

public struct RAB_Material
{
    public float3 diffuseAlbedo;
    public float3 specularF0;
    public float roughness;
};

public struct RAB_Surface
{
    public float3 worldPos;      // rebased world position (camOffset already added)
    public float3 normal;
    public float3 viewDir;       // surface -> camera
    public float3 pathDir;       // camera -> surface, the direction the path arrived along
    public float linearDepth;    // radial distance from the camera, the unit RTXDI compares depths in
    public RAB_Material material;
};

// The DI reservoir store is ordinary device memory addressed through the push constant, the same way
// every other per-pixel buffer in this renderer is reached. Three arrays rotate every frame: the
// temporal pass reads array N (last frame's shaded output) and writes N+1, the spatial pass reads
// N+1 and writes the shaded result to N+2, which becomes the next frame's history.
static DevicePtr<RTXDI_PackedDIReservoir> rtxdiReservoirs;
#define RTXDI_LIGHT_RESERVOIR_BUFFER rtxdiReservoirs

// Spatial resampling's neighbour table: 2D offsets inside the unit disc, in [-1,1]. The library reads
// it through this macro and scales the offsets by samplingRadius itself.
static DevicePtr<float2> rtxdiNeighborOffsets;
#define RTXDI_NEIGHBOR_OFFSETS_BUFFER rtxdiNeighborOffsets

#include "Rtxdi/DI/Reservoir.hlsli"
#include "Rtxdi/DI/ReservoirStorage.hlsli"
#include "Rtxdi/DI/InitialSampling.hlsli"
#include "Rtxdi/DI/TemporalResampling.hlsli"
#include "Rtxdi/DI/SpatialResampling.hlsli"

// RTXDI tiles the screen in 16x16 blocks padded to 256 elements, and indexes the buffer as
// arrayIndex * arrayPitch + block row + block column + in-block offset. RtComposite sizes the
// allocation with the same arithmetic; keep the two formulas in step.
RTXDI_ReservoirBufferParameters rtxdiReservoirParameters(uint2 size)
{
    RTXDI_ReservoirBufferParameters params = {};
    uint widthBlocks = (size.x + 15u) / 16u;
    uint heightBlocks = (size.y + 15u) / 16u;
    params.reservoirBlockRowPitch = widthBlocks * 256u;
    params.reservoirArrayPitch = params.reservoirBlockRowPitch * heightBlocks;
    return params;
}

// ---------------------------------------------------------------------------------------------
// Light records
// ---------------------------------------------------------------------------------------------

public RAB_LightInfo RAB_EmptyLightInfo()
{
    RAB_LightInfo light = {};
    return light;
}

// A stored reservoir's light index refers to the light buffer of the frame that stored it, so a
// previous-frame index has to go through the renderer's translation table, exactly as its own temporal
// reuse does. A negative result means the emitter is gone and the reservoir must be dropped.
public int RAB_TranslateLightIndex(uint lightIndex, bool currentToPrevious)
{
    if (currentToPrevious)
    {
        // Only the disabled bias correction asks for the inverse map, which this renderer does not
        // maintain; report "unknown" so that path would start from no light rather than a wrong one.
        return -1;
    }
    if (pc.lightBufAddr == 0ull || worldPush.lightCount == 0u)
    {
        return -1;
    }
    if (worldPush.lightTranslationValid != 0u)
    {
        if (lightIndex >= worldPush.lightTranslationCount)
        {
            return -1;
        }
        return ConstPtr<int>(pc.lightTranslationAddr)[lightIndex];
    }
    return lightIndex < worldPush.lightCount ? int(lightIndex) : -1;
}

public RAB_LightInfo RAB_LoadLightInfo(uint lightIndex, bool prevFrame)
{
    RAB_LightInfo info = RAB_EmptyLightInfo();
    uint index = lightIndex;
    if (prevFrame)
    {
        int translated = RAB_TranslateLightIndex(lightIndex, false);
        if (translated < 0)
        {
            return info;
        }
        index = uint(translated);
    }
    if (pc.lightBufAddr == 0ull || index >= worldPush.lightCount)
    {
        return info;
    }
    Light light = ConstPtr<Light>(pc.lightBufAddr)[index];
    info.position = light.pos + worldPush.lightRebase.xyz;
    info.radiance = lightRadiance(light);
    info.halfU = lightHalfU(light);
    info.halfV = lightHalfV(light);
    info.normal = lightGeometricNormal(light);
    info.area = lightArea(light);
    return info;
}

// The DI stages below never call these; the library's presampling and path-tracing headers reference
// them, so they have to exist for the include to type-check.
public uint RAB_LoadCompactLightInfo(uint compactLightIndex) { return 0u; }
public void RAB_StoreCompactLightInfo(uint compactLightIndex, uint packedLightInfo) {}
public float RAB_GetLightTargetPdfForVolume(RAB_LightInfo lightInfo, float3 position, float radius) { return 0.0; }

public float RAB_EvaluateLocalLightSourcePdf(uint lightIndex)
{
    return worldPush.lightCount > 0u ? 1.0 / float(worldPush.lightCount) : 0.0;
}

// No environment light is published to RTXDI: the sky is sampled by this renderer's sky code.
public float2 RAB_GetEnvironmentMapRandXYFromDir(float3 direction) { return float2(0.5, 0.5); }
public float RAB_EvaluateEnvironmentMapSamplingPdf(float3 direction) { return 0.0; }

// ---------------------------------------------------------------------------------------------
// Light samples
// ---------------------------------------------------------------------------------------------

public RAB_LightSample RAB_EmptyLightSample()
{
    RAB_LightSample sample = {};
    return sample;
}

public bool RAB_IsAnalyticLightSample(RAB_LightSample lightSample) { return false; }
public float RAB_LightSampleSolidAnglePdf(RAB_LightSample lightSample) { return lightSample.solidAnglePdf; }

public void RAB_GetLightDirDistance(RAB_Surface surface, RAB_LightSample lightSample,
                                    out float3 o_lightDir, out float o_lightDistance)
{
    float3 toLight = lightSample.position - surface.worldPos;
    o_lightDistance = length(toLight);
    o_lightDir = o_lightDistance > 0.0 ? toLight / o_lightDistance : surface.normal;
}

// The emitter is a parallelogram: halfU and halfV span half an edge each, so the library's [0,1]^2
// sample maps to st = uv * 2 - 1 around the centre (the same parametrization risInitial uses).
public RAB_LightSample RAB_SamplePolymorphicLight(RAB_LightInfo lightInfo, RAB_Surface surface, float2 uv)
{
    RAB_LightSample sample = RAB_EmptyLightSample();
    float2 st = uv * 2.0 - 1.0;
    sample.position = lightInfo.position + st.x * lightInfo.halfU + st.y * lightInfo.halfV;
    sample.normal = lightInfo.normal;
    sample.radiance = lightInfo.radiance;
    sample.area = lightInfo.area;
    sample.solidAnglePdf = 1.0;
    return sample;
}

// The target density RTXDI resamples towards is this renderer's own contribution estimate, so the
// reservoirs it builds are weighted in the same area measure as the hand-rolled ones: sourcePdf is
// uniform (1 / lightCount) and targetPdf is luminance(contrib).
public float RAB_GetLightSampleTargetPdfForSurface(RAB_LightSample lightSample, RAB_Surface surface)
{
    float phat = 0.0;
    evalSampleContrib(lightSample.position, lightSample.normal, lightSample.radiance, lightSample.area,
                      surface.worldPos, surface.normal, surface.viewDir, surface.pathDir,
                      surface.material.diffuseAlbedo, surface.material.specularF0,
                      surface.material.roughness, false, 0.0, phat);
    return phat;
}

// The published emitters are analytic records, not ray-traced geometry, so a BRDF sample can never
// resolve to a light index. The initial sampler is configured with zero BRDF samples and this returns
// false; it exists because the library text references it.
public bool RAB_TraceRayForLocalLight(float3 origin, float3 direction, float tMin, float tMax,
                                      out uint o_lightIndex, out float2 o_randXY)
{
    o_lightIndex = 0u;
    o_randXY = float2(0.5, 0.5);
    return false;
}

public float3 RAB_GetReflectedRadianceForSurface(RAB_LightSample lightSample, RAB_Surface surface)
{
    float ignored = 0.0;
    return evalSampleContrib(lightSample.position, lightSample.normal, lightSample.radiance, lightSample.area,
                             surface.worldPos, surface.normal, surface.viewDir, surface.pathDir,
                             surface.material.diffuseAlbedo, surface.material.specularF0,
                             surface.material.roughness, false, 0.0, ignored);
}

public float RAB_GetReflectedLuminanceForSurface(RAB_LightSample lightSample, RAB_Surface surface)
{
    return luminance(RAB_GetReflectedRadianceForSurface(lightSample, surface));
}

// ---------------------------------------------------------------------------------------------
// Visibility
// ---------------------------------------------------------------------------------------------

// The origin sits on the side the emitter is on, so a two-sided or back-lit emitter still gets a valid
// ray; the ray stops just short of the sample, matching the renderer's shadow-ray convention.
public bool RAB_GetConservativeVisibility(RAB_Surface surface, RAB_LightSample lightSample)
{
    float3 toLight = lightSample.position - surface.worldPos;
    float distance = length(toLight);
    if (distance <= SURF_BIAS)
    {
        return false;
    }
    float3 wi = toLight / distance;
    float side = dot(surface.normal, wi) >= 0.0 ? 1.0 : -1.0;
    float3 origin = surface.worldPos + side * surface.normal * SURF_BIAS;
    VisibilityResult shadow = visibility(origin, wi, max(distance - SURF_BIAS, SURF_BIAS) * 0.999);
    return any(shadow.transmittance > float3(0.0));
}

// Only the disabled bias correction calls this. The previous surface is reconstructed once from the
// current frame's guides (see RAB_GetGBufferSurface) and already carries the previous camera offset,
// so the visibility test is the same ray from the same world position.
public bool RAB_GetTemporalConservativeVisibility(RAB_Surface curSurface, RAB_Surface prevSurface,
                                                  RAB_LightSample lightSample)
{
    return RAB_GetConservativeVisibility(curSurface, lightSample);
}

// ---------------------------------------------------------------------------------------------
// Surfaces
// ---------------------------------------------------------------------------------------------

public RAB_Surface RAB_EmptySurface()
{
    RAB_Surface surface = {};
    return surface;
}

public bool RAB_IsSurfaceValid(RAB_Surface surface)
{
    return surface.linearDepth > 0.0 && dot(surface.normal, surface.normal) > 0.0;
}

public float3 RAB_GetSurfaceWorldPos(RAB_Surface surface) { return surface.worldPos; }
public float3 RAB_GetSurfaceNormal(RAB_Surface surface) { return surface.normal; }
public float RAB_GetSurfaceLinearDepth(RAB_Surface surface) { return surface.linearDepth; }
public RAB_Material RAB_GetMaterial(RAB_Surface surface) { return surface.material; }
public bool RAB_AreMaterialsSimilar(RAB_Material a, RAB_Material b) { return true; }

public float RAB_SurfaceEvaluateBrdfPdf(RAB_Surface surface, float3 dir) { return 0.0; }

bool RAB_SurfaceImportanceSampleBrdf(RAB_Surface surface, inout RTXDI_RandomSamplerState rng, out float3 dir)
{
    dir = surface.normal;
    return false;
}

public int2 RAB_ClampSamplePositionIntoView(int2 pixelPosition, bool prevFrame)
{
    uint2 size = {};
    gDepth.GetDimensions(size.x, size.y);
    return clamp(pixelPosition, int2(0, 0), int2(size) - 1);
}

// The renderer keeps no previous-frame G-buffer: guides are overwritten every frame. The previous
// view's depth and normal are therefore read from the current frame at the queried texel and
// unprojected through the previous camera matrices — the same one-frame approximation the renderer's
// own temporal reservoir reuse accepts. The resulting position is the previous camera's frame mapped
// into the current rebased world, which is what the depth and normal gates compare against.
public RAB_Surface RAB_GetGBufferSurface(int2 pixelPosition, bool prevFrame)
{
    RAB_Surface surface = RAB_EmptySurface();
    uint2 size = {};
    gDepth.GetDimensions(size.x, size.y);
    if (pixelPosition.x < 0 || pixelPosition.y < 0
        || uint(pixelPosition.x) >= size.x || uint(pixelPosition.y) >= size.y)
    {
        return surface;
    }
    float depth = gDepth[pixelPosition];
    if (!(depth > 0.0))
    {
        return surface;
    }
    float2 ndc = (float2(pixelPosition) + 0.5) / float2(size) * 2.0 - 1.0;
    float4x4 invViewProj = prevFrame ? worldPush.prevInvViewProj : worldPush.invViewProj;
    float4 homog = mul(invViewProj, float4(ndc, depth, 1.0));
    if (abs(homog.w) < 1.0e-9)
    {
        return surface;
    }
    float3 camRel = homog.xyz / homog.w;
    // prevInvViewProj yields previous-camera-relative positions and the previous camera sat at
    // camOffset - camDelta, so that offset maps them into the current rebased world.
    surface.worldPos = prevFrame ? camRel + worldPush.camOffset - worldPush.camDelta
                                 : camRel + worldPush.camOffset;
    surface.normal = gNormal[pixelPosition].xyz;
    surface.material.roughness = max(gNormal[pixelPosition].w, 1.0e-3);
    surface.material.diffuseAlbedo = gAlbedo[pixelPosition].rgb;
    surface.material.specularF0 = gSpecAlbedo[pixelPosition].rgb;
    // Radial depth keeps the current and previous surfaces in one unit for RTXDI's depth gate.
    surface.linearDepth = length(camRel);
    surface.viewDir = -normalize(camRel);
    surface.pathDir = normalize(camRel);
    return surface;
}

// ---------------------------------------------------------------------------------------------
// The inline DI pipeline
// ---------------------------------------------------------------------------------------------

// The visible surface the guides describe: pass A leaves depth plus a normal for every shaded opaque
// hit and nothing else, so that pair is the surface test. The depth is unprojected with the jittered
// NDC the primary ray used, which recovers the camera-relative position, and the rebased world
// position adds camOffset back because the light buffer stores rebased positions.
public bool rtxdiPrimarySurface(int2 pixel, out float3 hitPos, out float3 n, out float3 v, out float3 rd,
                                out float3 diffAlb, out float3 F0, out float rough)
{
    hitPos = float3(0.0);
    n = float3(0.0, 0.0, 1.0);
    v = float3(0.0, 0.0, 1.0);
    rd = float3(0.0, 0.0, -1.0);
    diffAlb = float3(0.0);
    F0 = float3(0.0);
    rough = 0.0;

    uint2 size = {};
    gDepth.GetDimensions(size.x, size.y);
    float2 fsize = float2(size);
    float depth = gDepth[pixel];
    float4 guideNormal = gNormal[pixel];
    if (!(depth > 0.0) || dot(guideNormal.xyz, guideNormal.xyz) < 0.5)
    {
        return false;
    }

    float2 jndc = ((float2(pixel) + 0.5) / fsize + worldPush.jitter / fsize) * 2.0 - 1.0;
    float4 surfaceH = mul(worldPush.invViewProj, float4(jndc, depth, 1.0));
    if (abs(surfaceH.w) < 1.0e-9)
    {
        return false;
    }
    float3 camRel = surfaceH.xyz / surfaceH.w;

    hitPos = camRel + worldPush.camOffset;
    n = normalize(guideNormal.xyz);
    v = -normalize(camRel);
    rd = -v;
    diffAlb = gAlbedo[pixel].rgb;
    F0 = gSpecAlbedo[pixel].rgb;
    rough = guideNormal.w;
    return true;
}

// Array rotation for the three-array store. The history array must be the one the previous frame's
// spatial pass shaded into, so with the spatial write at base+2 the history sits at base+1; the
// temporal output then takes the remaining slot. Both raygens derive this from the frame counter, so
// they agree without a second push-constant field.
public void rtxdiReservoirIndices(out uint historyIndex, out uint temporalIndex, out uint spatialIndex)
{
    uint base = pc.frameIndex % 3u;
    historyIndex = (base + 1u) % 3u;
    temporalIndex = base;
    spatialIndex = (base + 2u) % 3u;
}

// Initial sampling mixes the section light grid with the power-weighted global alias table, the same
// proposal the renderer's emitter RIS uses. RTXDI's own uniform selector would draw from the frame's
// entire published emitter list, where most records sit too far from this surface to contribute, so the
// few samples that survive would be scattered outliers rather than the light that actually reaches it.
RTXDI_DIReservoir rtxdiInitialReservoir(RAB_Surface surface, float3 diffAlb, float3 F0, float rough,
                                        inout uint seed, inout uint proposalSeed)
{
    RTXDI_DIReservoir state = RTXDI_EmptyDIReservoir();
    uint candidateCount = max(pc.rtxdiSamples, 1u);

    LightGridCell gridCell;
    int3 gridCellCoord;
    float3 gridLookup = surface.worldPos;
    if (pc.lightGridCellAddr != 0ull)
    {
        // Jitter the grid lookup across hard section boundaries; every cell proposal keeps full global
        // support, so conditioning on the jittered lookup stays unbiased.
        gridLookup += (float3(rndf(proposalSeed), rndf(proposalSeed), rndf(proposalSeed)) - 0.5)
                * worldPush.lightGridOrigin.w;
    }
    bool inGrid;
    bool hasGridCell = lightGridCellAt(gridLookup, gridCell, gridCellCoord, inGrid);

    // Deterministic stratification of the local/global mixture: a quarter of the candidates fall back to
    // the global alias table, which keeps full support when the grid cell proposes nothing.
    uint globalCandidateCount = hasGridCell
            ? max(1u, (candidateCount + 2u) / 4u) : candidateCount;
    uint localCandidateCount = candidateCount - globalCandidateCount;
    float localProbability = float(localCandidateCount) / float(candidateCount);

    for (uint c = 0u; c < candidateCount; c++)
    {
        uint globalsBefore = (c * globalCandidateCount) / candidateCount;
        uint globalsAfter = ((c + 1u) * globalCandidateCount) / candidateCount;
        bool useLocal = hasGridCell && globalsAfter == globalsBefore;
        uint lightIndex;
        selectLightGridLight(gridCell, useLocal, proposalSeed, lightIndex);

        Light light = ConstPtr<Light>(pc.lightBufAddr)[lightIndex];
        float s = rndf(seed) * 2.0 - 1.0;
        float t = rndf(seed) * 2.0 - 1.0;
        float3 sp = light.pos + worldPush.lightRebase.xyz
                + s * lightHalfU(light) + t * lightHalfV(light);
        float3 le = lightRadiance(light);
        float3 lightNormal = lightGeometricNormal(light);
        float area = lightArea(light);
        float phat;
        evalSampleContrib(sp, lightNormal, le, area, surface.worldPos, surface.normal, surface.viewDir,
                surface.pathDir, diffAlb, F0, rough, false, 0.0, phat);
        if (phat <= 0.0)
        {
            continue;
        }
        float sourcePdf = proposalPdf(light, le, gridCell, gridCellCoord, localProbability);
        // The reservoir stores the emitter-space uv in [0,1]^2; RAB_SamplePolymorphicLight maps it back
        // onto the same quad the candidate was drawn from.
        RTXDI_StreamSample(state, lightIndex, float2(s, t) * 0.5 + 0.5, rndf(seed), phat,
                           1.0 / max(sourcePdf, 1.0e-20));
    }
    // Same normalisation as the renderer's emitter RIS: targetPdf is phat, so the stored inverse pdf is
    // wSum / (targetPdf * candidates). The history length restarts at one because this is a fresh sample.
    RTXDI_FinalizeResampling(state, 1.0, float(candidateCount));
    state.M = 1.0;
    return state;
}

// Temporal resampling reuses the previous frame's shaded reservoir at the reprojected texel. The result
// is the reservoir the spatial pass combines across neighbouring pixels; it is stored, not shaded, so no
// visibility ray is traced here.
public void rtxdiTemporalPass(int2 pixel, float3 hitPos, float3 n, float3 v, float3 rd,
                              float3 diffAlb, float3 F0, float rough)
{
    if (pc.rtxdiReservoirAddr == 0ull || worldPush.lightCount == 0u || pc.lightBufAddr == 0ull)
    {
        return;
    }

    uint2 size = {};
    gDepth.GetDimensions(size.x, size.y);
    RTXDI_ReservoirBufferParameters reservoirParams = rtxdiReservoirParameters(size);
    rtxdiReservoirs = DevicePtr<RTXDI_PackedDIReservoir>(pc.rtxdiReservoirAddr);

    float3 camRel = hitPos - worldPush.camOffset;
    RAB_Surface surface = RAB_EmptySurface();
    surface.worldPos = hitPos;
    surface.normal = n;
    surface.viewDir = v;
    surface.pathDir = rd;
    surface.linearDepth = length(camRel);
    surface.material.diffuseAlbedo = diffAlb;
    surface.material.specularF0 = F0;
    surface.material.roughness = max(rough, 1.0e-3);

    uint historyIndex;
    uint temporalIndex;
    uint spatialIndex;
    rtxdiReservoirIndices(historyIndex, temporalIndex, spatialIndex);

    RTXDI_RandomSamplerState rng = RTXDI_InitRandomSampler(uint2(pixel), pc.frameIndex, 1u);
    uint seed = uint(pixel.x) | (uint(pixel.y) << 16) | (uint(pc.frameIndex) * 0x9e3779b9u);
    uint proposalSeed = seed ^ 0x85ebca6bu;
    seed = pcg(seed);
    proposalSeed = pcg(proposalSeed);
    RTXDI_DIReservoir reservoir = rtxdiInitialReservoir(surface, diffAlb, F0, rough, seed, proposalSeed);
    // Screen-space motion in pixels; gMotion stores (previous - current) and has no depth lane,
    // which the temporal depth gate tolerates because its thresholds are relative.
    float3 motion = float3(gMotion[pixel].xy, 0.0);

    RTXDI_RuntimeParameters runtime = {};
    runtime.frameIndex = pc.frameIndex;
    runtime.activeCheckerboardField = 0u;

    RTXDI_DITemporalResamplingParameters temporal = {};
    temporal.maxHistoryLength = max(worldPush.risTemporalHistory, 1u);
    temporal.depthThreshold = 0.1;
    temporal.normalThreshold = 0.5;
    temporal.enableVisibilityShortcut = 1u;
    temporal.uniformRandomNumber = 1u;
    temporal.enableFallbackSampling = 1u;
    temporal.biasCorrectionMode = RTXDI_BIAS_CORRECTION_OFF;

    int2 temporalPixel = pixel;
    RAB_LightSample temporalSample = RAB_EmptyLightSample();
    reservoir = RTXDI_DITemporalResampling(uint2(pixel), surface, reservoir, rng, runtime, reservoirParams,
                                           motion, historyIndex, temporal, temporalPixel, temporalSample);

    RTXDI_StoreDIReservoir(reservoir, reservoirParams, uint2(pixel), temporalIndex);
}

// Spatial resampling combines the neighbours' temporal reservoirs into this pixel's, then shades the
// result. The neighbours are shaded surfaces this frame, so their reservoirs carry this frame's
// visibility and reprojected history; combining them is what removes the per-pixel outliers that a
// temporal-only pipeline leaves behind.
public float3 rtxdiSpatialShade(int2 pixel, float3 hitPos, float3 n, float3 v, float3 rd,
                                float3 diffAlb, float3 F0, float rough)
{
    if (pc.rtxdiReservoirAddr == 0ull || pc.rtxdiNeighborOffsetAddr == 0ull
        || worldPush.lightCount == 0u || pc.lightBufAddr == 0ull)
    {
        return float3(0.0);
    }

    uint2 size = {};
    gDepth.GetDimensions(size.x, size.y);
    RTXDI_ReservoirBufferParameters reservoirParams = rtxdiReservoirParameters(size);
    rtxdiReservoirs = DevicePtr<RTXDI_PackedDIReservoir>(pc.rtxdiReservoirAddr);
    rtxdiNeighborOffsets = DevicePtr<float2>(pc.rtxdiNeighborOffsetAddr);

    float3 camRel = hitPos - worldPush.camOffset;
    RAB_Surface surface = RAB_EmptySurface();
    surface.worldPos = hitPos;
    surface.normal = n;
    surface.viewDir = v;
    surface.pathDir = rd;
    surface.linearDepth = length(camRel);
    surface.material.diffuseAlbedo = diffAlb;
    surface.material.specularF0 = F0;
    surface.material.roughness = max(rough, 1.0e-3);

    uint historyIndex;
    uint temporalIndex;
    uint spatialIndex;
    rtxdiReservoirIndices(historyIndex, temporalIndex, spatialIndex);

    RTXDI_RuntimeParameters runtime = {};
    runtime.frameIndex = pc.frameIndex;
    runtime.activeCheckerboardField = 0u;
    runtime.neighborOffsetMask = pc.rtxdiNeighborOffsetMask;

    RTXDI_DISpatialResamplingParameters spatial = {};
    // A pixel whose reprojected history failed is the one that needs the most neighbours: it enters the
    // frame with a single-candidate reservoir while its neighbours carry a full history. The boost is
    // RTXDI's own mechanism for that case and costs the extra samples only where they matter.
    spatial.numSamples = 8u;
    spatial.numDisocclusionBoostSamples = 8u;
    spatial.samplingRadius = 16.0;
    spatial.biasCorrectionMode = RTXDI_BIAS_CORRECTION_OFF;
    spatial.depthThreshold = 0.1;
    spatial.normalThreshold = 0.5;
    spatial.targetHistoryLength = max(worldPush.risTemporalHistory, 1u);
    spatial.enableMaterialSimilarityTest = 0u;
    spatial.discountNaiveSamples = 0u;
    spatial.neighborOffsetSamplingMode = RTXDI_DI_NEIGHBOR_OFFSET_SAMPLING_MODE_LOW_DISCREPANCY;

    RTXDI_DIReservoir centerSample = RTXDI_LoadDIReservoir(
        reservoirParams, RTXDI_PixelPosToReservoirPos(uint2(pixel), 0u), temporalIndex);

    RTXDI_RandomSamplerState rng = RTXDI_InitRandomSampler(uint2(pixel), pc.frameIndex, 2u);
    RAB_LightSample selectedSample = RAB_EmptyLightSample();
    RTXDI_DIReservoir reservoir = RTXDI_DISpatialResampling(
        uint2(pixel), surface, centerSample, rng, runtime, reservoirParams, temporalIndex, spatial,
        selectedSample);

    float3 radiance = float3(0.0);
    bool visible = false;
    float phat = 0.0;
    if (RTXDI_IsValidDIReservoir(reservoir))
    {
        RAB_LightSample lightSample = RAB_SamplePolymorphicLight(
            RAB_LoadLightInfo(RTXDI_GetDIReservoirLightIndex(reservoir), false), surface,
            RTXDI_GetDIReservoirSampleUV(reservoir));
        float3 contrib = evalSampleContrib(lightSample.position, lightSample.normal, lightSample.radiance,
                                           lightSample.area, surface.worldPos, surface.normal,
                                           surface.viewDir, surface.pathDir, diffAlb, F0,
                                           surface.material.roughness, false, 0.0, phat);
        visible = RAB_GetConservativeVisibility(surface, lightSample);
        if (visible)
        {
            radiance = contrib * RTXDI_GetDIReservoirInvPdf(reservoir);
        }
    }
    // A reservoir whose shadow ray failed has nothing left to try: the DI pipeline stores one sample per
    // pixel, while the path tracer's emitter RIS shades a second, independently seeded reservoir and keeps
    // whichever survives. Drawing one fresh batch here — only for the pixels that missed — gives an
    // occluded sample that same second chance at a cost that follows the occluded fraction rather than the
    // whole screen. That is what makes a newly visible surface light up on the frame it appears instead of
    // waiting for its history to accumulate.
    if (!visible)
    {
        uint rescueSeed = uint(pixel.x) * 1973u ^ uint(pixel.y) * 9277u
                ^ (uint(pc.frameIndex) * 0x27d4eb2du);
        uint rescueProposal = rescueSeed ^ 0x9e3779b9u;
        rescueSeed = pcg(rescueSeed);
        rescueProposal = pcg(rescueProposal);
        RTXDI_DIReservoir rescue = rtxdiInitialReservoir(surface, diffAlb, F0, rough, rescueSeed,
                                                         rescueProposal);
        if (RTXDI_IsValidDIReservoir(rescue))
        {
            RAB_LightSample rescueSample = RAB_SamplePolymorphicLight(
                RAB_LoadLightInfo(RTXDI_GetDIReservoirLightIndex(rescue), false), surface,
                RTXDI_GetDIReservoirSampleUV(rescue));
            float rescuePhat = 0.0;
            float3 rescueContrib = evalSampleContrib(rescueSample.position, rescueSample.normal,
                                                     rescueSample.radiance, rescueSample.area,
                                                     surface.worldPos, surface.normal, surface.viewDir,
                                                     surface.pathDir, diffAlb, F0,
                                                     surface.material.roughness, false, 0.0, rescuePhat);
            if (RAB_GetConservativeVisibility(surface, rescueSample))
            {
                radiance = rescueContrib * RTXDI_GetDIReservoirInvPdf(rescue);
                reservoir = rescue;
                visible = true;
            }
        }
    }
    // Store the visibility with the shaded reservoir: the next frame's temporal pass reads this array
    // as its history, and an occluded sample has to be dropped there rather than reused.
    RTXDI_StoreVisibilityInDIReservoir(reservoir, visible ? float3(1.0) : float3(0.0), true);
    RTXDI_StoreDIReservoir(reservoir, reservoirParams, uint2(pixel), spatialIndex);
    return radiance;
}
