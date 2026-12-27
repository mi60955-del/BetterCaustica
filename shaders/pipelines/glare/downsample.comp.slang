// Unthresholded, energy-preserving scene pyramid for the Glare chain. Unlike the bloom pass this does
// NOT threshold or roll off highlights and does not upsample-accumulate into its levels: each level k
// holds only its own octave (display size / 2^(k+1)), so averaging octaves k..m gives clean band-limited
// PSF bands without double-counting coarse bands. Alpha carries the mip-averaged above-white excess
// luminance (max(luma - 1, 0) of the exposed source at level 0, box/downsampled thereafter) which the
// point-spread redistribution reads as its highlight mip tail.

import display_common;
import glare_common;
import downsample_bindings;

[[vk::push_constant]] GlareDownsamplePush pc;

float4 tapSource(float2 uv, float exposure, bool prefilter) {
    float4 c = srcImage.SampleLevel(uv, 0.0);
    if (!prefilter) {
        return clamp(c, float4(0.0), float4(pc.maxValue));
    }
    float3 e = clamp(c.rgb * exposure, float3(0.0), float3(pc.maxValue));
    float luma = dot(e, GLARE_ACESCG_LUMA);
    float excess = clamp(luma - GLARE_POINT_SPREAD_WHITE, 0.0, pc.maxValue);
    return float4(e, excess);
}

// 13-tap downsample filter (Jimenez, SIGGRAPH 2014 "Next Generation Post Processing in Call of Duty"):
// five overlapping 2x2 groups with weights 0.5 / 0.125*4. Linear filter, so rgba (with alpha = excess
// on levels > 0) downsamples with identical weights and zero phase bias.
float4 downsample13(float2 uv, float2 srcTexel, float exposure, bool prefilter) {
    float4 a = tapSource(uv + float2(-2.0, -2.0) * srcTexel, exposure, prefilter);
    float4 b = tapSource(uv + float2( 0.0, -2.0) * srcTexel, exposure, prefilter);
    float4 c = tapSource(uv + float2( 2.0, -2.0) * srcTexel, exposure, prefilter);
    float4 d = tapSource(uv + float2(-1.0, -1.0) * srcTexel, exposure, prefilter);
    float4 e = tapSource(uv + float2( 1.0, -1.0) * srcTexel, exposure, prefilter);
    float4 f = tapSource(uv + float2(-2.0,  0.0) * srcTexel, exposure, prefilter);
    float4 g = tapSource(uv + float2( 0.0,  0.0) * srcTexel, exposure, prefilter);
    float4 h = tapSource(uv + float2( 2.0,  0.0) * srcTexel, exposure, prefilter);
    float4 i = tapSource(uv + float2(-1.0,  1.0) * srcTexel, exposure, prefilter);
    float4 j = tapSource(uv + float2( 1.0,  1.0) * srcTexel, exposure, prefilter);
    float4 k = tapSource(uv + float2(-2.0,  2.0) * srcTexel, exposure, prefilter);
    float4 l = tapSource(uv + float2( 0.0,  2.0) * srcTexel, exposure, prefilter);
    float4 m = tapSource(uv + float2( 2.0,  2.0) * srcTexel, exposure, prefilter);

    float4 g0 = (d + e + i + j) * 0.25;
    float4 g1 = (a + b + g + f) * 0.25;
    float4 g2 = (b + c + h + g) * 0.25;
    float4 g3 = (f + g + l + k) * 0.25;
    float4 g4 = (g + h + m + l) * 0.25;
    return g0 * 0.5 + (g1 + g2 + g3 + g4) * 0.125;
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    uint width, height;
    dstImage.GetDimensions(width, height);
    int2 pixel = int2(dispatchId.xy);
    if (pixel.x >= int(width) || pixel.y >= int(height)) {
        return;
    }
    uint srcWidth, srcHeight;
    srcImage.GetDimensions(srcWidth, srcHeight);
    float2 srcTexel = 1.0 / float2(float(srcWidth), float(srcHeight));
    float2 uv = (float2(pixel) + 0.5) / float2(float(width), float(height));
    bool prefilter = pc.prefilter != 0;
    float exposure = max(exposureImage[int2(0, 0)], 0.0);
    float4 value = downsample13(uv, srcTexel, exposure, prefilter);
    dstImage[pixel] = clamp(value, float4(0.0), float4(pc.maxValue));
}
