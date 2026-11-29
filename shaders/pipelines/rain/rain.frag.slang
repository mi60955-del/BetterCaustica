// Precipitation, fragment stage: the drop's own shape, the depth test, and a premultiplied write into
// the reconstructed scene image.
//
// There is no depth attachment on this pass — the drops are drawn over the already-resolved scene and
// the only depth that exists is the guide buffer the trace wrote. That image holds the hardware depth a
// rasterizer would have stored (NDC z/w of the reversed-Z projection, near = 1, far = 0), so the test is
// the same comparison the hardware would do, just read from a texture: the drop is occluded whenever
// the scene's own depth is the larger of the two.
import rain;
import bindings;

[[vk::push_constant]] RainPush pc;

struct FragmentInput {
    float4 position : SV_Position;
    [[vk::location(0)]] float2 uv;
    [[vk::location(1)]] float opacity;
    [[vk::location(2)]] float3 radiance;
};

[shader("fragment")]
float4 main(FragmentInput input) : SV_Target0 {
    // Both shapes are resolved before either discard below: the footprint is a derivative, and a
    // derivative taken after a conditional discard is undefined for the fragments of a 2x2 quad whose
    // neighbours did not survive the test.
    //
    // The footprint is the pixel's own size in uv, so a quad narrower than a texel still covers a
    // fraction of it instead of aliasing into a dashed line. That fraction is what makes a distant drop
    // fade out as its coverage shrinks rather than flicker between frames.
    float2 offset = input.uv * 2.0 - 1.0;
    float footprint = max(fwidth(input.uv.x) * 2.0, 1.0e-5);

    // Rain: a triangular profile across the streak, and both ends softened, because the quad's ends are
    // an artefact of the quad and a hard edge there reads as a line of dashes hanging in the air.
    float streak = saturate((1.0 - abs(offset.x)) / footprint)
            * saturate(input.uv.y * 8.0) * saturate((1.0 - input.uv.y) * 5.0);

    // Snow: a round flake. The body is a cone from centre to rim raised to three quarters — flat enough
    // that a flake reads as a speck rather than as a faint smudge, tight enough that a near one is a
    // flake rather than a disc of bokeh — and the second factor multiplies that body by its own coverage:
    // inside one pixel of the rim, and for every flake too small to cover a texel, the product falls to
    // the covered area instead of jumping to full brightness.
    float cone = saturate(1.0 - length(offset));
    float body = sqrt(cone * sqrt(cone));
    float flake = body * saturate(body / footprint);

    float shape = pc.snow != 0u ? flake : streak;
    float alpha = saturate(shape * input.opacity * pc.intensity * pc.brightness);
    if (alpha <= 0.0) {
        discard;
    }

    // The guide is render-res while this pass is display-res, so the nearest sampler picks the texel
    // whose surface this pixel sits on. Sampling is skipped for the fragments already faded out, which is
    // most of them: the quads are two triangles each and the drops occupy a small part of that area.
    float2 screenUv = input.position.xy / max(pc.displaySize, float2(1.0, 1.0));
    float sceneDepth = depthImage.SampleLevel(screenUv, 0.0).r;
    if (input.position.z <= sceneDepth) {
        discard;
    }

    // Premultiplied, matching the pass's blend state: the radiance is what the drop adds and alpha is
    // how much of what is behind it survives.
    return float4(input.radiance * alpha, alpha);
}
