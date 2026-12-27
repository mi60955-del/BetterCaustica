// Weighted-velocity pass bindings. All three are storage images so the guide reads stay unfiltered
// texel loads at the exact guide texel whose depth and motion are being combined.
[[vk::binding(0, 0)]] [format("rg16f")] public RWTexture2D<float2> velocityOut;
[[vk::binding(1, 0)]] [format("rg16f")] public RWTexture2D<float2> motionGuide;
[[vk::binding(2, 0)]] [format("r32f")] public RWTexture2D<float> depthGuide;
