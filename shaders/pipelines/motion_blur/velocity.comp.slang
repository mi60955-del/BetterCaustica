// Per-pixel weighted motion velocity in display pixels, with camera and object motion separated.
//
// The guide motion vector stores (previous screen position - current screen position) in render
// pixels, combining camera motion with each surface's own displacement. Splitting it lets the player
// scale turning/walking blur (cameraStrength) independently of moving-object blur (objectStrength):
// camera velocity reprojects the pixel's unprojected hit position through the previous camera matrix,
// and object velocity is the remainder of the guide vector.
//
// Strengths multiply a full frame-interval displacement: 0.5 integrates over half the frame interval
// (a 180-degree cinema shutter), 1.0 over the whole interval. The combined vector is capped at
// maxBlurPixels so a fast whip-pan cannot smear across half the frame.

import display_common;
import velocity_bindings;

[[vk::push_constant]] MotionBlurPush pc;

// Rejects NaN as well as absurd magnitudes without needing isinf capability instructions.
float2 finiteVec2(float2 v) {
    return (abs(v.x) < 1.0e6 && abs(v.y) < 1.0e6) ? v : float2(0.0);
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    int2 pix = int2(dispatchId.xy);
    uint w, h;
    velocityOut.GetDimensions(w, h);
    if (pix.x >= int(w) || pix.y >= int(h)) {
        return;
    }

    float2 displaySize = float2(w, h);
    float2 renderSize = max(pc.renderTexels, float2(1.0));
    float2 uv = (float2(pix) + 0.5) / displaySize;
    int2 guidePix = clamp(int2(uv * renderSize), int2(0), int2(renderSize) - int2(1));

    float2 totalMotionRender = finiteVec2(motionGuide[guidePix]);
    float rawDepth = depthGuide[guidePix];
    float2 camMotionRender;
    float2 objMotionRender;

    if (rawDepth <= 1.0e-6) {
        // Sky has no object-relative displacement: its guide motion is pure camera motion.
        camMotionRender = totalMotionRender;
        objMotionRender = float2(0.0);
    } else {
        float2 ndc = uv * 2.0 - 1.0;
        float4 rel = mul(pc.invCurViewProj, float4(ndc, rawDepth, 1.0));
        float3 pCamRel = abs(rel.w) > 1.0e-12 ? rel.xyz / rel.w : float3(0.0);
        float4 prevCamClip = mul(pc.prevViewProj, float4(pCamRel + pc.camDelta.xyz, 1.0));
        if (prevCamClip.w > 1.0e-5 && abs(prevCamClip.w) < 1.0e6) {
            camMotionRender = finiteVec2(
                    (prevCamClip.xy / prevCamClip.w - ndc) * 0.5 * renderSize);
        } else {
            camMotionRender = float2(0.0);
        }
        objMotionRender = totalMotionRender - camMotionRender;
    }

    // Convert render-pixel displacement into display pixels via UV so any RR upscaling factor applies.
    float2 toDisplay = displaySize / renderSize;
    float2 velocity = camMotionRender * toDisplay * max(pc.cameraStrength, 0.0)
            + objMotionRender * toDisplay * max(pc.objectStrength, 0.0);
    velocity = finiteVec2(velocity);
    float len = length(velocity);
    float maxBlur = max(pc.maxBlurPixels, 0.0);
    if (len > maxBlur && len > 1.0e-5) {
        velocity *= maxBlur / len;
    }
    velocityOut[pix] = velocity;
}
