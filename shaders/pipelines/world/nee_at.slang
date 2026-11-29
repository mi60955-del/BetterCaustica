// NEE-AT: adaptive next-event estimation over the emitter light buffer.
//
// The renderer's emitter sampler has two static distributions: a power-weighted alias table over every
// light, and a per-section alias table weighted by the light's inverse squared distance to the shading
// point. Both describe where emitters *are*, not which ones actually reach a given pixel. NEE-AT replaces
// both with a pair of distributions baked on the GPU from the previous frame's own lighting results:
//
//   * a global proxy distribution whose per-light share blends the light's emitted power with how much
//     feedback that light accumulated, so lights that demonstrably pay off for the current view get more
//     of the candidate budget than distant scenery emitters of equal power;
//   * a per-tile distribution over the lights that lit the pixels of that 8x8 screen tile last frame. A
//     tile is the screen-space neighbourhood of the shading point, so sampling from it proposes lights
//     that are local in the image rather than local in the world.
//
// Neither distribution biases the estimator: each candidate multiplies its contribution by
// `1/probability`, and the probability used is exactly the one the mixture below assigned to the drawn
// light. What the distribution controls is only how the fixed candidate budget is spent.
//
// This module is imported by lighting.slang (the sampler) and by the bake compute stage, so it holds only
// definitions both sides need: the state the host publishes, the distribution reads, the sampler, and the
// feedback write. Nothing here touches the alias tables or the section grid; when the bake has not been
// published the caller keeps using the static distributions.

module nee_at;

// Only the data layout and the RNG: math.slang imports world_core, whose `pc` binding exists in the raygen
// stages but not in the bake's, and this module is shared with the bake.
import world_common;

// Returned when a distribution can provide no light. Distinct from any index into the light buffer.
public static const uint NEE_AT_NO_LIGHT = 0xFFFFFFFFu;
// Set while the tile distributions describe a usable previous frame. Cleared on the first frames after a
// resize, a teleport, or any frame that broke temporal continuity, and then the sampler draws globally.
public static const uint NEE_AT_LOCAL_HISTORY_VALID = 1u;
// Feedback record bit: this pixel's sample came from a path whose light draw is representative of the
// screen neighbourhood. Only such records are allowed into the tile distributions; a sample drawn after
// an earlier emitter draw in the same path says nothing about the tile.
public static const uint NEE_AT_FEEDBACK_COHERENT = 0x80000000u;
// Feedback weights are quantised into log2 buckets so a tile can sum them with integer atomics: summing
// buckets is monotone in summing the weights they encode, which is all a tile CDF needs. The bucket cap
// bounds the per-pixel reservoir sum so it cannot overflow.
public static const uint NEE_AT_FEEDBACK_BUCKET_MAX = 65535u;
// Exponent on the global distribution pdf in the feedback weight. Below 1 it de-emphasises lights the
// global distribution already favours, so the local distributions learn what the global one misses instead
// of mirroring it.
public static const float NEE_AT_FEEDBACK_EXPONENT = 0.65;
public static const uint NEE_AT_FEEDBACK_SLOT_COUNT = 128u;
public static const uint NEE_AT_TILE_SIZE = 8u;
// Lights whose proxy counts one scan block covers. Matches the bake's group width so a block's counts are
// reduced by a single workgroup.
public static const uint NEE_AT_SCAN_BLOCK = 64u;

// Bake phases, dispatched in this order by RtNeeAtBake. Each phase depends on every thread of the previous
// one having finished, which is what the host's compute barrier between dispatches provides.
public static const uint NEE_AT_PHASE_COLLECT_GLOBAL = 0u;
public static const uint NEE_AT_PHASE_PROXY_COUNTS = 1u;
public static const uint NEE_AT_PHASE_SCAN_BLOCKS = 2u;
public static const uint NEE_AT_PHASE_PROXY_BASES = 3u;
public static const uint NEE_AT_PHASE_FILL_PROXIES = 4u;
public static const uint NEE_AT_PHASE_BAKE_LOCAL = 5u;

// Host-published description of this frame's distributions. Field order and types are a cross-stage ABI:
// the host writes the matching generated record straight into a mapped buffer, and both the bake and the
// raygen read it back through the same address.
public struct NeeAtState {
    // Per-light proxy counts, with the total in the entry past the last light:
    // `[i].x` = proxies owned by light i, `[i].y` = where they start, `[lightCount].y` = total proxies.
    public uint64_t globalDistributionAddress;
    // One entry per NEE_AT_SCAN_BLOCK lights: the block's local prefix sum while the scan runs, then the
    // block's exclusive base once phase 3 replaces it.
    public uint64_t blockSumsAddress;
    public uint64_t proxyIndexAddress;
    // Per-tile hashed CDF: `localSlotCount` entries of (lightIndex, cumulative mass) per tile.
    public uint64_t localDistributionAddress;
    // Per-light feedback mass for the current frame. Two entries past the last light hold the picks that
    // named a light which no longer exists, and the number of usable picks the masses are normalised by.
    public uint64_t lightFeedbackAddress;
    // Per-pixel reservoir of the light that last paid off there: `.x` = light | coherent bit,
    // `.y` = log2 bucket of the selection weight it won with.
    public uint64_t pixelFeedbackAddress;
    public uint lightCount;
    public uint extentWidth;
    public uint extentHeight;
    public uint tileCountX;
    public uint tileCountY;
    public uint tileSize;
    public uint localSlotCount;
    // Emitter candidates drawn per shading vertex; the bake also uses it to size the tile CDF.
    public uint candidateCount;
    public uint flags;
    // Local draws per vertex as a fraction of the candidate count, clamped to leave one global draw.
    public float localToGlobalRatio;
    // Blend factor between the power-weighted prior and the accumulated feedback in the proxy counts.
    public float feedbackWeight;
    public uint frameIndex;
};

// Push block of every bake phase. The phase is a field rather than a separate entry point so all six
// dispatches share one descriptor set and one pipeline; the host only rewrites the push bytes.
public struct NeeAtBakePush {
    public uint64_t stateAddress;
    public uint64_t lightBufferAddress;
    // Previous generation's dense light index -> this generation's, or -1 when the light is gone.
    public uint64_t translationAddress;
    // Linear view depth of the previous frame, and the buffer this phase writes the current one into. They
    // are different halves of one allocation, so reprojection never reads a value another thread of the
    // same dispatch is still writing.
    public uint64_t depthHistoryAddress;
    public uint64_t depthTargetAddress;
    public uint phase;
    public uint translationCount;
    public float invGlobalPowerSum;
};

public NeeAtState neeAtLoadState(uint64_t address) {
    if (address == 0u) {
        NeeAtState empty = {};
        return empty;
    }
    return ((ConstPtr<NeeAtState>)address)[0];
}

// Mixing hash: maps a light index or a pixel index onto a slot sequence, and seeds the feedback
// reservoir update. Not a stream generator; draws use math.slang's pcg.
public uint neeAtHash(uint value) {
    value ^= value >> 16u;
    value *= 0x7feb352du;
    value ^= value >> 15u;
    value *= 0x846ca68bu;
    value ^= value >> 16u;
    return value;
}

// The power the static global distribution weights an emitter by. NEE-AT blends feedback with this same
// quantity, so its prior is the distribution the renderer already had.
public float neeAtLightPower(Light light) {
    return max(0.0, lightArea(light) * dot(lightRadiance(light), ACESCG_LUMA));
}

// Which tile a pixel belongs to. The bake assigns pixels to tiles with this same mapping, so a tile's
// distribution always describes the pixels that will sample it.
public uint neeAtTileIndex(NeeAtState state, uint2 pixel) {
    if (state.tileCountX == 0u || state.tileCountY == 0u) return 0u;
    uint size = max(state.tileSize, 1u);
    uint2 tile = min(pixel / size, uint2(state.tileCountX - 1u, state.tileCountY - 1u));
    return tile.y * state.tileCountX + tile.x;
}

// Number of the per-vertex candidates taken from the tile distribution. The global distribution always
// keeps at least one draw: it is the only distribution guaranteed to cover every light, and a tile whose
// CDF happens to hold a single light would otherwise freeze the pixel onto it.
public uint neeAtLocalCandidateCount(NeeAtState state, uint candidateCount) {
    uint count = max(candidateCount, 1u);
    float ratio = saturate(state.localToGlobalRatio);
    return min(uint(float(count - 1u) * ratio + 0.75), count - 1u);
}

public uint neeAtProxyTotal(NeeAtState state) {
    if (state.globalDistributionAddress == 0u || state.lightCount == 0u) return 0u;
    ConstPtr<uint2> entries = (ConstPtr<uint2>)state.globalDistributionAddress;
    return entries[state.lightCount].y;
}

// Probability the global distribution assigns to one light.
public float neeAtGlobalPdf(NeeAtState state, uint lightIndex, uint total) {
    if (total == 0u || lightIndex >= state.lightCount) return 0.0;
    ConstPtr<uint2> entries = (ConstPtr<uint2>)state.globalDistributionAddress;
    return float(entries[lightIndex].x) / float(total);
}

// Mass of one tile slot: the running CDF difference that slot contributes.
float neeAtLocalSlotMass(ConstPtr<uint2> entries, uint slot) {
    uint cumulative = entries[slot].y;
    uint before = slot == 0u ? 0u : entries[slot - 1u].y;
    if (cumulative < before) return 0.0;
    return float(cumulative - before);
}

// Probability the tile distribution assigns to one light. The CDF is stored in hash order, so a light is
// found by probing forward from its home slot; the loop stops at the first empty slot, which is what the
// bake leaves behind a run of insertions.
public float neeAtLocalPdf(NeeAtState state, uint base, uint total, uint lightIndex) {
    if (total == 0u || state.localSlotCount == 0u) return 0.0;
    ConstPtr<uint2> entries = (ConstPtr<uint2>)state.localDistributionAddress;
    uint slotCount = state.localSlotCount;
    uint slot = neeAtHash(lightIndex) % slotCount;
    for (uint probe = 0u; probe < slotCount; probe++) {
        uint entry = base + slot;
        uint stored = entries[entry].x;
        if (stored == NEE_AT_NO_LIGHT) return 0.0;
        if (stored == lightIndex) return neeAtLocalSlotMass(entries, entry) / float(total);
        slot = (slot + 1u) % slotCount;
    }
    return 0.0;
}

// The proxy array already encodes the global distribution, so a draw is one indexed load and lanes that
// draw different lights take the same code path.
public uint neeAtSampleGlobal(NeeAtState state, uint total, float randomValue) {
    if (total == 0u || state.proxyIndexAddress == 0u) return NEE_AT_NO_LIGHT;
    ConstPtr<uint> proxies = (ConstPtr<uint>)state.proxyIndexAddress;
    return proxies[min(uint(randomValue * float(total)), total - 1u)];
}

// Binary search over the tile's cumulative masses. Slots with no mass share their predecessor's value, so
// the first slot whose cumulative exceeds the target is the drawn light.
public uint neeAtSampleLocal(NeeAtState state, uint base, uint total, float randomValue) {
    if (total == 0u || state.localSlotCount == 0u) return NEE_AT_NO_LIGHT;
    ConstPtr<uint2> entries = (ConstPtr<uint2>)state.localDistributionAddress;
    uint target = min(uint(randomValue * float(total)), total - 1u);
    uint low = 0u;
    uint high = state.localSlotCount - 1u;
    while (low < high) {
        uint mid = (low + high) >> 1u;
        if (entries[base + mid].y > target) high = mid;
        else low = mid + 1u;
    }
    return entries[base + low].x;
}

// Distribution state for all candidate draws at one shading vertex. Immutable by construction: the
// candidate budget split, the proxy total and the tile base are read once, so every candidate of a vertex
// is weighted against the same mixture.
public struct NeeAtSamplingContext {
    public NeeAtState state;
    public bool valid;
    public uint tileIndex;
    public uint globalTotal;
    public uint localBase;
    public uint localTotal;
    public uint localDrawCount;
    public uint globalDrawCount;
    public float localFraction;
    public float globalFraction;
};

public NeeAtSamplingContext neeAtSamplingContext(NeeAtState state, uint2 pixel, uint candidateCount,
        bool allowLocal) {
    NeeAtSamplingContext context = {};
    context.state = state;
    if (state.lightCount == 0u) return context;
    context.globalTotal = neeAtProxyTotal(state);
    if (context.globalTotal == 0u) return context;
    context.valid = true;
    if (allowLocal && (state.flags & NEE_AT_LOCAL_HISTORY_VALID) != 0u
            && state.localSlotCount != 0u && state.localDistributionAddress != 0u
            && state.tileCountX != 0u && state.tileCountY != 0u) {
        context.tileIndex = neeAtTileIndex(state, pixel);
        context.localBase = context.tileIndex * state.localSlotCount;
        ConstPtr<uint2> entries = (ConstPtr<uint2>)state.localDistributionAddress;
        context.localTotal = entries[context.localBase + state.localSlotCount - 1u].y;
    }
    uint count = max(candidateCount, 1u);
    context.localDrawCount = context.localTotal != 0u ? neeAtLocalCandidateCount(state, count) : 0u;
    context.globalDrawCount = count - context.localDrawCount;
    context.localFraction = float(context.localDrawCount) / float(count);
    context.globalFraction = float(context.globalDrawCount) / float(count);
    return context;
}

public bool neeAtLocalAvailable(NeeAtSamplingContext context) {
    return context.localDrawCount != 0u && context.localTotal != 0u;
}

// Draw candidate `candidateIndex` of this vertex. The first `localDrawCount` candidates come from the
// tile, the rest from the global proxy array, which makes the per-candidate selection probability exactly
// the mixture neeAtProposalPdf reports.
//
// The global fallback below is unreachable as long as `localDrawCount` is derived the way
// neeAtSamplingContext derives it: a tile is only drawn from when its total mass is nonzero, and a
// nonzero total always covers the target of neeAtSampleLocal. Were it reachable it would double-charge the
// global share and bias the reservoir, so the two must stay tied together.
public uint neeAtSampleLight(NeeAtSamplingContext context, uint candidateIndex, inout uint seed) {
    if (!context.valid) return NEE_AT_NO_LIGHT;
    if (candidateIndex < context.localDrawCount) {
        uint light = neeAtSampleLocal(context.state, context.localBase, context.localTotal, rndf(seed));
        if (light != NEE_AT_NO_LIGHT) return light;
    }
    return neeAtSampleGlobal(context.state, context.globalTotal, rndf(seed));
}

// Selection probability of one light under the mixture. This is the divisor the reservoir stores the
// candidate's contribution against, so it has to describe the draw above exactly: a light reachable only
// through the global array is charged only the global share.
public float neeAtProposalPdf(NeeAtSamplingContext context, uint lightIndex) {
    if (!context.valid || lightIndex >= context.state.lightCount) return 0.0;
    float pdf = 0.0;
    if (context.globalDrawCount != 0u) {
        pdf += context.globalFraction * neeAtGlobalPdf(context.state, lightIndex, context.globalTotal);
    }
    if (neeAtLocalAvailable(context)) {
        pdf += context.localFraction
                * neeAtLocalPdf(context.state, context.localBase, context.localTotal, lightIndex);
    }
    return pdf;
}

// Quantise a feedback weight onto a log2 scale. A weight of 1 bucket-resolution step is 1/1024 of an
// octave, so the buckets track the weight to better than a factor of two across the whole range a
// contribution can take.
public uint neeAtFeedbackBucket(float weight) {
    if (!(weight > 0.0) || !isfinite(weight)) return 1u;
    float buckets = log2(1.0 + min(weight, 1.0e12)) * 1024.0;
    return 1u + min(uint(buckets), NEE_AT_FEEDBACK_BUCKET_MAX - 1u);
}

// Record what actually lit this pixel, so the next bake can bias its distributions towards it.
//
// The stored light is replaced stochastically: a candidate's chance of taking the slot is
// weight/(stored + weight), which keeps one bright frame from pinning the tile for the rest of the
// session. The weight divides by the global pdf raised to NEE_AT_FEEDBACK_EXPONENT, so lights that the
// static power prior under-serves are worth more feedback than the ones it already favours.
public void neeAtAccumulateFeedback(NeeAtState state, uint2 pixel, uint lightIndex, float contribution,
        bool coherent) {
    if (state.pixelFeedbackAddress == 0u || state.lightCount == 0u
            || pixel.x >= state.extentWidth || pixel.y >= state.extentHeight) {
        return;
    }
    if (lightIndex >= state.lightCount || !(contribution > 0.0) || !isfinite(contribution)) return;
    uint total = neeAtProxyTotal(state);
    if (total == 0u) return;
    float globalPdf = max(neeAtGlobalPdf(state, lightIndex, total), 1.0e-12);
    uint weight = neeAtFeedbackBucket(contribution / pow(globalPdf, NEE_AT_FEEDBACK_EXPONENT));
    DevicePtr<uint2> feedback = (DevicePtr<uint2>)state.pixelFeedbackAddress;
    uint pixelIndex = pixel.y * state.extentWidth + pixel.x;
    uint2 stored = feedback[pixelIndex];
    uint accumulated = min(stored.y, NEE_AT_FEEDBACK_BUCKET_MAX);
    if (accumulated > NEE_AT_FEEDBACK_BUCKET_MAX - weight) accumulated = NEE_AT_FEEDBACK_BUCKET_MAX;
    else accumulated += weight;
    uint flags = coherent ? NEE_AT_FEEDBACK_COHERENT : 0u;
    uint selectionSeed = neeAtHash(pixelIndex ^ state.frameIndex ^ lightIndex ^ stored.y) | 1u;
    if (rndf(selectionSeed) * float(accumulated) < float(weight)) {
        feedback[pixelIndex] = uint2(lightIndex | flags, weight);
    }
}
