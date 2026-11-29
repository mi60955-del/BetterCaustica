// Descriptor interface for the NEE-AT bake. Everything else the phases touch is reached through the
// NeeAtState address in the push block, so the layout is just the two guides the bake reads: depth and
// motion. They are the same images the world pipeline writes, sampled here as storage images because the
// bake runs before the guides have any other consumer that would need a sampler.

import world_common;
import nee_at;

// Linear view depth of the frame being baked. The tile phase copies it into the history half that the
// next frame reprojects against.
[[vk::binding(0, 0)]] [format("r32f")] public RWTexture2D<float> depthImage;
// Previous minus current position, in render-resolution texels.
[[vk::binding(1, 0)]] [format("rg16f")] public RWTexture2D<float2> motionImage;
