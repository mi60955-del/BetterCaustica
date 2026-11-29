// NEE-AT bake: turn the previous frame's lighting feedback into this frame's light distributions.
//
// Six phases run as six dispatches of this one entry point, each separated by a compute barrier on the
// host, because every phase reads what the previous one wrote across the whole image and a workgroup-local
// barrier cannot express that:
//
//   0 collect global feedback     count, per light, how many pixels' feedback names it
//   1 proxy counts                blend that count with the light's power into a proxy share
//   2 scan blocks                 prefix-sum the shares in 64-light blocks
//   3 proxy bases                 combine the per-block bases into a global one
//   4 fill proxies                write the proxy array the sampler indexes
//   5 bake tiles                  build each screen tile's hash CDF from its pixels' feedback
//
// Phases 0 and 5 read `pixelFeedback`, which the raygen writes from the indirect pass, so their input is
// always the previous frame's result: the feedback written this frame has not been traced yet when the
// bake runs. Phase 5 also copies this frame's linear depth into the half of the history buffer the next
// frame reprojects against.

import world_common;
import nee_at;
import bindings;

[[vk::push_constant]] NeeAtBakePush pc;

// Proxies allocated per light. Mirrored by RtNeeAtBake.PROXY_RATIO; the proxy array is sized
// lightCount * this, and the counts below always sum to strictly less than that.
public static const uint NEE_AT_PROXY_RATIO = 12u;

// Tile scratch, reused by whichever phase the dispatch runs.
groupshared uint gLocalLights[NEE_AT_FEEDBACK_SLOT_COUNT];
groupshared uint gLocalMasses[NEE_AT_FEEDBACK_SLOT_COUNT];
groupshared uint gLocalCdf[NEE_AT_FEEDBACK_SLOT_COUNT];
groupshared uint gScanScratch[NEE_AT_SCAN_BLOCK];

// A stored feedback index belongs to the previous frame's light table. Translate it into this frame's dense
// index; a light that is gone has no proxy and its feedback is counted as unusable.
uint neeAtCurrentLight(uint previousIndex) {
    if (pc.translationAddress == 0ull || previousIndex >= pc.translationCount) return NEE_AT_NO_LIGHT;
    int current = ((ConstPtr<int>)pc.translationAddress)[previousIndex];
    return current < 0 ? NEE_AT_NO_LIGHT : uint(current);
}

// Phase 0. One thread per pixel. The two slots past the last light hold the unusable picks and the usable
// total, so phase 1 can normalise without a second reduction.
void collectGlobalFeedback(NeeAtState state, uint pixelIndex) {
    if (pixelIndex >= state.extentWidth * state.extentHeight) return;
    uint2 stored = ConstPtr<uint2>(state.pixelFeedbackAddress)[pixelIndex];
    if (stored.y == 0u) return; // this pixel has never recorded feedback
    DevicePtr<uint> counts = (DevicePtr<uint>)state.lightFeedbackAddress;
    uint previousLight = stored.x & ~NEE_AT_FEEDBACK_COHERENT;
    uint light = neeAtCurrentLight(previousLight);
    if (light == NEE_AT_NO_LIGHT || light >= state.lightCount) {
        InterlockedAdd(counts[state.lightCount], 1u);
        return;
    }
    InterlockedAdd(counts[light], 1u);
    InterlockedAdd(counts[state.lightCount + 1u], 1u);
}

// Phase 1. One thread per light. The prior is the same power share the static global alias table uses, so a
// frame with no feedback reproduces the distribution the renderer already had; feedback then tilts it.
void computeProxyCounts(NeeAtState state, uint lightIndex) {
    if (lightIndex >= state.lightCount) return;
    DevicePtr<uint2> global = (DevicePtr<uint2>)state.globalDistributionAddress;
    ConstPtr<uint> counts = ConstPtr<uint>(state.lightFeedbackAddress);
    float prior = neeAtLightPower(ConstPtr<Light>(pc.lightBufferAddress)[lightIndex])
            * pc.invGlobalPowerSum;
    uint usable = counts[state.lightCount + 1u];
    float historic = usable != 0u ? float(counts[lightIndex]) / float(usable) : 0.0;
    float pdf = saturate(lerp(prior, historic, state.feedbackWeight));
    // Every light keeps a proxy: a light that never wins feedback must stay reachable, or the distribution
    // could never discover that it became relevant.
    float budget = float(state.lightCount * (NEE_AT_PROXY_RATIO - 2u));
    uint count = max(1u, uint(ceil(budget * pdf)));
    global[lightIndex].x = count;
}

// Phase 2. One workgroup walks the lights in blocks of NEE_AT_SCAN_BLOCK, prefix-summing each block and
// keeping the block's total. The running base across blocks is phase 3's job.
void scanBlocks(NeeAtState state, uint lane) {
    DevicePtr<uint2> global = (DevicePtr<uint2>)state.globalDistributionAddress;
    DevicePtr<uint> blockSums = (DevicePtr<uint>)state.blockSumsAddress;
    uint blocks = (state.lightCount + NEE_AT_SCAN_BLOCK - 1u) / NEE_AT_SCAN_BLOCK;
    for (uint block = 0u; block < blocks; block++) {
        uint index = block * NEE_AT_SCAN_BLOCK + lane;
        gScanScratch[lane] = index < state.lightCount ? global[index].x : 0u;
        GroupMemoryBarrierWithGroupSync();
        for (uint offset = 1u; offset < NEE_AT_SCAN_BLOCK; offset <<= 1u) {
            uint add = lane >= offset ? gScanScratch[lane - offset] : 0u;
            GroupMemoryBarrierWithGroupSync();
            gScanScratch[lane] = gScanScratch[lane] + add;
            GroupMemoryBarrierWithGroupSync();
        }
        uint inclusive = gScanScratch[lane];
        // Block-local inclusive prefix; phase 3 turns it into a global base by subtracting the count and
        // adding the block base.
        if (index < state.lightCount) global[index].y = inclusive;
        if (lane == NEE_AT_SCAN_BLOCK - 1u) blockSums[block] = inclusive;
    }
}

// Phase 3. Lane 0 turns the per-block totals into bases and publishes the proxy total; the workgroup then
// rebases every light's prefix.
void computeProxyBases(NeeAtState state, uint lane) {
    DevicePtr<uint2> global = (DevicePtr<uint2>)state.globalDistributionAddress;
    DevicePtr<uint> blockSums = (DevicePtr<uint>)state.blockSumsAddress;
    uint blocks = (state.lightCount + NEE_AT_SCAN_BLOCK - 1u) / NEE_AT_SCAN_BLOCK;
    if (lane == 0u) {
        uint running = 0u;
        for (uint block = 0u; block < blocks; block++) {
            uint total = blockSums[block];
            blockSums[block] = running;
            running += total;
        }
        // The sampler reads the total from the entry past the last light, exactly as it reads the counts.
        global[state.lightCount].y = running;
    }
    GroupMemoryBarrierWithGroupSync();
    for (uint block = 0u; block < blocks; block++) {
        uint base = blockSums[block];
        uint index = block * NEE_AT_SCAN_BLOCK + lane;
        if (index < state.lightCount) {
            uint2 entry = global[index];
            entry.y = base + entry.y - entry.x;
            global[index] = entry;
        }
    }
}

// Phase 4. One thread per proxy: the owner is the last light whose base is at or below the proxy, which is
// a search over the bases phase 3 wrote.
void fillProxies(NeeAtState state, uint proxy) {
    ConstPtr<uint2> global = ConstPtr<uint2>(state.globalDistributionAddress);
    uint lightCount = state.lightCount;
    if (proxy >= global[lightCount].y) return;
    uint low = 0u;
    uint high = lightCount - 1u;
    while (low < high) {
        uint mid = (low + high + 1u) >> 1u;
        if (global[mid].y <= proxy) low = mid;
        else high = mid - 1u;
    }
    DevicePtr<uint> proxies = (DevicePtr<uint>)state.proxyIndexAddress;
    proxies[proxy] = low;
}

// Which pixel of its tile a lane owns, and whether that pixel exists.
uint2 tilePixel(NeeAtState state, uint tileIndex, uint lane, out bool inExtent) {
    uint tileSize = max(state.tileSize, 1u);
    uint2 tiles = uint2(state.tileCountX, state.tileCountY);
    uint2 tile = uint2(tileIndex % tiles.x, tileIndex / tiles.x);
    uint2 pixel = tile * tileSize + uint2(lane % tileSize, lane / tileSize);
    inExtent = pixel.x < state.extentWidth && pixel.y < state.extentHeight;
    return pixel;
}

// Insert one light's mass into the tile's hash table, summing with a light that is already there.
void insertTileLight(uint light, uint mass) {
    uint slotCount = NEE_AT_FEEDBACK_SLOT_COUNT;
    uint slot = neeAtHash(light) % slotCount;
    for (uint probe = 0u; probe < slotCount; probe++) {
        uint stored = gLocalLights[slot];
        if (stored == NEE_AT_NO_LIGHT) {
            uint observed = 0u;
            InterlockedCompareExchange(gLocalLights[slot], NEE_AT_NO_LIGHT, light, observed);
            // Re-read: another lane may have claimed the slot with a different light in between.
            stored = gLocalLights[slot];
        }
        if (stored == light) {
            InterlockedAdd(gLocalMasses[slot], mass);
            return;
        }
        slot = (slot + 1u) % slotCount;
    }
}

// Phase 5. One workgroup per tile. Each lane contributes its pixel's feedback when the history it came from
// still describes the same surface, and the workgroup's CDF becomes the tile's distribution.
//
// The depth test is a reprojection gate, not an occlusion test: the feedback at a pixel belongs to whatever
// surface was there last frame, so a pixel whose depth moved by more than its own magnitude can only carry
// a sample from a different surface and is dropped. Losing feedback this way is safe: the global
// distribution still covers every light, so the tile simply reverts to it.
void bakeTile(NeeAtState state, uint tileIndex, uint lane) {
    DevicePtr<uint2> local = (DevicePtr<uint2>)state.localDistributionAddress;
    uint base = tileIndex * state.localSlotCount;
    uint slotCount = NEE_AT_FEEDBACK_SLOT_COUNT;
    for (uint slot = lane; slot < slotCount; slot += NEE_AT_SCAN_BLOCK) {
        gLocalLights[slot] = NEE_AT_NO_LIGHT;
        gLocalMasses[slot] = 0u;
    }
    GroupMemoryBarrierWithGroupSync();

    bool inExtent;
    uint2 pixel = tilePixel(state, tileIndex, lane, inExtent);
    if (inExtent) {
        uint pixelIndex = pixel.y * state.extentWidth + pixel.x;
        float depth = depthImage[pixel];
        ((DevicePtr<float>)pc.depthTargetAddress)[pixelIndex] = depth;
        if ((state.flags & NEE_AT_LOCAL_HISTORY_VALID) != 0u) {
            uint2 size;
            motionImage.GetDimensions(size.x, size.y);
            float2 previousTexel = float2(pixel) + motionImage[pixel].xy + 0.5;
            if (previousTexel.x >= 0.0 && previousTexel.y >= 0.0
                    && previousTexel.x < float(size.x) && previousTexel.y < float(size.y)) {
                int2 previousPixel = int2(floor(previousTexel));
                float previousDepth = ((ConstPtr<float>)pc.depthHistoryAddress)[
                        uint(previousPixel.y) * state.extentWidth + uint(previousPixel.x)];
                float tolerance = 0.02 * max(depth, previousDepth);
                if (previousDepth > 0.0 && abs(depth - previousDepth) <= tolerance) {
                    uint2 stored = ConstPtr<uint2>(state.pixelFeedbackAddress)[pixelIndex];
                    uint light = neeAtCurrentLight(stored.x & ~NEE_AT_FEEDBACK_COHERENT);
                    bool coherent = (stored.x & NEE_AT_FEEDBACK_COHERENT) != 0u;
                    if (coherent && stored.y != 0u && light < state.lightCount) {
                        insertTileLight(light, stored.y);
                    }
                }
            }
        }
    }
    GroupMemoryBarrierWithGroupSync();

    // The CDF must be one running total over the slot array, so a single lane builds it while the others
    // wait; 128 dependent adds are cheaper than a second scan primitive here.
    if (lane == 0u) {
        uint running = 0u;
        for (uint slot = 0u; slot < slotCount; slot++) {
            if (gLocalLights[slot] == NEE_AT_NO_LIGHT) gLocalMasses[slot] = 0u;
            running += gLocalMasses[slot];
            gLocalCdf[slot] = running;
        }
    }
    GroupMemoryBarrierWithGroupSync();
    for (uint slot = lane; slot < slotCount; slot += NEE_AT_SCAN_BLOCK) {
        local[base + slot] = uint2(gLocalLights[slot], gLocalCdf[slot]);
    }
}

[shader("compute")]
[numthreads(NEE_AT_SCAN_BLOCK, 1, 1)]
void main(uint3 tid : SV_DispatchThreadID, uint3 gid : SV_GroupID, uint lane : SV_GroupIndex) {
    NeeAtState state = neeAtLoadState(pc.stateAddress);
    switch (pc.phase) {
    case NEE_AT_PHASE_COLLECT_GLOBAL:
        collectGlobalFeedback(state, tid.x);
        break;
    case NEE_AT_PHASE_PROXY_COUNTS:
        computeProxyCounts(state, tid.x);
        break;
    case NEE_AT_PHASE_SCAN_BLOCKS:
        scanBlocks(state, lane);
        break;
    case NEE_AT_PHASE_PROXY_BASES:
        computeProxyBases(state, lane);
        break;
    case NEE_AT_PHASE_FILL_PROXIES:
        fillProxies(state, tid.x);
        break;
    case NEE_AT_PHASE_BAKE_LOCAL:
        bakeTile(state, gid.x, lane);
        break;
    }
}
