// Motion blur gather bindings: linearly filtered scene-linear source plus the velocity, tile-velocity
// and reversed-Z depth guides as storage images (nearest texel loads).
[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> outputImage;
[[vk::binding(1, 0)]] public Sampler2D sourceImage;
[[vk::binding(2, 0)]] [format("rg16f")] public RWTexture2D<float2> velocityImage;
[[vk::binding(3, 0)]] [format("rg16f")] public RWTexture2D<float2> tileVelocity;
[[vk::binding(4, 0)]] [format("r32f")] public RWTexture2D<float> depthGuide;
