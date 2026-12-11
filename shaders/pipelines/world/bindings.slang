// Complete descriptor and push-constant interface for the world ray-tracing pipeline.
// Every world stage imports this module instead of redeclaring its own subset.

import world_common;

[[vk::push_constant]] public WorldPushConstants pc;

[[vk::binding(0, 0)]] public RaytracingAccelerationStructure topLevelAS;
[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> outImage;

[[vk::binding(3, 0)]] [format("rgba16f")] public RWTexture2D<float4> gNormal;
[[vk::binding(4, 0)]] [format("rgba16f")] public RWTexture2D<float4> gAlbedo;
[[vk::binding(5, 0)]] [format("r32f")] public RWTexture2D<float> gDepth;
[[vk::binding(6, 0)]] [format("rg16f")] public RWTexture2D<float2> gMotion;
[[vk::binding(7, 0)]] [format("rgba16f")] public RWTexture2D<float4> gSpecAlbedo;
[[vk::binding(8, 0)]] [format("rg16f")] public RWTexture2D<float2> gSpecMotion;
[[vk::binding(9, 0)]] [format("r32f")] public RWTexture2D<float> gSpecHitDist;

[[vk::binding(2, 0)]] public Sampler2D blockAlbedoAtlas;
// Kept at 22 so the G_* guides stay contiguous at 3..9: RtPipeline maps guide slots onto consecutive
// binding numbers, and 10..21 plus 23..29 already hold the LUTs, reservoirs, cloud volumes, half-res
// indirect scratch and lens history.
[[vk::binding(22, 0)]] public Sampler2D celestialsAtlas;
[[vk::binding(10, 0)]] public Sampler2D skyViewLut;
[[vk::binding(11, 0)]] public Sampler2D transmittanceLut;
// Order-2 SH of this frame's sky dome with the Lambert transfer applied, 9 texels of RGB. Written by
// sky_lut/irradiance.comp and read by the indirect pass as the closed-form diffuse sky irradiance.
// Declared as a storage image because that is how it is allocated, even though the trace only loads it.
[[vk::binding(12, 0)]] [format("rgba16f")] public RWTexture2D<float4> skyIrradianceLut;

// Bounce-0 diffuse RIS reservoir, one image per side of a host-side ping-pong so a thread can read the
// previous frame's pixel — anywhere on screen after reprojection — while writing its own. Lanes are
// (light index as float, W, M, linear depth of the point that was shaded). W rather than the raw weight
// sum is what persists so the merge can re-weight the survivor by this frame's p-hat over the p-hat it was
// selected under.
// The companion RG16F pair carries the survivor's coordinates (s,t) on the emitter rectangle. They are
// stored because the merge reweights the survivor by its own p-hat, so that p-hat must belong to the same
// rectangle point whose weight went into the sum: re-drawing it each frame is unbiased in expectation but
// leaves the two quantities describing different samples, which measured as a large magnitude bias. Half
// precision is enough — a quadrature audit put the quantisation's contribution to that bias below its own
// noise floor.
[[vk::binding(13, 0)]] [format("rgba32f")] public RWTexture2D<float4> reservoirPrev;
[[vk::binding(14, 0)]] [format("rgba32f")] public RWTexture2D<float4> reservoirCur;
[[vk::binding(15, 0)]] [format("rg16f")] public RWTexture2D<float2> reservoirSamplePrev;
[[vk::binding(16, 0)]] [format("rg16f")] public RWTexture2D<float2> reservoirSampleCur;

// The backup layer of that reservoir. It is a second RIS survivor over the same candidate batch with an
// independent keep stream, carried through the same temporal and spatial merges in its own history, so a
// pixel whose primary survivor is fully occluded can shade an independent emitter sample instead of
// returning black. Same lanes and same formats as the primary pair, and it must advance on exactly the
// same step: the backup merge reads the frame the primary merge reads, or it would pair a sample with
// another frame's weight.
[[vk::binding(26, 0)]] [format("rgba32f")] public RWTexture2D<float4> reservoirBackupPrev;
[[vk::binding(27, 0)]] [format("rgba32f")] public RWTexture2D<float4> reservoirBackupCur;
[[vk::binding(28, 0)]] [format("rg16f")] public RWTexture2D<float2> reservoirBackupSamplePrev;
[[vk::binding(29, 0)]] [format("rg16f")] public RWTexture2D<float2> reservoirBackupSampleCur;

[[vk::binding(0, 1)]] public Sampler2D entityAlbedoTex[];
[[vk::binding(1, 1)]] public Sampler2D materialSurface0Tex[];
[[vk::binding(2, 1)]] public Sampler2D materialNormalAoTex[];
[[vk::binding(3, 1)]] public Sampler2D materialSurface1Tex[];

// Vanilla end_sky.png (textures/environment/end_sky.png), bound by RtComposite with a linear, wrapping
// sampler: the end-sky cube repeats it 16x16 per face, which only REPEAT addressing can express. Sampled
// by the world miss shader's end-sky branch; the block-atlas fallback covers the frames before the
// texture is resolvable.
[[vk::binding(17, 0)]] public Sampler2D endSkyTex;

// Per-pixel volumetric diagnostics (fog transmittance / in-scatter luminance / cloud density / cloud
// shadow), written by the primary raygen only when WORLD_FLAG_VOLUME_DEBUG is set and shown by the debug
// present pass. Render resolution, matching the guides.
[[vk::binding(18, 0)]][format("rgba16f")] public RWTexture2D<float4> volumeDebug;

// The volumetric cloud deck's noise (ItrpVolumeNoise), both RGBA8 3D textures with repeat addressing
// and trilinear filtering: shape is 64^3 (r Perlin-Worley, gba Worley fBm at 4/8/16 cells), detail is
// 32^3 (rgb Worley fBm). Generated procedurally at device bring-up; see ItrpVolumeNoise.
[[vk::binding(19, 0)]] public Sampler3D itrpVolumeShapeNoise;
[[vk::binding(25, 0)]] public Sampler3D itrpVolumeDetailNoise;

// The lens ceiling's per-pixel history: the last frame's pinhole view depth, which the next frame's
// primary raygen reads before it builds its ray. Render resolution like the guides it sits beside, but it
// is not a guide -- DLSS-RR never samples it, and it holds the axial distance the lens math needs rather
// than the reversed-Z value RR reprojects with. A ping-pong pair for the same reason the reservoirs are
// one: a thread reads a texel another frame's trace wrote, so the two sides must never be the same image.
[[vk::binding(20, 0)]][format("r32f")] public RWTexture2D<float> focusDepthPrev;
[[vk::binding(21, 0)]][format("r32f")] public RWTexture2D<float> focusDepthCur;

// Half-resolution indirect: when the frame asks for it, the indirect raygen traces only the even/even
// pixel of every 2x2 block and stores the pre-exposed radiance here; the upsample raygen reconstructs the
// full-resolution outImage from these texels plus indirectHalfDepth, using the full-resolution depth guide
// to keep a foreground texel from bleeding across a silhouette. Alpha is 1 where the texel was traced.
// Both are allocated and bound on every frame so the descriptor layout does not change with the setting.
[[vk::binding(23, 0)]][format("rgba16f")] public RWTexture2D<float4> indirectHalf;
[[vk::binding(24, 0)]][format("r32f")] public RWTexture2D<float> indirectHalfDepth;

// The marched cloud deck at half resolution: rgb is the deck's own radiance in absolute scene units and
// alpha its transmittance, written by cloud_half.rgen and read back by the sky miss on the camera
// segment. Allocated and bound on every frame like the pair above, so the descriptor layout does not
// change with the setting.
[[vk::binding(30, 0)]][format("rgba16f")] public RWTexture2D<float4> cloudHalf;

// Indirect-trace counters, in the order RtTraceStats reads them. All are summed over the pixels this
// dispatch actually traced, so the host derives the layer failure/rescue rates and the mean shadow rays
// per traced pixel from them. The pixel count is accumulated here rather than computed on the host: the
// probe early-out returns before it, the subsample gate drops a pixel without recording one, and only the
// dispatch knows which pixels reached the end of the queue.
public static const uint TRACE_STAT_PIXELS = 0u;
public static const uint TRACE_STAT_SHADOW_RAYS = 1u;
public static const uint TRACE_STAT_PRIMARY_TESTED = 2u;
public static const uint TRACE_STAT_PRIMARY_FAILED = 3u;
public static const uint TRACE_STAT_BACKUP_RESCUED = 4u;

public void traceStatAdd(uint index, uint delta) {
    if (pc.traceStatsAddr == 0ull) {
        return;
    }
    uint unused;
    InterlockedAdd(*DevicePtr<uint>(pc.traceStatsAddr + uint64_t(index) * 4ull), delta, unused);
}
