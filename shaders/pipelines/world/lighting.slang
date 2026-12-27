// Direct lighting: the emitter light grid, RIS reservoirs, and reservoir shading.
// INDIRECT PASS ONLY — the primary pass shades nothing. Depends on trace and math.

// contribution weight, M the effective sample count. wSum/phat are streaming scratch (not persisted).

import world_common;
import world_core;
import bindings;
import math;
import nee_at;
import trace;

public struct Reservoir {
    public uint   lightIndex; // survivor's record in pc.lightBufAddr, so the sample can be re-derived
                              // against a later frame instead of shipping its geometry across frames
    public float2 suv;        // survivor's coordinates on the emitter rectangle, [-1,1]^2. Persisted
                              // alongside the index so a later frame re-derives the SAME point
    public float3 pos;  // light sample point (rebased world space)
    public float3 lnrm; // emitter outward normal
    public float3 le;   // emitter radiance
    public float area;  // emitter rectangle area (the area-light pdf factor)
    public float M;
    public float W;
    public float wSum;
    public float phat;
};

public Reservoir resEmpty() {
    Reservoir r;
    r.lightIndex = 0u;
    r.suv = float2(0.0, 0.0);
    r.pos = float3(0.0, 0.0, 0.0);
    r.lnrm = float3(0.0, 0.0, 0.0);
    r.le = float3(0.0, 0.0, 0.0);
    r.area = 0.0;
    r.M = 0.0;
    r.W = 0.0;
    r.wSum = 0.0;
    r.phat = 0.0;
    return r;
}

// The two bounce-0 reservoir layers. Both are RIS survivors over the same candidate batch, selected by
// independent keep streams, and both go through the same temporal and spatial merges. The primary is
// what the pixel normally shades; the backup exists so a fully occluded survivor can be replaced with a
// second, independent emitter sample instead of leaving the pixel black.
public struct ReservoirPair {
    public Reservoir primary;
    public Reservoir backup;
};

public bool resSameSample(Reservoir a, Reservoir b) {
    return a.lightIndex == b.lightIndex && all(a.suv == b.suv);
}

// Install one candidate as a reservoir's survivor. Shared by both layers so they cannot drift in which
// fields a survivor carries.
public void resTake(inout Reservoir r, uint lightIndex, float2 suv, float3 pos, float3 lnrm, float3 le,
                    float area, float phat) {
    r.lightIndex = lightIndex;
    r.suv = suv;
    r.pos = pos;
    r.lnrm = lnrm;
    r.le = le;
    r.area = area;
    r.phat = phat;
}

// Unshadowed contribution of a fixed light sample point at surface (hitPos,n,v); out p-hat = its
// luminance (the resampling target). Evaluated from the UNBIASED hitPos — SURF_BIAS is applied only to
// the shadow-ray origin in shadeReservoirPair, on whichever side the survivor sample lands. Three receiver
// modes share one target function because they are mutually exclusive per candidate:
//   - front hemisphere (ndl>0): the same Lambert(+GGX) BRDF split the sun NEE uses;
//   - twoSided (particles): billboards have no back face, ndl=abs(ndl) folds both sides into the front;
//   - back hemisphere with sss>0 (LabPBR leaves/grass): HG transmission phase — cosT = dot(wi,rd) peaks
//     when the ray points from the light through the slab toward the camera (same as the sun SSS term).
public float3 evalSampleContrib(float3 sp, float3 lnrm, float3 le, float area, float3 hitPos, float3 n,
                         float3 v, float3 rd, float3 diffAlb, float3 F0, float rough,
                         bool twoSided, float sss, out float phat) {
    phat = 0.0;
    float3 toL = sp - hitPos;
    float dist2 = dot(toL, toL);
    if (dist2 < 1.0e-6) {
        return float3(0.0, 0.0, 0.0);
    }
    float dist = sqrt(dist2);
    float3 wi = toL / dist;
    float cosL = max(0.0, dot(lnrm, -wi));
    if (cosL <= 0.0) {
        return float3(0.0, 0.0, 0.0); // receiver behind the emitter face
    }
    float ndl = dot(n, wi);
    if (twoSided) {
        ndl = abs(ndl);
    }
    float3 contrib = float3(0.0, 0.0, 0.0);
    if (ndl > 0.0) {
        float G = ndl * cosL / dist2; // area-light geometry term (x area)
        float3 brdf = diffAlb * INV_PI;
        // twoSided callers are particle billboards, which pass rough=1/F0=0 and want diffuse-only
        // shading: fresnelSchlick still returns up to full white at grazing angles even with F0=0 (that
        // IS the Fresnel effect), so skipping the term here — not just zeroing F0 — is what keeps
        // billboards from picking up a rim highlight they were never meant to have.
        if (!twoSided) {
            float3 h = normalize(wi + v);
            float ndh = max(0.0, dot(n, h));
            float ndv = max(1.0e-4, dot(n, v));
            float vdh = max(0.0, dot(v, h));
            float D = ggxD(ndh, rough);
            float Gs = ggxG1(ndv, rough) * ggxG1(ndl, rough);
            float3 Fs = fresnelSchlick(vdh, F0);
            brdf += (D * Gs) * Fs / (4.0 * ndv * ndl);
        }
        contrib = brdf * le * (G * area);
    } else if (sss > 0.0) {
        float backNdl = -ndl;
        float G = backNdl * cosL / dist2;
        float cosT = dot(wi, rd);
        contrib = diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * le * (G * area);
    }
    phat = luminance(contrib);
    return contrib;
}

// Select one light from the emitted-power distribution in O(1).
public void selectGlobalLight(inout uint proposalSeed, out uint lightIndex) {
    float aliasSample = rndf(proposalSeed) * float(worldPush.lightCount);
    uint column = min(uint(aliasSample), worldPush.lightCount - 1u);
    if (pc.lightAliasAddr != 0) {
        LightAlias a = ConstPtr<LightAlias>(pc.lightAliasAddr)[column];
        bool self = aliasSample - float(column) < a.accept;
        lightIndex = self ? column : a.aliasIndex;
    } else {
        lightIndex = column;
    }
}

// Look up the cell covering p. `inGrid` reports whether p landed inside the grid's extent at all, which
// is a different question from whether that cell proposes lights: the grid only spans the powered
// sections plus their neighbour halo, so a surface far from any emitter falls outside it and keeps the
// global proposal while an in-grid empty cell genuinely has no local candidates.
public bool lightGridCellAt(float3 p, out LightGridCell cell, out int3 cellCoord, out bool inGrid) {
    cell.spanOffset = 0u;
    cell.spanCount = 0u;
    cell.invWeightSum = 0.0;
    cellCoord = int3(0, 0, 0);
    inGrid = false;
    if (pc.lightGridCellAddr == 0 || pc.lightGridSpanAddr == 0) return false;
    int3 coord = int3(floor((p - worldPush.lightGridOrigin.xyz) / worldPush.lightGridOrigin.w));
    if (coord.x < 0 || coord.y < 0 || coord.z < 0
            || coord.x >= worldPush.lightGridDims.x
            || coord.y >= worldPush.lightGridDims.y
            || coord.z >= worldPush.lightGridDims.z) return false;
    uint linear = (uint(coord.z) * uint(worldPush.lightGridDims.y) + uint(coord.y))
            * uint(worldPush.lightGridDims.x) + uint(coord.x);
    cell = ConstPtr<LightGridCell>(pc.lightGridCellAddr)[linear];
    cellCoord = coord;
    inGrid = true;
    return cell.spanCount > 0u;
}

public bool findLightGridCell(float3 p, out LightGridCell cell, out int3 cellCoord) {
    bool inGrid;
    return lightGridCellAt(p, cell, cellCoord, inGrid);
}

public void selectSectionLight(uint firstLight, uint lightCount, inout uint proposalSeed,
                        out uint lightIndex) {
    float aliasSample = rndf(proposalSeed) * float(lightCount);
    uint column = min(uint(aliasSample), lightCount - 1u);
    LightAlias alias = ConstPtr<LightAlias>(pc.lightLocalAliasAddr)[firstLight + column];
    bool self = aliasSample - float(column) < alias.accept;
    uint localIndex = self ? column : alias.aliasIndex;
    lightIndex = firstLight + localIndex;
}

public float proposalPdf(Light light, float3 le, LightGridCell cell, int3 cellCoord,
                  float localProbability) {
    float power = max(0.0, lightArea(light) * luminance(le));
    float globalPdf = pc.lightAliasAddr != 0
            ? power * worldPush.lightRebase.w : 1.0 / float(worldPush.lightCount);
    float localPdf = 0.0;
    if (localProbability > 0.0 && power > 0.0) {
        int3 delta = lightSectionCoord(light) - cellCoord;
        if (all(abs(delta) <= int3(2, 2, 2))) {
            float3 deltaF = float3(delta);
            localPdf = power * cell.invWeightSum / max(1.0, dot(deltaF, deltaF));
        }
    }
    return localProbability * localPdf + (1.0 - localProbability) * globalPdf;
}

public void selectLightGridSpanLight(LightGridCell cell, inout uint proposalSeed,
                              out uint lightIndex) {
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(pc.lightGridSpanAddr);
    float aliasSample = rndf(proposalSeed) * float(cell.spanCount);
    uint column = min(uint(aliasSample), cell.spanCount - 1u);
    LightGridSpan span = spans[cell.spanOffset + column];
    bool self = aliasSample - float(column) < span.accept;
    uint firstLight = self ? span.firstLight : span.aliasFirstLight;
    uint lightCount = self ? (span.packedLightCounts & 0xffffu)
            : (span.packedLightCounts >> 16u);
    selectSectionLight(firstLight, lightCount, proposalSeed, lightIndex);
}

// Sample the exact mixture q = alpha*qCell + (1-alpha)*qGlobal. qCell first selects a nearby section
// by emitted power and section distance, then its section-local power alias. Every light in
// the neighborhood is represented without a fixed cap; qGlobal gives distant lights full support.
// Alias spans make weighted local selection O(1). The mixture PDF is reconstructed after the single
// Light48 load: section power cancels with the section-local light PDF.
public void selectLightGridLight(LightGridCell cell, bool useLocal, inout uint proposalSeed,
                          out uint lightIndex) {
    if (useLocal) {
        selectLightGridSpanLight(cell, proposalSeed, lightIndex);
    } else {
        selectGlobalLight(proposalSeed, lightIndex);
    }
}

// --- Emitter MIS -----------------------------------------------------------------------------
// Two techniques can see the same block emitter: light sampling at a vertex, and the continuation lobe
// that happens to land on the emitter. A binary either/or gate between them cannot apportion a single
// sample, and its partition was wrong for glossy receivers — the specular lobe is part of the
// light-sampling BRDF *and* part of the gathered emission, so a specular bounce that hit an emitter
// added that light twice. The weights below are the balance heuristic: for one direction they sum to
// one, so choosing between the techniques changes variance, not the estimate.

// Density (per steradian) with which the vertex's own lobe split samples a direction. `ps` is the
// specular probability that split used, so mixing the two lobe densities with it reproduces the
// density of the sampling that actually produced the ray.
public float bsdfSamplingDensity(float3 n, float3 v, float3 wi, float3 diffAlb, float3 F0, float rough,
                                 float ps, bool twoSided) {
    float ndl = dot(n, wi);
    if (twoSided) {
        ndl = abs(ndl);
    } else if (ndl <= 0.0) {
        return 0.0;
    }
    float ndv = max(1.0e-4, dot(n, v));
    float diffuse = max(0.0, ndl) * INV_PI;
    float specular = 0.0;
    if (rough > 0.0) {
        float3 h = normalize(wi + v);
        specular = ggxD(max(0.0, dot(n, h)), rough) * ggxG1(ndv, rough) / (4.0 * ndv);
    }
    return (1.0 - ps) * diffuse + ps * specular;
}

// Solid-angle density of one light sample at `samplePos`, viewed from `vertexPos`: the area-to-solid-
// angle Jacobian of the uniform area sampling the emitters are drawn with.
public float emitterShapePdf(Light light, float3 vertexPos, float3 samplePos) {
    float3 toSample = samplePos - vertexPos;
    float dist2 = max(dot(toSample, toSample), 1.0e-8);
    float3 wi = toSample / sqrt(dist2);
    float cosL = max(1.0e-6, dot(lightGeometricNormal(light), -wi));
    return dist2 / (cosL * max(lightArea(light), 1.0e-8));
}

// Probability this vertex's light sampler gave `lightIndex` for one candidate, with the shape term
// excluded. `candidateCount` and `localProbability` must be the values the candidate batch was drawn
// with: the mixture reweights its two distributions with them.
public float lightSelectionPdf(uint2 pixel, float3 vertexPos, uint candidateCount, float localProbability,
                               uint lightIndex) {
    if ((worldPush.flags & WORLD_FLAG_NEE_AT) != 0u && worldPush.neeAtStateAddress != 0ull) {
        NeeAtSamplingContext context = neeAtSamplingContext(
                neeAtLoadState(worldPush.neeAtStateAddress), pixel, candidateCount, true);
        return context.valid ? neeAtProposalPdf(context, lightIndex) : 0.0;
    }
    Light light = ConstPtr<Light>(pc.lightBufAddr)[lightIndex];
    LightGridCell cell;
    int3 cellCoord;
    bool inGrid;
    if (!lightGridCellAt(vertexPos, cell, cellCoord, inGrid)) {
        cell.spanOffset = 0u;
        cell.spanCount = 0u;
        cell.invWeightSum = 0.0;
        cellCoord = int3(0, 0, 0);
    }
    return proposalPdf(light, lightRadiance(light), cell, cellCoord, localProbability);
}

// Weight of one light-sampled candidate against the same emitter reached by the continuation lobe. A
// delta lobe cannot be reached by light sampling at all, so its sample takes the hit instead and the
// light-sampled term is dropped here.
public float emitterLightMisWeight(uint2 pixel, float3 vertexPos, float3 samplePos, uint lightIndex,
                                   float3 n, float3 v, float3 diffAlb, float3 F0, float rough,
                                   float ps, bool twoSided, uint candidateCount, float localProbability) {
    if (rough <= 0.0 || lightIndex >= worldPush.lightCount) {
        return 0.0;
    }
    Light light = ConstPtr<Light>(pc.lightBufAddr)[lightIndex];
    float3 toSample = samplePos - vertexPos;
    float3 wi = toSample / max(length(toSample), 1.0e-6);
    float pLight = lightSelectionPdf(pixel, vertexPos, candidateCount, localProbability, lightIndex)
            * emitterShapePdf(light, vertexPos, samplePos);
    float pBsdf = bsdfSamplingDensity(n, v, wi, diffAlb, F0, rough, ps, twoSided);
    float sum = pLight + pBsdf;
    return sum > 0.0 ? pLight / sum : 1.0;
}

// Weight of a gathered emitter hit against light sampling of the same emitter at the previous vertex.
// The emitter is looked up from the same grid the sampler draws from, so a miss means it was never a
// candidate (sparse or sub-threshold footprints, entities) and the gather must stand in full.
public float emitterHitMisWeight(uint2 pixel, float3 hitPos, float3 vertexPos, float3 n, float3 v,
                                 float3 diffAlb, float3 F0, float rough, float ps,
                                 uint candidateCount, float localProbability) {
    if (rough <= 0.0) {
        return 1.0;
    }
    uint lightIndex;
    if (!emitterLightAt(hitPos, lightIndex)) {
        return 1.0;
    }
    Light light = ConstPtr<Light>(pc.lightBufAddr)[lightIndex];
    float3 toHit = hitPos - vertexPos;
    float3 wi = toHit / max(length(toHit), 1.0e-6);
    float pLight = lightSelectionPdf(pixel, vertexPos, candidateCount, localProbability, lightIndex)
            * emitterShapePdf(light, vertexPos, hitPos);
    float pBsdf = bsdfSamplingDensity(n, v, wi, diffAlb, F0, rough, ps, false);
    float sum = pLight + pBsdf;
    return sum > 0.0 ? pBsdf / sum : 1.0;
}

// Which light of the buffer a surface hit belongs to. Each cell's spans name the sections near it and a
// section's lights are one contiguous run, so this scans exactly the candidates the grid would have
// offered at that place instead of the whole buffer.
public bool emitterLightAt(float3 hitPos, out uint lightIndex) {
    lightIndex = 0u;
    LightGridCell cell;
    int3 cellCoord;
    bool inGrid;
    if (!lightGridCellAt(hitPos, cell, cellCoord, inGrid)) {
        return false;
    }
    uint spanEnd = cell.spanOffset + cell.spanCount;
    for (uint spanIndex = cell.spanOffset; spanIndex < spanEnd; spanIndex++) {
        LightGridSpan span = ConstPtr<LightGridSpan>(pc.lightGridSpanAddr)[spanIndex];
        uint runLength = span.packedLightCounts & 0xffffu;
        for (uint offset = 0u; offset < runLength; offset++) {
            uint index = span.firstLight + offset;
            if (index >= worldPush.lightCount) {
                break;
            }
            Light light = ConstPtr<Light>(pc.lightBufAddr)[index];
            float3 halfU = lightHalfU(light);
            float3 halfV = lightHalfV(light);
            float3 relative = hitPos - (light.pos + worldPush.lightRebase.xyz);
            // The quad's own plane first: one dot rejects the rest of the section's lights.
            if (abs(dot(relative, lightGeometricNormal(light))) > 0.02) {
                continue;
            }
            float u = dot(relative, halfU) / max(dot(halfU, halfU), 1.0e-12);
            float v = dot(relative, halfV) / max(dot(halfV, halfV), 1.0e-12);
            if (abs(u) <= 1.02 && abs(v) <= 1.02) {
                lightIndex = index;
                return true;
            }
        }
    }
    return false;
}

// ---- RIS cost profile. Temporary probes pinned the candidate walk out of the shader to bound what
// memory-side RIS work could ever be worth. Against an
// 18.0ms frame at M=8, removing every dependent load (span -> alias -> record) and all lane divergence
// saved 5.9ms — a third of the frame. Split by vertex that was ~4.3ms at secondary vertices against
// ~1.1ms at the primary hit, and forcing coherent selection recovered at most 1.3ms of it. So the cost
// was chasing depth, not divergence, and it lived at secondary vertices. A presampled candidate pool
// would attack the same 5.9ms structurally, but see the note on
// proposalSeed in tracePath for why it should share the pool rather than the seed.

// Tiered emitter sampling (lights.ris-tiered). A secondary vertex is lit mostly by the bounce's own
// transported energy, so spending a full candidate batch on it buys less than the same candidates at the
// primary hit — the measured cost profile above put 4.3ms of RIS at secondary vertices. Secondary
// vertices therefore draw RIS_SECONDARY_DIVISOR fewer candidates, and a path stops resampling emitters
// after RIS_MAX_SHADED_DEPTH shaded surfaces. Both are defined here rather than in the raygen so the
// dispatch-side pairing and the shader agree on one number.
public static const uint RIS_SECONDARY_DIVISOR = 4u;
public static const uint RIS_MAX_SHADED_DEPTH = 2u;

// Initial RIS over M power-weighted candidates -> one resampled sample per layer, no shadow ray yet.
// Each layer runs its own weighted reservoir over the same candidates with an independent keep stream,
// so the two survivors are independent draws from the same target. The chosen sample's
// W = wSum / (M * p-hat); M counts every candidate, including zero-weight ones.
//
// `shadedDepth` is the index of this shading point among the path's shaded surfaces (interfaces and
// particles excluded), which is what tiered mode budgets its candidate count against; `tiered` lets a
// caller keep the uniform batch (the probe fill does, so its cached radiance does not inherit the path
// budget). With WORLD_FLAG_RIS_SINGLE_LAYER up, only the primary layer is filled: the backup exists
// solely to spend a second shadow ray on a fully occluded primary.
public ReservoirPair risInitial(uint2 pixel, float3 hitPos, float3 n, float3 v, float3 rd,
                     float3 diffAlb, float3 F0, float rough, bool twoSided, float sss,
                     uint shadedDepth, bool tiered, inout uint seed, inout uint proposalSeed,
                     out uint candidateBudget, out float localShare) {
    ReservoirPair pair;
    pair.primary = resEmpty();
    pair.backup = resEmpty();
    candidateBudget = 0u;
    localShare = 0.0;
    // The light buffer is published asynchronously with the light hierarchy: on the frames before the
    // first light is published it is null, and dereferencing it would fault the device.
    if (worldPush.lightCount == 0u || pc.lightBufAddr == 0ull) {
        return pair;
    }
    // Simple temporal reuse never reads the backup layer, so gathering it there would buy candidates and a
    // rescue shadow ray that nothing can consume.
    bool singleLayer = (worldPush.flags
            & (WORLD_FLAG_RIS_SINGLE_LAYER | WORLD_FLAG_RIS_SIMPLE_TEMPORAL)) != 0u;
    // The backup layer needs its own stream: sharing the primary's keep decisions would make both layers
    // select the same survivor, which is the one thing the backup must not be.
    uint backupSeed = seed ^ 0x9e3779b9u;
    backupSeed = pcg(backupSeed);
    LightGridCell gridCell;
    int3 gridCellCoord;
    float3 gridLookup = hitPos;
    if (pc.lightGridCellAddr != 0) {
        // Stochastically blend across hard section boundaries. Every cell proposal retains full global
        // support, so conditioning on this independently jittered lookup remains unbiased.
        gridLookup += (float3(rndf(proposalSeed), rndf(proposalSeed), rndf(proposalSeed)) - 0.5)
                * worldPush.lightGridOrigin.w;
    }
    bool inGrid;
    bool hasGridCell = lightGridCellAt(gridLookup, gridCell, gridCellCoord, inGrid);
    // Tiered mode: a cell inside the grid that proposes no light span has no emitter near enough to
    // sample, so the walk and its shadow ray are skipped outright. Outside the grid the global list still
    // holds every published emitter, so that case keeps the global proposal instead of going dark.
    if (tiered && inGrid && !hasGridCell) {
        return pair;
    }
    uint candidateCount = worldPush.risCandidates;
    if (tiered && shadedDepth > 0u) {
        candidateCount = max(1u, candidateCount / RIS_SECONDARY_DIVISOR);
    }
    pair.primary.M = float(candidateCount);
    pair.backup.M = singleLayer ? 0.0 : float(candidateCount);
    // Deterministically stratify the proposal mixture. At the default M=8 this schedules exactly six
    // local and two global candidates, with every lane taking the same branch for a given candidate.
    // Counts that are not divisible by four use the nearest practical split with at least one global
    // candidate; M=1 is global-only so the estimator retains full support.
    uint globalCandidateCount = hasGridCell
            ? max(1u, (candidateCount + 2u) / 4u) : candidateCount;
    uint localCandidateCount = candidateCount - globalCandidateCount;
    float localProbability = float(localCandidateCount) / float(candidateCount);
    candidateBudget = candidateCount;
    localShare = localProbability;
    // NEE-AT changes where the candidates come from, not how they are weighted: every drawn light is still
    // weighted by the probability this frame's distribution gave it, so the reservoir keeps estimating the
    // same integral. The emitter-hit side of the MIS balance needs exactly those two numbers back at the
    // vertex that gathers the hit, which is why the budget and the mixture share leave through the out
    // parameters. The context is built once per vertex: the tile it points at and the counts it splits
    // candidates against must not change between candidates of the same reservoir.
    NeeAtSamplingContext neeAtContext = {};
    bool neeAt = (worldPush.flags & WORLD_FLAG_NEE_AT) != 0u;
    if (neeAt) {
        neeAtContext = neeAtSamplingContext(neeAtLoadState(worldPush.neeAtStateAddress), pixel,
                candidateCount, true);
        // NEE-AT replaces the static samplers outright, so an unserviceable context (a pixel outside the
        // distribution, or a bake that has not run yet) yields no candidates instead of falling back to
        // the alias tables: a generation built while NEE-AT owns direct lighting carries no alias tables,
        // and reading them would run off an empty buffer. The bake is rebuilt every frame, so the gap
        // lasts at most one frame.
        if (!neeAtContext.valid) {
            pair.primary.M = 0.0;
            pair.backup.M = 0.0;
            return pair;
        }
    }
    for (uint c = 0u; c < candidateCount; c++) {
        uint li;
        if (neeAt) {
            li = neeAtSampleLight(neeAtContext, c, proposalSeed);
            // A tile with no usable history yet reports no light for its local candidates; those candidates
            // contribute nothing rather than resampling, which is the same estimate as drawing a light of
            // zero probability.
            if (li >= worldPush.lightCount) {
                continue;
            }
        } else {
            uint globalsBefore = (c * globalCandidateCount) / candidateCount;
            uint globalsAfter = ((c + 1u) * globalCandidateCount) / candidateCount;
            bool useLocal = hasGridCell && globalsAfter == globalsBefore;
            selectLightGridLight(gridCell, useLocal, proposalSeed, li);
        }
        Light lg = ConstPtr<Light>(pc.lightBufAddr)[li];
        // Soft shadows: uniform point on the emitter rectangle ((s,t) in [-1,1]^2, pdf 1/area).
        float s = rndf(seed) * 2.0 - 1.0;
        float t = rndf(seed) * 2.0 - 1.0;
        float3 sp = lg.pos + worldPush.lightRebase.xyz
                + s * lightHalfU(lg) + t * lightHalfV(lg);
        float3 le = lightRadiance(lg);
        float3 lightNormal = lightGeometricNormal(lg);
        float area = lightArea(lg);
        float phat;
        evalSampleContrib(sp, lightNormal, le, area, hitPos, n, v, rd,
                diffAlb, F0, rough, twoSided, sss, phat);
        if (phat <= 0.0) {
            continue;
        }
        float sourcePdf = neeAt ? neeAtProposalPdf(neeAtContext, li)
                : proposalPdf(lg, le, gridCell, gridCellCoord, localProbability);
        float w = phat / max(sourcePdf, 1.0e-20);
        pair.primary.wSum += w;
        if (rndf(seed) * pair.primary.wSum < w) { // weighted reservoir update
            resTake(pair.primary, li, float2(s, t), sp, lightNormal, le, area, phat);
        }
        if (!singleLayer) {
            pair.backup.wSum += w;
            if (rndf(backupSeed) * pair.backup.wSum < w) { // independent update, same candidate
                resTake(pair.backup, li, float2(s, t), sp, lightNormal, le, area, phat);
            }
        }
    }
    pair.primary.W = pair.primary.phat > 0.0
            ? (pair.primary.wSum / (pair.primary.M * pair.primary.phat)) : 0.0;
    pair.backup.W = pair.backup.phat > 0.0
            ? (pair.backup.wSum / (pair.backup.M * pair.backup.phat)) : 0.0;
    return pair;
}

// Reproject a current-frame pixel into last frame's reservoir image, in texels. False when it leaves the
// image, which is also the case on the frame after a resize if the motion buffer has not been refilled.
public bool prevTexelOf(uint2 pix, inout float2 prevTexel) {
    uint2 size;
    gMotion.GetDimensions(size.x, size.y);
    // gMotion holds (previous - current) in render-resolution pixels, so the history texel lies ahead of
    // this one by exactly that offset.
    prevTexel = float2(pix) + gMotion[pix].xy + 0.5;
    return prevTexel.x >= 0.0 && prevTexel.y >= 0.0
            && prevTexel.x < float(size.x) && prevTexel.y < float(size.y);
}

// One texel of last frame's reservoir, re-expanded and re-evaluated for the current shading point, or an
// empty reservoir when it cannot be used. The image lanes are (light index as float, W, M, the reversed-Z
// NDC depth the point was shaded at) and the companion pair holds the survivor's (s,t) on the emitter
// rectangle. `layer` selects the primary (0) or backup (1) history pair; both are gated identically.
//
// The stored index is remapped through pc.lightTranslationAddr before it is dereferenced, because a global
// light index carries no meaning across a republish. The sample point is then re-derived from this frame's
// emitter record rather than re-drawn: re-drawing it would leave W and p-hat describing different samples.
//
// The geometry gate is symmetric and lives entirely in the previous frame's space. Comparing the history
// lane against THIS frame's depth would reject a static surface as soon as the camera moved along its view
// axis, because the same point sits at a different NDC depth from the new camera; so the current point is
// projected through prevViewProj and both depths then belong to the same camera. The history point is
// unprojected back out of its texel and moved into this frame, where it must lie on this pixel's tangent
// plane: a coplanar neighbour passes however far it is from the reprojected centre, while a step or a
// different surface fails even when its depth happens to match. The normal test adds orientation, which
// the plane cannot express. It reads this frame's guide at the same texel, so it is only a proxy for the
// normal the history was written with: the reprojection tests above are what establish that the two
// texels describe the same point, and a moving camera can only make this last test more conservative.
// It is compared in absolute terms because the closest-hit shader orients every normal toward the ray:
// the same two-sided surface (foliage, panes, particles) legitimately carries opposite normals on either
// side, and a signed dot would reject that history on every other frame.
public bool storedReservoirAt(int layer, uint2 texel, float3 hitPos, float3 n, float3 v,
                             float3 rd, float3 diffAlb, float3 F0, float rough, float sss,
                             inout Reservoir stream) {
    stream = resEmpty();
    float4 stored;
    float2 histSuv;
    if (layer == 0) {
        stored = reservoirPrev[texel];
        histSuv = reservoirSamplePrev[texel].xy;
    } else {
        stored = reservoirBackupPrev[texel];
        histSuv = reservoirBackupSamplePrev[texel].xy;
    }
    if (stored.z <= 0.0 || stored.y <= 0.0) {
        return false;
    }
    // Forward: this pixel's own point, in the camera the history was written from.
    float4 prevClip = mul(worldPush.prevViewProj, float4(hitPos + worldPush.camDelta, 1.0));
    if (prevClip.w <= 1.0e-4) {
        return false; // the point sat behind the previous camera
    }
    uint2 size;
    gMotion.GetDimensions(size.x, size.y);
    float2 ndc = (float2(texel) + 0.5) / float2(size) * 2.0 - 1.0;
    float4 histH = mul(worldPush.prevInvViewProj, float4(ndc, stored.w, 1.0));
    if (histH.w <= 1.0e-6) {
        return false;
    }
    float3 histPrev = histH.xyz / histH.w; // the point the history texel shaded, previous-camera-relative
    float prevAxial = prevClip.w;
    float histAxial = -histPrev.z;
    // The axial tests are deliberately loose: their job is only to reject a surface that has slid a long
    // way in front of or behind this one, which is a coarse check a slanted-but-coplanar neighbour must
    // survive (20 px on a floor at a grazing angle spans several blocks of depth). The plane distance
    // below is what makes the fine decision.
    if (abs(histAxial - prevAxial) > max(0.5, 0.05 * prevAxial)) {
        return false;
    }
    // Backward: the same point moved into this frame, tested against this pixel's plane. A step or a
    // parallel surface at another offset puts the neighbour off this plane by its own separation, while a
    // coplanar neighbour passes at any lateral offset — which is what lets the disc reach across a
    // slanted floor without reaching across a ledge.
    float3 histCur = histPrev - worldPush.camDelta;
    float curAxial = -hitPos.z;
    if (abs(-histCur.z - curAxial) > max(0.5, 0.05 * curAxial)
            || abs(dot(histCur - hitPos, n)) > max(0.25, 0.02 * curAxial)) {
        return false;
    }
    if (abs(dot(gNormal[texel].xyz, n)) <= 0.8) {
        return false;
    }
    uint historyIndex = uint(stored.x);
    int translated = -1;
    if (worldPush.lightTranslationValid != 0u) {
        if (historyIndex < worldPush.lightTranslationCount) {
            translated = ConstPtr<int>(pc.lightTranslationAddr)[historyIndex];
        }
    } else if (historyIndex < worldPush.lightCount) {
        // No republish since the frame that wrote this history: its index is already current.
        translated = int(historyIndex);
    }
    if (translated < 0 || uint(translated) >= worldPush.lightCount) {
        return false;
    }
    Light lg = ConstPtr<Light>(pc.lightBufAddr)[uint(translated)];
    stream.lightIndex = uint(translated);
    stream.suv = histSuv;
    stream.pos = lg.pos + worldPush.lightRebase.xyz
            + histSuv.x * lightHalfU(lg) + histSuv.y * lightHalfV(lg);
    stream.lnrm = lightGeometricNormal(lg);
    stream.le = lightRadiance(lg);
    stream.area = lightArea(lg);
    stream.M = stored.z;
    stream.W = stored.y;
    evalSampleContrib(stream.pos, stream.lnrm, stream.le, stream.area, hitPos, n, v, rd,
            diffAlb, F0, rough, false, sss, stream.phat);
    return stream.phat > 0.0;
}

// Admit one reused stream into a running reservoir.
//
// The stream enters as p-hat_now(y) * W_stream * admitted rather than as a stored weight sum. W_stream is
// the normalisation the stream itself was selected under, so this divides that p-hat out and this frame's
// in, which is what accounts for a texel that over- or under-sampled the survivor relative to the current
// shading point. Where the two p-hats agree — a still camera over an unchanged emitter record — the product
// is exactly that stream's weight sum.
//
// `admitted` is how many of the stream's own candidates this pixel trusts. Admitting an unbounded history
// while the caller's ceiling stops M growing makes W = wSum / (M * p-hat) climb without bound the longer a
// pixel stands still, which reads as fireflies that worsen over time.
public void reuseInto(inout Reservoir best, Reservoir stream, float admitted, inout uint seed) {
    if (admitted <= 0.0) {
        return;
    }
    float w = stream.W * stream.phat * admitted;
    if (w <= 0.0) {
        return;
    }
    float wSum = best.wSum + w;
    float m = best.M + admitted;
    if (rndf(seed) * wSum < w) {
        stream.M = m;
        stream.wSum = wSum;
        stream.W = wSum / (m * stream.phat);
        best = stream;
    } else {
        // best.phat is positive whenever best.wSum is: a candidate with no contribution is skipped before
        // it can enter the weight sum, and only a contributing candidate becomes the survivor.
        best.M = m;
        best.wSum = wSum;
        best.W = wSum / (m * best.phat);
    }
}

// Write one layer's survivor into this frame's history image. The lanes are (light index, W, M, linear
// depth); the companion image carries (s,t). Both layers advance together, so the host can ping-pong the
// two pairs as one unit.
public void storeReservoirLayer(int layer, uint2 pix, Reservoir r, float depth) {
    if (layer == 0) {
        reservoirCur[pix] = float4(float(r.lightIndex), r.W, r.M, depth);
        reservoirSampleCur[pix] = r.suv;
    } else {
        reservoirBackupCur[pix] = float4(float(r.lightIndex), r.W, r.M, depth);
        reservoirBackupSampleCur[pix] = r.suv;
    }
}

// Drop one layer's stored history after its survivor turned out fully occluded. Without this the sample
// keeps its accumulated confidence and returns through the temporal merge on later frames even though
// every shading attempt rejects it, so the pixel would keep paying for a second ray to rediscover it.
public void clearStoredReservoir(int layer, uint2 pix, float depth) {
    storeReservoirLayer(layer, pix, resEmpty(), depth);
}

// Screen-space temporal reuse of the bounce-0 diffuse reservoir, and the write-back that feeds next frame.
// The ceiling never drops below this frame's own candidate count: at that point the history contributes
// zero and the merge degenerates exactly to single-frame shading. Each layer merges against its own
// history with its own admission stream, so the backup stays an independent sample rather than collapsing
// onto the primary's survivor.
public ReservoirPair risTemporal(ReservoirPair cur, uint2 pix, float depth, float3 hitPos, float3 n,
                                 float3 v, float3 rd, float3 diffAlb, float3 F0, float rough,
                                 float sss, inout uint seed) {
    ReservoirPair best = cur;
    // The history images are only ever read by the merge below, which the same switch gates, so with reuse
    // off both the merge and the four image writes it would feed are skipped. Enabling reuse therefore
    // starts from whatever the last reuse-on frame stored (the depth and normal gates reject the rest).
    if (worldPush.risTemporalReuse == 0u) {
        return best;
    }
    bool singleLayer = (worldPush.flags & WORLD_FLAG_RIS_SINGLE_LAYER) != 0u;
    uint backupSeed = seed ^ 0x51ed270bu;
    backupSeed = pcg(backupSeed);
    float2 prevTexel;
    Reservoir hist;
    if (prevTexelOf(pix, prevTexel)) {
        if (storedReservoirAt(0, int2(prevTexel), hitPos, n, v, rd, diffAlb, F0, rough, sss, hist)) {
            reuseInto(best.primary, hist,
                    min(hist.M, max(float(worldPush.risTemporalHistory), cur.primary.M) - cur.primary.M),
                    seed);
        }
        if (!singleLayer && storedReservoirAt(1, int2(prevTexel), hitPos, n, v, rd, diffAlb, F0,
                rough, sss, hist)) {
            reuseInto(best.backup, hist,
                    min(hist.M, max(float(worldPush.risTemporalHistory), cur.backup.M) - cur.backup.M),
                    backupSeed);
        }
    }
    storeReservoirLayer(0, pix, best.primary, depth);
    if (!singleLayer) {
        storeReservoirLayer(1, pix, best.backup, depth);
    }
    return best;
}

// How many samples the simple merge below is willing to accumulate in total.
public static const float RIS_SIMPLE_TEMPORAL_CEILING = 8.0;

// Simple temporal reuse: merge this pixel's own previous reservoir into this frame's, and keep this frame's
// survivor instead of drawing between the two.
//
// Growing only the effective sample count means the estimate stays p-hat_now(y) / pdf(y) * W with every
// admitted history sample's weight averaged in, so a still pixel converges the way an 8-sample reservoir
// would, while a moving one accumulates nothing and falls back to single-frame shading. Nothing here reads
// a neighbour or the backup layer: the result depends only on this pixel's own reprojected footprint, which
// is what makes the mode easy to judge against the full merge.
//
// The ceiling is fixed rather than a setting: this mode exists to be compared against the full path, and a
// second history-size knob would change two things at once.
public ReservoirPair risTemporalSimple(ReservoirPair cur, uint2 pix, float depth, float3 hitPos, float3 n,
                                      float3 v, float3 rd, float3 diffAlb, float3 F0, float rough,
                                      float sss) {
    ReservoirPair best = cur;
    if (worldPush.risTemporalReuse == 0u) {
        return best;
    }
    float2 prevTexel;
    Reservoir hist;
    if (!prevTexelOf(pix, prevTexel)) {
        // Off-screen last frame: keep this frame's reservoir and store it, so the pixel starts a fresh
        // history instead of inheriting whatever a different surface left in that texel.
        storeReservoirLayer(0, pix, best.primary, depth);
        return best;
    }
    if (storedReservoirAt(0, int2(prevTexel), hitPos, n, v, rd, diffAlb, F0, rough, sss, hist)) {
        float admitted = min(hist.M, max(RIS_SIMPLE_TEMPORAL_CEILING, cur.primary.M) - cur.primary.M);
        float w = hist.W * hist.phat * admitted;
        if (admitted > 0.0 && w > 0.0 && cur.primary.phat > 0.0) {
            best.primary.M = cur.primary.M + admitted;
            best.primary.wSum = cur.primary.wSum + w;
            best.primary.W = best.primary.wSum / (best.primary.M * cur.primary.phat);
        }
    }
    storeReservoirLayer(0, pix, best.primary, depth);
    return best;
}

// How many of last frame's neighbouring reservoirs one pixel borrows from, and the radius of that
// neighbourhood in render-resolution texels.
public static const uint RIS_SPATIAL_NEIGHBOURS = 3u;
public static const float RIS_SPATIAL_RADIUS_PX = 20.0;

// Spatial reuse: merge last frame's reservoirs from RIS_SPATIAL_NEIGHBOURS random texels inside a disc of
// RIS_SPATIAL_RADIUS_PX around this pixel's reprojected texel, so a pixel that drew a poor candidate this
// frame can still end up on the emitter its surroundings agreed on.
//
// Neighbours come from the PREVIOUS frame's image, not this one's: a raygen dispatch has no global barrier,
// so this frame's neighbours may not have written their reservoir yet. Every borrowed sample therefore
// crosses the same generation boundary the temporal merge does, and goes through the translation table for
// the same reason.
//
// Each neighbour is trusted with at most one frame's worth of its own candidates, so no single neighbour
// can dominate the survivor and the accumulated W cannot run away the way an uncapped history's does.
//
// This is the biased form of spatial reuse, matching ReSTIR's biased mode: a neighbour's proposal pdf
// covers its own cell of the light grid rather than this pixel's, and no visibility ray is traced for a
// borrowed sample, so the survivor can be one the neighbour could see and this point cannot. The visible
// cost of that trade is darkening at occlusion boundaries, which is what the depth and normal gates in
// storedReservoirAt limit.
//
// worldPush.risTemporalReuse gates this too, not just risTemporal: every borrowed sample comes from a
// previous frame, so the switch means "reuse last frame's reservoirs at all" and turning it off has to
// leave a pixel with nothing but this frame's own candidates.
public ReservoirPair risSpatial(ReservoirPair cur, uint2 pix, float3 hitPos, float3 n,
                                float3 v, float3 rd, float3 diffAlb, float3 F0, float rough,
                                float sss, inout uint seed) {
    ReservoirPair best = cur;
    if (worldPush.risTemporalReuse == 0u) {
        return best;
    }
    bool singleLayer = (worldPush.flags & WORLD_FLAG_RIS_SINGLE_LAYER) != 0u;
    uint backupSeed = seed ^ 0x51ed270bu;
    backupSeed = pcg(backupSeed);
    float2 centre;
    uint2 size;
    gMotion.GetDimensions(size.x, size.y);
    if (!prevTexelOf(pix, centre)) {
        return best;
    }
    for (uint j = 0u; j < RIS_SPATIAL_NEIGHBOURS; j++) {
        // A random point in the disc rather than a fixed box around the pixel: deterministic neighbour
        // patterns read as tile-shaped lighting noise.
        float angle = rndf(seed) * 6.28318530718;
        float radius = RIS_SPATIAL_RADIUS_PX * sqrt(rndf(seed));
        int2 texel = int2(centre + float2(cos(angle), sin(angle)) * radius);
        if (texel.x < 0 || texel.y < 0 || texel.x >= int(size.x) || texel.y >= int(size.y)) {
            continue;
        }
        Reservoir stream;
        if (storedReservoirAt(0, uint2(texel), hitPos, n, v, rd, diffAlb, F0, rough, sss, stream)) {
            reuseInto(best.primary, stream, min(stream.M, cur.primary.M), seed);
        }
        if (!singleLayer
                && storedReservoirAt(1, uint2(texel), hitPos, n, v, rd, diffAlb, F0, rough, sss,
                        stream)) {
            reuseInto(best.backup, stream, min(stream.M, cur.backup.M), backupSeed);
        }
    }
    return best;
}

public struct ShadedReservoir {
    public float3 radiance;
    // One bit per layer whose shadow ray was traced and came back fully occluded, so the caller can drop
    // that layer's stored history. A layer that was empty, or whose p-hat vanished at this receiver, is
    // not marked: it has nothing worth invalidating.
    public uint occluded;
    // Shadow rays this call actually traced (zero when shadowSkipDepth skipped them), so the raygen can
    // report an exact mean per traced pixel instead of re-deriving the depth condition at the call site.
    public uint shadowRays;
    // The primary layer's ray was traced: the failure rate's denominator.
    public bool primaryTested;
    // The primary layer's ray was traced and came back fully occluded.
    public bool primaryFailed;
    // The primary failed and the backup's ray then returned visible light: the pair rescued a pixel that
    // would otherwise have shaded black.
    public bool backupRescued;
};

// Shade a finalized pair: recompute the primary survivor's contribution at (hitPos,n,v) and cast its
// shadow ray. Only when that ray comes back fully occluded is the backup's ray cast, so an unoccluded
// pixel still pays exactly one ray and an occluded one pays two. Each ray serves whichever term fired
// for its survivor (front BRDF, twoSided billboard, or SSS backscatter) — the origin is biased toward
// the sample's side of the surface.
//
// Choosing the layer by the primary's visibility is a biased estimator: a pixel whose primary is hidden
// reports the backup's W instead of zero, so occluder silhouettes brighten instead of darkening. That is
// the intended trade — the second ray is spent only where the primary's own answer would have been
// black, and the backup is a genuine reservoir sample rather than an arbitrary guess.
public ShadedReservoir shadeReservoirPair(ReservoirPair pair, uint2 pixel, float3 hitPos, float3 n,
                                          float3 v, float3 rd, float3 diffAlb, float3 F0, float rough,
                                          bool twoSided, float sss, int hitDepth, uint candidateCount,
                                          float localProbability, float ps) {
    ShadedReservoir out;
    out.radiance = float3(0.0, 0.0, 0.0);
    out.occluded = 0u;
    out.shadowRays = 0u;
    out.primaryTested = false;
    out.primaryFailed = false;
    out.backupRescued = false;
    for (int layer = 0; layer < 2; layer++) {
        Reservoir s;
        if (layer == 0) {
            s = pair.primary;
        } else {
            s = pair.backup;
        }
        if (s.W <= 0.0 || s.phat <= 0.0) {
            continue;
        }
        // A backup holding the identical emitter point has the same visibility as the primary, so its ray
        // could only repeat the answer the primary already gave.
        if (layer == 1 && pair.primary.W > 0.0 && resSameSample(pair.primary, s)) {
            break;
        }
        float phat;
        float3 contrib = evalSampleContrib(s.pos, s.lnrm, s.le, s.area, hitPos, n, v, rd,
                diffAlb, F0, rough, twoSided, sss, phat);
        if (phat <= 0.0) {
            continue;
        }
        // Pick the shadow-ray origin on the sample's side of the surface FIRST, then measure the ray from
        // that origin — measuring dist from hitPos while tracing from the biased origin shifts the ray tip
        // up to SURF_BIAS*ndl toward the emitter plane, beating the 0.001*dist stop-short margin for lights
        // closer than ~SURF_BIAS/0.001 blocks -> shadow ray hits the emitter's own face -> per-texel black.
        float side = dot(n, s.pos - hitPos) >= 0.0 ? 1.0 : -1.0;
        float3 origin = hitPos + side * n * SURF_BIAS;
        float3 toL = s.pos - origin;
        float dist = length(toL);
        // Deeper vertices may skip the ray: their emitter light is indirect and dim, so losing its
        // occlusion reads as slightly leaked far-bounce glow, while each traced ray stalls the whole warp.
        bool traced = worldPush.shadowSkipDepth == 0u
                || uint(max(hitDepth, 0)) < worldPush.shadowSkipDepth;
        float3 vis = float3(1.0);
        if (traced) {
            out.shadowRays++;
            if (layer == 0) {
                out.primaryTested = true;
            }
            // Stop just short of the sample point so the ray doesn't self-occlude on the emitter's own face.
            VisibilityResult shadow = visibility(origin, toL / dist, dist * 0.999);
            vis = shadow.transmittance;
        }
        // Partial transmittance (coloured glass, fog) is a real contribution, not an occlusion: accept it
        // rather than paying a second ray for a dimmer but non-zero answer.
        if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
            // Apportion this sample against the continuation lobe that could have reached the same
            // emitter. The reservoir's target stays unweighted, so reuse and the W = wSum/(M*p-hat) form
            // are untouched; the balance weight only scales the one direction being shaded.
            float mis = emitterLightMisWeight(pixel, hitPos, s.pos, s.lightIndex, n, v, diffAlb, F0, rough,
                    ps, twoSided, candidateCount, localProbability);
            out.radiance = contrib * vis * s.W * mis;
            out.backupRescued = layer == 1 && out.primaryFailed;
            return out;
        }
        out.occluded |= 1u << uint(layer);
        if (layer == 0 && traced) {
            out.primaryFailed = true;
        }
    }
    return out;
}

// TLAS instance-mask bits (set on the Java side, ANDed against these per-ray cull masks):
//   bit 0 (0x01) — secondary rays: shadows, GI bounces, reflections.
//   bit 1 (0x02) — the primary camera ray.
// Terrain / entities / block entities keep 0xFF (both bits). Particles use 0x02: primary-visible

#ifndef CAUSTICA_NO_PROBE_PATH
// --- Indirect radiance probes -------------------------------------------------------------
// Camera-centred world-space L1 SH grid. A probe stores the radiance leaving the surface it sits on,
// refreshed every frame from that surface's own screen pixel; the indirect walk samples the grid at its
// first indirect vertex, so the second and later bounces of a camera path cost one trilinear gather
// instead of another traced continuation. The grid keeps two copies: the frame writes the copy opposite
// worldPush.probeParity and every query reads the copy probeParity names, so a path never sees a probe
// that this frame has only half refreshed.

public static const uint PROBE_DIM_X = 48u;
public static const uint PROBE_DIM_Y = 16u;
public static const uint PROBE_DIM_Z = 48u;
public static const uint PROBE_COUNT = PROBE_DIM_X * PROBE_DIM_Y * PROBE_DIM_Z;
public static const uint PROBE_BYTES = 64u;
// Radiance is stored in the pre-exposure units outImage holds, so a query can add it to the walk as it is.
public static const float PROBE_SH_C0 = 0.282095;
public static const float PROBE_SH_C1 = 0.488603;

public struct ProbeSH {
    public float4 shR;
    public float4 shG;
    public float4 shB;
    // x confidence 0..1, y unused, z the frame of the last accepted sample, w unused.
    public float4 meta;
};

float probeShChannel(float4 sh, float3 n) {
    return sh.x * PROBE_SH_C0 + PROBE_SH_C1 * dot(sh.yzw, float3(n.y, n.z, n.x));
}

float3 probeShRadiance(ProbeSH probe, float3 n) {
    // A single-direction EMA leaves the L1 lobe free to go negative on the side the sample did not see;
    // the gather below clamps instead of subtracting light.
    return max(float3(probeShChannel(probe.shR, n),
                      probeShChannel(probe.shG, n),
                      probeShChannel(probe.shB, n)), float3(0.0));
}

// A probe slot is addressed by world cell, not by window position: the same cell always lands in the
// same slot, so moving the camera does not reassign contents already stored. Slots wrap modulo the grid
// dims, and meta.y carries the cell tag so a slot reused by a cell one period away is rejected instead
// of answering with another place's radiance.
uint probeSlotOf(int3 cell) {
    int3 dims = int3(int(PROBE_DIM_X), int(PROBE_DIM_Y), int(PROBE_DIM_Z));
    int3 m = cell % dims;
    m = m + int3(m.x < 0 ? dims.x : 0, m.y < 0 ? dims.y : 0, m.z < 0 ? dims.z : 0);
    return uint(m.z) * PROBE_DIM_X * PROBE_DIM_Y + uint(m.y) * PROBE_DIM_X + uint(m.x);
}

uint probeTagOf(int3 cell) {
    return (uint(cell.x + 512) & 1023u) | ((uint(cell.y + 512) & 1023u) << 10)
            | ((uint(cell.z + 512) & 1023u) << 20);
}

// First cell of the camera window, in the same rebased space the probes and paths use.
int3 probeWindowBase() {
    float cellSize = max(worldPush.probeOrigin.w, 1.0e-3);
    return int3(int(floor(worldPush.probeOrigin.x / cellSize + 0.5)),
                int(floor(worldPush.probeOrigin.y / cellSize + 0.5)),
                int(floor(worldPush.probeOrigin.z / cellSize + 0.5)));
}

// Refresh the probe this pixel owns. Only the first PROBE_COUNT pixels of the dispatch take part; the
// rest return immediately. The probe is valid when its centre projects inside the frame and lands on the
// surface the depth guide reports there, which rejects probes inside geometry or outside the view.
public void updateProbeCache(uint2 pix, uint2 dimensions) {
    if (worldPush.probeEnabled == 0u) {
        return;
    }
    uint probeIndex = uint(pix.y) * dimensions.x + uint(pix.x);
    if (probeIndex >= PROBE_COUNT) {
        return;
    }
    uint3 offset = uint3(probeIndex % PROBE_DIM_X,
                         (probeIndex / PROBE_DIM_X) % PROBE_DIM_Y,
                         probeIndex / (PROBE_DIM_X * PROBE_DIM_Y));
    int3 cell = probeWindowBase() + int3(offset);
    float cellSize = max(worldPush.probeOrigin.w, 1.0e-3);
    float3 probePos = worldPush.probeOrigin.xyz + (float3(offset) + 0.5) * cellSize;

    // Ping-pong: the write half is the one no query is reading this frame, and the previous contents it
    // blends with are the same half's own last write.
    uint writeHalf = worldPush.probeParity != 0u ? 0u : PROBE_COUNT;
    uint readHalf = worldPush.probeParity != 0u ? PROBE_COUNT : 0u;
    uint slot = probeSlotOf(cell);
    uint64_t writeAddr = worldPush.probeGridAddr
            + uint64_t((writeHalf + slot) * PROBE_BYTES);
    uint64_t readAddr = worldPush.probeGridAddr
            + uint64_t((readHalf + slot) * PROBE_BYTES);
    ProbeSH previous = ConstPtr<ProbeSH>(readAddr)[0];
    // A wrapped slot may hold a cell one period away; its radiance must not seed this cell's average.
    if (uint(previous.meta.y) != probeTagOf(cell)) {
        previous = ProbeSH(float4(0.0), float4(0.0), float4(0.0), float4(0.0, 0.0, 0.0, 0.0));
    }

    bool valid = false;
    float3 radiance = float3(0.0);
    float3 towardEye = float3(0.0, 1.0, 0.0);
    // curViewProj is camera-relative, so the probe is projected from its offset to the eye.
    float4 clip = mul(worldPush.curViewProj, float4(probePos - worldPush.camOffset, 1.0));
    if (clip.w > 1.0e-4) {
        float2 uv = clip.xy / clip.w * 0.5 + 0.5;
        if (all(uv >= 0.0) && all(uv < 1.0)) {
            uint2 screenPix = uint2(clamp(uv * float2(dimensions), float2(0.0),
                                          float2(dimensions) - 1.0));
            // The probe is valid when the surface the pixel shows sits within a cell and a half of it:
            // that is the neighbourhood whose radiance a probe at this corner can speak for. A raw depth
            // comparison would be meaningless here, because the probe sits up to a cell off the surface
            // and reversed-Z depth is not linear in distance.
            float2 ndc = (float2(screenPix) + 0.5) / float2(dimensions) * 2.0 - 1.0;
            float4 surfaceH = mul(worldPush.invViewProj, float4(ndc, gDepth[screenPix], 1.0));
            float3 surface = surfaceH.xyz / surfaceH.w;
            if (length(surface - (probePos - worldPush.camOffset)) <= cellSize * 3.0) {
                radiance = outImage[screenPix].rgb * (1.0 / max(worldPush.preExposure, 1.0e-6));
                towardEye = normalize(worldPush.camOffset - probePos);
                valid = true;
            }
        }
    }

    float confidence = previous.meta.x;
    if (valid) {
        // First sighting snaps harder so a probe lights up within a few frames; after that the refresh
        // is slow enough to average the pixel's own noise.
        float alpha = confidence < 0.05 ? 0.5 : 0.125;
        float4 basis = float4(PROBE_SH_C0, PROBE_SH_C1 * towardEye.yzx);
        ProbeSH updated;
        updated.shR = previous.shR * (1.0 - alpha) + radiance.r * basis * alpha;
        updated.shG = previous.shG * (1.0 - alpha) + radiance.g * basis * alpha;
        updated.shB = previous.shB * (1.0 - alpha) + radiance.b * basis * alpha;
        updated.meta = float4(min(1.0, confidence + 0.25), asfloat(probeTagOf(cell)),
                float(worldPush.frameIndex), 0.0);
        Ptr<ProbeSH>(writeAddr)[0] = updated;
    } else if (float(worldPush.frameIndex) - previous.meta.z > 120.0) {
        // Age-based expiry: a probe is only stale once nothing has refreshed it for two seconds.
        // Decaying on every missed screen projection would erase the ray fill's confidence, because
        // every probe has exactly one screen owner and unseen probes always miss that projection.
        ProbeSH decayed = previous;
        decayed.meta.x = confidence * 0.9;
        Ptr<ProbeSH>(writeAddr)[0] = decayed;
    }
}

// Trilinear gather of the eight probes around p, evaluated against n. The sum is confidence-weighted,
// so a texel whose probes are stale or absent pulls the result toward the live path instead of the
// cache.
public float3 sampleProbeRadiance(float3 p, float3 n, out float confidence) {
    confidence = 0.0;
    if (worldPush.probeEnabled == 0u) {
        return float3(0.0);
    }
    float cellSize = max(worldPush.probeOrigin.w, 1.0e-3);
    float3 grid = (p - worldPush.probeOrigin.xyz) / cellSize - 0.5;
    int3 base = int3(floor(grid));
    float3 frac = grid - float3(base);
    int3 windowBase = probeWindowBase();
    uint readBase = worldPush.probeParity != 0u ? PROBE_COUNT : 0u;

    float3 sum = float3(0.0);
    float weights = 0.0;
    for (int dz = 0; dz < 2; dz++) {
        for (int dy = 0; dy < 2; dy++) {
            for (int dx = 0; dx < 2; dx++) {
                int3 corner = base + int3(dx, dy, dz);
                if (any(corner < int3(0)) || corner.x >= int(PROBE_DIM_X)
                        || corner.y >= int(PROBE_DIM_Y) || corner.z >= int(PROBE_DIM_Z)) {
                    continue;
                }
                float3 weight = float3(dx != 0 ? frac.x : 1.0 - frac.x,
                                       dy != 0 ? frac.y : 1.0 - frac.y,
                                       dz != 0 ? frac.z : 1.0 - frac.z);
                float w = weight.x * weight.y * weight.z;
                if (w <= 0.0) {
                    continue;
                }
                int3 worldCell = windowBase + corner;
                uint index = probeSlotOf(worldCell);
                ProbeSH probe = ConstPtr<ProbeSH>(worldPush.probeGridAddr
                        + uint64_t((readBase + index) * PROBE_BYTES))[0];
                if (uint(probe.meta.y) != probeTagOf(worldCell)) {
                    continue;
                }
                float probeConfidence = clamp(probe.meta.x, 0.0, 1.0);
                sum += probeShRadiance(probe, n) * (w * probeConfidence);
                weights += w * probeConfidence;
            }
        }
    }
    confidence = weights;
    return weights > 1.0e-4 ? sum / weights : float3(0.0);
}

// True when p lies inside the probe grid. The cutoff uses this instead of a confidence test: a
// per-lane confidence threshold makes neighbouring lanes disagree, and a wave that keeps one
// tracing lane pays for the whole continuation anyway. Grid membership changes only across cells,
// so lanes in a warp usually agree and the break actually removes work.
public bool probeGridContains(float3 p) {
    float3 grid = (p - worldPush.probeOrigin.xyz) / max(worldPush.probeOrigin.w, 1.0e-3);
    return all(grid >= float3(0.0)) && all(grid < float3(float(PROBE_DIM_X), float(PROBE_DIM_Y), float(PROBE_DIM_Z)));
}

// Amortized probe-ray fill.
//
// The screen-space writeback can only refresh probes whose projected pixel is visible, and most
// bounce-1 vertices sit on surfaces the camera cannot see. A small, rotating subset of rays therefore
// samples the grid directly from the probe centres: each frame traces PROBE_RAY_COUNT rays spread over
// the grid, so every probe is revisited once per PROBE_COUNT / PROBE_RAY_COUNT frames. The samples are
// isotropic (a probe in air has no hemisphere), shaded with the same emitter NEE the path vertex uses,
// and folded into the same ping-pong half as the screen writeback.
public static const uint PROBE_RAY_COUNT = 2048u;
public static const float PROBE_RAY_GAIN = 4.0;

public void fillProbeRay(uint2 pix, uint2 dimensions) {
    if (worldPush.probeEnabled == 0u) {
        return;
    }
    uint pixelIndex = uint(pix.y) * dimensions.x + uint(pix.x);
    if (pixelIndex < PROBE_COUNT || pixelIndex >= PROBE_COUNT + PROBE_RAY_COUNT) {
        return;
    }
    uint raySlot = pixelIndex - PROBE_COUNT;
    uint probeIndex = (raySlot + uint(worldPush.frameIndex) * PROBE_RAY_COUNT) % PROBE_COUNT;
    uint3 offset = uint3(probeIndex % PROBE_DIM_X,
                         (probeIndex / PROBE_DIM_X) % PROBE_DIM_Y,
                         probeIndex / (PROBE_DIM_X * PROBE_DIM_Y));
    int3 cell = probeWindowBase() + int3(offset);
    float cellSize = max(worldPush.probeOrigin.w, 1.0e-3);
    float3 probePos = worldPush.probeOrigin.xyz + (float3(offset) + 0.5) * cellSize;

    uint seed = probeIndex * 9781u + uint(worldPush.frameIndex) * 6271u + 17u;
    seed = pcg(seed);
    float2 u = float2(rndf(seed), rndf(seed));
    float cosTheta = u.x * 2.0 - 1.0;
    float sinTheta = sqrt(max(0.0, 1.0 - cosTheta * cosTheta));
    float phi = u.y * 6.28318530718;
    float3 dir = float3(sinTheta * cos(phi), cosTheta, sinTheta * sin(phi));

    traceRadiance(CULL_SECONDARY, probePos, 0.0, dir, 10000.0, true, 0.0, 0.0, false, false, false);
    float3 radiance;
    if (payload.hitT < 0.0) {
        radiance = payloadSky();
    } else {
        float3 hitPos = probePos + dir * payload.hitT;
        float3 albedo = payloadAlbedo();
        radiance = albedo * payloadEmission();
        if (payloadMaterial() == MATERIAL_OPAQUE) {
            float3 n = payloadNormal();
            float rough = payloadRoughness();
            float metal = payloadMetalness();
            float3 diffAlb = albedo * (1.0 - metal);
            float3 p = hitPos + n * SURF_BIAS;
            uint proposalSeed = seed ^ (probeIndex * 2654435761u);
            proposalSeed = pcg(proposalSeed);
            uint probeCandidates = 0u;
            float probeShare = 0.0;
            ReservoirPair reservoir = risInitial(pix, p, n, -dir, dir, diffAlb, payload.f0, rough,
                    false, 0.0, 0u, false, seed, proposalSeed, probeCandidates, probeShare);
            // The probe gathers the whole BRDF, so its lobe mix is the one the shader would sample: the
            // same specular share, never a delta (the probe path has no exactSpecular notion).
            float probePs = clamp(luminance(payload.f0) / (luminance(payload.f0) + luminance(diffAlb) + 1.0e-4),
                    0.1, 0.9);
            radiance += shadeReservoirPair(reservoir, pix, p, n, -dir, dir, diffAlb, payload.f0, rough,
                    false, 0.0, 0, probeCandidates, probeShare, probePs).radiance;
        }
    }

    uint writeHalf = worldPush.probeParity != 0u ? 0u : PROBE_COUNT;
    uint readHalf = worldPush.probeParity != 0u ? PROBE_COUNT : 0u;
    uint probeSlot = probeSlotOf(cell);
    uint64_t writeAddr = worldPush.probeGridAddr + uint64_t((writeHalf + probeSlot) * PROBE_BYTES);
    uint64_t readAddr = worldPush.probeGridAddr + uint64_t((readHalf + probeSlot) * PROBE_BYTES);
    ProbeSH previous = ConstPtr<ProbeSH>(readAddr)[0];
    if (uint(previous.meta.y) != probeTagOf(cell)) {
        previous = ProbeSH(float4(0.0), float4(0.0), float4(0.0), float4(0.0, 0.0, 0.0, 0.0));
    }
    ProbeSH updated;
    // The screen writeback stores one radiance direction per probe and the query weights it by about
    // 1/pi; averaging isotropic directions cancels that dipole term, so the ray samples carry the
    // reciprocal of the query kernel's self-response to keep both fills on one scale.
    float4 basis = float4(PROBE_SH_C0, PROBE_SH_C1 * dir.yzx);
    float alpha = previous.meta.x < 0.05 ? 0.5 : 0.2;
    updated.shR = lerp(previous.shR, radiance.r * basis * PROBE_RAY_GAIN, alpha);
    updated.shG = lerp(previous.shG, radiance.g * basis * PROBE_RAY_GAIN, alpha);
    updated.shB = lerp(previous.shB, radiance.b * basis * PROBE_RAY_GAIN, alpha);
    updated.meta = float4(min(1.0, previous.meta.x + 0.2), asfloat(probeTagOf(cell)),
            float(worldPush.frameIndex), 0.0);
    Ptr<ProbeSH>(writeAddr)[0] = updated;
}
#endif
