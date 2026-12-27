// Tile-max velocity pass bindings: one max-velocity vector per coarse tile of the velocity image.
[[vk::binding(0, 0)]] [format("rg16f")] public RWTexture2D<float2> tileVelocityOut;
[[vk::binding(1, 0)]] [format("rg16f")] public RWTexture2D<float2> velocityIn;
