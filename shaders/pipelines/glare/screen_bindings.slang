// Bindings of the bright-pixel screen glare gather (screen_flare.comp.slang).
[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> outImage;
[[vk::binding(1, 0)]] public Sampler2D band0Image;
[[vk::binding(2, 0)]] public Sampler2D band1Image;
[[vk::binding(3, 0)]] public Sampler2D band2Image;
[[vk::binding(4, 0)]] public Sampler2D band3Image;
[[vk::binding(5, 0)]] public Sampler2D band4Image;
[[vk::binding(6, 0)]] public Sampler2D band5Image;
