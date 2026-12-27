// Depth-aware motion blur gather over the scene-linear display source.
//
// Runs before the display mapper and before any UI overlay is composited: light is averaged in linear
// space (what a physical shutter integrates) and both SDR and PQ HDR outputs inherit it from the display
// mapper without a second pass. HUD, menus and crosshair are composited later and stay sharp.
//
// Two neighbouring taps on different depth layers are treated by occlusion, not averaged blindly:
//  - same layer (within DEPTH_TOLERANCE relative range): full weight;
//  - a nearer surface: contributes only over the part of the line its own blur disc reaches, which lets
//    a passing object lay its trail over the background behind it;
//  - a farther surface: weight zero, so background and sky never bleed into a foreground object's blur.
//
// Pixels whose weighted velocity is below MIN_BLUR_PIXELS write the unmodified centre texel and skip
// the march entirely, keeping still parts of the frame bit-sharp.

import display_common;
import gather_bindings;

[[vk::push_constant]] MotionBlurPush pc;

static const float MIN_BLUR_PIXELS = 0.5;
// Relative axial-range difference still treated as one surface layer (8%).
static const float DEPTH_TOLERANCE = 0.08;
// Reversed-Z depth at or below this is sky (matches exposure_hist and god_rays).
static const float SKY_DEPTH = 1.0e-6;
// 1 / reversedZDepth is proportional to view-space range; sky sits at infinity.
static const float SKY_RANGE = 1.0e8;

// Interleaved gradient noise in [0, 1), fixed per pixel (not per frame) so the tap phase turns kernel
// banding into a stable fine pattern that does not crawl while the scene is still.
float tapPhase(int2 pix) {
    return frac(52.9829189 * frac(dot(float2(pix), float2(0.06711056, 0.00583715))));
}

float guideRange(int2 guidePix) {
    float d = depthGuide[guidePix];
    return d > SKY_DEPTH ? 1.0 / d : SKY_RANGE;
}

// Longest weighted velocity among the 2x2 tiles surrounding this pixel's continuous tile coordinate:
// max (not average) so opposite motions on either side of an edge do not cancel each other out.
float2 neighbourhoodTileVelocity(float2 uv) {
    uint tilesW, tilesH;
    tileVelocity.GetDimensions(tilesW, tilesH);
    float2 tilePos = uv * float2(tilesW, tilesH) - 0.5;
    int2 base = int2(floor(tilePos));
    // Include both floor and ceil corners of the surrounding 2x2 tile neighbourhood.
    int2 lastTile = int2(tilesW, tilesH) - 1;
    int2 t00 = clamp(base, int2(0), lastTile);
    int2 t10 = clamp(base + int2(1, 0), int2(0), lastTile);
    int2 t01 = clamp(base + int2(0, 1), int2(0), lastTile);
    int2 t11 = clamp(base + int2(1, 1), int2(0), lastTile);
    float2 best = tileVelocity[t00];
    float bestSq = dot(best, best);
    float2 candidates[3] = { tileVelocity[t10], tileVelocity[t01], tileVelocity[t11] };
    for (int i = 0; i < 3; ++i) {
        float sq = dot(candidates[i], candidates[i]);
        if (sq > bestSq) {
            bestSq = sq;
            best = candidates[i];
        }
    }
    return best;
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

    int2 size = int2(w, h);
    float2 displaySize = float2(size);
    float2 renderSize = max(pc.renderTexels, float2(1.0));
    float2 uv = (float2(pix) + 0.5) / displaySize;
    float3 centreColor = sourceImage.Load(int3(pix, 0)).rgb;

    float2 ownVelocity = velocityImage[pix];
    float2 tileVel = neighbourhoodTileVelocity(uv);
    float2 line = length(tileVel) > length(ownVelocity) ? tileVel : ownVelocity;
    float lineLen = length(line);
    if (lineLen < MIN_BLUR_PIXELS) {
        outputImage[pix] = float4(centreColor, 1.0);
        return;
    }

    float2 dir = line / lineLen;
    int2 ownGuidePix = clamp(int2(uv * renderSize), int2(0), int2(renderSize) - int2(1));
    float centreRange = guideRange(ownGuidePix);
    float centreLayerLimit = DEPTH_TOLERANCE * centreRange;

    int samples = clamp(pc.samples, 4, 128);
    float phase = tapPhase(pix);
    float3 sum = centreColor;
    float weightSum = 1.0;

    for (int i = 0; i < samples; ++i) {
        // Stratified tap within [-0.5, +0.5] of the shutter line (centred on the current instant).
        float t = ((float(i) + phase) / float(samples) - 0.5) * lineLen;
        float2 tapPos = float2(pix) + 0.5 + dir * t;
        float2 tapUv = tapPos / displaySize;
        // Off-screen taps are skipped rather than clamped: clamping would streak border colours inward.
        if (!all(tapUv >= float2(0.0)) || !all(tapUv <= float2(1.0))) {
            continue;
        }
        int2 tapGuidePix = clamp(int2(tapUv * renderSize), int2(0), int2(renderSize) - int2(1));
        float tapRange = guideRange(tapGuidePix);

        float weight;
        if (abs(tapRange - centreRange) <= max(centreLayerLimit, DEPTH_TOLERANCE * tapRange)) {
            weight = 1.0;
        } else if (tapRange < centreRange) {
            // Nearer tap: its own motion smear must reach this pixel to cover it.
            float2 tapVelocity = velocityImage[clamp(int2(tapPos), int2(0), size - int2(1))];
            float halfTapBlur = max(length(tapVelocity) * 0.5, 0.5);
            weight = saturate(halfTapBlur + 0.5 - abs(t));
        } else {
            // Farther tap sits behind this pixel's surface and is occluded from its shutter.
            weight = 0.0;
        }

        if (weight > 0.0) {
            float3 sampleColor = max(sourceImage.SampleLevel(tapUv, 0.0).rgb, float3(0.0));
            sum += weight * sampleColor;
            weightSum += weight;
        }
    }

    outputImage[pix] = float4(max(sum / weightSum, float3(0.0)), 1.0);
}
