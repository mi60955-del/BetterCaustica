// Screen-space god rays: the sun's light scattered by the air, gathered from the frame's own sky.
//
// The pass walks from every output texel toward the sun's projected screen position and accumulates
// the over-bright light it meets on the way. The medium is not simulated; what makes a beam is the
// OCCLUSION STRUCTURE of the frame. Where a canopy, a window bar or a ridge hides the sun, the sky
// behind it is absent from the line, and the wedge that points away from the sun stays dark: that
// dark wedge, next to a lit one, is the shaft. This is why the source is thresholded: a lit wall must
// not launch beams, and only light the scene produces in emitters, sun and specular passes.
//
// The gather runs at the display size divided by the host's resolution setting (a quarter by default),
// which keeps a few dozen taps per texel affordable. The taps march in UV space along the straight
// pixel line to the sun, so the beams are straight on screen; an exponential decay dims the far end of
// each line, and a per-texel random phase spreads the tap positions of neighbouring texels so what
// would be a dotted chain reads as a continuous beam.
//
// The result is scene-referred and the display mapper adds it before the tone curve, in the same place
// as the bloom and the lens flare. Its intensity is deliberately tied to the sky it gathers: a sunset's
// warm horizon throws warm beams, and an overcast day, whose sky never clears the threshold, throws
// none. `pc.sunStrength` is the host's own gate: the sun on or just outside the frame, above the
// horizon, in a dimension that has a sky.
//
// The source is gated by the depth guide, so only sky pixels launch light: a torch-lit cave wall or a
// sunlit floor never does. That gate is also what keeps the price honest: taps outside the frame are
// skipped before any fetch, and taps behind geometry pay their two reads and add nothing.

import display_common;
import bindings;

[[vk::push_constant]] GodRaysPush pc;

static const float3 ACESCG_LUMA = float3(0.2722287168, 0.6740817658, 0.0536895174);

// Exposed ACEScg luminance a sample must exceed before it launches a beam. Mid grey sits near 0.2
// and exposed white near 1 on this scale, so the base sky stays out and only the aureole around the
// sun, the brightest cloud edges and specular highlights gather; a lit wall lands at exactly zero.
static const float HOT_THRESHOLD = 1.0;

// Soft ceiling on one tap. The sun is orders of magnitude over white, and without the ceiling a single
// tap would swamp the whole gather; strictly increasing, so a brighter source still throws more light.
static const float HOT_CEILING = 32.0;

// Authored scale on the normalised gather: the sum is a mean over the taps, so this is what puts a
// fully lit line at a fraction of exposed white rather than at the source's own radiance.
static const float SHAFT_GAIN = 0.20;

// The depth guide stores reversed-Z NDC: 1 at the near plane, 0 at the far plane. At or below this
// the endpoint is sky. Must agree with the exposure histogram's own sky test.
static const float SKY_DEPTH = 1.0e-6;

uint hashUint(uint x) {
    x ^= x >> 16;
    x *= 0x7feb352du;
    x ^= x >> 15;
    x *= 0x846ca68bu;
    x ^= x >> 16;
    return x;
}

// Per-texel phase in [0,1), fixed to the pixel rather than to the frame: the pattern is then stable
// while the camera moves, which is what keeps a still scene from shimmering under the gather.
float pixelJitter(int2 pixel) {
    uint seed = uint(pixel.x) * 1973u + uint(pixel.y) * 9277u + 26699u;
    return float(hashUint(seed) >> 8) * (1.0 / 16777216.0);
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    uint width, height;
    godRayImage.GetDimensions(width, height);
    int2 pixel = int2(dispatchId.xy);
    if (uint(pixel.x) >= width || uint(pixel.y) >= height) {
        return;
    }

    float2 uv = (float2(pixel) + 0.5) / float2(width, height);
    float2 toSun = pc.sunUv - uv;
    float2 renderTexels = max(pc.renderTexels, float2(1.0, 1.0));
    int samples = clamp(pc.samples, 1, 128);
    float density = clamp(pc.density, 0.0, 1.0);
    float decay = clamp(pc.decay, 0.0, 1.0);
    float jitter = pixelJitter(pixel);

    float exposure = max(exposureImage[int2(0, 0)], 0.0);
    float3 acc = float3(0.0);
    float weight = 1.0;
    for (int i = 0; i < samples; i++) {
        float f = (float(i) + jitter) / float(samples);
        float2 pos = uv + toSun * (f * density);
        // Off-frame taps contribute nothing, not the edge texel: a clamped read would smear the border
        // colour into a beam along the frame's edge.
        if (all(pos >= float2(0.0)) && all(pos <= float2(1.0))) {
            int2 depthPixel = clamp(int2(pos * renderTexels), int2(0), int2(renderTexels) - int2(1));
            if (depthImage[depthPixel] <= SKY_DEPTH) {
                float3 exposed = max(sceneImage.SampleLevel(pos, 0.0).rgb * exposure, float3(0.0));
                float luma = dot(exposed, ACESCG_LUMA);
                // Only the part above the threshold gathers, and it keeps the source's own colour
                // instead of turning into a white mask. The soft ceiling then bounds one tap.
                float above = max(luma - HOT_THRESHOLD, 0.0);
                float3 value = exposed * (above / max(luma, 1.0e-6));
                value = value / (1.0 + value / HOT_CEILING);
                acc += value * weight;
            }
        }
        weight *= decay;
    }

    float3 rays = acc * (SHAFT_GAIN * clamp(pc.sunStrength, 0.0, 1.0) / float(samples));
    godRayImage[pixel] = float4(max(rays, float3(0.0)), 1.0);
}
