// Bindings of the screen-space god rays pass (main.comp.slang). The scene is sampled: the taps sit
// between display texels along the line to the sun, so the fetch must filter. Depth and exposure are
// storage reads, since neither is ever filtered.
[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> godRayImage;
[[vk::binding(1, 0)]] public Sampler2D sceneImage;
[[vk::binding(2, 0)]] [format("r32f")] public RWTexture2D<float> depthImage;
[[vk::binding(3, 0)]] [format("r32f")] public RWTexture2D<float> exposureImage;
