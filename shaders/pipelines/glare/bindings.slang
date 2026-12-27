// Bindings of the full-resolution glare composite (composite.comp.slang). It reads the scene-linear
// pre-exposure source and writes the glared scene-linear image to a separate image the display mapper
// then maps with no changes to the display pass itself.
[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> sceneImage;
[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> outImage;
[[vk::binding(2, 0)]] [format("r32f")] public RWTexture2D<float> exposureImage;
[[vk::binding(3, 0)]] [format("r32f")] public RWTexture2D<float> depthImage;
[[vk::binding(4, 0)]] public Sampler2D band0Image;
[[vk::binding(5, 0)]] public Sampler2D band1Image;
[[vk::binding(6, 0)]] public Sampler2D band2Image;
[[vk::binding(7, 0)]] public Sampler2D band3Image;
[[vk::binding(8, 0)]] public Sampler2D band4Image;
[[vk::binding(9, 0)]] public Sampler2D band5Image;
[[vk::binding(10, 0)]] public Sampler2D band6Image;
[[vk::binding(11, 0)]] public Sampler2D screenImage;
