package dev.comfyfluffy.caustica.rt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanGpuTexture;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.client.CausticaJitter;
import dev.comfyfluffy.caustica.client.DistantHorizonsCompat;
import dev.comfyfluffy.caustica.mixin.CommandEncoderAccessor;
import dev.comfyfluffy.caustica.rt.gen.DofPostGatherPushData;
import dev.comfyfluffy.caustica.rt.gen.DofPostRecombinePushData;
import dev.comfyfluffy.caustica.rt.gen.GlareCompositePushData;
import dev.comfyfluffy.caustica.rt.gen.GlareScreenPushData;
import dev.comfyfluffy.caustica.rt.gen.GodRaysPushData;
import dev.comfyfluffy.caustica.rt.gen.LensFlarePushData;
import dev.comfyfluffy.caustica.rt.gen.LensSourcePushData;
import dev.comfyfluffy.caustica.rt.gen.RainPushData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushConstantsData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.BreakEntry;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float2;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float3;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Int4;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.EndFlashState;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.MoonPhase;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.entity.RtEntityTextures;
import dev.comfyfluffy.caustica.rt.material.RtBlockMaterials;
import dev.comfyfluffy.caustica.rt.material.RtEmissionSemantics;
import dev.comfyfluffy.caustica.rt.material.RtMaterialOverrides;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import dev.comfyfluffy.caustica.rt.pipeline.RtDebugPresentPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtBloomPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtGlarePipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtGodRaysPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtLensPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtMotionBlurPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtSkyLut;
import dev.comfyfluffy.caustica.rt.pipeline.RtDisplayPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtDofPostPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtSharpenPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtFocusProbe;
import dev.comfyfluffy.caustica.rt.pipeline.RtTraceStats;
import dev.comfyfluffy.caustica.rt.pipeline.RtNeeAtBake;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssRr;
import dev.comfyfluffy.caustica.rt.pipeline.RtStillDenoisePipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtFgInterpPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtFsrFg;
import dev.comfyfluffy.caustica.rt.overlay.RtWorldOverlay;
import dev.comfyfluffy.caustica.rt.pipeline.RtHdrCompositePipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtSdrPresentPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtExposure;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtRainPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtToneLut;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * On-screen composite. Each frame, ray-trace into a render-res storage image (+ guide buffers), use
 * DLSS Ray Reconstruction to denoise and upscale it to display res, write that into a storage-capable
 * copy of the world color, and copy the result back to the world target at the
 * end-of-world seam. Gated by {@code -Dcaustica.rt=true}.
 *
 * <p>The path tracer and its guide buffers run at the configured render scale of display res with a per-frame
 * sub-pixel camera jitter; DLSS-RR ({@link RtDlssRr}) reconstructs the display-res image. With RR
 * disabled the trace runs at 1:1 and a linear blit stands in for the upscale (a raw, noisy reference).
 *
 * <p>Traces the extracted {@link RtTerrain} with perspective camera rays (camera matrices captured
 * each frame via {@link #captureFrame}); writes nothing until terrain is available.
 * Pipelines/SBT/descriptors are built once; sized images rebuilt on resize.
 */
public final class RtComposite {
    public static final RtComposite INSTANCE = new RtComposite();

    public static boolean enabled() {
        return CausticaConfig.Rt.ENABLED.value();
    }

    // WorldPushData and its serializer are generated from Slang's reflected Std430DataLayout. Java never
    // owns or calculates a shader byte offset, struct size, array stride, or fixed-array capacity.
    private static final int WORLD_PUSH_SIZE = WorldPushData.BYTE_SIZE;
    // Real inline push constants (fast constant-bank reads), separate from the WorldPush BDA ring above.
    // Hot addresses/frameIndex avoid unnecessary global-memory dereferences; WorldPushConstantsData is
    // generated from the same Slang module and owns this second ABI as well. debugView is no longer
    // part of it -- no world shader reads it anymore; debug views are a downstream compute pass.
    private static final long PATH_RECORD_BYTES = 48L;
    // Probe grid geometry, mirrored by PROBE_DIM_* in lighting.slang: 48x16x48 probes spaced two blocks
    // apart, each an L1 SH radiance record of 64 bytes. The allocation holds two copies for ping-pong.
    private static final int PROBE_DIM_X = 48;
    private static final int PROBE_DIM_Y = 16;
    private static final int PROBE_DIM_Z = 48;
    private static final long PROBE_ENTRY_BYTES = 64L;
    private static final float PROBE_CELL_SIZE = 4.0f;
    // Divisor on the display size for the lens flare's source field. Fixed rather than following the
    // resolution setting: a coarse field is what leaves the rays thin, because a ray is as wide as the
    // source texels that launch it.
    private static final int LENS_SOURCE_DIVISOR = 8;
    /**
     * Rain streak fall speed in blocks per second. The streak length is the player's dial, but the rate
     * the field moves at is a look constant: how fast a drop falls is not a quality setting, and the
     * animation clock it rides is the same wave clock the water surface uses.
     */
    private static final float RAIN_FALL_SPEED = 14.0f;
    /** Below this rain level the field is empty: vanilla's own weather is invisible there too. */
    private static final float RAIN_MIN_LEVEL = 0.01f;
    /**
     * How much a storm adds on top of the player's wind dials: foliage swings twice as far and takes
     * 75% longer per swing, the sea grows taller and its clock slows. Eased through
     * {@link #STORM_WIND_FADE_SECONDS}, so a shower arrives as a rising wind rather than a jump.
     */
    private static final float STORM_WIND_FADE_SECONDS = 2.0f;
    private static final float STORM_SWAY_STRENGTH_GAIN = 1.0f;
    private static final float STORM_SWAY_PERIOD_GAIN = 0.75f;
    private static final float STORM_WAVE_HEIGHT_GAIN = 1.0f;
    private static final float STORM_WAVE_SPEED_GAIN = 0.3f;
    /** Seconds the camera lens takes to take on the weather, and to dry once the rain has left it. */
    private static final float LENS_WETTING_SECONDS = 1.5f;
    private static final float LENS_DRYING_SECONDS = 3.0f;
    /**
     * Seconds the aurora takes to reach a new biome's state. The biome's precipitation type is discrete,
     * so without this the curtains would snap on at a chunk boundary; a couple of seconds reads as the
     * sky settling rather than as a switch.
     */
    private static final float AURORA_FADE_SECONDS = 2.0f;
    /** Ceiling on the drop count, so an out-of-range density in the TOML cannot run away with the draw. */
    private static final int RAIN_MAX_DROPS = 12000;
    // The god rays' gather target fades out between this far outside the frame and this far inside it,
    // so a sun crossing the frame edge arrives as a widening glow rather than a hard pop.
    private static final float GOD_RAY_EDGE_MARGIN = 0.25f;
    // Lens glare keeps solar flare alive further off-screen than god rays because lens ghosts and
    // diffraction spikes still enter the frame from a sun just beyond the border.
    private static final float GLARE_EDGE_MARGIN = 0.35f;
    private static final float GLARE_EDGE_FULL = 0.05f;
    private static final float GLARE_ELEVATION_FADE = 0.05f;
    private static final float GOD_RAY_EDGE_FULL = 0.10f;
    // The sun's elevation fade: it is fully on this far above the horizon and gone this far below it.
    private static final float GOD_RAY_ELEVATION_FADE = 0.05f;

    private static int debugView() {
        return CausticaConfig.Rt.Composite.DEBUG_VIEW.value();
    }

    /**
     * Whether this frame runs the motion blur gather and feeds its result to the display mapper. Read
     * identically in render() (which binds the mapper's source view) and recordFrame() (which records
     * the pass), so descriptor binding and dispatch can never disagree on the same frame.
     */
    /** Whether this photo still frame blurs the accumulated mean with the saved pre-pause velocity field. */
    private boolean shouldBlurPhotoMean() {
        int view = debugView();
        return RtStillRender.INSTANCE.photoBlurMeanRequested()
                && CausticaConfig.Rt.MotionBlur.ENABLED.value()
                && motionBlurPipeline != null && motionBlurImage != null
                && motionBlurVelocity != null && motionBlurTile != null
                && gDepth != null && gMotion != null
                && (view == 0 || view == DEBUG_VIEW_RTXDI);
    }

    private boolean shouldGlare() {
        int view = debugView();
        return CausticaConfig.Rt.Glare.ENABLED.value()
                && glarePipeline != null && glareComposedImage != null
                && glareScreenImage != null && glareLevels.length == RtGlarePipeline.LEVELS
                && CausticaConfig.Rt.Glare.STRENGTH.value() > 0.0f
                && hasAnyGlareEffectEnabled()
                && (view == 0 || view == DEBUG_VIEW_RTXDI);
    }

    private static boolean hasAnyGlareEffectEnabled() {
        return CausticaConfig.Rt.Glare.BLOOM.value() > 0.0f
                || CausticaConfig.Rt.Glare.SOFT_FOCUS.value() > 0.0f
                || CausticaConfig.Rt.Glare.BLOOM_FOG.value() > 0.0f
                || CausticaConfig.Rt.Glare.VEILING_GLARE.value() > 0.0f
                || CausticaConfig.Rt.Glare.POINT_SPREAD.value() > 0.0f
                || CausticaConfig.Rt.Glare.HALATION.value() > 0.0f
                || CausticaConfig.Rt.Glare.STARBURST.value() > 0.0f
                || CausticaConfig.Rt.Glare.GHOSTS.value() > 0.0f
                || CausticaConfig.Rt.Glare.STREAK.value() > 0.0f;
    }

    /** The scene-linear image the display mapper reads this frame, after optional glare composite. */
    private RtImage displayMapperSource() {
        if (glareActive && glareComposedImage != null) {
            return glareComposedImage;
        }
        return (shouldMotionBlur() || blurPhotoMeanFrame) ? motionBlurImage : stillSource;
    }

    private boolean shouldMotionBlur() {
        int view = debugView();
        return CausticaConfig.Rt.MotionBlur.ENABLED.value()
                && motionBlurPipeline != null && motionBlurImage != null
                && gDepth != null && gMotion != null
                && (CausticaConfig.Rt.MotionBlur.CAMERA_STRENGTH.value() > 0.0f
                        || CausticaConfig.Rt.MotionBlur.OBJECT_STRENGTH.value() > 0.0f)
                && !RtStillRender.INSTANCE.active()
                && (view == 0 || view == DEBUG_VIEW_RTXDI);
    }

    private static int spp() {
        return CausticaConfig.Rt.Composite.SPP.value();
    }

    private static int maxBounces() {
        return CausticaConfig.Rt.Composite.MAX_BOUNCES.value();
    }

    private static boolean waterWaves() {
        return CausticaConfig.Rt.Composite.WATER_WAVES.value();
    }

    // Wrap for the cloud/fog and the foliage float clocks. The water wave field reads neither: its
    // per-band phases are reduced from an unwrapped double clock, so this wrap only has to sit far
    // enough out that no session ever reaches the seam.
    private static final double CLOUD_CLOCK_WRAP = 1.0e6;
    /**
     * How many tiles of the cloud noise volume the shape evolution scrolls through per second at 100%.
     * The shape volume's largest features span about a ninth of a tile, so one tile per five minutes
     * reshapes the bodies on a half-minute timescale and the fine detail faster — the pace of cumulus
     * growing and tearing. The multiplier lets a player freeze the shapes or race them.
     */
    private static final double CLOUD_EVOLUTION_TILES_PER_SECOND = 1.0 / 300.0;
    // Puddle cells repeat every 4096 blocks, which is what makes this reduction invisible; the wave field
    // used to share it and no longer does.
    private static final int PUDDLE_ANCHOR_MASK = 4095;
    // worldPush.flags bits mirrored from world_common.slang.
    private static final int WORLD_FLAG_FOG = 1 << 7;
    /** Visible cloud layer: sky sheet/walk and the deck in front of geometry. */
    private static final int WORLD_FLAG_CLOUD = 1 << 8;
    /** The water body's own in-scatter: the haze a submerged path integrates through. */
    private static final int WORLD_FLAG_WATER_FOG = 1 << 9;
    /**
     * The rain's own aerial perspective: the haze a downpour puts in front of everything, independent
     * of the height fog's switch.
     */
    private static final int WORLD_FLAG_RAIN_FOG = 1 << 11;
    /** Rain level below which the weather is not raining at all (volume.slang's RAIN_FOG_MIN_LEVEL). */
    private static final float RAIN_FOG_MIN_LEVEL = 0.001f;
    private static final int WORLD_FLAG_VOLUME_DEBUG = 1 << 12;
    /**
     * Raygen records of the world pipeline's SBT. 2/3 remove every volume, 4/5 remove every cloud,
     * and 6/7 keep only the cloud shadow field with the visible cloud layer compiled out. 8-13 are the
     * twins of 0-7's tiers with the heterogeneous fog integrator compiled out, dispatched while the
     * march tier is off so a closed-form-only frame does not carry that integrator's registers.
     */
    private static final int RAYGEN_PRIMARY = 0;
    private static final int RAYGEN_INDIRECT = 1;
    private static final int RAYGEN_PRIMARY_LEAN = 2;
    private static final int RAYGEN_INDIRECT_LEAN = 3;
    private static final int RAYGEN_PRIMARY_NO_CLOUD = 4;
    private static final int RAYGEN_INDIRECT_NO_CLOUD = 5;
    private static final int RAYGEN_PRIMARY_SHADOW_ONLY = 6;
    private static final int RAYGEN_INDIRECT_SHADOW_ONLY = 7;
    private static final int RAYGEN_PRIMARY_NO_MARCH = 8;
    private static final int RAYGEN_INDIRECT_NO_MARCH = 9;
    private static final int RAYGEN_PRIMARY_NO_CLOUD_NO_MARCH = 10;
    private static final int RAYGEN_INDIRECT_NO_CLOUD_NO_MARCH = 11;
    private static final int RAYGEN_PRIMARY_SHADOW_ONLY_NO_MARCH = 12;
    private static final int RAYGEN_INDIRECT_SHADOW_ONLY_NO_MARCH = 13;
    /** Rebuilds outImage from the half-resolution indirect trace; dispatched only when that path is on. */
    private static final int RAYGEN_INDIRECT_UPSAMPLE = 14;
    /**
     * The lean pair with the radiance-probe grid compiled out of pass B, dispatched while Radiance Cache
     * is off. The probe reads are inert in that case, but their inlined gather still reserves raygen
     * registers, and the raygen's register footprint is what a shadow-ray launch has to save and restore.
     */
    private static final int RAYGEN_PRIMARY_LEAN_NO_PROBE = 15;
    private static final int RAYGEN_INDIRECT_LEAN_NO_PROBE = 16;
    /**
     * The lean twin with the probe grid and the ReSTIR reservoir code compiled out, dispatched while
     * Radiance Cache and Ris Candidates are both off. Pass A never carried either path, so it reuses
     * {@link #RAYGEN_PRIMARY_LEAN_NO_PROBE}.
     */
    private static final int RAYGEN_PRIMARY_LEAN_FAST = 17;
    private static final int RAYGEN_INDIRECT_LEAN_FAST = 18;
    /**
     * The fused trace: one raygen that runs pass A and the path loop for the same pixel, dispatched
     * instead of {@link #RAYGEN_PRIMARY} + {@link #RAYGEN_INDIRECT}. It uses plain TraceRay and so has no
     * SER twin. Its variants mirror the tiers the two-pass pair selects from, so a comparison against
     * the pair charges the fused side for the same inert paths and nothing more.
     */
    private static final int RAYGEN_MONOLITHIC = 19;
    private static final int RAYGEN_MONOLITHIC_LEAN = 20;
    private static final int RAYGEN_MONOLITHIC_LEAN_NO_PROBE = 21;
    private static final int RAYGEN_MONOLITHIC_LEAN_FAST = 22;
    /**
     * The flat cloud layer's passes: the same tiers as {@link #RAYGEN_PRIMARY} and its no-march twin,
     * built with {@code CAUSTICA_FLAT_CLOUD_PATH}. The deck's march, its cone-sampled light march and
     * its reference-unit atmosphere are compiled out of them, so a flat frame carries neither their
     * registers nor the sky miss that draws them. They have no SER twins: the layer is a single slab
     * crossing with nothing for the reorder extension to group.
     */
    private static final int RAYGEN_PRIMARY_FLAT = 23;
    private static final int RAYGEN_INDIRECT_FLAT = 24;
    private static final int RAYGEN_PRIMARY_FLAT_NO_MARCH = 25;
    private static final int RAYGEN_INDIRECT_FLAT_NO_MARCH = 26;
    private static final int RAYGEN_MONOLITHIC_FLAT = 27;
    /**
     * The flat layer's tier for a frame whose other volume features and whose probe grid / ReSTIR
     * reservoirs are off: the flat twin of {@link #RAYGEN_PRIMARY_LEAN}, and the record a flat frame
     * actually wants. Every inert path it leaves out is registers the raygen keeps for its whole life,
     * which is most of what a cloud layer costs a frame on a 6 GB laptop.
     */
    private static final int RAYGEN_PRIMARY_FLAT_FAST = 28;
    private static final int RAYGEN_INDIRECT_FLAT_FAST = 29;
    private static final int RAYGEN_MONOLITHIC_FLAT_FAST = 30;
    /**
     * The marched cloud deck at half resolution, dispatched between Pass A and Pass B so the sky miss
     * sees a finished image when the indirect trace reaches the camera segment.
     */
    private static final int RAYGEN_CLOUD_HALF = 31;
    /**
     * RTXDI's direct lighting, dispatched after the indirect trace and before the composite. It is
     * appended last because its record only exists in builds that vendored the RTXDI shader library;
     * a build without it leaves this index out of the array instead of shifting the others.
     */
    private static final int RAYGEN_RTXDI_DI = 32;
    /**
     * RTXDI's spatial resampling and shading, a second dispatch because it reads the neighbours' temporal
     * reservoirs and must observe the whole first pass.
     */
    private static final int RAYGEN_RTXDI_SPATIAL = 33;
    /** Mirrors WORLD_FLAG_RTXDI_DI in world_common.slang: direct light comes from the RTXDI pass. */
    private static final int WORLD_FLAG_RTXDI_DI = 1 << 25;
    /**
     * Mirrors WORLD_FLAG_NEE_AT in world_common.slang: the emitter sampler takes its candidates from the
     * baked adaptive distributions. Exclusive with {@link #WORLD_FLAG_RTXDI_DI}, which owns the same term.
     */
    private static final int WORLD_FLAG_NEE_AT = 1 << 26;
    /** Mirrors WORLD_FLAG_RTXDI_DEBUG: the RTXDI spatial pass replaces the frame with its own estimate. */
    private static final int WORLD_FLAG_RTXDI_DEBUG = 1 << 27;
    /**
     * Mirrors WORLD_FLAG_CLOUD_HALF in world_common.slang: the marched deck is walked once per 2x2 block
     * by {@link #RAYGEN_CLOUD_HALF} and read back by the sky miss on the camera segment.
     */
    private static final int WORLD_FLAG_CLOUD_HALF = 1 << 13;
    /** RTXDI's neighbour table length; the shader masks its sequence index with {@code count - 1}. */
    private static final int RTXDI_NEIGHBOR_OFFSET_COUNT = 8192;
    /** R2 sequence's first step: 1/1.3247179572447, the plastic number's inverse. */
    private static final float RTXDI_R2_PHI = 1.0f / 1.3247179572447f;
    /** The render edge's fade: a blend of the finished pixel toward the sky, not an air medium. */
    private static final int WORLD_FLAG_EDGE_FADE = 1 << 16;
    /** The focus meter's depth image carries reflected-image distances, not the reflector's own. */
    private static final int WORLD_FLAG_DOF_REFLECTION = 1 << 17;
    /** Cloud mode: 0 off, 1 the marched deck, 2 the flat sheet. Mirrors WORLD_CLOUD_* in world_common.slang. */
    private static final int WORLD_CLOUD_MODE_SHIFT = 21;
    /**
     * Path-continuation Russian roulette kill switch, mirroring WORLD_FLAG_RR_DISABLED in
     * world_common.slang. Up lets every indirect path run to the bounce cap; clear (the default)
     * keeps the biased-but-much-cheaper estimator.
     */
    private static final int WORLD_FLAG_RR_DISABLED = 1 << 19;
    /** Independent cloud shadow field consumed by NEE, fog sun legs and sun shafts. */
    private static final int WORLD_FLAG_CLOUD_SHADOW = 1 << 20;
    /** Tiered emitter sampling: depth-scaled candidate count, depth cap, and empty-cell early-out. */
    private static final int WORLD_FLAG_RIS_TIERED = 1 << 18;
    /** Emitter reservoirs are single-layer: no backup survivor and no second, rescue shadow ray. */
    private static final int WORLD_FLAG_RIS_SINGLE_LAYER = 1 << 23;
    /** Temporal merge is this pixel's own history only, keeping this frame's survivor. */
    private static final int WORLD_FLAG_RIS_SIMPLE_TEMPORAL = 1 << 24;
    // Debug views the primary raygen fills the volume debug image for; one channel per view.
    private static final int DEBUG_VIEW_VOLUME_FIRST = 10;
    private static final int DEBUG_VIEW_VOLUME_LAST = 13;
    /**
     * Debug view 14: RTXDI's direct-light estimate alone. The world flag makes the spatial pass replace
     * outImage with its radiance, and this view bypasses the debug-present pass so the ordinary display
     * chain presents that image instead of a guide buffer.
     */
    private static final int DEBUG_VIEW_RTXDI = 14;
    // The versioned look package owns every photometric anchor and the sky geometry. Its sun illuminance is the
    // photometric solar constant at the top of the atmosphere; the shader's transmittance LUT brings that
    // to ~117,000 lux under a zenith sun and reddens/dims it through sunset, and because world.rmiss tints
    // the visible disc from the same LUT, the light on terrain and the sky's sunset are one number.
    //
    // world.rgen consumes it as ILLUMINANCE at normal incidence (lux) 鈥?the NEE term is brdf路E路ndl with no
    // solid-angle factor, and the diffuse BRDF's 1/蟺 turns 100,000 lux into
    // 31,800 cd/m虏 white / 5,730 cd/m虏 18%-grey noon surface. It is therefore independent of the sky
    // package's angular radii, which only jitter the shadow ray and so only set penumbra softness.
    private static final RtLookPackage LOOK = RtLookPackage.current();
    /**
     * The night ramp for {@link #nightFactor()}: a quarter of a day separates midnight from either horizon
     * crossing, and the lift reaches full once {@code NIGHT_RAMP} of that has been crossed. 0.08 puts full
     * night from about 1900 ticks after sunset to the same before sunrise, and leaves both ramps roughly
     * 96 seconds long, so a sunrise still looks like one instead of a light switch.
     */
    private static final float NIGHT_RAMP = 0.08f;
    private static final long DAY_TICKS = 24000L;
    private static final Identifier SUN_ID = Identifier.withDefaultNamespace("sun");
    private static final Identifier[] MOON_IDS = createMoonIds();
    private static final Identifier END_FLASH_ID = Identifier.withDefaultNamespace("end_flash");
    // Vanilla's standalone end-sky texture (SkyRenderer.END_SKY_LOCATION), loaded by the TextureManager
    // when the client's SkyRenderer is constructed, i.e. always before the first traced frame.
    private static final Identifier END_SKY_LOCATION =
            Identifier.withDefaultNamespace("textures/environment/end_sky.png");
    // Sign of the sub-pixel jitter as reported to DLSS-RR + applied to the primary ray, mirroring the
    // validated DLSS-SR convention (Vulkan flipped clip space wants Y negated).
    private static float jitterSignX() {
        return CausticaConfig.Rt.Composite.JITTER_SIGN_X.value();
    }

    private static float jitterSignY() {
        return CausticaConfig.Rt.Composite.JITTER_SIGN_Y.value();
    }

    // Monotonic per-composite frame counter used for cache eviction, shader sampling, and diagnostics.
    private static volatile long frameCounter;

    public static long frameCounter() {
        return frameCounter;
    }

    private RtPipeline worldPipeline;
    // Set at the HEAD of Minecraft.reloadResourcePacks() (mixin): a resource reload recreates the block
    // atlas + entity textures. We tear down the world pipeline there (drops all descriptor references) and
    // rebuild it once the NEW atlas is in place 鈥?detected by the atlas view handle changing away from
    // boundBlockAlbedoAtlasHandle to a fresh non-zero value (MC's deferred free keeps the old handle live for a few
    // frames, so "handle != 0" alone isn't enough to tell old from new).
    private volatile boolean reloadRebindRequested;
    // The block-atlas view handle currently bound into the world pipeline (set by bindWorldTextures).
    private long boundBlockAlbedoAtlasHandle;
    private int bindlessTextureCapacity;
    // True after the LabPBR atlases have been resolved/bound for the currently alive world pipeline.
    private boolean materialBindingsReady;
    // Set when a new material epoch is published. The first composite returns to vanilla so the next
    // client tick can apply RtTerrain's full-clear before any old-epoch primitive IDs are traced.
    private boolean materialEpochTraceGate;
    // World push data lives in a host-visible BDA ring; only the slot address and a small hot subset are
    // pushed inline (the full generated structure exceeds NVIDIA's 256-byte push-constant ceiling).
    // Exact graphics completion guards host writes; ring depth only avoids routine waits.
    private static final int PUSH_RING = 6;
    private PushSlot[] pushRing;
    private int pushSlot;
    // The cloud layer and the pass-A record last written to the log, so the pairing is reported once
    // per change: switching the mode is the one thing a player cannot check from the frame itself.
    private int loggedCloudMode = -1;
    private int loggedPrimaryRaygen = -1;
    private RtDisplayPipeline displayPipeline;
    private RtSharpenPipeline sharpenPipeline;
    private RtDofPostPipeline dofPostPipeline;
    private RtBloomPipeline bloomPipeline;
    // Atmosphere LUTs (transmittance + multiple scattering + this frame's sky view). Device-lifetime; the
    // two static tables are baked on the first frame that records the pass.
    private RtSkyLut skyLut;
    private ItrpVolumeNoise cloudNoise;
    // Rain streaks: the last pass to write rrOutput. Created alongside the sky LUT it samples, and torn
    // down before it, because its descriptor set holds that LUT's sampler.
    private RtRainPipeline rainPipeline;
    private RtDebugPresentPipeline debugPresentPipeline;
    private RtToneLut sdrToneLut;
    private RtToneLut hdrToneLut;
    private RtToneLut lookLut;
    // Absolute classpath path of the LMT currently uploaded into lookLut (null until first load), so
    // the swap check above is a string compare on the steady-state path and a matching name is never
    // re-read from the Resource.
    private String loadedLookLutName;
    private int loadedHdrLutNits = -1;
    private RtImage output;
    // Packed primary -> indirect continuations. Pass A is fixed at one sample and owns two records per
    // render pixel (base + optional transmission); Pass B resamples them at the configured SPP.
    private RtBuffer continuationQueue;
    // Camera-centred radiance probe grid the indirect walk reads instead of tracing its deeper bounces.
    // One allocation holds both copies: the frame writes one and every query reads the other, so a path
    // never samples a probe that this frame is still refreshing.
    private RtBuffer probeGrid;
    private boolean probeGridNeedsClear;
    private RtImage displayImage;
    // The display mapper's own output, before sharpening: the mapper writes these and the sharpen pass reads
    // them, so the 3x3 taps never race a neighbouring thread's write to the image being produced. The HDR
    // member exists only while HDR output is enabled, exactly like hdrDisplayImage.
    private RtImage displayComposeImage;
    private RtImage hdrComposeImage;
    // The post-process depth of field's half-res accumulation pair: the gather's far and near fields
    // for the SDR channel, plus the HDR pair while HDR output is on. Always allocated 鈥?the dof mode
    // is a live setting and these are the smallest images in the display chain's buffer set (~7 MB a
    // pair at 1440p) 鈥?so switching the mode never needs a resource rebuild.
    private RtImage dofFarImage;
    private RtImage dofNearImage;
    private RtImage dofHdrFarImage;
    private RtImage dofHdrNearImage;
    // Bloom pyramid, finest first: level 0 is half display resolution and each level halves again. The
    // display mapper reads level 0, which the upsample sweep leaves holding the sum of every band.
    private RtImage[] bloomLevels = new RtImage[0];
    // Lens flare chain, both textures at display size / lensDivisor: the source field (the exposed frame's
    // light that overflows the lens) and the flare image the display mapper adds. The flare pass reads the
    // first and writes the second, and the dust is lit by bloom level 0.
    private RtLensPipeline lensPipeline;
    private RtImage lensHotImage;
    private RtImage lensFlareImage;
    // The divisor the two lens images were allocated with, so a resolution change reaches the rebuild below
    // instead of leaving images at the old size bound to the gathers.
    private int lensDivisor;
    // Screen-space god rays: the rays image the display mapper adds and the one-dispatch pass that
    // gathers it. Sized like the flare image, at the display size divided by its own resolution dial.
    private RtGodRaysPipeline godRaysPipeline;
    private RtImage godRaysImage;
    private int godRayDivisor;
    // Shutter motion blur before tone mapping: weighted display-res velocity, 16x16 tile-max velocity
    // and the linear blurred image the display mapper reads while the effect is active. All three are
    // allocated with the rest of the display chain so toggling motion blur never rebuilds resources.
    private RtMotionBlurPipeline motionBlurPipeline;
    private RtImage motionBlurVelocity;
    private RtImage motionBlurTile;
    private RtImage motionBlurImage;
    // Glare chain: unthresholded octave pyramid, low-res bright-pixel gather and its full-resolution
    // composite target. The display mapper reads glareComposedImage while glareActive is latched true.
    private RtGlarePipeline glarePipeline;
    private RtImage[] glareLevels = new RtImage[0];
    private RtImage glareScreenImage;
    private RtImage glareComposedImage;
    private int glareDivisor;
    private float glareSunU;
    private float glareSunV;
    private float glareSunStrength;
    private float glareSunHalfTan;
    private int glareSunSquare;
    private boolean glareActive;

    // One-shot live photograph requested by the camera mod. The next live display frame integrates
    // motion blur over the camera's shutter interval and copies displayImage directly into a host
    // readback buffer in its own command buffer; a later endFrame reads it once the graphics-use
    // timeline token proves the GPU copy has completed (non-blocking poll on the render thread).
    private RtPhotoApi.Frame livePhotoSink;
    private float livePhotoShutter = 1.0f / 60.0f;
    private long livePhotoRequestedNano;
    private RtBuffer livePhotoBuffer;
    private int livePhotoWidth, livePhotoHeight;
    private boolean livePhotoCopyArmed, livePhotoTokenArmed;
    private final RtGpuExecutor.TrackedGraphicsUse livePhotoUse = new RtGpuExecutor.TrackedGraphicsUse();
    private long liveFrameLastNano;
    private float liveFrameIntervalSeconds = 1.0f / 30.0f;
    private final Matrix4f motionBlurInvCurViewProj = new Matrix4f();
    // Latched once per render() before displayPipeline.setImages so binding and dispatch always agree.
    private boolean blurPhotoMeanFrame;
    // Pre-pause live motion guide and matrices for a motion-blurred accumulated still photo.
    private RtImage photoMotionGuide;
    private RtImage photoDepthGuide;
    private final Matrix4f photoBlurCurViewProj = new Matrix4f();
    private final Matrix4f photoBlurPrevViewProj = new Matrix4f();
    private float photoBlurCamDeltaX, photoBlurCamDeltaY, photoBlurCamDeltaZ;
    private float photoBlurFrameInterval = 1.0f / 30.0f;
    private boolean photoBlurGuidesReady;
    // This frame's gather target (display UV) and host visibility gate, set once in recordFrame.
    private float godRaySunU;
    private float godRaySunV;
    private float godRaySunStrength;
    // Parallel PQ-encoded ([0,1], ST.2084) HDR display image. Written alongside displayImage only while
    // HDR output is enabled (allocated on demand for exactly that state 鈥?see ensureOutput). When the PQ
    // swapchain is active, the combined UI overlay is composited over this image, then this image is
    // blitted straight to the swapchain.
    private RtImage hdrDisplayImage;
    /**
     * 1x1 stand-in bound into the display pipeline's HDR slot while {@link #hdrDisplayImage} does not
     * exist: the shader binding is format-qualified rgba16f, so the descriptor always needs a legal view
     * even though the dispatch's hdrEnabled flag keeps the write gated off.
     */
    private RtImage hdrBindingPlaceholder;
    // Set true after this frame's display dispatch wrote hdrDisplayImage (HDR enabled + RT ran); gates the
    // HDR present blit so a frame where RT did not run falls back to the vanilla SDR present.
    private boolean hdrWrittenThisFrame;
    // DLSS-FG "hudless" resource: a copy of the main render target before the combined UI overlay
    // composites back on top. Lazily allocated (only meaningful once FG + the UI overlay redirect are both
    // active), resized on demand.
    private RtImage fgHudlessImage;
    // Same idea as fgHudlessImage but for the HDR present path: a copy of hdrDisplayImage taken in
    // presentHdr right before its own combined-UI composite dispatch overwrites it in place (see
    // captureFgHdrHudless). Already PQ-encoded (same as hdrDisplayImage), so this is a plain image copy, not
    // a format conversion 鈥?DLSS-FG requires a display-ready EOTF-encoded [0,1] signal (its programming
    // guide explicitly disallows scRGB), and PQ is exactly that.
    private RtImage fgHdrHudlessImage;
    // Composites the combined UI overlay over hdrDisplayImage at paper white, just before present.
    private RtHdrCompositePipeline hdrCompositePipeline;
    private long hdrUiSampler;

    private static final class PushSlot {
        final RtBuffer buffer;
        final RtGpuExecutor.TrackedGraphicsUse graphicsUse = new RtGpuExecutor.TrackedGraphicsUse();

        PushSlot(RtBuffer buffer) {
            this.buffer = buffer;
        }
    }
    // Menu/non-RT present: converts the SDR main target (sRGB) to PQ-encoded at paper white so menus,
    // the title panorama and the loading screen present correctly to the PQ swapchain instead of being
    // raw-copied (misdisplayed). Lazily created; the image is sized to the swapchain.
    private RtSdrPresentPipeline sdrPresentPipeline;
    private RtImage sdrPresentImage;
    // DLSS Frame Generation: per-generated-frame interpolated output images (backbuffer size/format), and
    // the jitter-free reprojection matrices derived from the MV view-projections each frame. In HDR mode
    // these hold DLSSG's raw PQ-encoded output, which is blitted straight to the (PQ) swapchain 鈥?no decode
    // needed since the swapchain itself is PQ-native.
    private RtImage[] fgInterp = new RtImage[0];
    private int fgInterpW = -1;
    private int fgInterpH = -1;
    private int fgInterpFormat = Integer.MIN_VALUE;
    private boolean fgReset = true;
    private final Matrix4f fgClipToPrev = new Matrix4f();
    private final Matrix4f fgPrevToClip = new Matrix4f();
    private final Matrix4f fgMatTmp = new Matrix4f();
    // Self-made interpolation instead of a vendor backend: the generated frame plus the previous displayed
    // frame it blends against. The history is written only after the interpolation has read it.
    private RtFgInterpPipeline fgInterpPipeline;
    /** Packs the swapchain size of the last logged missing-HUD-less warning, so it warns once per size. */
    private int fgHudlessMismatch = -1;
    /** No traced guides yet: routine on menu/loading frames, so it is counted without being logged. */
    private static final int FG_FSR_SKIP_GUIDES = 1;
    /** The FidelityFX context is absent or could not be built. */
    private static final int FG_FSR_SKIP_NO_CONTEXT = 2;
    /** A context exists but a rebuild is still waiting for the resize to settle. */
    private static final int FG_FSR_SKIP_SETTLING = 3;
    /** The context is up and the inputs were valid, but the dispatch itself returned non-OK. */
    private static final int FG_FSR_SKIP_DISPATCH_FAILED = 4;
    /**
     * Why the last FSR call produced no generated frame, and when that reason was last reported. FSR's own
     * diagnostics only speak when a call fails; a context that never came up, or a dispatch the SDK rejects,
     * otherwise costs the feature silently and looks identical to frame generation simply not running.
     */
    private int fgFsrSkipReason = -1;
    private long fgFsrSkipLoggedNs;
    private int fgFsrSkipStreak;
    /** Shortest gap between two warnings for the same reason, so a persistent cause costs one line per interval. */
    private static final long FG_FSR_SKIP_RELOG_NS = 2_000_000_000L;
    private RtImage fgSelfInterp;
    private RtImage fgSelfHistory;
    private boolean fgSelfHistoryWritten;
    // Guide buffers (first-hit attributes for DLSS-RR): normal+roughness, albedo, depth, motion,
    // specular albedo, reflection motion, and reflection hit distance.
    private RtImage gNormal;
    private RtImage gAlbedo;
    private RtImage gDepth;
    private RtImage gMotion;
    /**
     * NEE-AT's distribution buffers and bake, created on the first frame the feature is on and kept for the
     * renderer's lifetime so a toggle does not churn allocations. Null until then.
     */
    private RtNeeAtBake neeAtBake;
    /** The two bounce-0 reservoir images, and which index this frame writes. */
    private RtImage[] reservoirImages = new RtImage[0];
    /** The companion (s,t) rectangle coordinates, one image per side, advanced on the same index. */
    private RtImage[] reservoirSampleImages = new RtImage[0];
    /**
     * The backup layer's ping-pong pair, advanced on the same index as the primary's. A pixel whose
     * primary survivor is fully occluded shades this layer's survivor instead, so the two pairs must
     * never be one step apart.
     */
    private RtImage[] reservoirBackupImages = new RtImage[0];
    private RtImage[] reservoirBackupSampleImages = new RtImage[0];
    /**
     * Half-resolution indirect scratch, {@code [radiance, depth]}. Allocated at half the render size on
     * every frame even when the setting is off, because bindings 23/24 are part of the descriptor layout
     * either way and an unbound slot is an undefined-descriptor device fault.
     */
    private RtImage[] indirectHalfImages = new RtImage[0];
    /**
     * The marched cloud deck at half the render size: rgb the deck's own radiance, alpha its
     * transmittance. Allocated on every frame for the same reason the pair above is — binding 30 is part
     * of the descriptor layout either way.
     */
    private RtImage cloudHalfImage;
    private int reservoirWrite;
    /**
     * RTXDI's DI reservoir store: three arrays of packed reservoirs that rotate once per traced frame, so
     * the temporal pass reads the shaded history, the spatial pass reads the temporal output, and the
     * shade lands in the array the next frame reads back. Null when the RTXDI record was not built, which
     * leaves the pass switched off.
     */
    private RtBuffer rtxdiReservoirs;
    /**
     * Spatial resampling's neighbour table: 8192 unit-disc offsets, filled once. Null on the same terms as
     * the reservoir store; the shader then skips the spatial pass.
     */
    private RtBuffer rtxdiNeighborOffsets;
    /** SBT index of the RTXDI temporal raygen, or -1 when the record was not compiled into this build. */
    private int rtxdiRaygen = -1;
    /** SBT index of the RTXDI spatial raygen, or -1 when the record was not compiled into this build. */
    private int rtxdiSpatialRaygen = -1;
    private RtImage gSpecAlbedo;
    private RtImage gSpecMotion;
    /** Axial distance to the reflected image, or 0 where the pixel shows no reflection. Optional RR input. */
    private RtImage gSpecHitDist;
    // The pinhole view depth per render pixel. Two things read it back: the primary raygen, to ceiling its
    // own aperture per pixel, and the autofocus meter, to decide where the focal plane sits next (see
    // RtDepthOfField and RtFocusProbe). Not a guide: DLSS-RR never sees it, and only a frame with a lens
    // open writes it. A ping-pong pair for the same reason the reservoirs are one -- a thread reads the
    // texel the previous traced frame wrote while writing its own -- and it advances on that pair's step.
    private RtImage[] focusDepthImages = new RtImage[0];
    private int focusDepthWrite;
    /** Meters the centre of that depth into this frame's focal distance. Created while the lens is open. */
    private RtFocusProbe focusProbe;
    /** Indirect trace counters, copied back one frame late; read by the frame stats row. */
    private RtTraceStats traceStats;
    /**
     * Per-pixel adaptive sample target, one uint per render pixel. Null while {@code lights.adaptive-spp}
     * is off, which also pushes address 0 so the shaders keep the base count and skip the map writes.
     */
    private RtBuffer sppMap;
    private boolean sppMapNeedsClear;
    /** The RTXDI history was freshly allocated and its reservoir store still reads as garbage. */
    private boolean rtxdiReservoirsNeedsClear;
    /** Whether this frame records the indirect-trace counters; decided once so every publish agrees. */
    private boolean traceStatsThisFrame;
    // Per-pixel volumetric diagnostics (debug views 10..13), render-res like the guides. Written by the
    // primary raygen only on frames whose WorldPush carries WORLD_FLAG_VOLUME_DEBUG; the debug present
    // pass shows one channel per view. Allocated only while one of those views is selected: it is a
    // render-res RGBA16F image that nothing else reads.
    private RtImage volumeDebug;
    /** Bound in volumeDebug's slot while no view samples it, so the descriptor stays format-legal. */
    private RtImage volumeDebugPlaceholder;
    // Display-res RT image the display mapper reads: DLSS-RR writes it (render -> display denoise+upscale), or a
    // linear blit of `output` fills it when RR is off/unavailable (the no-RR reference / fallback).
    private RtImage rrOutput;
    // Display-res source the display chain actually maps. A still run writes its accumulated mean here;
    // without one the live rrOutput is copied in, so the chain's descriptor bindings never change per frame.
    private RtImage stillSource;
    /** Render-res colour the reconstructor reads: the trace after isolated outliers have been clamped. */
    private RtImage rrInput;
    /** Own pipeline instance, so the clamp's descriptor set cannot collide with a still run's. */
    private RtStillDenoisePipeline rrFireflyClamp;
    private final RtExposure exposure = new RtExposure();

    // Trace + guide buffers run at render res; composite (display-mapping) runs at display res.
    private int displayW = -1;
    private int displayH = -1;
    private int renderW = -1;
    private int renderH = -1;
    // What ensureOutput last sized the render/guide images for, so a quality change (or RR being
    // toggled) at a fixed window size is noticed even though displayW/displayH didn't change.
    private boolean renderSizeRrEnabled;
    private int renderSizeRrQuality = Integer.MIN_VALUE;
    // Same idea for the HDR output toggle: it decides whether hdrDisplayImage exists at all, so a runtime
    // switch must trigger the ensureOutput rebuild that allocates or frees it.
    private boolean renderSizeHdrEnabled;
    // ...and for the volume-debug image, which only exists while a view that samples it is selected.
    private boolean renderSizeVolumeDebug;

    // Motion-vector reprojection state: the previous frame's camera-relative view-projection and
    // camera position, read into the push constant each frame then advanced at frame end.
    private final Matrix4f mvPrevProjView = new Matrix4f();
    private final Matrix4f mvCurProjView = new Matrix4f();
    private final Matrix4f mvPushMatrix = new Matrix4f();
    private final Matrix4f mvPrevInvProjView = new Matrix4f();
    private final Matrix4f frameInvViewProj = new Matrix4f();
    private final BlockPos.MutableBlockPos cameraBlockPos = new BlockPos.MutableBlockPos();
    private double mvPrevCamX;
    private double mvPrevCamY;
    private double mvPrevCamZ;
    private float mvCamDeltaX;
    private float mvCamDeltaY;
    private float mvCamDeltaZ;
    private boolean mvHasPrev;
    private double previousWaterWaveClock;
    private boolean waterWaveTimeValid;
    // The rain level pushed last frame, so WorldPush.weather can carry both ends of the transition
    // instead of forcing the shaders to diff against a history they do not have.
    private float previousRainLevel;
    // Eased wetness of the camera lens 0..1: fills while the eye is in the rain and dries after it,
    // so the drop field arrives and leaves as droplets thinning rather than as a switch.
    private float lensWetness;
    // The drop field's density and its own clock, both held while the lens dries: existing drops
    // stop moving and fade out with lensWetness instead of the field spawning new ones.
    private float lensDensity;
    private double lensClockSeconds;
    // Seconds spent drying since the rain left the lens; drives the slowed slide of the leftovers.
    private double lensDrySeconds;
    // The rainbow strength of the previous frame, so its comings and goings reach the log once each.
    private float loggedRainbow;
    // Accumulated rain soak 0..1: fills while it rains, dries slowly after. Pushed as the weather's share
    // of surface wetness, so a shower keeps the ground dark and puddled through its gaps.
    private float rainSoak;
    // Eased share of the aurora's on/off state: 0 outside a snowy biome or with the switch off, 1 inside
    // one. Easing across the biome boundary is the whole reason it is a float rather than a boolean.
    private float auroraGain;
    // Accumulated wave clock (s) and the timestamp it was last advanced from. Accumulating is what lets
    // the speed control change the rate without jumping the phase to a different wall-clock multiple. It
    // is a double and never wraps: only each band's reduced share of it reaches the shader.
    private double waterWaveClock;
    // Clouds/fog and foliage each accumulate their own seconds, so the time warp can race one without the
    // other. Both are doubles like the wave clock and only their wrapped float share is pushed.
    private double cloudClockSeconds;
    // Accumulated wind displacement of the cloud layers, in blocks, in the direction the noise field is
    // sampled. Each layer integrates its own speed, so a slider move changes the rate and never
    // teleports a cloud; the azimuth rotates the rate, so turning the wind re-aims what comes next.
    private double cloudDeckDriftX;
    private double cloudDeckDriftZ;
    private double cloudFlatDriftX;
    private double cloudFlatDriftZ;
    // Scroll through the shape/detail volumes' height axis, in texture tiles. Only a moving slice
    // changes the cloud shapes; integrated against the evolution speed so the slider is continuous.
    private double cloudEvolveTiles;
    // The wave clock rate last frame, so a storm's rate change can be folded into the clock phase.
    private float lastWaterWaveRate = -1f;
    // Eased share of the storm's wind 0..1. One value drives the plants' throw and period and the
    // sea's height and pace, so the whole scene answers the same gust.
    private float stormWind;
    // Accumulated sway angle in radians. Accumulating the angle rather than multiplying a clock by
    // the period keeps a period change (rain arriving) from teleporting every plant's phase.
    private double foliageWindPhase;
    private final RtTimeWarp timeWarp = new RtTimeWarp();
    private long waveClockNanos;
    // The traced camera's lens, which carries the focal plane from frame to frame so auto-focus racks
    // into place rather than jumping to whatever the crosshair found last frame.
    private final RtDepthOfField depthOfField = new RtDepthOfField();
    private long atlasSampler;
    private long endSkySampler;
    private boolean failed;
    private boolean loggedActive;

    // Camera captured each frame from GameRenderer (unjittered level projection + camera rotation + pos).
    private final Matrix4f frameProjection = new Matrix4f();
    private final Matrix4f frameViewRotation = new Matrix4f();
    // Scratch for projecting the sun: clip = projection * viewRotation * direction.
    private final Matrix4f godRayProjView = new Matrix4f();
    private final Vector4f godRaySunClip = new Vector4f();
    private double camX;
    private double camY;
    private double camZ;
    private boolean frameCaptured;
    private long celestialUvAtlasHandle;
    private int celestialUvMoonPhase = -1;
    private float sunU0;
    private float sunV0;
    private float sunU1 = 1f;
    private float sunV1 = 1f;
    private float moonU0;
    private float moonV0;
    private float moonU1 = 1f;
    private float moonV1 = 1f;
    private float endFlashU0;
    private float endFlashV0;
    private float endFlashU1 = 1f;
    private float endFlashV1 = 1f;

    // Per-frame TLAS resources, rebuilt in place from a small ring of persistent slots (see
    // RtAccel.TlasRing 鈥?replaces the old create-and-defer-destroy-per-frame churn whose VMA slow path
    // showed up as rare multi-ms prepareTlas spikes).
    private final RtAccel.TlasRing tlasRing = new RtAccel.TlasRing();

    // This frame's TLAS handle, published after prepareTlas so the world-overlay pass (block outline's
    // rayQueryEXT occlusion test) can bind the exact same acceleration structure the primary trace used 鈥?    // same-queue submission order (RtWorldOverlay's transient buffer runs later, same graphics queue)
    // makes the TLAS build's writes visible without an extra semaphore, matching every other overlay
    // feature's reliance on in-order queue execution for this frame's world content.
    private volatile long currentTlasHandle;
    private RtGpuExecutor.GraphicsUse pendingGraphicsUse;

    private RtComposite() {
    }

    /** This frame's TLAS handle (0 if none built yet), for {@code dev.comfyfluffy.caustica.rt.overlay} occlusion queries. */
    public long currentTlasHandle() {
        return currentTlasHandle;
    }

    private static Identifier[] createMoonIds() {
        MoonPhase[] phases = MoonPhase.values();
        Identifier[] ids = new Identifier[phases.length];
        for (int i = 0; i < phases.length; i++) {
            ids[i] = Identifier.withDefaultNamespace("moon/" + phases[i].getSerializedName());
        }
        return ids;
    }

    public boolean hasFailed() {
        return this.failed;
    }

    /** Read-only access to the auto-exposure controller, for diagnostics (F3 entry, frame stats log). */
    public RtExposure exposure() {
        return exposure;
    }

    /**
     * Export the latest RT scene image at the exact input seam of the Look/LMT stage.
     *
     * <p>The GPU image stores {@code sceneLinear * preExposure} in fp16. This readback multiplies RGB by
     * the display shader's current 1x1 {@code residualExposure}, in float32, then quantizes the resulting
     * exposure-adjusted scene-linear image to fp16 EXR. Metadata keeps both factors so the original scene-linear
     * values can be reconstructed with {@code RGB / (preExposure * residualExposure)}.
     *
     * @return {@code true} when a current RT frame was available and written
     */
    public boolean exportLatestResidualExposureExr(Path outputPath) throws java.io.IOException {
        RenderSystem.assertOnRenderThread();
        RtContext ctx = RtContext.currentOrNull();
        if (!enabled() || failed || ctx == null || rrOutput == null || exposure.image() == null
                || displayW <= 0 || displayH <= 0 || pendingGraphicsUse != null) {
            return false;
        }

        long pixelCount = Math.multiplyExact((long) displayW, (long) displayH);
        long rgbaBytes = Math.multiplyExact(pixelCount, 4L * Short.BYTES);
        long totalBytes = Math.addExact(rgbaBytes, Float.BYTES);
        if (pixelCount > Integer.MAX_VALUE / 4L) {
            throw new IllegalArgumentException("EXR capture is too large for a Java array: "
                    + displayW + "x" + displayH);
        }

        // All ordinary frame commands have been submitted before the F2 key is handled. Drain them before
        // a private one-shot copy so rrOutput and the exposure image describe the same completed frame.
        ctx.waitIdle();
        RtBuffer readback = ctx.createReadbackBuffer(totalBytes, "residual-exposure EXR readback");
        try {
            ctx.submitSync(cmd -> recordExrReadback(ctx, cmd, readback, rgbaBytes));
            readback.invalidate();

            float residualExposure = MemoryUtil.memGetFloat(readback.mapped + rgbaBytes);
            RtExposure.CaptureMetadata exposureMetadata = exposure.captureMetadata(residualExposure);
            short[] exposedRgba = new short[Math.toIntExact(pixelCount * 4L)];
            for (int sample = 0; sample < exposedRgba.length; sample++) {
                short storedHalf = MemoryUtil.memGetShort(readback.mapped + (long) sample * Short.BYTES);
                float value = Float.float16ToFloat(storedHalf);
                if ((sample & 3) != 3) {
                    value *= residualExposure;
                }
                // Residual exposure is expected to keep this seam comfortably centred in fp16. Clamp only
                // true outliers/infinities so a pathological light cannot poison a grading application.
                value = Math.clamp(value, -65504.0f, 65504.0f);
                exposedRgba[sample] = Float.floatToFloat16(value);
            }

            RtOpenExrWriter.write(outputPath, displayW, displayH, exposedRgba,
                    new RtOpenExrWriter.Metadata(
                            exposureMetadata.preExposure(),
                            exposureMetadata.residualExposure(),
                            exposureMetadata.absoluteExposure(),
                            exposureMetadata.mode(),
                            exposureMetadata.evScene(),
                            exposureMetadata.evTarget(),
                            exposureMetadata.evApplied(),
                            LOOK.id() + "@" + LOOK.packageVersion(),
                            frameCounter));
            return true;
        } finally {
            readback.destroy();
        }
    }

    private void recordExrReadback(RtContext ctx, VkCommandBuffer cmd, RtBuffer readback, long exposureOffset) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd,
                     "residual-exposure EXR readback")) {
            VkImageMemoryBarrier.Buffer imageBarriers = VkImageMemoryBarrier.calloc(2, stack);
            imageBarriers.get(0).sType$Default()
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(rrOutput.image);
            imageBarriers.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .levelCount(1).layerCount(1);
            imageBarriers.get(1).sType$Default()
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(exposure.image().image);
            imageBarriers.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .levelCount(1).layerCount(1);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, imageBarriers);

            VkBufferImageCopy.Buffer sceneCopy = VkBufferImageCopy.calloc(1, stack);
            sceneCopy.get(0).bufferOffset(0L);
            sceneCopy.get(0).imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            sceneCopy.get(0).imageExtent().set(displayW, displayH, 1);
            VK10.vkCmdCopyImageToBuffer(cmd, rrOutput.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    readback.handle, sceneCopy);

            VkBufferImageCopy.Buffer exposureCopy = VkBufferImageCopy.calloc(1, stack);
            exposureCopy.get(0).bufferOffset(exposureOffset);
            exposureCopy.get(0).imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            exposureCopy.get(0).imageExtent().set(1, 1, 1);
            VK10.vkCmdCopyImageToBuffer(cmd, exposure.image().image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    readback.handle, exposureCopy);

            VkMemoryBarrier.Buffer hostBarrier = VkMemoryBarrier.calloc(1, stack);
            hostBarrier.get(0).sType$Default().srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_HOST_BIT, 0, hostBarrier, null, null);
        }
    }

    /**
     * Whether the current frame must retain vanilla world rendering while RT resource state converges.
     *
     * <p>The composite still runs at the normal seam so it can consume the one-frame epoch gate or observe
     * the newly uploaded atlas. This method only prevents {@code LevelRenderer} from being cancelled before
     * a deliberately transient {@link #composite} return. Such a return is not a renderer failure and must
     * not trip {@code VanillaRenderController}'s permanent safety latch.</p>
     */
    public boolean requiresVanillaWorldFallback() {
        // Pipeline creation publishes a new material epoch and deliberately makes composite() return
        // false once so RtTerrain can apply the matching full clear. Keep vanilla alive for that bring-up
        // frame; otherwise LevelRenderer is cancelled before composite() discovers it must fall back and
        // VanillaRenderController permanently latches the resulting missing replacement frame.
        if (worldPipeline == null || !materialBindingsReady) {
            return true;
        }
        if (materialEpochTraceGate) {
            return true;
        }
        if (RtEntityTextures.maxTextures() > bindlessTextureCapacity) {
            return true;
        }
        if (reloadRebindRequested) {
            long atlas = blockAlbedoAtlasView();
            return atlas == 0L || atlas == boundBlockAlbedoAtlasHandle;
        }
        return false;
    }

    /**
     * Clear the failure latch on an explicit render-state invalidation (F3+A, dimension change) so RT
     * re-arms after a transient error instead of staying on vanilla until restart. A deterministic
     * failure just latches again on the next frame (bounded log spam: one error line per invalidation).
     */
    public void resetFailureLatch() {
        if (failed) {
            failed = false;
            CausticaMod.LOGGER.info("RT failure latch cleared by render-state invalidation; retrying RT");
        }
        // RR and the frame-generation backends latch independently of the composite; hand them the
        // same recovery path. Each reset is a no-op while its backend is healthy.
        RtFramePresenter.INSTANCE.resetFailure();
        RtFsrFg.INSTANCE.resetFailure();
        RtDlssFg.INSTANCE.resetFailure();
        RtDlssRr.INSTANCE.resetFailure();
        RtWorldOverlay.INSTANCE.resetFailureLatch();
        RtUiOverlay.resetFailureLatch();
    }

    /** Capture the frame's camera for the next composite. Called from GameRendererMixin. */
    public void captureFrame(Matrix4f projection, Matrix4fc viewRotation, double cameraX, double cameraY, double cameraZ) {
        frameProjection.set(projection);
        frameViewRotation.set(viewRotation);
        camX = cameraX;
        camY = cameraY;
        camZ = cameraZ;
        frameCaptured = true;
    }

    /** Reset exposure filtering after an explicit render-state invalidation such as F3+A. */
    public void resetExposureHistory() {
        exposure.requestReset();
    }

    /**
     * The frame's forward camera-relative view-projection (jitter-free), exactly what {@code world.rgen}
     * traced with 鈥?overlay raster passes ({@code dev.comfyfluffy.caustica.rt.overlay}) reuse it so their content lands
     * pixel-exact on the RT image. Valid after {@code updateMotion} ran this frame; do not mutate.
     */
    public Matrix4fc currentViewProjection() {
        return mvCurProjView;
    }

    /**
     * This frame's world-to-view rotation and projection, and the camera position they were built
     * for. {@link dev.comfyfluffy.caustica.rt.pipeline.RtFsrFg} needs all three because FidelityFX
     * asks for a camera basis and frustum scalars rather than matrices, and re-deriving them from
     * Minecraft's settings would risk disagreeing with what the tracer actually used.
     *
     * <p>Do not mutate what these return; they are the live fields.
     */
    public Matrix4fc frameViewRotation() {
        return frameCaptured ? frameViewRotation : null;
    }

    public Matrix4fc frameProjection() {
        return frameCaptured ? frameProjection : null;
    }

    public double cameraX() {
        return camX;
    }

    public double cameraY() {
        return camY;
    }

    public double cameraZ() {
        return camZ;
    }

    /**
     * The size the display chain renders at 鈥?what the still run's accumulator and output are sized to, and
     * what {@link RtStillRender#record} compares a new frame against.
     */
    public int displayWidth() {
        return displayW;
    }

    public int displayHeight() {
        return displayH;
    }

    /**
     * Reset per-frame present state at the very start of {@link net.minecraft.client.renderer.GameRenderer}
     * render (before any RT work). Critical for menu/no-world frames: {@link #composite()} is only called
     * while a level is rendering ({@code WorldRenderScaler} opens its window in {@code renderLevel}), so on
     * menu frames {@code composite} never runs and {@code hdrWrittenThisFrame} would otherwise keep its stale
     * {@code true} from the last world frame 鈥?presenting a black/stale HDR image behind the menu. Clearing it
     * here every frame makes {@link #isHdrPresentActive()} false on menu frames so the SDR convert-present path
     * runs instead.
     */
    public void beginFrame() {
        if (pendingGraphicsUse != null) {
            throw new IllegalStateException("Previous RT graphics use was never completed");
        }
        RtFrameStats.FRAME.beginIfInactive();
        hdrWrittenThisFrame = false;
    }

    /** This frame's completion token, valid until {@link #finishGraphicsUse()} signals it. */
    public RtGpuExecutor.GraphicsUse currentGraphicsUse() {
        RenderSystem.assertOnRenderThread();
        return pendingGraphicsUse;
    }

    /** Signal this RT frame's shared completion token after its final TLAS consumer (world overlay). */
    public void finishGraphicsUse() {
        RtGpuExecutor.GraphicsUse graphicsUse = pendingGraphicsUse;
        if (graphicsUse == null) {
            return;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            throw new IllegalStateException("RT context disappeared before graphics use completed");
        }
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice()
                .createCommandEncoder()).caustica$getBackend();
        ctx.gpuExecutor().endGraphicsUse(encoder, graphicsUse);
        pendingGraphicsUse = null;
    }

    public void endFrame() {
        RtFrameStats.FRAME.end();
        serviceLivePhoto();
        RtStillRender.INSTANCE.beginPendingMotionPhoto();
    }

    /** Starts a one-shot live display-frame photograph whose motion blur integrates over shutterSeconds. */
    public boolean requestLivePhoto(float shutterSeconds, RtPhotoApi.Frame sink) {
        RenderSystem.assertOnRenderThread();
        if (sink == null || shutterSeconds <= 0.0f || failed || livePhotoSink != null || livePhotoTokenArmed) {
            return false;
        }
        if (RtStillRender.INSTANCE.active() || !shouldMotionBlur()) {
            return false;
        }
        livePhotoShutter = shutterSeconds;
        livePhotoSink = sink;
        livePhotoRequestedNano = System.nanoTime();
        livePhotoCopyArmed = false;
        livePhotoTokenArmed = false;
        return true;
    }

    /** Drops an undelivered live photograph request; an in-flight GPU copy is retired without a callback. */
    public void cancelLivePhoto() {
        livePhotoSink = null;
        if (!livePhotoTokenArmed) {
            livePhotoCopyArmed = false;
        }
    }

    private void recordLivePhotoCopy(RtContext ctx, VkCommandBuffer cmd, MemoryStack stack) {
        if (livePhotoSink == null || livePhotoCopyArmed || livePhotoTokenArmed) {
            return;
        }
        int width = displayImage.width;
        int height = displayImage.height;
        long bytes = (long) width * height * 4L;
        RtBuffer readback = ctx.createReadbackBuffer(bytes, "camera live motion photo readback");
        VkMemoryBarrier.Buffer before = VkMemoryBarrier.calloc(1, stack);
        before.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT);
        VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, before, null, null);
        VkBufferImageCopy.Buffer copy = VkBufferImageCopy.calloc(1, stack);
        copy.get(0).imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                .baseArrayLayer(0).layerCount(1);
        copy.get(0).imageExtent().set(width, height, 1);
        VK10.vkCmdCopyImageToBuffer(cmd, displayImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                readback.handle, copy);
        VkMemoryBarrier.Buffer toHost = VkMemoryBarrier.calloc(1, stack);
        toHost.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT);
        VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT,
                0, toHost, null, null);

        livePhotoBuffer = readback;
        livePhotoWidth = width;
        livePhotoHeight = height;
        livePhotoCopyArmed = true;
        CausticaMod.LOGGER.info("Camera live motion frame recorded: {}x{}, shutter {} s, frame interval {} s",
                width, height, livePhotoShutter, liveFrameIntervalSeconds);
    }

    private void serviceLivePhoto() {
        if (!livePhotoTokenArmed || livePhotoBuffer == null) {
            return;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return;
        }
        long required = livePhotoUse.value();
        long completed = ctx.gpuExecutor().completedGraphicsUseValue();
        if (completed < required) {
            // Safety valve if the renderer stops presenting for a long time: never wedge the shutter.
            if (System.nanoTime() - livePhotoRequestedNano < 15_000_000_000L) {
                return;
            }
            ctx.waitIdle();
        }
        livePhotoBuffer.invalidate();
        ByteBuffer pixels = MemoryUtil.memByteBuffer(livePhotoBuffer.mapped, livePhotoWidth * livePhotoHeight * 4);
        int width = livePhotoWidth, height = livePhotoHeight;
        float[] rgb = new float[3 * width * height];
        for (int y = 0; y < height; y++) {
            // displayImage texel row 0 is the bottom of the frame (same row order copyRegion copies into
            // mainRenderTarget and Screenshot flips), so emit top-down rows.
            int srcRow = height - 1 - y;
            int base = srcRow * width * 4;
            int to = y * width * 3;
            for (int x = 0; x < width; x++) {
                int from = base + x * 4;
                rgb[to] = srgbByteToLinear(pixels.get(from) & 0xFF);
                rgb[to + 1] = srgbByteToLinear(pixels.get(from + 1) & 0xFF);
                rgb[to + 2] = srgbByteToLinear(pixels.get(from + 2) & 0xFF);
                to += 3;
            }
        }
        livePhotoBuffer.destroy();
        livePhotoBuffer = null;
        livePhotoCopyArmed = false;
        livePhotoTokenArmed = false;
        RtPhotoApi.Frame sink = livePhotoSink;
        livePhotoSink = null;
        if (sink != null) {
            try {
                sink.accept(rgb, width, height, 1);
            } catch (Throwable t) {
                CausticaMod.LOGGER.error("The camera could not take the live motion photograph", t);
            }
        }
    }

    private static float srgbByteToLinear(int code) {
        double value = code / 255.0;
        return (float) (value <= 0.04045 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4));
    }

    public boolean composite(GpuTexture nativeColor, int width, int height) {
        frameCounter++; // global frame serial used by remaining per-frame/entity rings and diagnostics
        VulkanDiagnostics.setInFlight("graphics-latest", "frame=" + frameCounter + " size=" + width + "x" + height);
        hdrWrittenThisFrame = false; // set true again below once this frame's HDR display image is written
        if (failed) {
            return false;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null) {
            return false;
        }
        ctx.gpuExecutor().throwIfFailed();
        // Count-bounded terrain streaming (dispatch/drain/build kick) runs here once per render frame 鈥?before
        // the ready gate below, because it is what MAKES terrain ready during the initial fill.
        try {
            RtTerrain.frame(ctx);
        } catch (Throwable t) {
            ctx.gpuExecutor().throwIfFailed();
            failed = true;
            CausticaMod.LOGGER.error("RT terrain streaming failed; reverting to vanilla path", t);
            return false;
        }
        if (RtTerrain.currentOrNull() == null || !frameCaptured || Minecraft.getInstance().level == null) {
            // No world this frame (incl. after quitting to the title 鈥?terrain residency + frameCaptured can
            // linger until an explicit invalidate, which would otherwise present a stale/empty HDR image as a
            // black menu background). Skip RT so the present path falls back to vanilla SDR / the PQ SDR
            // convert path, which shows the menu + panorama correctly.
            return false;
        }
        try {
            if (displayPipeline == null) {
                displayPipeline = RtDisplayPipeline.create(ctx);
            }
            if (sharpenPipeline == null) {
                sharpenPipeline = RtSharpenPipeline.create(ctx);
            }
            if (focusProbe == null && usesFocusMeter()) {
                focusProbe = RtFocusProbe.create(ctx);
            }
            if (traceStats == null && RtFrameStats.enabled()) {
                traceStats = RtTraceStats.create(ctx);
            }
            if (bloomPipeline == null) {
                bloomPipeline = RtBloomPipeline.create(ctx);
            }
            if (lensPipeline == null) {
                lensPipeline = RtLensPipeline.create(ctx);
            }
            if (godRaysPipeline == null) {
                godRaysPipeline = RtGodRaysPipeline.create(ctx);
            }
            if (glarePipeline == null) {
                glarePipeline = RtGlarePipeline.create(ctx);
            }
            if (motionBlurPipeline == null && CausticaConfig.Rt.MotionBlur.ENABLED.value()) {
                motionBlurPipeline = RtMotionBlurPipeline.create(ctx);
            }
            if (skyLut == null) {
                // Normally already created by ensureWorld before the pipeline exists at all; this only
                // fires if render() somehow runs before the tick-driven ensureResourcesReady has, which
                // ensureWorld's own binding order otherwise guarantees never happens.
                skyLut = RtSkyLut.create(ctx);
            }
            if (cloudNoise == null) {
                cloudNoise = new ItrpVolumeNoise();
                cloudNoise.ensure(ctx);
            }
            if (rainPipeline == null && skyLut != null) {
                // The sky-view LUT's sampler is bound into the rain pass's descriptor set, so this is
                // created after the LUT and destroyed before it.
                rainPipeline = RtRainPipeline.create(ctx, skyLut.sampler());
            }
            if (debugPresentPipeline == null) {
                debugPresentPipeline = RtDebugPresentPipeline.create(ctx);
            }
            if (rrFireflyClamp == null) {
                rrFireflyClamp = RtStillDenoisePipeline.create(ctx);
            }
            if (sdrToneLut == null) {
                sdrToneLut = RtToneLut.load(ctx, "sdr_aces2_rec709.bin");
            }
            // The mastering target is live, so track it each frame.
            int wantedHdrNits = CausticaConfig.Rt.Hdr.PEAK_NITS.value();
            if (hdrToneLut == null || loadedHdrLutNits != wantedHdrNits) {
                RtToneLut newHdrLut = RtToneLut.load(ctx, "hdr_aces2_rec2020_" + wantedHdrNits + "nit.bin");
                if (newHdrLut.size != sdrToneLut.size) {
                    // display.comp's lutSize push constant is shared by both LUT samples (see
                    // lutTexCoord()); bake_display_lut.py currently always sizes both the same, but
                    // this would silently misalign one LUT's edge texels if that ever changed.
                    newHdrLut.destroy();
                    throw new IllegalStateException("SDR/HDR tone LUT size mismatch: "
                            + sdrToneLut.size + " vs " + newHdrLut.size);
                }
                if (hdrToneLut != null) {
                    ctx.waitIdle(); // nits-step change is rare; no in-flight frame may sample the old LUT
                    hdrToneLut.destroy();
                }
                hdrToneLut = newHdrLut;
                loadedHdrLutNits = wantedHdrNits;
            }
            // The scene-referred LMT is part of the immutable versioned look package and shared by
            // both SDR and HDR output transforms. Unlike the HDR LUT above it CAN be swapped
            // independently at runtime 鈥?tonemap.look-override names another .bin in the same
            // directory 鈥?because an LMT is a scene-referred curve: it never changes how much of the
            // scene the display transform sees, only its shape, so the exposure history stays valid.
            // Re-checked every frame rather than only when null, so iterating on a look does not need
            // a rebuild. Reading the Resource is skipped when the name already matches.
            String wantedLmtName = lookQualifiedLmtName();
            if (!wantedLmtName.equals(loadedLookLutName)) {
                RtToneLut newLookLut = tryLoadLookLut(ctx, wantedLmtName);
                if (newLookLut != null) {
                    if (lookLut != null) {
                        ctx.waitIdle(); // no in-flight frame may sample the old LUT
                        lookLut.destroy();
                    }
                    lookLut = newLookLut;
                    loadedLookLutName = wantedLmtName;
                }
            }
            if (lookLut == null) {
                // First load failed and there was nothing to fall back to (should not happen: the
                // packaged LMT is validated by RtLookPackage's static initializer).
                lookLut = RtToneLut.loadResource(ctx, LOOK.lmtResource());
                loadedLookLutName = LOOK.lmtResource();
            }
            // A resource reload re-stitches the block atlas. We've already torn down the world pipeline
            // (onResourceReloadStart) so nothing references the old atlas, but MC's deferred free keeps the
            // old view handle live for a few frames, then swaps in the new atlas (whose GPU upload may lag,
            // leaving the handle 0 transiently). Skip RT 鈥?vanilla renders 鈥?until the handle becomes a
            // fresh, non-zero value different from what we last bound; only then rebuild against it.
            if (reloadRebindRequested) {
                long atlas = blockAlbedoAtlasView();
                if (atlas == 0L || atlas == boundBlockAlbedoAtlasHandle) {
                    return false;
                }
            }
            // RR resolved its true optimal render size after the first feature creation (the DLSSD
            // library registers the optimal-settings callback only once loaded) 鈥?invalidate the
            // cached render size so ensureOutput re-queries and rebuilds at it.
            if (RtDlssRr.INSTANCE.takeRefreshRequest()) {
                renderSizeRrQuality = Integer.MIN_VALUE;
            }
            ensureOutput(ctx, width, height);
            // ensureOutput's rebuild path (only taken on resize/RR-setting change) already rebinds
            // displayPipeline's descriptor set; this covers the case ensureOutput early-returned but
            // hdrToneLut/lookLut may have been hot-swapped just above; setImages is a no-op if the bound
            // views already match, so this is cheap on every other frame.
            RtToneLut boundLookLut = lookLut;
            blurPhotoMeanFrame = shouldBlurPhotoMean();
            glareActive = shouldGlare();
            displayPipeline.setImages(displayComposeImage.view, displayMapperSource().view, exposure.image().view,
                    hdrBindingView(ctx, hdrComposeImage),
                    sdrToneLut.view(), sdrToneLut.sampler(), hdrToneLut.view(), hdrToneLut.sampler(),
                    boundLookLut.view(), boundLookLut.sampler(), bloomLevels[0].view, bloomPipeline.sampler(),
                    lensFlareImage.view, lensPipeline.sampler(),
                    godRaysImage.view, godRaysPipeline.sampler(), exposure.stateBuffer());
            bloomPipeline.setImages(stillSource.view, exposure.image().view, bloomLevels);
            lensPipeline.setImages(stillSource.view, exposure.image().view, lensHotImage, lensFlareImage,
                    bloomLevels[0].view);
            godRaysPipeline.setImages(stillSource.view, gDepth.view, exposure.image().view, godRaysImage);
            sharpenPipeline.setImages(displayImage.view, hdrBindingView(ctx, hdrDisplayImage),
                    displayComposeImage.view, hdrBindingView(ctx, hdrComposeImage));
            debugPresentPipeline.setImages(displayImage.view, gNormal.view, gAlbedo.view, gDepth.view,
                    gMotion.view, gSpecAlbedo.view, gSpecMotion.view, rrOutput.view, exposure.image().view,
                    volumeDebugView(), exposure.stateBuffer());
            // Cheap idempotent check every frame (not just on resize): if the exposure mode is switched
            // manual -> auto at runtime (video settings), the auto-mode histogram/state/pipeline must be
            // allocated before recordFrame's exposure.record() below needs them, or it throws.
            exposure.ensureResources(ctx);
            refreshPipelineShapeIfNeeded(ctx);
            RtPipeline active = ensureWorld(ctx);
            if (materialEpochTraceGate) {
                materialEpochTraceGate = false;
                return false;
            }
            refreshMaterialBindingsIfNeeded(ctx);
            updateMotion();
            recordFrame(ctx, active, nativeColor);
            if (!loggedActive) {
                loggedActive = true;
                CausticaMod.LOGGER.info("RT composite active (terrain): {}x{}, RT output replaces the world target{}"
                        , width, height,
                        RtAccel.cutoutOpaqueProbeActive() ? " [cutout any-hit ceiling probe ON]" : "");
            }
            return true;
        } catch (Throwable t) {
            // Close a graphics-use claimed by a half-run recordFrame before anything else: an open
            // token would make the next beginFrame() throw, turning one bad frame into a crash loop.
            if (pendingGraphicsUse != null) {
                try {
                    finishGraphicsUse();
                } catch (Throwable cleanup) {
                    pendingGraphicsUse = null;
                    CausticaMod.LOGGER.warn("RT graphics use could not be closed after a composite failure",
                            cleanup);
                }
            }
            ctx.gpuExecutor().throwIfFailed();
            failed = true;
            CausticaMod.LOGGER.error("RT composite failed; reverting to vanilla path", t);
            return false;
        }
    }

    /**
     * Bring the world pipeline + LabPBR atlases up as soon as we're in a world and the block atlas is
     * loaded 鈥?<em>before</em> terrain tessellates 鈥?so the immutable material snapshot is available to
     * the first worker section. Driven from the client tick ahead of {@link RtTerrain#update}. No-op once
     * the pipeline exists, while a reload rebuild is pending (the reload path rebuilds against the new
     * atlas), or until we're in a world with the atlas ready. The heavy {@code _s}/{@code _n} atlases are
     * deliberately not built at the menu 鈥?only once a world is entered.
     */
    public void ensureResourcesReady(RtContext ctx) {
        if (failed || worldPipeline != null || reloadRebindRequested) {
            return;
        }
        if (Minecraft.getInstance().level == null || blockAlbedoAtlasView() == 0L) {
            return;
        }
        try {
            ensureWorld(ctx);
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("RT resource bring-up failed; reverting to vanilla path", t);
        }
    }

    /**
     * Whether this build carries the RTXDI raygen. Its SPIR-V exists only when the vendored RTXDI shader
     * library was present during {@code compileShaders}, so the pass is absent rather than broken in a
     * checkout without it: no SBT record, no dispatch and a zero reservoir address on the wire.
     */
    private static boolean rtxdiRaygenAvailable() {
        return RtComposite.class.getResource("/bettercaustica/shaders/pipelines/world/rtxdi.rgen.spv") != null
                && RtComposite.class.getResource("/bettercaustica/shaders/pipelines/world/rtxdi_spatial.rgen.spv") != null;
    }

    /**
     * Whether the RTXDI direct-lighting pass runs this frame. Every gate matters: the setting can be on in
     * a build without the record or before the first resize allocated the store, and either case must fall
     * back to the renderer's own emitter RIS rather than dispatch into nothing.
     */
    private boolean rtxdiEnabled() {
        return CausticaConfig.Rt.Lights.RTXDI_DI.value()
                && rtxdiRaygen >= 0 && rtxdiSpatialRaygen >= 0
                && rtxdiReservoirs != null && rtxdiNeighborOffsets != null;
    }

    /**
     * Whether NEE-AT owns the bounce-0 emitter term this frame. Both estimators draw the same candidates
     * from the same light buffer for the same surface, so running them together would sample one emitter
     * twice; the exclusivity is the same contract {@link #WORLD_FLAG_RTXDI_DI} enforces on the record.
     * RTXDI wins that contest: it is the heavier, reservoir-reusing estimator, and a build that has it
     * switched on asked for it explicitly. NEE-AT therefore only takes over while RTXDI is off — including
     * the frames before its store exists, so a surface is never left without a direct term.
     */
    private boolean neeAtOwnsDirect() {
        return !rtxdiEnabled() && CausticaConfig.Rt.Lights.NEE_AT.value()
                && CausticaConfig.Rt.Lights.RIS_CANDIDATES.value() > 0;
    }

    /**
     * Whether this frame records the NEE-AT flag and runs its bake. It has to stay on past the moment NEE-AT
     * stops being the configured sampler, because the light tables published under it carry no pick tables:
     * the renderer keeps drawing from NEE-AT until a generation that has them is published, and only then
     * hands the term back to the static sampler. This holds whatever made NEE-AT step aside — the switch, or
     * RTXDI taking the bounce-0 term — since the static sampler is also what the deeper bounces use.
     * Turning NEE-AT back on needs no such handover, as its sampler never reads a pick table.
     */
    private boolean neeAtDirect(boolean lightAliasesPresent) {
        if (CausticaConfig.Rt.Lights.RIS_CANDIDATES.value() <= 0) {
            return false;
        }
        if (!lightAliasesPresent) {
            return true;
        }
        return neeAtOwnsDirect();
    }

    /**
     * Fills the neighbour table with the R2 sequence's unit-disc points. The sequence, the radius cut and
     * the disc-centred values match RtxdiUtils' FillLowDiscrepancyNeighborOffsetBuffer, so the GPU samples
     * the same offset distribution the library's spatial estimators assume; the entries are stored as the
     * [-1, 1] floats the shader multiplies by its sampling radius.
     */
    private static void fillRtxdiNeighborOffsets(RtBuffer buffer) {
        FloatBuffer offsets = MemoryUtil.memFloatBuffer(buffer.mapped, Math.toIntExact(RTXDI_NEIGHBOR_OFFSET_COUNT * 2L));
        float u = 0.5f;
        float v = 0.5f;
        int written = 0;
        while (written < RTXDI_NEIGHBOR_OFFSET_COUNT * 2) {
            u += RTXDI_R2_PHI;
            v += RTXDI_R2_PHI * RTXDI_R2_PHI;
            if (u >= 1.0f) {
                u -= 1.0f;
            }
            if (v >= 1.0f) {
                v -= 1.0f;
            }
            float du = u - 0.5f;
            float dv = v - 0.5f;
            if (du * du + dv * dv > 0.25f) {
                continue;
            }
            offsets.put(written++, du * 2.0f);
            offsets.put(written++, dv * 2.0f);
        }
    }

    private RtPipeline ensureWorld(RtContext ctx) {
        if (worldPipeline == null) {
            // Must exist before bindWorldTextures below writes the sky-LUT descriptors. This is the
            // earliest possible bind: ensureResourcesReady drives this from the client tick, ahead of the
            // render()/composite path. bindWorldTextures only ever runs again on a
            // resource reload, so a skyLut that is still null on this first call stays permanently unbound
            // and every miss/raygen sky sample reads the pre-vkUpdateDescriptorSets undefined descriptor
            // (VUID-vkCmdTraceRaysKHR-None-08114).
            if (skyLut == null) {
                skyLut = RtSkyLut.create(ctx);
            }
            if (cloudNoise == null) {
                cloudNoise = new ItrpVolumeNoise();
                cloudNoise.ensure(ctx);
            }
            bindlessTextureCapacity = RtEntityTextures.maxTextures();
            // Compile-time tiers, in the same order as the RAYGEN_* constants: every volume off, no
            // cloud at all, cloud shadow field only, and each of those with the heterogeneous fog
            // integrator compiled out. Selecting a record removes code from the dispatched raygen
            // rather than relying on a runtime branch whose unused paths still reserve registers.
            String[] raygenShaders = new String[]{
                    RtDeviceBringup.worldPrimaryRaygenShader(),
                    RtDeviceBringup.worldRaygenShader(),
                    RtDeviceBringup.worldPrimaryLeanRaygenShader(),
                    RtDeviceBringup.worldLeanRaygenShader(),
                    RtDeviceBringup.worldPrimaryNoCloudRaygenShader(),
                    RtDeviceBringup.worldNoCloudRaygenShader(),
                    RtDeviceBringup.worldPrimaryShadowOnlyRaygenShader(),
                    RtDeviceBringup.worldShadowOnlyRaygenShader(),
                    RtDeviceBringup.worldPrimaryNoMarchRaygenShader(),
                    RtDeviceBringup.worldNoMarchRaygenShader(),
                    RtDeviceBringup.worldPrimaryNoCloudNoMarchRaygenShader(),
                    RtDeviceBringup.worldNoCloudNoMarchRaygenShader(),
                    RtDeviceBringup.worldPrimaryShadowOnlyNoMarchRaygenShader(),
                    RtDeviceBringup.worldShadowOnlyNoMarchRaygenShader(),
                    RtDeviceBringup.worldUpsampleRaygenShader(),
                    // Pass A has no probe grid to strip, so this pair shares the lean pass A module and
                    // only swaps pass B.
                    RtDeviceBringup.worldPrimaryLeanRaygenShader(),
                    RtDeviceBringup.worldLeanNoProbeRaygenShader(),
                    RtDeviceBringup.worldPrimaryLeanRaygenShader(),
                    RtDeviceBringup.worldLeanFastRaygenShader(),
                    // The fused trace, in the same four tiers the two-pass pair is dispatched from: the
                    // ordinary volume build, the every-volume-off twin, and that twin with the inert probe
                    // grid / ReSTIR code compiled out exactly as the pair does on those frames.
                    "monolithic.rgen.spv",
                    "monolithic_lean.rgen.spv",
                    "monolithic_lean_noprobe.rgen.spv",
                    "monolithic_lean_fast.rgen.spv",
                    // The flat cloud layer, in the same order as the RAYGEN_*_FLAT constants.
                    "primary_flat.rgen.spv",
                    "indirect_flat.rgen.spv",
                    "primary_flat_no_march.rgen.spv",
                    "indirect_flat_no_march.rgen.spv",
                    "monolithic_flat.rgen.spv",
                    "primary_flat_fast.rgen.spv",
                    "indirect_flat_fast.rgen.spv",
                    "monolithic_flat_fast.rgen.spv",
                    "cloud_half.rgen.spv"};
            // The RTXDI record exists only when the vendored shader library was present at build time
            // (it is NVIDIA-proprietary and not committed). Dropping it here leaves one pipeline path
            // for both builds: without the record the pass is never dispatched and its flag stays clear.
            if (rtxdiRaygenAvailable()) {
                raygenShaders = java.util.Arrays.copyOf(raygenShaders, RAYGEN_RTXDI_SPATIAL + 1);
                raygenShaders[RAYGEN_RTXDI_DI] = "rtxdi.rgen.spv";
                raygenShaders[RAYGEN_RTXDI_SPATIAL] = "rtxdi_spatial.rgen.spv";
                rtxdiRaygen = RAYGEN_RTXDI_DI;
                rtxdiSpatialRaygen = RAYGEN_RTXDI_SPATIAL;
            }
            worldPipeline = RtPipeline.create(ctx, raygenShaders,
                    new String[]{"sky.rmiss.spv", "guide.rmiss.spv", "sky_no_cloud.rmiss.spv",
                            "sky_flat.rmiss.spv"},
                    "closest_hit.rchit.spv", "any_hit.rahit.spv",
                    WorldPushConstantsData.BYTE_SIZE, bindlessTextureCapacity);
            // Per-frame world data lives in this BDA ring; the pipeline pushes its address and hot fields.
            if (pushRing == null) {
                pushRing = new PushSlot[PUSH_RING];
                for (int i = 0; i < PUSH_RING; i++) {
                    pushRing[i] = new PushSlot(ctx.createBuffer(WORLD_PUSH_SIZE,
                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, "rt world push " + i));
                }
            }
            if (output != null) {
                worldPipeline.setStorageImage(output.view);
                bindGuideImages();
            }
            bindWorldTextures(ctx);
            reloadRebindRequested = false;
        }
        // The TLAS is rebuilt and bound per frame in recordFrame since dynamic entity content animates
        // the instance set every frame.
        return worldPipeline;
    }

    private void refreshPipelineShapeIfNeeded(RtContext ctx) {
        if (worldPipeline == null || reloadRebindRequested) {
            return;
        }
        int desiredBindlessCapacity = RtEntityTextures.maxTextures();
        if (desiredBindlessCapacity <= bindlessTextureCapacity) {
            return;
        }
        ctx.waitIdle();
        worldPipeline.destroy();
        worldPipeline = null;
        bindlessTextureCapacity = 0;
        materialBindingsReady = false;
    }

    /**
     * Resolve + bind every world-pipeline texture: the block atlas (binding 2 + bindless fallback slot 0)
     * and the canonical material page bundles in reserved bindless slots. Shared by first creation and
     * the post-reload rebind. Resets the entity bindless registry, recreates material pages, builds
     * the shared material registry, and invalidates old-epoch geometry before tracing resumes.
     */
    private void bindWorldTextures(RtContext ctx) {
        long sampler = atlasSampler(ctx);
        long atlasView = blockAlbedoAtlasView();
        boundBlockAlbedoAtlasHandle = atlasView; // remember what we bound so a reload can detect the new atlas
        worldPipeline.setBlockAlbedoAtlas(atlasView, sampler);
        // Bindless slot 0 = fallback texture (the block atlas) so an entity whose texture can't be
        // resolved samples something defined rather than an unbound (partially-bound) descriptor.
        RtBlockMaterials.INSTANCE.reset();
        RtMaterialOverrides materialOverrides = RtMaterialOverrides.load();
        RtEmissionSemantics emissionSemantics = RtEmissionSemantics.analyze();
        RtBlockMaterials.INSTANCE.prepareAll(ctx, bindlessTextureCapacity, emissionSemantics, materialOverrides);
        RtEntityTextures.INSTANCE.reset(bindlessTextureCapacity);
        worldPipeline.setEntityAlbedoTexture(0, atlasView, sampler);
        RtBlockMaterials.INSTANCE.bindPages(worldPipeline, sampler);
        RtMaterialRegistry.INSTANCE.rebuild(ctx, RtBlockMaterials.INSTANCE, emissionSemantics, materialOverrides);
        materialBindingsReady = true;
        // Sky rewrite: bind the vanilla celestials atlas (sun + moon phases) for world.rmiss. The view
        // handle is stable across frames; the shader only samples it inside the sun/moon discs (sky
        // directions), so the block-atlas fallback is never read if the celestials atlas isn't ready.
        long celView = celestialsAtlasView();
        worldPipeline.setSkyAtlas(celView != 0L ? celView : atlasView, sampler);
        // The end sky's own texture: linear + wrapping (the cube repeats it 16x16 per face), so it cannot
        // share the nearest-filtered atlas sampler. Falls back to the block atlas the same way the
        // celestials binding does 鈥?the descriptor must always be written 鈥?and is only ever sampled by
        // the miss shader's end-sky branch, which requires the End's own skybox.
        long endSkyView = endSkyAtlasView();
        worldPipeline.setEndSkyTexture(endSkyView != 0L ? endSkyView : atlasView, endSkySampler(ctx));
        // Atmosphere LUTs live for the device's lifetime, but the world pipeline's descriptor sets do
        // not (a resource reload rebuilds it), so rebind them alongside the atlas.
        if (skyLut != null) {
            worldPipeline.setSkyLuts(skyLut.skyViewView(), skyLut.transmittanceView(),
                    skyLut.skyIrradianceView(), skyLut.sampler());
        }
        if (cloudNoise != null && cloudNoise.shape() != null && cloudNoise.detail() != null) {
            worldPipeline.setItrpVolumeNoise(cloudNoise.shape().view(), cloudNoise.shape().sampler(),
                    cloudNoise.detail().view(), cloudNoise.detail().sampler());
        }
        setCelestialUvAtlas(celView);
        // Atlas UVs and material IDs are one resource epoch. Drop old terrain as a unit rather than
        // incrementally displaying old UVs/IDs against the new atlas/table.
        RtTerrain.requestFullClear();
        materialEpochTraceGate = true;
    }

    private void refreshMaterialBindingsIfNeeded(RtContext ctx) {
        if (worldPipeline == null || reloadRebindRequested) {
            return;
        }
        if (!materialBindingsReady) {
            bindWorldTextures(ctx);
        }
    }

    /** Vulkan image-view of the vanilla celestials atlas (sun + moon-phase sprites), or 0 if unavailable. */
    private static long celestialsAtlasView() {
        try {
            GpuTextureView view = Minecraft.getInstance().getAtlasManager()
                    .getAtlasOrThrow(AtlasIds.CELESTIALS).getTextureView();
            return vkImageView(view);
        } catch (Exception e) {
            return 0L;
        }
    }

    /** Vulkan image-view of vanilla's end_sky.png, or 0 if it is not registered yet. */
    private static long endSkyAtlasView() {
        try {
            GpuTextureView view = Minecraft.getInstance().getTextureManager()
                    .getTexture(END_SKY_LOCATION).getTextureView();
            return vkImageView(view);
        } catch (Exception e) {
            return 0L;
        }
    }

    /**
     * Hooked at the HEAD of {@link net.minecraft.client.Minecraft#reloadResourcePacks()} (mixin). A
     * resource reload re-stitches the block atlas (and reloads entity textures): MC frees the old GPU
     * images via its deferred destruction queue, which refuses while any descriptor set still references
     * them ("in use by VkDescriptorSet" 鈫?device lost). So we drain in-flight frames and then <b>destroy
     * the world pipeline outright</b> 鈥?dropping every descriptor reference (block atlas binding 2 +
     * bindless set) 鈥?so MC can free its textures cleanly. The pipeline is cheap to rebuild (no terrain
     * re-upload); {@code ensureWorld} recreates it on the first world frame after the reload, once the new
     * atlas is ready (gated in {@link #composite}). The new material epoch clears terrain before trace.
     */
    public void onResourceReloadStart() {
        reloadRebindRequested = true;
        materialBindingsReady = false;
        setCelestialUvAtlas(0L);
        RtEntities.INSTANCE.onResourceReload();
        RtContext ctx = RtContext.currentOrNull();
        if (ctx != null) {
            ctx.waitIdle();
            RtWorldOverlay.INSTANCE.onResourceReload();
            if (worldPipeline != null) {
                worldPipeline.destroy();
                worldPipeline = null;
                bindlessTextureCapacity = 0;
            }
            RtMaterialRegistry.INSTANCE.destroy();
        }
    }

    /** Bind the guide buffers into the world pipeline's extra storage-image slots. */
    private void bindGuideImages() {
        if (worldPipeline == null || gNormal == null || gSpecHitDist == null) {
            return;
        }
        worldPipeline.setExtraStorageImage(0, gNormal.view);
        worldPipeline.setExtraStorageImage(1, gAlbedo.view);
        worldPipeline.setExtraStorageImage(2, gDepth.view);
        worldPipeline.setExtraStorageImage(3, gMotion.view);
        worldPipeline.setExtraStorageImage(4, gSpecAlbedo.view);
        worldPipeline.setExtraStorageImage(5, gSpecMotion.view);
        worldPipeline.setExtraStorageImage(6, gSpecHitDist.view);
        bindReservoirImages();
        bindFocusDepthImages();
        bindIndirectHalfImages();
        bindCloudHalfImage();
        // Always bound: the trace writes this slot on frames flagged for volume diagnostics, and the
        // placeholder keeps that write legal while no debug view samples the image.
        long volumeView = volumeDebugView();
        if (volumeView != 0L) {
            worldPipeline.setVolumeDebugImage(volumeView);
        }
    }

    /** The view for the volume-debug slot: the real image, or the 1x1 stand-in when none is needed. */
    private long volumeDebugView() {
        if (volumeDebug != null) {
            return volumeDebug.view;
        }
        if (volumeDebugPlaceholder == null) {
            RtContext ctx = RtContext.currentOrNull();
            if (ctx == null) {
                return 0L;
            }
            volumeDebugPlaceholder = ctx.createStorageImage(1, 1, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT volume debug placeholder");
        }
        return volumeDebugPlaceholder.view;
    }

    /** Whether the selected debug view reads per-pixel volume diagnostics (views 10..13). */
    private static boolean volumeDebugRequested() {
        int view = debugView();
        return view >= 10 && view <= 13;
    }

    /** Rebind the reservoir pairs so the trace reads the images last frame wrote and writes the others. */
    private void bindReservoirImages() {
        if (worldPipeline == null || reservoirImages.length != 2 || reservoirSampleImages.length != 2
                || reservoirBackupImages.length != 2 || reservoirBackupSampleImages.length != 2) {
            return;
        }
        worldPipeline.setReservoirImages(reservoirImages[reservoirWrite ^ 1].view,
                reservoirImages[reservoirWrite].view,
                reservoirSampleImages[reservoirWrite ^ 1].view,
                reservoirSampleImages[reservoirWrite].view,
                reservoirBackupImages[reservoirWrite ^ 1].view,
                reservoirBackupImages[reservoirWrite].view,
                reservoirBackupSampleImages[reservoirWrite ^ 1].view,
                reservoirBackupSampleImages[reservoirWrite].view);
    }

    /** Bind the half-resolution indirect pair, the radiance the indirect raygen writes and the depth it stores. */
    private void bindIndirectHalfImages() {
        if (worldPipeline == null || indirectHalfImages.length != 2) {
            return;
        }
        worldPipeline.setIndirectHalfImages(indirectHalfImages[0].view, indirectHalfImages[1].view);
    }

    /** Bind the half-resolution cloud deck image the cloud pass writes and the sky miss reads. */
    private void bindCloudHalfImage() {
        if (worldPipeline == null || cloudHalfImage == null) {
            return;
        }
        worldPipeline.setCloudHalfImage(cloudHalfImage.view);
    }

    /**
     * The half-resolution deck image's size along one axis. sky.rmiss derives the same dimensions from its
     * own dispatch size to place a pixel in the image, so the allocation, the dispatch and the shader's
     * {@code (dims + 1) / 2} must all round identically.
     */
    private static int cloudHalfSize(int renderSize) {
        return Math.max(1, (renderSize + 1) / 2);
    }

    /** Whether this frame's focal plane comes from metering the trace, which needs the depth image live. */
    private static boolean usesFocusMeter() {
        return CausticaConfig.Rt.DepthOfField.MODE.value() != 0
                && CausticaConfig.Rt.DepthOfField.AUTO_FOCUS.value();
    }

    /** Bind the lens ceiling's depth pair, prev and cur, into the world pipeline. */
    private void bindFocusDepthImages() {
        if (worldPipeline == null || focusDepthImages.length != 2) {
            return;
        }
        worldPipeline.setFocusDepthImages(focusDepthImages[focusDepthWrite ^ 1].view,
                focusDepthImages[focusDepthWrite].view);
    }

    /** Zero the images this frame's trace is about to write, so uncovered texels read as empty history. */
    private void clearReservoir(RtContext ctx, VkCommandBuffer cmd, MemoryStack stack) {
        if (reservoirImages.length != 2 || reservoirSampleImages.length != 2
                || reservoirBackupImages.length != 2 || reservoirBackupSampleImages.length != 2) {
            return;
        }
        try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "reservoir clear")) {
            VkClearColorValue color = VkClearColorValue.calloc(stack);
            VkImageSubresourceRange.Buffer range = VkImageSubresourceRange.calloc(1, stack);
            range.get(0).aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            for (RtImage[] pair : new RtImage[][]{reservoirImages, reservoirBackupImages}) {
                VK10.vkCmdClearColorImage(cmd, pair[reservoirWrite].image,
                        VK10.VK_IMAGE_LAYOUT_GENERAL, color, range);
            }
            for (RtImage[] pair : new RtImage[][]{reservoirSampleImages, reservoirBackupSampleImages}) {
                VK10.vkCmdClearColorImage(cmd, pair[reservoirWrite].image,
                        VK10.VK_IMAGE_LAYOUT_GENERAL, color, range);
            }
            // The indirect trace writes these same images from the raygen. Submission order alone does not
            // order a transfer write against a shader write, so without this barrier the clear can land
            // after the trace and erase (or tear) the reservoirs this frame just built.
            VkMemoryBarrier.Buffer cleared = VkMemoryBarrier.calloc(1, stack);
            cleared.get(0).sType$Default()
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, cleared, null, null);
        }
    }

    // Zero every probe once, right after allocation. A zero confidence reads as "never seen", so a probe
    // the camera has not projected onto yet makes the walk trace instead of sampling uninitialised SH.
    private void clearProbeGrid(RtContext ctx, VkCommandBuffer cmd, MemoryStack stack) {
        if (probeGrid == null || !probeGridNeedsClear) {
            return;
        }
        try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "probe grid clear")) {
            VK10.vkCmdFillBuffer(cmd, probeGrid.handle, 0L, probeGrid.size, 0);
            // Same order as the reservoir clear: a transfer fill must complete before the raygen reads
            // the grid, and submission order alone does not order it.
            VkMemoryBarrier.Buffer cleared = VkMemoryBarrier.calloc(1, stack);
            cleared.get(0).sType$Default()
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, cleared, null, null);
        }
        probeGridNeedsClear = false;
    }

    // The adaptive sample map starts at zero, which the shader reads as "use the base spp". One fill per
    // (re)allocation is enough: every write-back target already clamps itself into [base, cap].
    private void clearSppMap(RtContext ctx, VkCommandBuffer cmd, MemoryStack stack) {
        if (sppMap == null || !sppMapNeedsClear) {
            return;
        }
        try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "adaptive spp map clear")) {
            VK10.vkCmdFillBuffer(cmd, sppMap.handle, 0L, sppMap.size, 0);
            VkMemoryBarrier.Buffer cleared = VkMemoryBarrier.calloc(1, stack);
            cleared.get(0).sType$Default()
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, cleared, null, null);
        }
        sppMapNeedsClear = false;
    }

    /**
     * Zeroes RTXDI's DI history once per (re)allocation. A zeroed reservoir unpacks to an empty one, so a
     * first frame on a new size starts every pixel from the initial-sampling pass alone.
     */
    private void clearRtxdiReservoirs(RtContext ctx, VkCommandBuffer cmd, MemoryStack stack) {
        if (rtxdiReservoirs == null || !rtxdiReservoirsNeedsClear) {
            return;
        }
        try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "rtxdi reservoir clear")) {
            VK10.vkCmdFillBuffer(cmd, rtxdiReservoirs.handle, 0L, rtxdiReservoirs.size, 0);
            VkMemoryBarrier.Buffer cleared = VkMemoryBarrier.calloc(1, stack);
            cleared.get(0).sType$Default()
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, cleared, null, null);
        }
        rtxdiReservoirsNeedsClear = false;
    }

    private void destroyGuideImages() {
        for (RtImage reservoir : reservoirImages) {
            reservoir.destroy();
        }
        reservoirImages = new RtImage[0];
        for (RtImage reservoir : reservoirSampleImages) {
            reservoir.destroy();
        }
        reservoirSampleImages = new RtImage[0];
        for (RtImage reservoir : reservoirBackupImages) {
            reservoir.destroy();
        }
        reservoirBackupImages = new RtImage[0];
        for (RtImage reservoir : reservoirBackupSampleImages) {
            reservoir.destroy();
        }
        reservoirBackupSampleImages = new RtImage[0];
        for (RtImage half : indirectHalfImages) {
            half.destroy();
        }
        indirectHalfImages = new RtImage[0];
        if (cloudHalfImage != null) {
            cloudHalfImage.destroy();
            cloudHalfImage = null;
        }
        reservoirWrite = 0;
        if (gNormal != null) {
            gNormal.destroy();
            gNormal = null;
        }
        if (gAlbedo != null) {
            gAlbedo.destroy();
            gAlbedo = null;
        }
        if (gDepth != null) {
            gDepth.destroy();
            gDepth = null;
        }
        if (gMotion != null) {
            gMotion.destroy();
            gMotion = null;
        }
        if (gSpecAlbedo != null) {
            gSpecAlbedo.destroy();
            gSpecAlbedo = null;
        }
        if (gSpecMotion != null) {
            gSpecMotion.destroy();
            gSpecMotion = null;
        }
        if (gSpecHitDist != null) {
            gSpecHitDist.destroy();
            gSpecHitDist = null;
        }
        for (RtImage image : focusDepthImages) {
            image.destroy();
        }
        focusDepthImages = new RtImage[0];
        if (focusProbe != null) {
            // Every view the meter binds is gone with this pair, so anything it still holds was measured
            // off surfaces the next frame will not show.
            focusProbe.reset();
        }
        focusDepthWrite = 0;
        if (dofFarImage != null) {
            dofFarImage.destroy();
            dofFarImage = null;
        }
        if (dofNearImage != null) {
            dofNearImage.destroy();
            dofNearImage = null;
        }
        if (dofHdrFarImage != null) {
            dofHdrFarImage.destroy();
            dofHdrFarImage = null;
        }
        if (dofHdrNearImage != null) {
            dofHdrNearImage.destroy();
            dofHdrNearImage = null;
        }
        if (motionBlurVelocity != null) {
            motionBlurVelocity.destroy();
            motionBlurVelocity = null;
        }
        if (motionBlurTile != null) {
            motionBlurTile.destroy();
            motionBlurTile = null;
        }
        if (motionBlurImage != null) {
            motionBlurImage.destroy();
            motionBlurImage = null;
        }
        if (photoMotionGuide != null) {
            photoMotionGuide.destroy();
            photoMotionGuide = null;
        }
        if (photoDepthGuide != null) {
            photoDepthGuide.destroy();
            photoDepthGuide = null;
        }
        photoBlurGuidesReady = false;
        blurPhotoMeanFrame = false;
        glareActive = false;
        if (volumeDebug != null) {
            volumeDebug.destroy();
            volumeDebug = null;
        }
        if (rrOutput != null) {
            rrOutput.destroy();
            rrOutput = null;
        }
        if (rrInput != null) {
            rrInput.destroy();
            rrInput = null;
        }
    }

    private void ensureOutput(RtContext ctx, int width, int height) {
        // Debug presentation is downstream of the ordinary frame graph and must not change the image
        // being inspected. In particular, toggling it must not rebuild at native resolution or disable
        // the RR path whose render-resolution guide inputs the debug pass visualizes.
        boolean rrEnabled = RtDlssRr.enabled();
        int rrQuality = rrEnabled ? RtDlssRr.quality() : Integer.MIN_VALUE;
        boolean hdrEnabled = CausticaConfig.Rt.Hdr.enabled();
        // Decides whether the image exists at all, so a runtime toggle has to reach the rebuild below
        // rather than leaving a stale (or absent) one bound.
        boolean volumeDebugWanted = volumeDebugRequested();
        if (output != null && continuationQueue != null
                && displayImage != null && displayComposeImage != null && rrOutput != null
                && rrInput != null && gSpecHitDist != null
                && bloomLevels.length > 0 && exposure.ready()
                && lensHotImage != null && lensFlareImage != null
                && lensDivisor == CausticaConfig.Rt.Lens.RESOLUTION.value()
                && motionBlurVelocity != null && motionBlurTile != null && motionBlurImage != null
                && godRaysImage != null
                && godRayDivisor == CausticaConfig.Rt.GodRays.RESOLUTION.value()
                && glareComposedImage != null && glareScreenImage != null
                && glareLevels.length == RtGlarePipeline.LEVELS
                && glareDivisor == CausticaConfig.Rt.Glare.RESOLUTION.value()
                && displayW == width && displayH == height
                && renderSizeRrEnabled == rrEnabled && renderSizeRrQuality == rrQuality
                && renderSizeHdrEnabled == hdrEnabled && hdrEnabled == (hdrDisplayImage != null)
                && hdrEnabled == (hdrComposeImage != null)
                && renderSizeVolumeDebug == volumeDebugWanted) {
            return;
        }
        ctx.waitIdle(); // resize is rare; no in-flight frame may use the old image/descriptor
        // Every image created below defers its UNDEFINED->GENERAL init barrier into one synchronous
        // submit, instead of one submit+wait per image across a 15+-image rebuild.
        ctx.beginImageInitBatch();
        try {
            if (displayImage != null) {
                displayImage.destroy();
            }
            if (stillSource != null) {
                stillSource.destroy();
                stillSource = null;
            }
            if (displayComposeImage != null) {
                displayComposeImage.destroy();
                displayComposeImage = null;
            }
            if (hdrDisplayImage != null) {
                hdrDisplayImage.destroy();
                hdrDisplayImage = null;
            }
            if (hdrComposeImage != null) {
                hdrComposeImage.destroy();
                hdrComposeImage = null;
            }
            destroyBloomLevels();
            destroyLensImages();
            destroyGodRaysImage();
            destroyGlareImages();
            if (output != null) {
                output.destroy();
            }
            if (continuationQueue != null) {
                continuationQueue.destroy();
                continuationQueue = null;
            }
            if (probeGrid != null) {
                probeGrid.destroy();
                probeGrid = null;
            }
            if (sppMap != null) {
                sppMap.destroy();
                sppMap = null;
            }
            if (rtxdiReservoirs != null) {
                rtxdiReservoirs.destroy();
                rtxdiReservoirs = null;
            }
            // The neighbour table does not depend on the render size, but it is created next to the store
            // and freed with it so a checkout that loses the RTXDI record lets go of every buffer together.
            if (rtxdiNeighborOffsets != null) {
                rtxdiNeighborOffsets.destroy();
                rtxdiNeighborOffsets = null;
            }
            destroyGuideImages();

            displayW = width;
            displayH = height;
            // The path tracer + its guide buffers run at render res; DLSS-RR (or a fallback blit) upscales
            // to display res. With RR off there is no reconstruction pass, so trace at 1:1 for a faithful reference.
            // With RR on, ask NGX what render resolution its chosen quality mode actually expects rather
            // than assuming a fixed ratio: different quality modes (and driver versions) use different
            // ratios, and DLSSD's own optimal-settings query is the source of truth for what it will accept.
            int[] optimal = rrEnabled ? RtDlssRr.INSTANCE.queryOptimalRenderSize(width, height) : null;
            renderW = optimal != null ? optimal[0] : width;
            renderH = optimal != null ? optimal[1] : height;
            renderSizeRrEnabled = rrEnabled;
            renderSizeRrQuality = rrQuality;
            renderSizeHdrEnabled = hdrEnabled;

            // RT traces and DLSS-RR reconstruct scene-linear ACEScg in an HDR R16G16B16A16_SFLOAT target,
            // so radiance > 1 and wide-gamut colour survive to the display seam. displayImage stays
            // R8G8B8A8 to match the main target it is copied into
            // (vkCmdCopyImage requires texel-size-compatible formats).
            output = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "trace color " + renderW + "x" + renderH);
            // Same size and format as the trace: the clamp reads one and writes the other, and RR reads the
            // result instead of the raw trace. Keeping them separate avoids a read/write hazard on one texel.
            rrInput = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RR clamped colour " + renderW + "x" + renderH);
            long pixelRecords = Math.multiplyExact((long) renderW, (long) renderH);
            long continuationBytes = Math.multiplyExact(
                    Math.multiplyExact(pixelRecords, 2L), PATH_RECORD_BYTES);
            continuationQueue = ctx.createBuffer(continuationBytes,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
                    "path continuation queue " + renderW + "x" + renderH + "x2");
            // Both probe copies live here and are cleared once below: zero confidence is what makes an
            // untouched probe fall back to the traced path instead of contributing an uninitialised SH.
            long probeBytes = 2L * PROBE_DIM_X * PROBE_DIM_Y * PROBE_DIM_Z * PROBE_ENTRY_BYTES;
            probeGrid = ctx.createBuffer(probeBytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
                    "radiance probe grid " + PROBE_DIM_X + "x" + PROBE_DIM_Y + "x" + PROBE_DIM_Z);
            probeGridNeedsClear = true;
            // Adaptive SPP: one uint per render pixel, allocated with the other render-res state so
            // toggling lights.adaptive-spp needs no rebuild. The address is only published while the
            // feature is on, so an off frame reads and writes nothing here.
            sppMap = ctx.createBuffer(Math.multiplyExact(pixelRecords, 4L),
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    false, "adaptive spp map " + renderW + "x" + renderH);
            sppMapNeedsClear = true;
            // RTXDI's DI store: one packed 24-byte reservoir per (pixel, array), three arrays so the
            // temporal pass reads the shaded history, the spatial pass reads the temporal output, and the
            // shade lands in the array the next frame reads back. The pitch is RTXDI's own addressing,
            // which pads the screen to whole 16x16 blocks, so the size follows the render size rather than
            // the visible pixel count.
            long rtxdiBlocksX = (renderW + 15L) / 16L;
            long rtxdiBlocksY = (renderH + 15L) / 16L;
            long rtxdiArrayPitch = Math.multiplyExact(Math.multiplyExact(rtxdiBlocksX, 256L), rtxdiBlocksY);
            rtxdiReservoirs = ctx.createBuffer(Math.multiplyExact(Math.multiplyExact(3L, rtxdiArrayPitch), 24L),
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    false, "rtxdi di reservoirs " + renderW + "x" + renderH);
            rtxdiReservoirsNeedsClear = true;
            if (rtxdiNeighborOffsets == null) {
                rtxdiNeighborOffsets = ctx.createBuffer(
                        Math.multiplyExact((long) RTXDI_NEIGHBOR_OFFSET_COUNT, 8L),
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, "rtxdi neighbour offsets");
                fillRtxdiNeighborOffsets(rtxdiNeighborOffsets);
            }
            displayImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM, "RT display image " + width + "x" + height);
            // Same format as displayImage: the sharpen pass stores what it read plus a high-pass term in the
            // same code values, so separating the two costs one more display-res copy of the image and buys
            // each thread an unmodified 3x3 neighbourhood.
            displayComposeImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    "RT display compose " + width + "x" + height);
            // PQ-encoded ([0,1], ST.2084) HDR display image, paired with hdrComposeImage exactly like the SDR
            // pair above and written by the sharpen pass. Allocated only while HDR output is enabled: both
            // images together cost ~58 MB at 1440p / ~132 MB at 4K and are never read when the flag is off.
            // While they are absent the display-chain HDR slots bind the 1x1 placeholder (see hdrBindingView).
            if (hdrEnabled) {
                hdrDisplayImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        "RT HDR display image " + width + "x" + height);
                hdrComposeImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        "RT HDR display compose " + width + "x" + height);
            }
            // The post dof's half-res accumulation pair, SDR always and HDR alongside its compose
            // pair, recreated on the same resize cadence as everything else in the display chain.
            int dofHalfWidth = Math.max(1, (width + 1) / 2);
            int dofHalfHeight = Math.max(1, (height + 1) / 2);
            dofFarImage = ctx.createStorageImage(dofHalfWidth, dofHalfHeight,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "dof post far " + dofHalfWidth + "x" + dofHalfHeight);
            dofNearImage = ctx.createStorageImage(dofHalfWidth, dofHalfHeight,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "dof post near " + dofHalfWidth + "x" + dofHalfHeight);
            if (hdrEnabled) {
                dofHdrFarImage = ctx.createStorageImage(dofHalfWidth, dofHalfHeight,
                        VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        "dof post HDR far " + dofHalfWidth + "x" + dofHalfHeight);
                dofHdrNearImage = ctx.createStorageImage(dofHalfWidth, dofHalfHeight,
                        VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        "dof post HDR near " + dofHalfWidth + "x" + dofHalfHeight);
            }
            // Bloom pyramid. Level 0 is half display resolution (the prefilter's 13-tap already covers a 5x5
            // display-pixel footprint, so nothing is lost by starting there); each further level halves again
            // until the look package's level count or the smallest useful size is reached.
            int bloomWidth = Math.max(1, (width + 1) / 2);
            int bloomHeight = Math.max(1, (height + 1) / 2);
            int bloomLevelCount = RtBloomPipeline.levelsFor(bloomWidth, bloomHeight, LOOK.bloom().levels());
            bloomLevels = new RtImage[bloomLevelCount];
            for (int level = 0; level < bloomLevelCount; level++) {
                bloomLevels[level] = ctx.createStorageImage(bloomWidth, bloomHeight,
                        VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        "RT bloom level " + level + " " + bloomWidth + "x" + bloomHeight);
                bloomWidth = Math.max(1, bloomWidth / 2);
                bloomHeight = Math.max(1, bloomHeight / 2);
            }
            // Lens flare pair. The source field keeps its fixed divisor while the flare image follows the
            // resolution setting: the gathers are the frame's most expensive per-texel work and every artifact
            // they produce is smooth, so the flare image's size is the quality dial; the source's coarseness is
            // a look constant, because a ray is as wide as the source texels that launch it.
            // Two images because the flare pass reads the source field and writes the flare image.
            lensDivisor = Math.max(1, CausticaConfig.Rt.Lens.RESOLUTION.value());
            int sourceWidth = Math.max(1, width / LENS_SOURCE_DIVISOR);
            int sourceHeight = Math.max(1, height / LENS_SOURCE_DIVISOR);
            int flareWidth = Math.max(1, width / lensDivisor);
            int flareHeight = Math.max(1, height / lensDivisor);
            lensHotImage = ctx.createStorageImage(sourceWidth, sourceHeight, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT lens source " + sourceWidth + "x" + sourceHeight);
            lensFlareImage = ctx.createStorageImage(flareWidth, flareHeight, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT lens flare " + flareWidth + "x" + flareHeight);
            // Screen-space god rays: one image at the display size divided by its own resolution dial.
            // Always allocated, so the display descriptor has a legal binding while the pass is off;
            // an image of zeros is what a skipped dispatch leaves behind, and the display fetch is
            // gated by a zero strength on exactly those frames.
            godRayDivisor = Math.max(1, CausticaConfig.Rt.GodRays.RESOLUTION.value());
            int raysWidth = Math.max(1, width / godRayDivisor);
            int raysHeight = Math.max(1, height / godRayDivisor);
            godRaysImage = ctx.createStorageImage(raysWidth, raysHeight, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT god rays " + raysWidth + "x" + raysHeight);
            // Glare chain images: unthresholded 7-level octave pyramid from half size down, low-res
            // bright-pixel screen gather and the full-resolution composite output the mapper reads.
            glareLevels = new RtImage[RtGlarePipeline.LEVELS];
            int glareLevelW = Math.max(1, width / 2);
            int glareLevelH = Math.max(1, height / 2);
            for (int level = 0; level < RtGlarePipeline.LEVELS; level++) {
                glareLevels[level] = ctx.createStorageImage(glareLevelW, glareLevelH,
                        VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        "RT glare level " + level + " " + glareLevelW + "x" + glareLevelH);
                glareLevelW = Math.max(1, glareLevelW / 2);
                glareLevelH = Math.max(1, glareLevelH / 2);
            }
            glareDivisor = Math.max(1, CausticaConfig.Rt.Glare.RESOLUTION.value());
            int glareScreenW = Math.max(1, width / glareDivisor);
            int glareScreenH = Math.max(1, height / glareDivisor);
            glareScreenImage = ctx.createStorageImage(glareScreenW, glareScreenH,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT glare screen " + glareScreenW + "x" + glareScreenH);
            glareComposedImage = ctx.createStorageImage(width, height,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT glare composed " + width + "x" + height);
            // Guide buffers match the trace (render) resolution. They are not RR-only: the indirect
            // pass reads the normal and depth history for its temporal reservoir reuse, exposure
            // metering reads depth and albedo, and the screenshot exporter reads depth and motion, so
            // every one of them has to exist at full size on the no-RR path too.
            gNormal = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide normal roughness " + renderW + "x" + renderH);
            gAlbedo = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide diffuse albedo " + renderW + "x" + renderH);
            gDepth = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32_SFLOAT, "guide linear depth " + renderW + "x" + renderH);
            gMotion = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT, "guide motion " + renderW + "x" + renderH);
            gSpecAlbedo = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide specular albedo " + renderW + "x" + renderH);
            gSpecMotion = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT, "guide specular motion " + renderW + "x" + renderH);
            // Optional DLSS-RR input: how far away the reflected image sits. Written from the same guide
            // probe that already resolves specular motion, so it costs no extra trace.
            gSpecHitDist = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32_SFLOAT,
                    "guide specular hit distance " + renderW + "x" + renderH);
            // The lens ceiling's depth history. r32f because it carries an axial distance the raygen
            // compares against the frame's focus, not the reversed-Z value the depth guide holds.
            focusDepthImages = new RtImage[]{
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32_SFLOAT,
                            "lens focus depth A " + renderW + "x" + renderH),
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32_SFLOAT,
                            "lens focus depth B " + renderW + "x" + renderH)};
            focusDepthWrite = 0;
            // Bounce-0 RIS reservoir ping-pong. Both sides are render-res RGBA32F: the trace writes one and
            // reads the other, and they alternate per traced frame. They are not DLSS-RR guides, so they get
            // their own bindings rather than a guide slot. The format must match the rgba32f the shaders
            // declare 鈥?a narrower texel would make every reservoir access alias its neighbour. The backup
            // layer below doubles that footprint; it is the price of a second, independent survivor that a
            // fully occluded pixel can shade instead of returning black.
            reservoirImages = new RtImage[]{
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32G32B32A32_SFLOAT,
                            "reservoir A " + renderW + "x" + renderH),
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32G32B32A32_SFLOAT,
                            "reservoir B " + renderW + "x" + renderH)};
            // The survivor's rectangle coordinates. Half precision is deliberate: a quadrature audit of the
            // merge showed quantising (s,t) to fp16 changes the estimator's bias by less than its own noise.
            reservoirSampleImages = new RtImage[]{
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT,
                            "reservoir sample A " + renderW + "x" + renderH),
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT,
                            "reservoir sample B " + renderW + "x" + renderH)};
            // The backup layer: same formats and same size as the primary pair, because it goes through the
            // identical merge and shading paths. It is a second RIS survivor, not a copy of the first, so
            // it needs its own history; sharing the primary's images would make the fallback useless.
            reservoirBackupImages = new RtImage[]{
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32G32B32A32_SFLOAT,
                            "reservoir backup A " + renderW + "x" + renderH),
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32G32B32A32_SFLOAT,
                            "reservoir backup B " + renderW + "x" + renderH)};
            reservoirBackupSampleImages = new RtImage[]{
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT,
                            "reservoir backup sample A " + renderW + "x" + renderH),
                    ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT,
                            "reservoir backup sample B " + renderW + "x" + renderH)};
            reservoirWrite = 0;
            // Subsample factor 2 packs one traced pixel per 2x2 block, factor 3 packs two of every three
            // pixels per axis. The compact texture is sized for factor 3, the larger of the two, so switching
            // the factor at runtime never needs a resize.
            int halfW = Math.max(1, ((renderW + 2) / 3) * 2);
            int halfH = Math.max(1, ((renderH + 2) / 3) * 2);
            indirectHalfImages = new RtImage[]{
                    ctx.createStorageImage(halfW, halfH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                            "indirect half " + halfW + "x" + halfH),
                    ctx.createStorageImage(halfW, halfH, VK10.VK_FORMAT_R32_SFLOAT,
                            "indirect half depth " + halfW + "x" + halfH)};
            // Half the render size per axis, rounded up. sky.rmiss derives the same dimensions from its own
            // dispatch size to place this pixel in the image, so the two must round identically.
            int cloudHalfW = cloudHalfSize(renderW);
            int cloudHalfH = cloudHalfSize(renderH);
            cloudHalfImage = ctx.createStorageImage(cloudHalfW, cloudHalfH,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "cloud half " + cloudHalfW + "x" + cloudHalfH);
            // Per-pixel volumetric diagnostics, same render resolution as the guides the primary pass
            // writes them from. Only the dedicated volume views read them.
            renderSizeVolumeDebug = volumeDebugWanted;
            if (volumeDebugWanted) {
                volumeDebug = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                        "volume debug " + renderW + "x" + renderH);
            }
            // Display-res RT image the display mapper reads. Always present (DLSS-RR target, or blit-upscale fallback).
            // Its color-attachment usage is for the rain streaks, the one pass that draws onto it instead of
            // writing it through a storage image.
            rrOutput = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "DLSS-RR output " + width + "x" + height, VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT);
            // The display chain reads this image instead of rrOutput, so a still run can put its mean in
            // front of exposure/bloom without rebinding a descriptor set mid-flight.
            stillSource = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "display source " + width + "x" + height);
            int mbTileW = (width + RtMotionBlurPipeline.TILE_SIZE - 1) / RtMotionBlurPipeline.TILE_SIZE;
            int mbTileH = (height + RtMotionBlurPipeline.TILE_SIZE - 1) / RtMotionBlurPipeline.TILE_SIZE;
            motionBlurVelocity = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16_SFLOAT,
                    "motion blur velocity " + width + "x" + height);
            motionBlurTile = ctx.createStorageImage(mbTileW, mbTileH, VK10.VK_FORMAT_R16G16_SFLOAT,
                    "motion blur tile velocity " + mbTileW + "x" + mbTileH);
            motionBlurImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "motion blur output " + width + "x" + height);
            if (gMotion != null && gDepth != null) {
                photoMotionGuide = ctx.createStorageImage(gMotion.width, gMotion.height,
                        VK10.VK_FORMAT_R16G16_SFLOAT, "photo motion guide " + gMotion.width + "x" + gMotion.height);
                photoDepthGuide = ctx.createStorageImage(gDepth.width, gDepth.height,
                        VK10.VK_FORMAT_R32_SFLOAT, "photo depth guide " + gDepth.width + "x" + gDepth.height);
            }
            // Also creates the 1x1 exposure image, so it stays inside the init-batch window.
            exposure.ensureResources(ctx);
        } finally {
            ctx.endImageInitBatch();
        }

        mvHasPrev = false; // recreated images -> first MV frame is zero
        waterWaveTimeValid = false;
        if (worldPipeline != null) {
            worldPipeline.setStorageImage(output.view);
            bindGuideImages();
        }
        RtToneLut boundLookLut = lookLut;
        displayPipeline.setImages(displayComposeImage.view, displayMapperSource().view, exposure.image().view,
                hdrBindingView(ctx, hdrComposeImage),
                sdrToneLut.view(), sdrToneLut.sampler(), hdrToneLut.view(), hdrToneLut.sampler(),
                boundLookLut.view(), boundLookLut.sampler(), bloomLevels[0].view, bloomPipeline.sampler(),
                lensFlareImage.view, lensPipeline.sampler(),
                godRaysImage.view, godRaysPipeline.sampler(), exposure.stateBuffer());
        bloomPipeline.setImages(stillSource.view, exposure.image().view, bloomLevels);
        lensPipeline.setImages(stillSource.view, exposure.image().view, lensHotImage, lensFlareImage,
                bloomLevels[0].view);
        godRaysPipeline.setImages(stillSource.view, gDepth.view, exposure.image().view, godRaysImage);
        sharpenPipeline.setImages(displayImage.view, hdrBindingView(ctx, hdrDisplayImage),
                displayComposeImage.view, hdrBindingView(ctx, hdrComposeImage));
        debugPresentPipeline.setImages(displayImage.view, gNormal.view, gAlbedo.view, gDepth.view,
                gMotion.view, gSpecAlbedo.view, gSpecMotion.view, rrOutput.view, exposure.image().view,
                volumeDebugView(), exposure.stateBuffer());
    }

    /**
     * The view bound into a display-chain pass's HDR slot: the real image while HDR output is enabled,
     * otherwise the persistent 1x1 placeholder that keeps the format-qualified descriptor legally bound
     * without pinning a display-resolution image.
     */
    private long hdrBindingView(RtContext ctx, RtImage hdrImage) {
        if (hdrImage != null) {
            return hdrImage.view;
        }
        if (hdrBindingPlaceholder == null) {
            hdrBindingPlaceholder = ctx.createStorageImage(1, 1, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT HDR display placeholder");
        }
        return hdrBindingPlaceholder.view;
    }

    private void destroyBloomLevels() {
        for (RtImage level : bloomLevels) {
            if (level != null) {
                level.destroy();
            }
        }
        bloomLevels = new RtImage[0];
    }

    private void destroyLensImages() {
        if (lensHotImage != null) {
            lensHotImage.destroy();
            lensHotImage = null;
        }
        if (lensFlareImage != null) {
            lensFlareImage.destroy();
            lensFlareImage = null;
        }
        lensDivisor = 0;
    }

    private void destroyGodRaysImage() {
        if (godRaysImage != null) {
            godRaysImage.destroy();
            godRaysImage = null;
        }
        godRayDivisor = 0;
    }

    private void destroyGlareImages() {
        for (RtImage level : glareLevels) {
            if (level != null) {
                level.destroy();
            }
        }
        glareLevels = new RtImage[0];
        if (glareScreenImage != null) {
            glareScreenImage.destroy();
            glareScreenImage = null;
        }
        if (glareComposedImage != null) {
            glareComposedImage.destroy();
            glareComposedImage = null;
        }
        glareDivisor = 0;
    }

    /**
     * Packs the flare pass's parameters. The tap counts are the per-artifact counts scaled by the chain's
     * sample rate, which is the one dial that moves both gathers at once; the shader floors what it needs to.
     *
     * <p>The constants that describe the lens itself (spike envelope, ring flatness, dust lighting ceiling,
     * the source's threshold and ceiling) live in the shaders, so only what a user may tune crosses this
     * boundary. A switched-off artifact contributes a gain of zero rather than relying on its strength dial:
     * the dial is a look control that remembers its value while the switch is off, and the shader's own gate
     * is that zero.
     */
    private static LensFlarePushData lensFlarePushData(boolean starburst, boolean halo, boolean dirt) {
        float sampleRate = CausticaConfig.Rt.Lens.SAMPLE_RATE.value();
        int samples = Math.max(1, Math.round(CausticaConfig.Rt.Lens.SAMPLES.value() * sampleRate));
        int haloTaps = Math.max(8, Math.round(CausticaConfig.Rt.Lens.HALO_TAPS.value() * sampleRate));
        return new LensFlarePushData(
                starburst ? CausticaConfig.Rt.Lens.STARBURST.value() : 0f,
                halo ? CausticaConfig.Rt.Lens.HALO.value() : 0f,
                dirt ? CausticaConfig.Rt.Lens.DIRT.value() : 0f,
                CausticaConfig.Rt.Lens.SPIKES.value(),
                samples,
                haloTaps,
                CausticaConfig.Rt.Lens.SPIKE_LENGTH.value(),
                CausticaConfig.Rt.Lens.HALO_RADIUS.value(),
                CausticaConfig.Rt.Lens.DISPERSION.value(),
                CausticaConfig.Rt.Lens.DIRT_SCALE.value());
    }

    /**
     * Compute this frame's motion-vector push data: the matrix that projects a current world point
     * into the previous frame's clip space, plus the per-frame camera translation. On the first frame
     * (or after a reset) push the current view-projection with zero delta so MVs come out zero.
     */
    private void updateMotion() {
        // The reservoir pairs advance on the same cadence as the motion-vector history: exactly one step
        // per frame that runs the trace, so "the image the previous traced frame wrote" is always the one
        // bound as prev.
        reservoirWrite ^= 1;
        bindReservoirImages();
        // The lens depth pair rides the same step: the texel this frame reads must be the one the
        // previous traced frame wrote.
        focusDepthWrite ^= 1;
        bindFocusDepthImages();
        mvCurProjView.set(frameProjection).mul(frameViewRotation);
        long motionNowNano = System.nanoTime();
        if (liveFrameLastNano != 0L) {
            liveFrameIntervalSeconds = (float) Math.max(1.0 / 240.0,
                    Math.min(0.5, (motionNowNano - liveFrameLastNano) * 1e-9));
        }
        liveFrameLastNano = motionNowNano;
        if (mvHasPrev) {
            mvPushMatrix.set(mvPrevProjView);
            mvCamDeltaX = (float) (camX - mvPrevCamX);
            mvCamDeltaY = (float) (camY - mvPrevCamY);
            mvCamDeltaZ = (float) (camZ - mvPrevCamZ);
        } else {
            mvPushMatrix.set(mvCurProjView);
            mvCamDeltaX = 0f;
            mvCamDeltaY = 0f;
            mvCamDeltaZ = 0f;
        }
        // The reuse gate unprojects a history texel through the same matrix the shaders reproject with,
        // so the inverse must describe exactly the pushed matrix (including the reset case above).
        mvPrevInvProjView.set(mvPushMatrix).invert();
        mvPrevProjView.set(mvCurProjView);
        mvPrevCamX = camX;
        mvPrevCamY = camY;
        mvPrevCamZ = camZ;
        mvHasPrev = true;
    }

    private void recordFrame(RtContext ctx, RtPipeline active, GpuTexture nativeColor) {
        long dstImage = vkImage(nativeColor);
        // RR drives the upscale: trace + jitter at render res, DLSS-RR denoises+upscales to display.
        // A debug view observes this ordinary path; it never changes jitter or disables RR.
        boolean rrPath = RtDlssRr.enabled();
        // With RR off nothing imposes a phase count, so a still run asks for a long sequence: 32 phases
        // repeat four times across a 128-sample exposure, which leaves edges under-sampled. Outside a
        // run the live path keeps its zero jitter.
        int stillJitterPhases = rrPath ? 0 : RtStillRender.INSTANCE.stillJitterPhases();
        float jitterX = 0f;
        float jitterY = 0f;
        if (rrPath || stillJitterPhases > 0) {
            CausticaJitter.INSTANCE.prepare(renderW, renderH, displayW, stillJitterPhases);
            jitterX = CausticaJitter.INSTANCE.jitterPixelsX() * jitterSignX();
            jitterY = CausticaJitter.INSTANCE.jitterPixelsY() * jitterSignY();
        }
        // Distant Horizons rebuilds its LOD geometry inside its own pass, and may recreate targets and
        // submit Minecraft work doing it. That has to happen before this frame owns an unfinished
        // transient command buffer, and with the same jitter the rays below carry.
        DistantHorizonsCompat.prepare(ctx, frameProjection, frameViewRotation, jitterX, jitterY, renderW, renderH);
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice().createCommandEncoder()).caustica$getBackend();
        RtGpuExecutor gpuExecutor = ctx.gpuExecutor();
        // Reserve the graphics-use value that guards this frame's reusable TLAS and entity resources.
        RtGpuExecutor.GraphicsUse graphicsUse = gpuExecutor.beginGraphicsUse(encoder);
        RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter = gpuExecutor.graphicsUseWaiter();
        // Reuse a completed readback slot, then latch one pre-exposure value for both raygen and resolve.
        // This belongs after the timeline snapshot and before any world push data is written.
        exposure.beginFrame(graphicsUseWaiter, nightFactor(), stormExposureStops());
        if (focusProbe != null) {
            focusProbe.beginFrame(graphicsUseWaiter);
        }
        traceStatsThisFrame = traceStats != null && CausticaConfig.Rt.FrameStats.ENABLED.value();
        if (traceStatsThisFrame) {
            // Latch the counters the previous frame's trace wrote, then publish the rates for this row.
            // The values arrive one frame late, like the focus meter's distance.
            traceStats.beginFrame(graphicsUseWaiter);
            RtFrameStats.FRAME.count("risPrimaryFailBp", traceStats.primaryFailBasisPoints());
            RtFrameStats.FRAME.count("risBackupRescueBp", traceStats.backupRescueBasisPoints());
            RtFrameStats.FRAME.count("shadowRaysMilliPerPixel", traceStats.shadowRaysMilliPerPixel());
        }
        pendingGraphicsUse = graphicsUse;
        RtEntities.FrameEntities frameEntities = null;
        VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_COMMAND_BUFFER, cmd.address(), "composite command buffer");
        // Per-pass GPU timestamps, off unless -Dcaustica.rt.gpuTiming=true: each mark below closes the
        // interval named after it, so the CSV row attributes the time spent between two stages to the pass
        // that ends there.
        RtGpuTiming.beginFrame(ctx, cmd);
        int debugView = debugView();
        RtTerrain terrain = RtTerrain.currentOrNull();
        try (MemoryStack stack = MemoryStack.stackPush(); RtDebugLabels.Scope frameLabel = RtDebugLabels.scope(ctx, cmd, "composite frame")) {
            boolean rrDone = false;
            // Select the next BDA ring slot; the generated WorldPushData serializer fills it once all
            // frame-derived values (including entity addresses and block-breaking entries) are known.
            pushSlot = (pushSlot + 1) % PUSH_RING;
            PushSlot selectedPushSlot = pushRing[pushSlot];
            graphicsUseWaiter.await(selectedPushSlot.graphicsUse);
            selectedPushSlot.graphicsUse.mark(graphicsUse);
            RtBuffer pushBuf = selectedPushSlot.buffer;
            ByteBuffer push = MemoryUtil.memByteBuffer(pushBuf.mapped, WORLD_PUSH_SIZE);
            frameInvViewProj.set(frameProjection).mul(frameViewRotation).invert();
            // flags: camera-in-water (so the path tracer starts in the water medium when the eye is
            // submerged, fixing the air鈫抴ater first-segment orientation) and animated water normals.
            // Bit 1 remains unused to avoid conflicting with stale external readers.
            int flags = 0;
            var level = Minecraft.getInstance().level;
            if (level != null) {
                cameraBlockPos.set(Mth.floor(camX), Mth.floor(camY), Mth.floor(camZ));
                // Height-aware, mirroring vanilla's own Camera.getFluidInCamera(): a plain block-granular
                // test wrongly flags the eye submerged anywhere in a water column's top block, even well
                // above its actual surface (shallow/flowing water, or standing with your head just over a
                // source block).
                FluidState fs = level.getFluidState(cameraBlockPos);
                if (fs.is(FluidTags.WATER) && camY < cameraBlockPos.getY() + fs.getHeight(level, cameraBlockPos)) {
                    flags |= 0b01;
                }
            }
            if (waterWaves()) {
                flags |= 0b10000; // animated water wave normals
            }
            if (CausticaConfig.Rt.Sky.VANILLA_SUN.value()) {
                flags |= 0b100000; // draw the sun from the celestials sprite rather than as a disc
            }
            if (CausticaConfig.Rt.Sky.VANILLA_MOON.value()) {
                flags |= 0b1000000; // likewise for the moon
            }

            // Water parameters: camera-biome tint plus wrapped animation time. Per-water-body tint
            // comes from the primitive; this is the fallback for a camera already inside the medium.
            float wtr = 0.25f, wtg = 0.46f, wtb = 0.9f; // neutral ocean-ish default if no level/biome
            if (level != null) {
                int wc = BiomeColors.getAverageWaterColor(level, cameraBlockPos);
                wtr = ((wc >> 16) & 0xFF) / 255f;
                wtg = ((wc >> 8) & 0xFF) / 255f;
                wtb = (wc & 0xFF) / 255f;
            }
            // Accumulate the three animation clocks from a clamped per-frame step rather than reading
            // them off the wall clock, so changing a speed control alters the rate without teleporting a
            // phase. The step clamp keeps a stall or a pause from fast-forwarding a field. Each clock is a
            // double; water never wraps, and the shader only ever sees each band's share reduced modulo
            // 2*pi, so no wrap can jump the pattern.
            long waveClockNow = System.nanoTime();
            double waveClockStep = waveClockNanos == 0L ? 0.0
                    : Math.min(Math.max((waveClockNow - waveClockNanos) / 1.0e9, 0.0), 0.25);
            waveClockNanos = waveClockNow;
            // A day-clock jump (a time command or a sleep skip) starts a short burst in which the clocks
            // run fast and ease back. The envelope is shared; each channel applies it only while its own
            // switch is on, so a switch changed in the settings screen takes effect on the next frame.
            float warp = timeWarp.update(level, level == null ? 0L : level.getDefaultClockTime(),
                    (float) waveClockStep);
            // Frame accumulation averages one instant, so every animated field the still run can see
            // is held while the run owns the display chain: clouds (drift, shapes and the shared clock
            // that also moves fog, aurora and the rain overlay), foliage sway, the water wave field and
            // the storm wind that sets wave height/pace and the plants' throw. The hold starts with the
            // run's warm-up, not just its first counted sample, so the wave temporal guide's previous
            // phase is already the held one when sample one is traced. waveClockNanos keeps advancing
            // above, so after the run the clocks resume from the next frame's real step rather than
            // replaying the whole exposure. Live frames, burst capture and a motion photo's live
            // reference frame do not hold a run, so they stay animated.
            boolean holdAnimation = RtStillRender.INSTANCE.active();
            double animationStep = holdAnimation ? 0.0 : waveClockStep;
            waterWaveClock += animationStep
                    * (CausticaConfig.Rt.TimeWarp.WATER.value() ? warp : 1f);
            cloudClockSeconds += animationStep
                    * (CausticaConfig.Rt.TimeWarp.CLOUDS.value() ? warp : 1f);
            // The float clock clouds and fog animate on still has to wrap somewhere. The wrap is long
            // enough that a session cannot reach it.
            float cloudClock = (float) (cloudClockSeconds % CLOUD_CLOCK_WRAP);
            // Both layers drift on the authored wind, turned by the rain's wind azimuth: one control
            // describes the whole sky. Each layer integrates its own speed into a displacement vector,
            // so moving a speed slider changes the rate instead of rephasing everything that already
            // drifted, and turning the azimuth re-aims the wind from here on.
            double cloudWindAzimuth = Math.toRadians(CausticaConfig.Rt.Sky.RAIN_STREAK_WIND_ANGLE.value());
            Float2 cloudWind = RtCloudField.samplingWind(cloudWindAzimuth);
            double cloudDriftStep = animationStep
                    * (CausticaConfig.Rt.TimeWarp.CLOUDS.value() ? warp : 1f);
            cloudDeckDriftX += cloudWind.x() * cloudDriftStep
                    * CausticaConfig.Rt.Volume.CLOUD_SPEED.value();
            cloudDeckDriftZ += cloudWind.y() * cloudDriftStep
                    * CausticaConfig.Rt.Volume.CLOUD_SPEED.value();
            cloudFlatDriftX += cloudWind.x() * cloudDriftStep
                    * CausticaConfig.Rt.Volume.CLOUD_FLAT_SPEED.value();
            cloudFlatDriftZ += cloudWind.y() * cloudDriftStep
                    * CausticaConfig.Rt.Volume.CLOUD_FLAT_SPEED.value();
            // The shapes' own clock, independent of how fast the field travels.
            cloudEvolveTiles += cloudDriftStep * CausticaConfig.Rt.Volume.CLOUD_EVOLUTION.value()
                    * CLOUD_EVOLUTION_TILES_PER_SECOND;
            Float4 waterParams = linearAcesCgFromSrgb(wtr, wtg, wtb, cloudClock);
            // Weather drives the volume block, the sky's own dimming and the storm wind below: the levels
            // are read before any consumer so every reader sees one consistent snapshot.
            float partialTick = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
            boolean weatherPossible = level.canHaveWeather();
            float rainLevel = weatherPossible ? level.getRainLevel(partialTick) : 0f;
            float thunderLevel = weatherPossible ? level.getThunderLevel(partialTick) : 0f;
            float stormTarget = weatherPossible ? Math.clamp(rainLevel, 0f, 1f) : 0f;
            // The storm wind is held with the other animated fields: it scales wave height and sway
            // throw, so easing it inside an exposure would drift both mid-accumulation.
            float stormStep = 1f - (float) Math.exp(
                    -Math.max(animationStep, 0.0) / STORM_WIND_FADE_SECONDS);
            stormWind += (stormTarget - stormWind) * stormStep;
            // Wave-shape controls, read per frame: height and wavelength scale the spectrum in the
            // shader, clock rate scales the accumulated time above. All 1 is the authored look. A storm
            // raises the height and lowers the clock rate, so the sea grows into a slower swell. The
            // wavelength is deliberately left alone: every band reads it with its own wavenumber, so a
            // change there could not be folded back into one clock without a jump; the rate can.
            float waveHeight = Math.min(3f, CausticaConfig.Rt.Composite.WATER_WAVE_HEIGHT.value()
                    * (1f + STORM_WAVE_HEIGHT_GAIN * stormWind));
            float waveRate = Math.max(0f, CausticaConfig.Rt.Composite.WATER_WAVE_SPEED.value()
                    * (1f - STORM_WAVE_SPEED_GAIN * stormWind));
            // Rescale the accumulated clock by the rate ratio so the per-band phases stay where they
            // were when a storm changes the rate: rate * clock is continuous, so the sea slows down
            // in place instead of re-rolling from a new phase.
            if (waterWaveTimeValid && lastWaterWaveRate > 1.0e-4 && waveRate > 1.0e-4) {
                double rateScale = lastWaterWaveRate / waveRate;
                waterWaveClock *= rateScale;
                previousWaterWaveClock *= rateScale;
            }
            lastWaterWaveRate = waveRate;
            // While held, the previous phase is the current one: a frozen surface has no temporal wave
            // motion, and this stays true from the first held frame so no accumulated sample carries a
            // stale previous-phase normal into the reflection history.
            double priorWaveClock = holdAnimation || !waterWaveTimeValid
                    ? waterWaveClock : previousWaterWaveClock;
            previousWaterWaveClock = waterWaveClock;
            waterWaveTimeValid = true;
            Float4 waterWave = new Float4(waveHeight, CausticaConfig.Rt.Composite.WATER_WAVE_SCALE.value(),
                    waveRate, CausticaConfig.Rt.Composite.WATER_REFLECTION.value());
            // Lock the wave field to the world: the shaders shade at the rebased hit position, so the
            // per-band phase, clock phase and noise-lattice shift below fold the rebase origin back in.
            RtWaterWaves.Frame waves = RtWaterWaves.frame(terrain.blockX, terrain.blockY, terrain.blockZ,
                    waterWave, waterWaveClock, priorWaveClock);

            // Rebuild the TLAS this frame from static section instances merged with dynamic entity
            // instances, bind it into the pipeline's descriptor ring, record the build, then barrier so
            // the trace sees the finished TLAS. Section BLASes are already built (async, by RtTerrain);
            // only the cheap instance-level TLAS is rebuilt per frame. Retired terrain geometry/table
            // generations are reclaimed by graphics-timeline completion.
            // Entity BLASes are built inline below and merged into the per-frame TLAS. geomTableAddr
            // feeds the hit shader entity path (per-prim normal/tint) and motion vectors.
            // Plants inside the sway radius get their cutout vertices rewritten and their acceleration
            // structure rebuilt here, before the instance list is handed to the entity pass: the TLAS below
            // copies the instances, so the new structures must be in place first. The wind has its own
            // accumulator, whose clamped step keeps a stall from teleporting it.
            // Plants answer the same storm with a longer, stronger swing. The phase accumulates from
            // the instantaneous period, so the gust changes the pace without moving a single plant.
            float swayPeriod = CausticaConfig.Rt.Foliage.SWAY_PERIOD.value()
                    * (1f + STORM_SWAY_PERIOD_GAIN * stormWind);
            double windStep = Math.max(animationStep, 0.0)
                    * (CausticaConfig.Rt.TimeWarp.FOLIAGE.value() ? warp : 1f);
            foliageWindPhase += windStep * (Math.PI * 2.0) / Math.max(swayPeriod, 0.1);
            // 20*pi is the common period of the gust and the 0.7x ripple, so reducing the angle to it
            // keeps both continuous while the float handed to the mesh stays small.
            foliageWindPhase %= 20.0 * Math.PI;
            List<RtAccel.PreparedBlas> foliageBlas = terrain.prepareFoliageSway(ctx, (float) camX,
                    (float) camY, (float) camZ, foliageWindPhase,
                    CausticaConfig.Rt.Foliage.swayThrow()
                            * (1f + STORM_SWAY_STRENGTH_GAIN * stormWind));
            RtEntities.FrameEntities fe = RtEntities.INSTANCE.beginFrame(ctx, terrain.staticInstances(),
                    terrain.blockX, terrain.blockY, terrain.blockZ, camX, camY, camZ, frameProjection, frameViewRotation);
            frameEntities = fe;
            // Block-breaking overlay: resolves each destroy-stage RenderType's texture into the
            // SAME bindless entity-texture array (destroy_stage_N.png is a standalone Sampler0 texture,
            // not a block-atlas sprite 鈥?see ModelBakery.BREAKING_LOCATIONS/DESTROY_TYPES), so any newly
            // resolved slot rides along with the uploadPending() call right below.
            BreakEntry[] breaking = breakingEntries(terrain);
            SkyPush sky = skyPush((float) waveClockStep);
            updateGodRaySun(sky);
            updateGlareSun(sky);
            // Volumetric flags. Fog follows the sky LUT's own sky-light gate: its ambient term is the
            // sky dome, which has no meaning where the sky does not light the world. The volume debug
            // views ask the primary raygen to fill the volume debug image this frame.
            boolean skyLit = sky.skyEnvironment().x() > 0f;
            boolean fogOn = CausticaConfig.Rt.Volume.FOG_ENABLED.value() && skyLit;
            // The render edge's fade. Its geometry is the view distance, which only the CPU knows: the
            // renderer's own window is this many chunks around the player's chunk (RtTerrain reads the
            // same dial), so the far step in the world sits at 16路chunks blocks axial. The shader turns
            // those two distances into a coverage that rises from zero to the opacity setting between
            // them, so the look survives a render-distance change.
            boolean edgeFadeOn = CausticaConfig.Rt.Volume.EDGE_FADE_ENABLED.value() && skyLit;
            double edgeBlocks = 16.0 * Math.max(1, Minecraft.getInstance().options
                    .getEffectiveRenderDistance());
            float edgeFadeStart = (float) (edgeBlocks
                    * CausticaConfig.Rt.Volume.EDGE_FADE_START.value());
            // The traced LOD field's own far fade, with a switch, an opacity and a start of its own: it
            // touches LOD rectangles only, and never the traced world inside the render distance. Its end
            // is dh.lod-max-distance, the cap that admits sections at all (RtDhLods applies the same dial),
            // so 0 keeps every section DH asks for and leaves the field with no end the CPU can name: no
            // band. The start is held at or beyond the render distance, so the two fades own disjoint
            // ranges, and a cap inside the render distance leaves nothing beyond it to fade.
            int lodEdgeBlocks = CausticaConfig.Rt.Dh.MAX_DISTANCE.value();
            boolean lodFadeOn = skyLit && CausticaConfig.Rt.Dh.LOD_ENABLED.value()
                    && CausticaConfig.Rt.Dh.LOD_FADE_ENABLED.value() && lodEdgeBlocks > edgeBlocks;
            float lodFadeStart = (float) Math.min(lodEdgeBlocks,
                    Math.max(edgeBlocks, CausticaConfig.Rt.Dh.LOD_FADE_START.value()));
            if (fogOn) {
                flags |= WORLD_FLAG_FOG;
            }
            if (edgeFadeOn) {
                flags |= WORLD_FLAG_EDGE_FADE;
            }
            // The water body's own medium. It is its own bit because a submerged path must not be given
            // the air fog's height profile, and a frame that only carries water haze still needs the
            // raygen records that integrate it.
            boolean waterFogOn = CausticaConfig.Rt.Composite.WATER_FOG.value()
                    && CausticaConfig.Rt.Composite.WATER_FOG_DENSITY.value() > 0f;
            if (waterFogOn) {
                flags |= WORLD_FLAG_WATER_FOG;
            }
            Biome.Precipitation cameraPrecipitation = cameraPrecipitationType();
            boolean precipitatingAtCamera = cameraPrecipitation != Biome.Precipitation.NONE;
            boolean snowAtCamera = cameraPrecipitation == Biome.Precipitation.SNOW;
            boolean liquidRainAtCamera = cameraPrecipitation == Biome.Precipitation.RAIN;
            if (!precipitatingAtCamera) {
                rainSoak = 0f;
            } else {
                rainSoak = CausticaConfig.Rt.Composite.rainSoak(rainSoak, rainLevel, (float) waveClockStep);
            }
            // Rain fog is the weather's own medium, so it follows its own switch and the rain level
            // alone: the height fog's switch is not consulted, and a raining frame raises this bit
            // whatever the fog dial says. The dial is the gain, so zero means the term is inert.
            boolean rainFogOn = CausticaConfig.Rt.Volume.RAIN_FOG_ENABLED.value();
            if (weatherPossible && rainLevel > RAIN_FOG_MIN_LEVEL && rainFogOn
                    && CausticaConfig.Rt.Volume.FOG_RAIN.value() > 0f) {
                flags |= WORLD_FLAG_RAIN_FOG;
            }
            // Cloud mode: 0 off, 1 the marched deck, 2 the flat vanilla-style sheet. A dimension with no
            // sky light has no sky for either layer to sit in, so the mode is forced off.
            int cloudMode = skyLit ? CausticaConfig.Rt.Volume.CLOUD_MODE.value() : 0;
            // Both layers sample the shape noise volume. If it could not be generated (device memory)
            // there is nothing to march or to threshold, so the sky stays clear rather than sampling an
            // undefined descriptor.
            if (cloudNoise == null || cloudNoise.shape() == null || cloudNoise.detail() == null) {
                cloudMode = CausticaConfig.Rt.Volume.CLOUD_OFF;
            }
            boolean cloudVisible = cloudMode > CausticaConfig.Rt.Volume.CLOUD_OFF;
            boolean flatCloud = cloudMode == CausticaConfig.Rt.Volume.CLOUD_FLAT;
            boolean cloudShadowActive = cloudMode > 0 && CausticaConfig.Rt.Volume.CLOUD_SHADOW.value();
            if (cloudMode > 0) {
                flags |= WORLD_FLAG_CLOUD | (cloudMode << WORLD_CLOUD_MODE_SHIFT);
            }
            if (cloudShadowActive) {
                flags |= WORLD_FLAG_CLOUD_SHADOW;
            }
            // Only the marched deck has a walk to move: the flat sheet is one slab crossing whatever the
            // resolution, so a half-resolution pass would buy nothing and the flag stays clear there.
            boolean cloudHalfRes = cloudMode == CausticaConfig.Rt.Volume.CLOUD_MARCHED
                    && CausticaConfig.Rt.Volume.CLOUD_HALF_RES.value();
            if (cloudHalfRes) {
                flags |= WORLD_FLAG_CLOUD_HALF;
            }
            int debugViewValue = debugView();
            if (skyLit && debugViewValue >= DEBUG_VIEW_VOLUME_FIRST && debugViewValue <= DEBUG_VIEW_VOLUME_LAST) {
                flags |= WORLD_FLAG_VOLUME_DEBUG;
            }
            // The one bit in this block that is not about a volume. It is raised only where the meter that
            // reads the depth image exists, because the same image is the per-pixel blur ceiling's history:
            // a manual focus has no meter to serve, and handing its ceiling a reflected image's distance
            // would stop it narrowing the lens on exactly the pixels closest to the plane.
            if (CausticaConfig.Rt.DepthOfField.MODE.value() == 1
                    && usesFocusMeter() && CausticaConfig.Rt.DepthOfField.REFLECTION_FOCUS.value()) {
                flags |= WORLD_FLAG_DOF_REFLECTION;
            }
            // Russian roulette's kill switch: a diagnostic A/B bit, raised only when the estimator is
            // deliberately turned off so every indirect path runs to the bounce cap. Not a volume
            // feature, so the lean-record routing below does not consider it.
            if (!CausticaConfig.Rt.Composite.RR_ENABLED.value()) {
                flags |= WORLD_FLAG_RR_DISABLED;
            }
            // Emitter-sampling shape. Both are read from the flags inside the reservoir code, so neither
            // changes the raygen record the frame dispatches: the same indirect record serves either
            // estimator and a switch applies on the next frame.
            if (CausticaConfig.Rt.Lights.RIS_TIERED.value()) {
                flags |= WORLD_FLAG_RIS_TIERED;
            }
            if (!CausticaConfig.Rt.Lights.RIS_BACKUP_LAYER.value()) {
                flags |= WORLD_FLAG_RIS_SINGLE_LAYER;
            }
            // Temporal-reuse shape: the simple merge reads this and nothing else, so it also needs no
            // record of its own. Gated on the reuse switch, which the shader already checks.
            if (CausticaConfig.Rt.Lights.TEMPORAL_REUSE.value()
                    && CausticaConfig.Rt.Lights.SIMPLE_TEMPORAL_REUSE.value()) {
                flags |= WORLD_FLAG_RIS_SIMPLE_TEMPORAL;
            }
            // Whether the light tables this frame samples carry the static pick tables. NEE-AT decides the
            // direct term for as long as they do not, so the record and the shader never disagree about
            // which sampler owns it.
            boolean lightAliasesPresent = terrain.lightAliasesPresent();
            // RTXDI owns direct light while it runs: the indirect record drops its own bounce-0 emitter
            // sampling on this bit, so the two estimators never add the same emitter twice.
            if (rtxdiEnabled()) {
                flags |= WORLD_FLAG_RTXDI_DI;
            }
            // The RTXDI debug view only reads the spatial pass's own output, so it travels with the same
            // enablement the pass itself has: without reservoirs the frame keeps its traced radiance.
            if (debugViewValue == DEBUG_VIEW_RTXDI) {
                flags |= WORLD_FLAG_RTXDI_DEBUG;
            }
            // NEE-AT owns the same bounce-0 emitter term RTXDI would, so the two bits never travel together;
            // the shader additionally requires a published state address, which is why a frame whose bake
            // could not run falls back to the static distributions instead of sampling nothing.
            if (neeAtDirect(lightAliasesPresent)) {
                flags |= WORLD_FLAG_NEE_AT;
            }
            // The volume-free raygen records are only correct while nothing that consumes those integrals
            // is on. The cloud shadow field is one of those consumers even when the visible layer is off.
            // The edge fade is not an integral: it is a blend toward the sky that compiles into every
            // tier, so its flag stays out of this test.
            boolean leanVolumePath = (flags & (WORLD_FLAG_FOG | WORLD_FLAG_CLOUD
                    | WORLD_FLAG_CLOUD_SHADOW | WORLD_FLAG_RAIN_FOG
                    | WORLD_FLAG_WATER_FOG | WORLD_FLAG_VOLUME_DEBUG)) == 0;
            // Vanilla's own GameTime fraction, for the end portal's layer scroll (see the lane's comment).
            float timeOfDayFrac = (level.getGameTime() % 24000L + partialTick) / 24000.0f;
            // The camera's own sky access: the sky-light level at the eye, sharpened the way the fog
            // gate expects (a cave must stay clear). Vanilla counts 15 steps from sky to ground, and
            // the fog's own curve cubes this, so the raw fraction is the right input.
            float skyAccess = level.getBrightness(LightLayer.SKY, cameraBlockPos) / 15f;
            // The deck's field is anchored to the camera: rebased XZ keeps the lattice small far from
            // the origin, absolute Y keeps the altitude a world height.
            float cloudCameraX = (float) (camX - terrain.blockX);
            float cloudCameraZ = (float) (camZ - terrain.blockZ);
            float cloudAbsoluteY = (float) camY;
            // The rain blend itrpVolumeParams applies to the noise scale, repeated here so the pushed
            // world anchors describe the exact lattice the shader samples this frame.
            float cloudRain = Mth.clamp(rainLevel * CausticaConfig.Rt.Volume.CLOUD_RAIN.value(), 0f, 1f);
            float cloudRainScale = CausticaConfig.Rt.Volume.VOL_RAIN_SCALE.value() > 0f
                    ? CausticaConfig.Rt.Volume.VOL_RAIN_SCALE.value()
                    : CausticaConfig.Rt.Volume.VOL_SCALE.value();
            float cloudScale = Math.max(
                    Mth.lerp(cloudRain, CausticaConfig.Rt.Volume.VOL_SCALE.value(), cloudRainScale), 1e-3f);
            RtCloudField.Frame cloudField = RtCloudField.frame(terrain.blockX, terrain.blockZ,
                    cloudDeckDriftX, cloudDeckDriftZ, cloudFlatDriftX, cloudFlatDriftZ,
                    cloudScale, CausticaConfig.Rt.Volume.VOL_BASE_NOISE.value(),
                    CausticaConfig.Rt.Volume.VOL_DETAIL_NOISE.value());
            Float2 cloudLean = RtCloudField.lean(cloudWindAzimuth);
            // The enchantment overlay is not an animated texture: vanilla scrolls one fixed glint image
            // across the model with a texture matrix. The matrix's translation is that scroll, and it is
            // identical for every glint render type (the UV scale, which does differ per type, rides the
            // prim instead), so reading it from the armour transform serves them all. It has to be read
            // rather than recomputed here: the clock, the glint-speed option and the two wrap periods
            // (110 s and 30 s) are vanilla's, and a copy of them would drift out of phase with the game.
            // z is the Glint Strength slider (vanilla's GlintAlpha), w the factor the closest-hit
            // multiplies the squared pattern by: 1.0 reproduces vanilla's src*src addition on screen.
            Vector3f glintScroll = TextureTransform.ARMOR_ENTITY_GLINT_TEXTURING.createMatrix()
                    .getTranslation(new Vector3f());
            Float4 glintParams = new Float4(glintScroll.x, glintScroll.y,
                    Minecraft.getInstance().options.glintStrength().get().floatValue(),
                    1.0f);
            // The frame's lens. waveClockStep is this frame's clamped wall-clock step, which is what the
            // focus rack needs to move the same distance per second at any frame rate.
            Float4 dof = depthOfField.push((float) waveClockStep, displayH, frameProjection,
                    focusProbe == null ? 0.0f : focusProbe.distanceBlocks());
            // The probe grid is stored in the same rebased block space the rays traverse, snapped to whole
            // cells and centred on the camera. Parity flips every frame: the walk reads the copy the last
            // frame finished and this frame refreshes the other one.
            float probeOriginX = (float) ((Math.floor((camX - terrain.blockX) / PROBE_CELL_SIZE)
                    - PROBE_DIM_X * 0.5) * PROBE_CELL_SIZE);
            float probeOriginY = (float) ((Math.floor((camY - terrain.blockY) / PROBE_CELL_SIZE)
                    - PROBE_DIM_Y * 0.5) * PROBE_CELL_SIZE);
            float probeOriginZ = (float) ((Math.floor((camZ - terrain.blockZ) / PROBE_CELL_SIZE)
                    - PROBE_DIM_Z * 0.5) * PROBE_CELL_SIZE);
            int probeParity = (int) (frameCounter & 1L);
            // The translation table maps the previous light generation onto this one only on the frame it
            // was rebuilt; on any other frame its entries name lights that no longer line up, so both the
            // reservoir reuse and NEE-AT's feedback must treat the mapping as the identity instead.
            boolean lightTranslationValid = terrain.lightTranslationApplies();
            // NEE-AT's distributions are rebuilt on the GPU from the previous frame's results, so the host
            // publishes this frame's state before the trace and the dispatch between the two passes does the
            // work. Nothing here allocates once the extent and the light capacity settle.
            long neeAtState = 0L;
            if (neeAtDirect(lightAliasesPresent)) {
                if (neeAtBake == null) {
                    neeAtBake = RtNeeAtBake.create(ctx);
                }
                neeAtState = neeAtBake.prepare(renderW, renderH, terrain.lightCount(),
                        terrain.lightBufferAddress(),
                        CausticaConfig.Rt.Lights.RIS_CANDIDATES.value(),
                        CausticaConfig.Rt.Lights.NEE_AT_LOCAL.value(),
                        CausticaConfig.Rt.Lights.NEE_AT_FEEDBACK.value() / 100.0f,
                        (int) frameCounter);
            }
            new WorldPushData(
                    frameInvViewProj,
                    new Float3((float) (camX - terrain.blockX), (float) (camY - terrain.blockY),
                            (float) (camZ - terrain.blockZ)),
                    (int) frameCounter,
                    mvPushMatrix,
                    mvPrevInvProjView,
                    new Float3(mvCamDeltaX, mvCamDeltaY, mvCamDeltaZ),
                    spp(),
                    new Float2(jitterX, jitterY),
                    flags,
                    maxBounces(),
                    sky.celestial(),
                    sky.look0(),
                    sky.look1(),
                    sky.look2(),
                    sky.look3(),
                    sky.skyEnvironment(),
                    sky.skyboxState(),
                    sky.dimensionLight(),
                    sky.dimensionAmbient(),
                    sky.dimensionFog(),
                    sky.look4(),
                    sky.look5(),
                    sky.aurora(),
                    sky.rainbow(),
                    sky.sunUv(),
                    sky.moonUv(),
                    sky.endFlashUv(),
                    waterParams,
                    waves.phase(),
                    waves.previous(),
                    waves.cellOffset(),
                    waterWave,
                    mvCurProjView,
                    breaking.length,
                    breaking,
                    // RIS emitter NEE: candidate count (0 = emitter NEE off; the shader also requires
                    // lightCount > 0, so an empty buffer leaves only direct-hit emission). The light buffer
                    // device addresses themselves are pc.light*Addr 鈥?every 64-bit address lives in the
                    // push-constant block now, not here.
                    new Float4(terrain.lightRebaseOffsetX(), terrain.lightRebaseOffsetY(),
                            terrain.lightRebaseOffsetZ(), terrain.lightInvGlobalPowerSum()),
                    new Float4(terrain.lightGridOriginX(), terrain.lightGridOriginY(), terrain.lightGridOriginZ(), 16f),
                    new Int4(terrain.lightGridDimX(), terrain.lightGridDimY(), terrain.lightGridDimZ(), 0),
                    terrain.lightCount(),
                    terrain.lightTranslationCount(),
                    lightTranslationValid ? 1 : 0,
                    CausticaConfig.Rt.Lights.RIS_CANDIDATES.value(),
                    CausticaConfig.Rt.Lights.TEMPORAL_REUSE.value() ? 1 : 0,
                    CausticaConfig.Rt.Lights.TEMPORAL_HISTORY.value(),
                    CausticaConfig.Rt.Lights.SHADOW_SKIP_DEPTH.value(),
                    CausticaConfig.Rt.Lights.INDIRECT_SUBSAMPLE.value(),
                    // Must be the SAME value the exposure resolve divides out this frame (it reads it
                    // from the same RtExposure accessor), or the two stop cancelling.
                    exposure.preExposure(),
                    CausticaConfig.Rt.Composite.WATER_OPACITY.value(),
                    // Vanilla's own GameTime. The end portal's layer scroll is authored against a value
                    // that completes one cycle per in-game day, so a monotonic seconds clock churns it
                    // more than a thousand times too fast. Same fraction the fog day factor consumed.
                    timeOfDayFrac,
                    // ---- Volumetric block (volume.slang). Fog zero means no fog: the shaders gate on
                    // the flags bits, but a zero density keeps the WorldPush honest on its own. The fog
                    // base is pushed already rebased so the height profile is world-pinned. Cloud and
                    // spray lanes ride along at zero until their phases arrive. This lane is the
                    // Rayleigh DENSITY: volume.slang multiplies it by its per-channel coefficient, which
                    // is what gives the medium its colour. The day factor leaves 1 only when the player
                    // dials volume.fog-day-decay away from 0.
                    // x rain level 0..1, y thunder level 0..1, z the Rain Sky Darkening dial (how much the
                    // weather dims the atmosphere), w the previous frame's rain level. The dial rides the
                    // weather lane because the sky bake already reads this block, so no consumer can see
                    // a different weather than the one the light was dimmed by.
                    new Float4(rainLevel, thunderLevel,
                            CausticaConfig.Rt.Sky.RAIN_SKY_DARKENING.value(), previousRainLevel),
                    // ---- Cloud layer. xyz the camera in the deck's own space (rebased XZ, ABSOLUTE Y),
                    // w the rain level. The water shaders read xz for the camera-relative far compression
                    // and y for the absolute altitude, so all three must be this exact point.
                    new Float4(cloudCameraX, cloudAbsoluteY, cloudCameraZ, rainLevel),
                    // x wind speed (the clock the deck's drift runs on), y rain response, z the
                    // cloud-shadow look switch (0 = shadows on, which is what the shader's own test
                    // reads), w unused.
                    new Float4(CausticaConfig.Rt.Volume.CLOUD_SPEED.value(),
                            CausticaConfig.Rt.Volume.CLOUD_RAIN.value(),
                            cloudShadowActive ? 0f : 1f,
                            0f),
                    // ---- Wind displacement of the two layers and the world anchors of their fields.
                    // A rebase moves the trace's origin; the anchors are what keep the sky's pattern
                    // where it was, and the flat grid phase is what slides its boxes with the wind.
                    cloudField.motion(),
                    cloudField.anchor(),
                    cloudField.field(),
                    cloudLean,
                    (float) cloudEvolveTiles,
                    // ---- The deck's option set.
                    new Float4(CausticaConfig.Rt.Volume.VOL_ALTITUDE.value(),
                            CausticaConfig.Rt.Volume.VOL_THICKNESS.value(),
                            CausticaConfig.Rt.Volume.VOL_COVERAGE.value(),
                            CausticaConfig.Rt.Volume.VOL_RAIN_COVERAGE.value()),
                    new Float4(CausticaConfig.Rt.Volume.VOL_DENSITY.value(),
                            CausticaConfig.Rt.Volume.VOL_SCALE.value(),
                            CausticaConfig.Rt.Volume.VOL_SUNLIGHT.value(),
                            CausticaConfig.Rt.Volume.VOL_RAIN_SUNLIGHT.value()),
                    new Float4(CausticaConfig.Rt.Volume.VOL_SKYLIGHT.value(),
                            CausticaConfig.Rt.Volume.VOL_BASE_NOISE.value(),
                            CausticaConfig.Rt.Volume.VOL_DETAIL_NOISE.value(),
                            CausticaConfig.Rt.Volume.VOL_DETAIL_STRENGTH.value()),
                    new Float4(CausticaConfig.Rt.Volume.VOL_COVERAGE_OFFSET.value(),
                            CausticaConfig.Rt.Volume.VOL_QUALITY.value(),
                            CausticaConfig.Rt.Volume.VOL_RAIN_DENSITY.value(),
                            CausticaConfig.Rt.Volume.VOL_RAIN_SCALE.value()),
                    // ---- Frame-cost dials of the two volume passes (the shaders' budgets, not their
                    // look). x the deck's march distance cap in blocks, y the empty-space step
                    // multiplier, z the sky samples behind the uniform fog's horizon average, w the
                    // patchy band's march steps.
                    new Float4(CausticaConfig.Rt.Volume.VOL_MAX_MARCH.value(),
                            CausticaConfig.Rt.Volume.VOL_EMPTY_STEP.value(),
                            CausticaConfig.Rt.Volume.FOG_HAZE_SAMPLES.value(),
                            CausticaConfig.Rt.Volume.FOG_LAYER_STEPS.value()),
                    // ---- Patchy fog band. x bottom abs Y, y the densest height (clamped above the
                    // bottom so an inverted pair cannot make the band's span negative), z falloff above
                    // the centre, w strength (0 = the band is off, the shader's own early-out).
                    new Float4(CausticaConfig.Rt.Volume.FOG_LAYER_BOTTOM.value(),
                            Math.max(CausticaConfig.Rt.Volume.FOG_LAYER_TOP.value(),
                                    CausticaConfig.Rt.Volume.FOG_LAYER_BOTTOM.value() + 1f),
                            CausticaConfig.Rt.Volume.FOG_LAYER_FALLOFF.value(),
                            fogOn ? CausticaConfig.Rt.Volume.FOG_LAYER.value() : 0f),
                    // x patch coverage, y ambient gain, z sunlight gain, w sunlight absorption.
                    new Float4(CausticaConfig.Rt.Volume.FOG_LAYER_COVERAGE.value(),
                            CausticaConfig.Rt.Volume.FOG_LAYER_LIGHT.value(),
                            CausticaConfig.Rt.Volume.FOG_LAYER_SUN.value(),
                            CausticaConfig.Rt.Volume.FOG_LAYER_ABSORB.value()),
                    // x the uniform fog's height falloff (blocks), y rain gain (0 = switch off), z far
                    // haze, w sun gain.
                    new Float4(CausticaConfig.Rt.Volume.FOG_HEIGHT.value(),
                            rainFogOn ? CausticaConfig.Rt.Volume.FOG_RAIN.value() : 0f,
                            CausticaConfig.Rt.Volume.FOG_HAZE.value(),
                            CausticaConfig.Rt.Volume.FOG_SUN.value()),
                    // x the camera's sky access (gates both air layers), y the uniform fog's base density
                    // multiplier (0 = off), z the band's even veil, w the fog's sea level in ABSOLUTE Y
                    // (the profile is pinned to the world, not to the terrain rebase).
                    new Float4(skyAccess,
                            fogOn ? CausticaConfig.Rt.Volume.FOG_BASE.value() : 0f,
                            CausticaConfig.Rt.Volume.FOG_LAYER_VEIL.value(),
                            level.getSeaLevel()),
                    // ---- The render edge's fade. x peak coverage 0..1 (zero while the feature is off,
                    // which is the shader's own early-out), y where the fade begins and z where the loaded
                    // world stops 鈥?both measured from the EYE, because a coverage measured along the
                    // segment would restart on the second bounce and put the boundary back into every
                    // reflection. yz are read only through x, so an off frame pushes an inert band whatever
                    // the render distance says.
                    new Float4(edgeFadeOn ? CausticaConfig.Rt.Volume.EDGE_FADE_OPACITY.value() : 0f,
                            edgeFadeStart, (float) edgeBlocks, 0f),
                    // ---- The traced LOD field's far fade, the same shape with every dial of its own. Only a
                    // PAYLOAD_LOD hit reads it, and a zero x leaves it inert: a field with no cap, or a fade
                    // switched off, has nothing to dissolve.
                    new Float4(lodFadeOn ? CausticaConfig.Rt.Dh.LOD_FADE_OPACITY.value() : 0f,
                            lodFadeStart, lodEdgeBlocks, 0f),
                    // ---- Water-volume block. x the body's single-scatter fraction sigmaS/sigmaT
                    // (zero while the fog is off, which is the integrator's own early-out), y the
                    // water phase's Henyey鈥揋reenstein g, z the sky term's weight, w the surface
                    // plane the ambient term attenuates against 鈥?the sea level, already rebased
                    // like the fog's own level so the depth profile stays pinned as the terrain
                    // rebase shifts.
                    new Float4(waterFogOn ? CausticaConfig.Rt.Composite.WATER_FOG_DENSITY.value() : 0f,
                            CausticaConfig.Rt.Composite.WATER_FOG_ANISOTROPY.value(),
                            CausticaConfig.Rt.Composite.WATER_FOG_AMBIENT.value(),
                            (float) (level.getSeaLevel() - terrain.blockY)),
                    glintParams,
                    dof,
                    CausticaConfig.Rt.DepthOfField.CAT_EYE.value(),
                    CausticaConfig.Rt.DepthOfField.SWIRL.value(),
                    // Radiance probe grid: the base of the two copies (0 when the grid could not be
                    // allocated), the rebased corner of probe (0,0,0), its spacing, which copy queries
                    // read this frame, and whether the walk may end a path on the cache.
                    probeGrid != null ? probeGrid.deviceAddress : 0L,
                    new Float4(probeOriginX, probeOriginY, probeOriginZ, PROBE_CELL_SIZE),
                    probeParity,
                    probeGrid != null && CausticaConfig.Rt.Lights.RADIANCE_CACHE.value() ? 1 : 0,
                    // Adaptive SPP state. The address is zero while the feature is off, which is also the
                    // shader's signal to leave the per-pixel sample count alone.
                    CausticaConfig.Rt.Lights.ADAPTIVE_SPP.value() > 0 && sppMap != null
                            ? sppMap.deviceAddress : 0L,
                    CausticaConfig.Rt.Lights.ADAPTIVE_SPP.value(),
                    // ---- Sampling controls. x/y Sample Clamp direct and indirect, z Filter Glossy; all
                    // three are inert at zero. The clamp dials are in pre-exposed image units, which is
                    // the space the still accumulator stores and the display chain maps.
                    new Float4(CausticaConfig.Rt.Composite.CLAMP_DIRECT.value(),
                            CausticaConfig.Rt.Composite.CLAMP_INDIRECT.value(),
                            CausticaConfig.Rt.Composite.FILTER_GLOSSY.value(),
                            0f),
                    // NEE-AT's published distribution state. Zero while the feature is off, which is also
                    // the shader's signal to keep sampling the static alias tables.
                    neeAtState
            ).write(push);
            previousRainLevel = rainLevel;
            pushBuf.flush(0L, WORLD_PUSH_SIZE);
            // Upload any entity textures registered this frame into the bindless set before the trace.
            RtEntityTextures.INSTANCE.uploadPending(active, atlasSampler(ctx));
            // Build the entity BLAS, the TLAS that references it and the terrain BLAS, then the trace.
            // Barriers separate each stage; the graphics-use timeline guards resource reuse.
            if (!fe.blas().isEmpty()) {
                try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("entity.blasRecord")) {
                    RtAccel.recordBlasBuilds(ctx, cmd, fe.blas());
                }
            }
            if (!foliageBlas.isEmpty()) {
                try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("foliage.blasRecord")) {
                    RtAccel.recordBlasBuilds(ctx, cmd, foliageBlas);
                }
            }
            if (!fe.blas().isEmpty() || !foliageBlas.isEmpty()) {
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // BLAS writes visible to the TLAS build
            }
            RtAccel.PreparedTlas frameTlas;
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.prepareTlas")) {
                frameTlas = RtAccel.prepareTlas(ctx, fe.baseInstances(), fe.dynamicInstances(), tlasRing,
                        graphicsUse);
            }
            active.setTlas(frameTlas.accel.handle, graphicsUse, graphicsUseWaiter);
            currentTlasHandle = frameTlas.accel.handle;
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.recordTlas")) {
                RtAccel.recordTlasBuild(ctx, cmd, frameTlas);
            }
            VulkanCommandEncoder.memoryBarrier(cmd, stack); // TLAS build visible to the trace

            // Push the BDA ring slot's address plus the small hot subset used directly by the shaders.
            // Every 64-bit device address the trace needs lives here, not behind worldPushAddr: the
            // section/entity/material tables are read from world.rahit/world.rchit, which never load
            // WorldPush at all, and the RIS light buffers are read from world.rgen's hot inner loop, so
            // none of them should cost an extra BDA dereference to find.
            ByteBuffer pushConstants = stack.malloc(WorldPushConstantsData.BYTE_SIZE);
            // The Materials page's switches, packed into one word for the same reason wetness and the
            // parallax depth ride in this block: world.rchit evaluates materials and dereferences WorldPush
            // only where a material carries a height field, so a per-hit world load stays off the hot path.
            int materialToggles =
                    (CausticaConfig.Rt.Materials.TEXTURE_EMISSION.value()
                            ? CausticaConfig.Rt.Materials.TOGGLE_TEXTURE_EMISSION : 0)
                    | (CausticaConfig.Rt.Materials.BLOCK_EMISSION.value()
                            ? CausticaConfig.Rt.Materials.TOGGLE_BLOCK_EMISSION : 0)
                    | (CausticaConfig.Rt.Materials.SUBSURFACE.value()
                            ? CausticaConfig.Rt.Materials.TOGGLE_SUBSURFACE : 0)
                    | (CausticaConfig.Rt.Materials.POROSITY.value()
                            ? CausticaConfig.Rt.Materials.TOGGLE_POROSITY : 0)
                    | (CausticaConfig.Rt.Materials.ENTITY_PARALLAX.value()
                            ? CausticaConfig.Rt.Materials.TOGGLE_ENTITY_PARALLAX : 0)
                    | (CausticaConfig.Rt.Materials.PARALLAX_SHADOW.value()
                            ? CausticaConfig.Rt.Materials.TOGGLE_PARALLAX_SHADOW : 0);
            new WorldPushConstantsData(pushBuf.deviceAddress, terrain.tableAddress(), fe.geomTableAddr(),
                    RtMaterialRegistry.INSTANCE.tableAddress(),
                    terrain.lightBufferAddress(), terrain.lightAliasBufferAddress(),
                    terrain.lightLocalAliasBufferAddress(), terrain.lightGridCellBufferAddress(),
                    terrain.lightGridSpanBufferAddress(), terrain.lightTranslationAddress(),
                    continuationQueue.deviceAddress,
                    (int) frameCounter,
                    Math.clamp(CausticaConfig.Rt.Composite.WETNESS.value()
                            + CausticaConfig.Rt.Composite.RAIN_WETNESS.value() * rainSoak, 0f, 1f),
                    CausticaConfig.Rt.Composite.PARALLAX_DEPTH.value(),
                    CausticaConfig.Rt.Materials.PARALLAX_LAYERS.value(),
                    materialToggles,
                    CausticaConfig.Rt.Materials.PARALLAX_STYLE.value(),
                    // Puddle field: its lattice is exactly 4096 blocks periodic, so reducing the rebase
                    // origin modulo that keeps the puddles world-pinned without a push of their own.
                    // Coverage dial rides z (0 = no standing water).
                    // Snow, deserts, the Nether and the End push zero: they never have liquid rain to
                    // pool, whatever the global storm is doing.
                    new WorldPushConstantsData.Float4(
                            terrain.blockX & PUDDLE_ANCHOR_MASK,
                            terrain.blockZ & PUDDLE_ANCHOR_MASK,
                            liquidRainAtCamera
                                    ? CausticaConfig.Rt.Composite.PUDDLE_COVERAGE.value() : 0f,
                            0f),
                    // The indirect trace's counters. In the push block because the RIS shadow path reads
                    // them per candidate layer; a WorldPush dereference there would land on every ray.
                    // Published only while the frame-stats profile is enabled, so a closed profile does
                    // not make every traced pixel pay the atomic.
                    traceStatsThisFrame ? traceStats.deviceAddress() : 0L,
                    // RTXDI's DI history: the three-array store, the neighbour table, and the mask the
                    // shader applies to its sequence index. The addresses are zero while the pass is off or
                    // the record was not built, which is what the raygens test before touching a reservoir.
                    rtxdiEnabled() ? rtxdiReservoirs.deviceAddress : 0L,
                    rtxdiEnabled() ? rtxdiNeighborOffsets.deviceAddress : 0L,
                    rtxdiEnabled() ? RTXDI_NEIGHBOR_OFFSET_COUNT - 1 : 0,
                    CausticaConfig.Rt.Lights.RTXDI_SAMPLES.value(),
                    CausticaConfig.Rt.Materials.SPECULAR_REFLECTION.value(),
                    CausticaConfig.Rt.Materials.SPECULAR_GLOSS.value(),
                    CausticaConfig.Rt.Materials.MIRROR_BOUNCE.value()).write(pushConstants);
            // Sky LUTs, from the same WorldPush slot the trace is about to read: the sky the LUT holds and
            // the sky the frame shades are built from one set of angles, not two. Recorded here (after the
            // push flush, before the trace) so the miss shader's very first fetch sees this frame's dome.
            // A dimension with no sky light blends the whole atmosphere out, so nothing reads these and the
            // bake is skipped; the first frame back in a lit dimension re-bakes before its own trace.
            if (sky.skyEnvironment().x() > 0f) {
                try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.skyLut")) {
                    skyLut.record(cmd, pushBuf.deviceAddress);
                }
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // sky LUT writes visible to raygen/miss
            }
            RtGpuTiming.mark(cmd, "skyLut");

            // Compile-time path selection: an all-volume-off frame uses the lean twins; a frame with
            // fog/shafts but neither visible clouds nor a relevant shadow field keeps those integrals
            // while every cloud function is stubbed; a shadow-only frame keeps the shadow field but
            // removes the visible layer; only a visible cloud frame pays the full records. The edge
            // fade compiles into every tier, so it never pushes a frame off the lean twins.
            // The no-march twins compile out only itrpFogLayer (the patchy band's march) and keep the
            // uniform height fog's single-sample closed form, so any frame whose patchy band is not
            // marching uses them even while the height fog stays on. The volume debug image is the
            // exception: it reads the band's integral directly, so debug frames keep the march tier.
            boolean fogMarchOn = fogOn && CausticaConfig.Rt.Volume.FOG_LAYER.value() > 0f
                    && (flags & WORLD_FLAG_VOLUME_DEBUG) == 0;
            int primaryRaygen;
            int indirectRaygen;
            // The probe grid only runs while Radiance Cache is on, and the ReSTIR reservoir code only
            // while Ris Candidates is above zero, so a frame with them inactive picks the tier that
            // compiles the inert paths out.
            boolean probesOn = CausticaConfig.Rt.Lights.RADIANCE_CACHE.value();
            boolean risOn = CausticaConfig.Rt.Lights.RIS_CANDIDATES.value() > 0;
            // The flat tier cuts more than the deck's march: the fog/water integrals and the probe
            // grid / ReSTIR code go with it. That is only honest while every one of those features is
            // off, which is the same test the lean tier applies to the whole frame; the edge fade is
            // not one of them, since its blend compiles into this tier too.
            boolean flatFast = flatCloud && !probesOn && !risOn
                    && (flags & (WORLD_FLAG_FOG | WORLD_FLAG_RAIN_FOG
                            | WORLD_FLAG_WATER_FOG | WORLD_FLAG_VOLUME_DEBUG)) == 0;
            if (leanVolumePath) {
                if (!probesOn && !risOn) {
                    primaryRaygen = RAYGEN_PRIMARY_LEAN_FAST;
                    indirectRaygen = RAYGEN_INDIRECT_LEAN_FAST;
                } else if (!probesOn) {
                    primaryRaygen = RAYGEN_PRIMARY_LEAN_NO_PROBE;
                    indirectRaygen = RAYGEN_INDIRECT_LEAN_NO_PROBE;
                } else {
                    primaryRaygen = RAYGEN_PRIMARY_LEAN;
                    indirectRaygen = RAYGEN_INDIRECT_LEAN;
                }
            } else if (!fogMarchOn) {
                // The visible layer is a sky-miss record, not a raygen integral, so it survives the
                // no-march swap: a frame that still shows clouds needs a record whose miss draws them.
                if (flatFast) {
                    primaryRaygen = RAYGEN_PRIMARY_FLAT_FAST;
                    indirectRaygen = RAYGEN_INDIRECT_FLAT_FAST;
                } else if (flatCloud) {
                    primaryRaygen = RAYGEN_PRIMARY_FLAT_NO_MARCH;
                    indirectRaygen = RAYGEN_INDIRECT_FLAT_NO_MARCH;
                } else if (cloudVisible) {
                    primaryRaygen = RAYGEN_PRIMARY_NO_MARCH;
                    indirectRaygen = RAYGEN_INDIRECT_NO_MARCH;
                } else if (cloudShadowActive) {
                    primaryRaygen = RAYGEN_PRIMARY_SHADOW_ONLY_NO_MARCH;
                    indirectRaygen = RAYGEN_INDIRECT_SHADOW_ONLY_NO_MARCH;
                } else {
                    primaryRaygen = RAYGEN_PRIMARY_NO_CLOUD_NO_MARCH;
                    indirectRaygen = RAYGEN_INDIRECT_NO_CLOUD_NO_MARCH;
                }
            } else if (flatCloud) {
                // The flat layer has its own records: the deck's march is not compiled into them, so
                // this mode never carries its registers even though the sky pass still runs.
                primaryRaygen = RAYGEN_PRIMARY_FLAT;
                indirectRaygen = RAYGEN_INDIRECT_FLAT;
            } else if (cloudVisible) {
                // Visible clouds select the record whose miss draws the layer, shadow field or not:
                // "shadow only" and "no cloud" both compile the visible layer out of their miss.
                primaryRaygen = RAYGEN_PRIMARY;
                indirectRaygen = RAYGEN_INDIRECT;
            } else if (cloudShadowActive) {
                primaryRaygen = RAYGEN_PRIMARY_SHADOW_ONLY;
                indirectRaygen = RAYGEN_INDIRECT_SHADOW_ONLY;
            } else {
                primaryRaygen = RAYGEN_PRIMARY_NO_CLOUD;
                indirectRaygen = RAYGEN_INDIRECT_NO_CLOUD;
            }

            // Which layer the frame draws is decided above by the mode flag, and which record draws it
            // by this pair of indices; neither is visible in the picture, so the pairing is logged once
            // per change (the RAYGEN_* constants name the records).
            if (cloudMode != loggedCloudMode || primaryRaygen != loggedPrimaryRaygen) {
                CausticaMod.LOGGER.info("RT cloud layer: {} (mode {}), pass-A record {}{}",
                        cloudMode == CausticaConfig.Rt.Volume.CLOUD_FLAT ? "vanilla boxes"
                                : cloudMode == CausticaConfig.Rt.Volume.CLOUD_MARCHED
                                        ? "volumetric deck" : "off",
                        cloudMode, primaryRaygen, flatFast ? " (flat fast tier)" : "");
                loggedCloudMode = cloudMode;
                loggedPrimaryRaygen = primaryRaygen;
            }

            // The fused raygen owns both dispatches' outputs, so it is dispatched instead of them, never
            // alongside. It is kept off a frame whose path loop reads pass A output another pixel owns
            // (temporal reuse reprojects a neighbour's guides, indirect subsampling leaves neighbours
            // untraced); those frames stay on the two-pass order, where the primary dispatch has finished
            // before any of that is read.
            int fusedRaygen = -1;
            if (CausticaConfig.Rt.Composite.MONOLITHIC_TRACE.value()
                    && CausticaConfig.Rt.Lights.INDIRECT_SUBSAMPLE.value() == 0
                    && !CausticaConfig.Rt.Lights.TEMPORAL_REUSE.value()
                    // The fused record traces both passes in one dispatch, so there is no point between them
                    // for the NEE-AT bake to run: the distributions would describe the frame before.
                    && !neeAtDirect(lightAliasesPresent)) {
                if (!leanVolumePath) {
                    // No fused record compiles out itrpFogLayer: a frame without the patchy band's
                    // march keeps fusedRaygen at -1 and runs the two-pass no-march pair so its raygen
                    // sheds the march's registers.
                    if (fogMarchOn) {
                        fusedRaygen = flatFast ? RAYGEN_MONOLITHIC_FLAT_FAST
                                : flatCloud ? RAYGEN_MONOLITHIC_FLAT : RAYGEN_MONOLITHIC;
                    }
                } else if (!probesOn && !risOn) {
                    fusedRaygen = RAYGEN_MONOLITHIC_LEAN_FAST;
                } else if (!probesOn) {
                    fusedRaygen = RAYGEN_MONOLITHIC_LEAN_NO_PROBE;
                } else {
                    fusedRaygen = RAYGEN_MONOLITHIC_LEAN;
                }
            }
            // The half-resolution deck has to be finished before either dispatch reaches a camera miss: the
            // two-pass order reads it in pass B, and the fused record reads it in the one dispatch that
            // covers both. Pass A never reads it — a guide-only trace skips the layer entirely.
            if (cloudHalfRes) {
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "world cloud half trace")) {
                    active.trace(cmd, cloudHalfSize(renderW), cloudHalfSize(renderH), pushConstants,
                            RAYGEN_CLOUD_HALF);
                }
                VulkanCommandEncoder.memoryBarrier(cmd, stack);
            }
            if (fusedRaygen >= 0) {
                // One dispatch writes both image sets, so the clears must land ahead of it rather than
                // between the pair.
                clearReservoir(ctx, cmd, stack);
                clearProbeGrid(ctx, cmd, stack);
                clearSppMap(ctx, cmd, stack);
                clearRtxdiReservoirs(ctx, cmd, stack);
                if (traceStatsThisFrame) {
                    traceStats.recordClear(cmd, stack);
                }
                // Positional marks: the fused dispatch covers both intervals in one launch, so the split
                // between them is not observable and stays with the second interval to keep every other
                // row of the csv aligned.
                RtGpuTiming.mark(cmd, "tracePrimary");
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "world fused trace");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.traceIndirect")) {
                    active.trace(cmd, renderW, renderH, pushConstants, fusedRaygen);
                }
                RtGpuTiming.mark(cmd, "traceIndirect");
            } else {
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "world primary trace");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.tracePrimary")) {
                    active.trace(cmd, renderW, renderH, pushConstants, primaryRaygen);
                }
                RtGpuTiming.mark(cmd, "tracePrimary");
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // continuation/guide writes visible to pass B
                // NEE-AT's bake sits exactly between the two passes: it reprojects the depth and motion the
                // primary pass just wrote, so the indirect pass samples distributions that already describe
                // this frame's pixels. Its six phases each read the whole previous phase's output, hence one
                // barrier more per phase than the usual single-dispatch pass.
                if (neeAtState != 0L) {
                    try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "nee-at bake");
                         RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.neeAtBake")) {
                        neeAtBake.record(cmd, stack, gDepth, gMotion, terrain.lightBufferAddress(),
                                lightTranslationValid ? terrain.lightTranslationAddress() : 0L,
                                terrain.lightTranslationCount(), terrain.lightInvGlobalPowerSum());
                    }
                }
                // The reservoir write only reaches pixels that get a bounce-0 diffuse vertex, so clear this
                // frame's image first: an unwritten texel has to read as "no history" next frame, not as
                // whatever vkAllocateMemory returned, which interpreted as RGBA32F can be NaN or Inf.
                clearReservoir(ctx, cmd, stack);
                clearProbeGrid(ctx, cmd, stack);
                clearSppMap(ctx, cmd, stack);
                clearRtxdiReservoirs(ctx, cmd, stack);
                if (traceStatsThisFrame) {
                    // Fill before the trace: its raygen adds to these counters, and the fill's own barrier
                    // orders the transfer write ahead of those atomics.
                    traceStats.recordClear(cmd, stack);
                }
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "world indirect trace");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.traceIndirect")) {
                    active.trace(cmd, renderW, renderH, pushConstants, indirectRaygen);
                    if (CausticaConfig.Rt.Lights.INDIRECT_SUBSAMPLE.value() > 0) {
                        // The upsample reads every texel the indirect pass just wrote, so the two dispatches
                        // cannot share a stage. It stays inside the same stats stage and GPU-timing interval:
                        // it is the other half of this pass's cost, not a separate budget line.
                        VulkanCommandEncoder.memoryBarrier(cmd, stack);
                        active.trace(cmd, renderW, renderH, pushConstants, RAYGEN_INDIRECT_UPSAMPLE);
                    }
                }
                // RTXDI's direct light is added on top of what the trace wrote: it reads the guides pass A
                // produced and the colour the indirect pass left in outImage, so its dispatch follows that
                // write and shares this pass's GPU-timing interval.
                if (rtxdiEnabled()) {
                    VulkanCommandEncoder.memoryBarrier(cmd, stack);
                    active.trace(cmd, renderW, renderH, pushConstants, rtxdiRaygen);
                    // The spatial pass combines the temporal reservoirs the previous dispatch just wrote,
                    // so the barrier between them is what makes the whole screen visible to it.
                    VulkanCommandEncoder.memoryBarrier(cmd, stack);
                    active.trace(cmd, renderW, renderH, pushConstants, rtxdiSpatialRaygen);
                }
                RtGpuTiming.mark(cmd, "traceIndirect");
            }
            VulkanCommandEncoder.memoryBarrier(cmd, stack); // RT writes visible to DLSS reads
            if (traceStatsThisFrame) {
                // Copy the completed counters into this frame's ring slot; beginFrame latches them once
                // the graphics timeline says this submission finished.
                traceStats.recordReadback(cmd, stack);
            }
            // Where the lens focuses next, metered off the depth the primary pass just wrote for its own
            // blur ceiling. The answer reaches the host through a readback ring a few frames later, which
            // the focal glide is slower than, and it is the traced surface rather than the block shape:
            // entities, particles, water faces and half-blocks are in it.
            if (focusProbe != null && usesFocusMeter() && focusDepthImages.length == 2) {
                try (RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.focusMeter")) {
                    focusProbe.record(cmd, stack, focusDepthImages[focusDepthWrite].view,
                            renderW, renderH, RtDepthOfField.FAR_BLOCKS);
                }
            }
            // Marked whether or not the meter ran: the names above are positional, so a mark that came and
            // went with the setting would relabel every interval after it.
            RtGpuTiming.mark(cmd, "focusMeter");
            // DLSS-RR denoise + upscale. The RT pass wrote noisy color (render res) + guides;
            // RR reads them and writes the display-res denoised result straight into rrOutput.
            if (rrPath && RtDlssRr.INSTANCE.ensureFeature(cmd.address(), renderW, renderH, displayW, displayH)) {
                // One traced frame has no running mean to cap an outlier against, so a lone sub-pixel
                // highlight survives the reconstructor as a sparkle. Clamp it into rrInput first; the raw
                // trace stays intact for the no-RR fallback and the debug views.
                boolean clampReady = rrFireflyClamp != null && rrInput != null
                        && CausticaConfig.Rt.DlssRr.FIREFLY_CLAMP.value();
                if (clampReady) {
                    rrFireflyClamp.setImages(output.view, gNormal.view, gAlbedo.view, gDepth.view, rrInput.view);
                    rrFireflyClamp.dispatch(cmd, renderW, renderH,
                            RtStillDenoisePipeline.MODE_FIREFLY_CLAMP, 1, 0.0f, 0.0f, 0);
                    VulkanCommandEncoder.memoryBarrier(cmd, stack); // clamp writes visible to the RR read
                }
                RtImage rrColor = clampReady ? rrInput : output;
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "DLSS-RR evaluate");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.dlssRr")) {
                    rrDone = RtDlssRr.INSTANCE.evaluate(cmd.address(), rrColor, gDepth, gMotion, gAlbedo,
                            gSpecAlbedo, gNormal, gSpecMotion, gSpecHitDist, rrOutput,
                            renderW, renderH, displayW, displayH,
                            -jitterX, -jitterY, frameViewRotation, frameProjection);
                }
            }

            // When DLSS-RR did not produce the display-res image (disabled or a runtime failure), bring
            // the render-res trace up to display res with a linear blit so the display mapper and
            // downstream debug pass always have a valid display-res scene image. With RR off
            // render == display, so this is a 1:1 copy.
            if (!rrDone) {
                VulkanCommandEncoder.memoryBarrier(cmd, stack);
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "fallback upscale");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.upscale")) {
                    blitUpscale(cmd, stack, output, rrOutput);
                }
            }
            RtGpuTiming.mark(cmd, "dlss");
            VulkanCommandEncoder.memoryBarrier(cmd, stack); // rrOutput visible to the rain pass and the still copy

            // Falling weather is the only thing drawn onto the reconstructed image, and it is drawn
            // here 鈥?after the upscale, before anything reads that image 鈥?so the exposure meter, bloom
            // and the tone curve all treat it as scene light. It is not traced: a drop is a camera-facing
            // quad with no surface for a ray to hit, and at display resolution it lands on exactly the
            // pixels it covers. Which shape hangs on the drop is the biome's call: rain streaks below the
            // snow line, flakes above it.
            boolean fallingWeather = CausticaConfig.Rt.Sky.RAIN_STREAKS.value() && rainPipeline != null
                    && rainLevel > RAIN_MIN_LEVEL && skyLit && skyAccess > 0.2f
                    && precipitatingAtCamera && cameraExposedToSky()
                    && gDepth != null && skyLut != null
                    // A still run averages the live scene into a mean, and a mean of falling drops is a
                    // smear of them: the picture it saves is a long exposure of the light, not of the
                    // overlay. The live view is what the feature is for, so it stays out of the mean.
                    && !RtStillRender.INSTANCE.active();
            if (fallingWeather) {
                rainPipeline.bindViews(gDepth.view, skyLut.skyViewView());
                // How many drops the weather has. The disc is fixed, so a drizzle is a thinner field of
                // the same drops rather than a smaller one; the opacity ramp is separate because the
                // first thousandths of a level would otherwise arrive as the full count at full strength.
                float density = snowAtCamera
                        ? CausticaConfig.Rt.Sky.SNOW_FLAKE_COUNT.value()
                        : CausticaConfig.Rt.Sky.RAIN_STREAK_DENSITY.value();
                int drops = (int) Math.min(RAIN_MAX_DROPS, density * rainLevel);
                // The streak quad's width axis is the camera's own right, flattened into the horizontal
                // plane: a streak leans with the view but its long axis stays vertical, so it reads as
                // falling water rather than as a billboard turning to face the eye. Snow builds its own
                // billboard in the vertex stage and never reads this lane.
                Vector3fc forward = Minecraft.getInstance().gameRenderer.mainCamera().forwardVector();
                float rightX = -forward.z();
                float rightZ = forward.x();
                float rightLength = (float) Math.sqrt(rightX * rightX + rightZ * rightZ);
                if (rightLength < 1.0e-3f) {
                    // Looking straight up or down: there is no horizontal forward to project, and a streak
                    // seen from directly beneath is edge-on anyway. Any horizontal axis will do.
                    rightX = 1f;
                    rightZ = 0f;
                    rightLength = 1f;
                }
                // The drops fall through the same wind the sky page's other dials describe: the azimuth
                // is shared with the fog and cloud drift, and its speed is what leans the streaks and
                // carries the drops sideways by one consistent motion.
                float windSpeed = CausticaConfig.Rt.Sky.RAIN_STREAK_WIND_SPEED.value();
                float windAzimuth = (float) Math.toRadians(CausticaConfig.Rt.Sky.RAIN_STREAK_WIND_ANGLE.value());
                RainPushData rainPush = new RainPushData(pushBuf.deviceAddress,
                        new RainPushData.Float2(displayW, displayH),
                        new RainPushData.Float4(rightX / rightLength, 0f, rightZ / rightLength, 0f),
                        Math.min(1f, rainLevel * 4f),
                        CausticaConfig.Rt.Sky.RAIN_STREAK_LENGTH.value(),
                        snowAtCamera ? CausticaConfig.Rt.Sky.SNOW_FALL_SPEED.value() : RAIN_FALL_SPEED,
                        CausticaConfig.Rt.Sky.RAIN_STREAK_WIDTH.value(),
                        snowAtCamera ? CausticaConfig.Rt.Sky.SNOW_BRIGHTNESS.value()
                                : CausticaConfig.Rt.Sky.RAIN_STREAK_BRIGHTNESS.value(),
                        cloudClock,
                        drops, snowAtCamera ? 1 : 0,
                        CausticaConfig.Rt.Sky.SNOW_FLAKE_SIZE.value(),
                        CausticaConfig.Rt.Sky.SNOW_SWIRL.value(),
                        new RainPushData.Float4((float) (Math.cos(windAzimuth) * windSpeed),
                                (float) (Math.sin(windAzimuth) * windSpeed), 0f, 0f));
                try (RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.rain")) {
                    rainPipeline.draw(cmd, stack, rrOutput, rainPush);
                }
            }
            // Marked whether or not the pass ran: the names above are positional, so a mark that came and
            // went with the weather would relabel every interval after it.
            RtGpuTiming.mark(cmd, "rain");
            VulkanCommandEncoder.memoryBarrier(cmd, stack); // rain writes visible to the still copy and exposure

            // A still run writes the mean into the display chain's source; without one the live image is
            // copied there, because the chain's bindings are fixed at rebuild time. Either way the chain
            // maps stillSource, so exposure, bloom and the tone curve see exactly one scene image 鈥?and
            // while a run is active that image is the mean of the light, not the mean of mapped frames.
            // Only the raw path is unfiltered: DLSS-RR already reconstructs the image it hands over, and
            // its guides are render-res while its output is display-res.
            boolean stillDenoise = !rrPath && gNormal != null && gAlbedo != null && gDepth != null;
            boolean stillSourceWritten = RtStillRender.INSTANCE.previewSource(ctx, cmd, rrOutput, stillSource,
                    stillDenoise ? gNormal.view : 0L, stillDenoise ? gAlbedo.view : 0L,
                    stillDenoise ? gDepth.view : 0L, stillDenoise,
                    camX, camY, camZ, frameViewRotation, frameProjection);
            if (!stillSourceWritten) {
                copyImage(cmd, stack, rrOutput, stillSource);
            }
            // Live reference frame for a motion-blurred accumulated photo: world is not paused yet, so
            // gMotion and prevViewProj still hold real camera/object velocities. Copy guides on this frame
            // and pair them with the exact matrices and deltas that produced them. A failed capture must
            // not leave an older shot's guides marked ready.
            if (RtStillRender.INSTANCE.motionPhotoPending() && !RtStillRender.INSTANCE.active()) {
                photoBlurGuidesReady = false;
                if (photoMotionGuide != null && photoDepthGuide != null
                        && gMotion != null && gDepth != null
                        && photoMotionGuide.width == gMotion.width && photoMotionGuide.height == gMotion.height
                        && photoDepthGuide.width == gDepth.width && photoDepthGuide.height == gDepth.height) {
                    copyImage(cmd, stack, gMotion, photoMotionGuide);
                    copyImage(cmd, stack, gDepth, photoDepthGuide);
                    photoBlurCurViewProj.set(mvCurProjView);
                    photoBlurPrevViewProj.set(mvPushMatrix);
                    photoBlurCamDeltaX = mvCamDeltaX;
                    photoBlurCamDeltaY = mvCamDeltaY;
                    photoBlurCamDeltaZ = mvCamDeltaZ;
                    photoBlurFrameInterval = Math.max(1e-4f, liveFrameIntervalSeconds);
                    photoBlurGuidesReady = true;
                }
            }

            // Auto-exposure meters rrOutput (the post-RR, denoised/converged image), not the raw
            // pre-RR trace: RR has no notion of exposure (DLSS-RR Integration Guide 搂3.7 鈥?ignore
            // exposure/auto-exposure/sharpness entirely for RR), so this is purely our own metering
            // choice, independent of RR's pipeline placement. Metering the noisy pre-RR buffer made
            // the histogram's log-luminance average biased by Monte-Carlo noise (Jensen's inequality
            // on the concave log()), so the computed exposure drifted with SPP; rrOutput is stable
            // regardless of SPP, keeping exposure consistent.
            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "exposure");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.exposure")) {
                exposure.record(ctx, cmd, stack, stillSource, gDepth, gAlbedo);
                exposure.recordStateReadback(cmd, stack);
            }
            RtGpuTiming.mark(cmd, "exposure");
            VulkanCommandEncoder.memoryBarrier(cmd, stack); // exposure image visible to the display mapper

            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "bloom");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.bloom")) {
                RtLookPackage.Bloom bloom = LOOK.bloom();
                // The tent radius is in source texels, so it needs no resolution scaling: the pyramid's
                // reach is set by its level count, and each level's texel already scales with the frame.
                bloomPipeline.dispatch(cmd, bloomLevels,
                        bloom.thresholdSceneLinear(), bloom.softKneeFraction(), bloom.radius());
            }
            RtGpuTiming.mark(cmd, "bloom");

            // Lens flare: the starburst, the aperture halos and the dust, gathered from the exposed image after
            // bloom because the dust is lit by bloom level 0 and because all three are light the display mapper
            // adds before the tone curve. The source reduction is its own dispatch: the gathers need the
            // source's neighbourhood, so folding the box average into them would multiply their cost.
            //
            // Each artifact has its own switch on top of the chain's. The chain runs while at least one is on,
            // because a flare image of zeros costs the same as none; the source field is skipped when neither
            // gather that reads it is on, which leaves the dust's single bloom fetch as the whole cost.
            boolean lensChain = CausticaConfig.Rt.Lens.ENABLED.value();
            boolean lensStarburst = lensChain && CausticaConfig.Rt.Lens.STARBURST_ENABLED.value();
            boolean lensHalo = lensChain && CausticaConfig.Rt.Lens.HALO_ENABLED.value();
            boolean lensDirt = lensChain && CausticaConfig.Rt.Lens.DIRT_ENABLED.value();
            boolean lensEnabled = lensStarburst || lensHalo || lensDirt;
            if (lensEnabled) {
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // exposed image + glow visible to the lens source
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "lens flare");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.lens")) {
                    if (lensStarburst || lensHalo) {
                        lensPipeline.dispatchSource(cmd, lensHotImage, new LensSourcePushData(
                                new LensSourcePushData.Float2(1.0f / Math.max(displayW, 1),
                                        1.0f / Math.max(displayH, 1))));
                        VulkanCommandEncoder.memoryBarrier(cmd, stack); // source field visible to the gathers
                    }
                    lensPipeline.dispatchFlare(cmd, lensFlareImage,
                            lensFlarePushData(lensStarburst, lensHalo, lensDirt));
                }
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // flare image visible to the display mapper
            }
            RtGpuTiming.mark(cmd, "lens");

            // Screen-space god rays: one dispatch that gathers the exposed frame's over-bright sky
            // toward the sun's projected position, writing the light the display mapper adds with the
            // bloom and the flare. It only runs while the sun is up and on or just outside the frame;
            // on any other frame the display mapper receives a zero strength and never reads the image.
            boolean godRaysOn = CausticaConfig.Rt.GodRays.ENABLED.value()
                    && CausticaConfig.Rt.GodRays.STRENGTH.value() > 0f
                    && godRaySunStrength > 0f;
            if (godRaysOn) {
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // exposed frame + guides visible to the gather
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "god rays");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.godRays")) {
                    godRaysPipeline.dispatch(cmd, godRaysImage, new GodRaysPushData(
                            new GodRaysPushData.Float2(godRaySunU, godRaySunV),
                            new GodRaysPushData.Float2(renderW, renderH),
                            godRaySunStrength,
                            CausticaConfig.Rt.GodRays.DENSITY.value(),
                            CausticaConfig.Rt.GodRays.DECAY.value(),
                            CausticaConfig.Rt.GodRays.SAMPLES.value()));
                }
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // rays image visible to the display mapper
            }
            RtGpuTiming.mark(cmd, "godRays");
            float godRayStrength = godRaysOn ? CausticaConfig.Rt.GodRays.STRENGTH.value() : 0f;

            // Shutter motion blur: averages the scene-linear source over the weighted shutter vector
            // before tone mapping and before UI is composited. Still runs and debug views bypass it;
            // when it is skipped the mapper already holds stillSource in its rtImage binding.
            if (shouldMotionBlur() || blurPhotoMeanFrame) {
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // source and guides visible to the blur
                boolean usePhotoGuides = blurPhotoMeanFrame && photoBlurGuidesReady
                        && photoMotionGuide != null && photoDepthGuide != null;
                motionBlurInvCurViewProj.set(usePhotoGuides ? photoBlurCurViewProj : mvCurProjView).invert();
                motionBlurPipeline.setImages(motionBlurVelocity.view,
                        usePhotoGuides ? photoMotionGuide.view : gMotion.view,
                        usePhotoGuides ? photoDepthGuide.view : gDepth.view,
                        motionBlurTile.view, motionBlurImage.view, stillSource.view);
                float camBlurStrength = CausticaConfig.Rt.MotionBlur.CAMERA_STRENGTH.value();
                float objBlurStrength = CausticaConfig.Rt.MotionBlur.OBJECT_STRENGTH.value();
                float maxBlurPixels = CausticaConfig.Rt.MotionBlur.MAX_BLUR.value() * displayH;
                Matrix4f blurPrevMatrix = usePhotoGuides ? photoBlurPrevViewProj : mvPushMatrix;
                float blurDeltaX = usePhotoGuides ? photoBlurCamDeltaX : mvCamDeltaX;
                float blurDeltaY = usePhotoGuides ? photoBlurCamDeltaY : mvCamDeltaY;
                float blurDeltaZ = usePhotoGuides ? photoBlurCamDeltaZ : mvCamDeltaZ;
                if (blurPhotoMeanFrame) {
                    // The mean is already clean (N samples, no world drift) and was traced with the camera
                    // held still at the reference pose. Camera travel measured between two live frames
                    // (mouse look, lens-shake roll settling while the shutter is pressed) is not motion of
                    // this exposure and must not smear it: only the object-relative velocity field blurs,
                    // integrated over the camera's shutter time (never weaker than the screen's setting).
                    camBlurStrength = 0.0f;
                    float shutterFraction = RtStillRender.INSTANCE.photoBlurShutterSeconds()
                            / Math.max(photoBlurFrameInterval, 1e-4f);
                    objBlurStrength = Math.max(objBlurStrength, shutterFraction);
                    float referenceStrength = CausticaConfig.Rt.MotionBlur.OBJECT_STRENGTH.value();
                    float capScale = referenceStrength > 1e-4f ? Math.max(1.0f, shutterFraction / referenceStrength) : 1.0f;
                    maxBlurPixels = Math.min(0.35f * displayH, maxBlurPixels * capScale);
                    CausticaMod.LOGGER.info("Photo mean motion blur: cameraStrength=0, objectStrength={}, shutter={} s, frameInterval={} s",
                            objBlurStrength, RtStillRender.INSTANCE.photoBlurShutterSeconds(), photoBlurFrameInterval);
                } else if (livePhotoSink != null) {
                    // Never weaker than the motion blur on screen, and longer for slower shutters: the
                    // configured strength covers part of one frame interval, while shutter / interval
                    // is the fraction of one frame's displacement a real shutter of T seconds integrates.
                    float shutterFraction = livePhotoShutter / Math.max(liveFrameIntervalSeconds, 1e-4f);
                    camBlurStrength = Math.max(camBlurStrength, shutterFraction);
                    objBlurStrength = Math.max(objBlurStrength, shutterFraction);
                    float referenceStrength = Math.max(CausticaConfig.Rt.MotionBlur.CAMERA_STRENGTH.value(),
                            CausticaConfig.Rt.MotionBlur.OBJECT_STRENGTH.value());
                    float capScale = referenceStrength > 1e-4f ? Math.max(1.0f, shutterFraction / referenceStrength) : 1.0f;
                    maxBlurPixels = Math.min(0.35f * displayH, maxBlurPixels * capScale);
                }
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "motion blur")) {
                    motionBlurPipeline.dispatch(cmd, displayW, displayH, renderW, renderH,
                            camBlurStrength, objBlurStrength, maxBlurPixels,
                            CausticaConfig.Rt.MotionBlur.SAMPLES.value(),
                            motionBlurInvCurViewProj, blurPrevMatrix,
                            blurDeltaX, blurDeltaY, blurDeltaZ);
                }
            }
            RtGpuTiming.mark(cmd, "motionBlur");

            // Glare: runs after motion blur so it gathers from the exact image the display mapper
            // will read, and writes its own composite target before display mapping.
            if (glareActive && glarePipeline != null && glareComposedImage != null) {
                RtImage glareInput = (shouldMotionBlur() || blurPhotoMeanFrame) ? motionBlurImage : stillSource;
                VulkanCommandEncoder.memoryBarrier(cmd, stack); // source + exposure + depth visible to glare
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "glare");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.glare")) {
                    glarePipeline.setImages(glareInput.view, exposure.image().view, gDepth.view,
                            glareLevels, glareScreenImage, glareInput, glareComposedImage);
                    glarePipeline.dispatch(cmd, glareLevels, glareScreenImage, glareComposedImage,
                            glareScreenPushData(), glareCompositePushData());
                }
            }
            RtGpuTiming.mark(cmd, "glare");

            // Rain on the camera. The lens wets at the weather's own rate and dries in three
            // seconds once the rain has left it -- including wherever rain streaks are not drawn at
            // all, so stepping under a roof or through a portal still lets the drops run dry.
            boolean dropletsOn = CausticaConfig.Rt.Sky.SCREEN_DROPLETS.value();
            if (!dropletsOn) {
                // The switch is the player asking for a dry lens, not for a slow dry-out.
                lensWetness = 0f;
                lensDensity = 0f;
            }
            boolean rainingOnLens = dropletsOn && weatherPossible && liquidRainAtCamera
                    && rainLevel > RAIN_MIN_LEVEL && skyLit && skyAccess > 0.2f
                    && cameraExposedToSky();
            float lensTarget = rainingOnLens ? Math.min(1f, rainLevel * 4f) : 0f;
            float lensStep = (float) Math.max(waveClockStep, 0.0);
            if (lensTarget >= lensWetness) {
                lensWetness = Math.min(lensTarget, lensWetness + lensStep / LENS_WETTING_SECONDS);
            } else {
                lensWetness = Math.max(lensTarget, lensWetness - lensStep / LENS_DRYING_SECONDS);
            }
            if (lensWetness <= 0f) {
                lensWetness = 0f;
                lensDensity = 0f;
            }
            if (rainingOnLens) {
                // While it rains, the field follows the weather and keeps falling. Drying freezes
                // both the density and the clock, so no drop is born during the fade: the leftovers
                // only slide on, slowed, until they leave the glass.
                lensDensity = lensTarget;
                lensClockSeconds += Math.max(waveClockStep, 0.0);
                lensDrySeconds = 0.0;
            } else if (lensWetness > 0f) {
                lensDrySeconds += Math.max(waveClockStep, 0.0);
            } else {
                lensDrySeconds = 0.0;
            }
            float dropletStrength = lensDensity;
            float dropletFade = lensWetness;
            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "map RT to display");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.displayMap")) {
                displayPipeline.dispatch(cmd, displayW, displayH, CausticaConfig.Rt.Hdr.enabled(),
                        sdrToneLut.size, CausticaConfig.Rt.Tonemap.GAMMA.value(), loadedHdrLutNits,
                        CausticaConfig.Rt.Tonemap.LOOK_ENABLED.value(), lookLut.size,
                        LOOK.bloom().strength() * CausticaConfig.Rt.Tonemap.BLOOM_STRENGTH.value()
                                / bloomLevels.length,
                        // The flare pass has already applied the per-artifact gains, so this is the fetch gate:
                        // 0 is how a disabled chain keeps the display pass off its unwritten image.
                        lensEnabled ? 1.0f : 0.0f,
                        godRayStrength,
                        CausticaConfig.Rt.Tonemap.ADVANCED_GRADING.value(),
                        CausticaConfig.Rt.Tonemap.AGX_GAIN.value(),
                        CausticaConfig.Rt.Tonemap.AGX_SATURATION.value(),
                        CausticaConfig.Rt.Tonemap.AGX_CONTRAST.value(),
                        CausticaConfig.Rt.Tonemap.AGX_RANGE.value(),
                        // Needs the meter, not just the setting: in manual exposure mode evScene is
                        // never refreshed, so there is no absolute luminance to adapt to.
                        CausticaConfig.Rt.Tonemap.PURKINJE.value() && exposure.isAuto(),
                        CausticaConfig.Rt.Tonemap.PURKINJE_STRENGTH.value(),
                        dropletStrength, (float) (lensClockSeconds % CLOUD_CLOCK_WRAP),
                        dropletFade, (float) lensDrySeconds);
            }
            VulkanCommandEncoder.memoryBarrier(cmd, stack); // compose images visible to the sharpen pass

            // Post-process depth of field, mode 2: defocuses the mapper's compose pair in place before
            // sharpening reads it. The gather runs at half res and the recombine layers its fields back
            // over the pair, so the sharpen pass below keeps reading the compose pair no matter which
            // dof mode is set 鈥?in the other two modes this block is skipped and the pair arrives as
            // the mapper wrote it. The depth it defocuses with is the one this frame's primary pass
            // published (its cur side), and the focus distance is the one this frame's push racked to.
            // Marked unconditionally either way: the marks are positional, and a mark that came and
            // went with the mode would relabel every interval after it.
            if (CausticaConfig.Rt.DepthOfField.MODE.value() == 2) {
                if (dofPostPipeline == null) {
                    dofPostPipeline = RtDofPostPipeline.create(ctx);
                }
                int dofHalfWidth = dofFarImage.width;
                int dofHalfHeight = dofFarImage.height;
                boolean dofHdr = CausticaConfig.Rt.Hdr.enabled();
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "dof post gather");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.dofPost")) {
                    dofPostPipeline.setImages(dofFarImage.view, dofNearImage.view,
                            hdrBindingView(ctx, dofHdrFarImage), hdrBindingView(ctx, dofHdrNearImage),
                            displayComposeImage.view, hdrBindingView(ctx, hdrComposeImage),
                            focusDepthImages[focusDepthWrite].view,
                            displayComposeImage.view, hdrBindingView(ctx, hdrComposeImage));
                    dofPostPipeline.dispatchGather(cmd, dofHalfWidth, dofHalfHeight,
                            new DofPostGatherPushData(
                                    dofHdr ? 1 : 0,
                                    CausticaConfig.Rt.DepthOfField.APERTURE.value(),
                                    depthOfField.focusBlocks(),
                                    RtDepthOfField.tangentPerDisplayPixel(displayH, frameProjection),
                                    CausticaConfig.Rt.DepthOfField.MAX_BLUR_PIXELS.value(),
                                    CausticaConfig.Rt.DepthOfField.BLADES.value(),
                                    (float) Math.toRadians(
                                            CausticaConfig.Rt.DepthOfField.BLADE_ROTATION.value()),
                                    CausticaConfig.Rt.DepthOfField.CAT_EYE.value(),
                                    CausticaConfig.Rt.DepthOfField.SWIRL.value(),
                                    new DofPostGatherPushData.Float2(renderW, renderH),
                                    new DofPostGatherPushData.Float2(dofHalfWidth, dofHalfHeight)));
                    VulkanCommandEncoder.memoryBarrier(cmd, stack); // fields visible to the recombine
                    dofPostPipeline.dispatchRecombine(cmd, displayW, displayH,
                            new DofPostRecombinePushData(
                                    dofHdr ? 1 : 0,
                                    new DofPostRecombinePushData.Float2(dofHalfWidth, dofHalfHeight)));
                }
            }
            RtGpuTiming.mark(cmd, "dofPost");

            // Sharpening closes the display chain: it reads the mapper's compose pair and writes the images
            // every present path already consumes, so the copy below, the HDR present and the FG hudless
            // captures all see the sharpened frame without knowing this pass exists.
            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "display sharpen");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.sharpen")) {
                sharpenPipeline.dispatch(cmd, displayW, displayH,
                        CausticaConfig.Rt.Sharpen.ENABLED.value(), CausticaConfig.Rt.Sharpen.AMOUNT.value(),
                        CausticaConfig.Rt.Hdr.enabled());
            }
            hdrWrittenThisFrame = CausticaConfig.Rt.Hdr.enabled();
            RtGpuTiming.mark(cmd, "display");
            VulkanCommandEncoder.memoryBarrier(cmd, stack); // display output visible to debug composite

            if (debugView != 0 && debugView != DEBUG_VIEW_RTXDI) {
                // Debug content is composited only after the real scene has completed trace, RR/fallback,
                // exposure, and display mapping. It therefore observes the renderer without perturbing
                // exposure history or feeding literal diagnostic colors through ACES. Debug presentation
                // remains SDR for now; a PQ swapchain uses the existing SDR->PQ conversion path.
                // View 14 is not composited here: the RTXDI spatial pass already replaced the scene, and
                // the normal display chain above is what has to present it.
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "debug present");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.debugPresent")) {
                    debugPresentPipeline.dispatch(cmd, displayW, displayH, debugView,
                            CausticaConfig.Rt.Exposure.CENTER_WEIGHT_SIGMA.value(),
                            CausticaConfig.Rt.Exposure.CENTER_WEIGHT_FLOOR.value());
                }
                hdrWrittenThisFrame = false;
            }
            VulkanCommandEncoder.memoryBarrier(cmd, stack);

            // A still run's finishing frame is captured here, after the display chain has mapped the mean:
            // this is the picture the file gets, and the one the copy below puts on screen.
            RtStillRender.INSTANCE.record(ctx, cmd, displayImage);
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
            recordLivePhotoCopy(ctx, cmd, stack);

            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "copy composite to main target");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.copyOutput")) {
                VK10.vkCmdCopyImage(cmd, displayImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                        dstImage, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, displayW, displayH));
            }
            RtGpuTiming.mark(cmd, "copy");
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(rt composite) failed");
        }
        RtGpuTiming.endFrame();
        encoder.execute(cmd); // deferred into the frame's submission 鈥?correct for per-frame work
        // Do not attach a merely reserved token: failed recording may never signal it. Once execute succeeds,
        // every owner in this frame's manifest is protected through the final overlay consumer.
        RtEntities.INSTANCE.markGraphicsUse(frameEntities, graphicsUse);
        terrain.markFoliageSwayUse(ctx, graphicsUse);
        exposure.markStateReadbackUse(graphicsUse);
        if (livePhotoCopyArmed && !livePhotoTokenArmed) {
            livePhotoUse.mark(graphicsUse);
            livePhotoTokenArmed = true;
        }
        if (focusProbe != null) {
            focusProbe.markReadbackUse(graphicsUse);
        }
        if (traceStatsThisFrame) {
            traceStats.markReadbackUse(graphicsUse);
        }
    }

    /**
     * Block-breaking overlay: mirrors vanilla's {@code ClientLevel.destructionProgress()} (populated
     * by network packets, independent of the cancelled {@code LevelRenderer.render()}) into the push's
     * {@code breaking[]} list, so {@code world.rchit} can blend
     * the matching destroy-stage crack texture into a hit terrain block's albedo. Each block's own
     * destroy-stage texture ({@code minecraft:textures/block/destroy_stage_N.png}, resolved via
     * {@link ModelBakery#DESTROY_TYPES}) is a standalone {@code Sampler0} texture, not a block-atlas sprite,
     * so it rides the same bindless entity-texture array as entity textures ({@link RtEntityTextures}).
     */
    private BreakEntry[] breakingEntries(RtTerrain terrain) {
        BreakEntry[] result = new BreakEntry[WorldPushData.BREAKING_CAPACITY];
        int count = 0;
        var level = Minecraft.getInstance().level;
        if (level != null) {
            for (var entry : level.destructionProgress().long2ObjectEntrySet()) {
                if (count >= result.length) {
                    break;
                }
                var progresses = entry.getValue();
                if (progresses == null || progresses.isEmpty()) {
                    continue;
                }
                int stage = Mth.clamp(progresses.last().getProgress(), 0, 9);
                BlockPos pos = BlockPos.of(entry.getLongKey());
                int slot = RtEntityTextures.INSTANCE.slotFor(ModelBakery.DESTROY_TYPES.get(stage));
                result[count++] = new BreakEntry(new Int4(
                        pos.getX() - terrain.blockX,
                        pos.getY() - terrain.blockY,
                        pos.getZ() - terrain.blockZ,
                        slot));
            }
        }
        return count == result.length ? result : java.util.Arrays.copyOf(result, count);
    }

    private record SkyPush(Float4 celestial, Float4 look0, Float4 look1, Float4 look2, Float4 look3,
                           Float4 skyEnvironment, Float4 skyboxState, Float4 dimensionLight,
                           Float4 dimensionAmbient, Float4 dimensionFog, Float4 look4, Float4 look5,
                           Float4 aurora, Float4 rainbow, Float4 sunUv, Float4 moonUv,
                           Float4 endFlashUv) {}

    private record CelestialUv(Float4 sun, Float4 moon) {}

    /**
     * The precipitation the camera's biome can deliver, independent of where the current storm happens
     * to be. {@code NONE} covers both a biome that never precipitates 鈥?a desert or badlands 鈥?and a
     * dimension with no weather at all (the Nether, the End, or any sky-less custom dimension). The
     * answer is a property of the biome and its temperature, so it stays {@code RAIN} through the dry
     * gap between two showers and keeps the ground wet in the place the shower soaked it.
     */
    private Biome.Precipitation cameraPrecipitationType() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.canHaveWeather()) {
            return Biome.Precipitation.NONE;
        }
        return mc.level.getBiome(cameraBlockPos).value()
                .getPrecipitationAt(cameraBlockPos, mc.level.getSeaLevel());
    }

    /**
     * Whether the camera's own block is open to the sky. Vanilla's precipitation test needs both the
     * sky-light level and the MOTION_BLOCKING heightmap: a glass roof passes full sky light but still
     * stands between the rain and the floor, while a room lit only through a window fails the light
     * test on its own. A camera-attached streak field needs this before drawing drops inside a house.
     */
    private boolean cameraExposedToSky() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.canSeeSky(cameraBlockPos)) {
            return false;
        }
        return mc.level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, cameraBlockPos).getY()
                <= cameraBlockPos.getY();
    }

    /** True while the camera is looking far enough down that ground cloud shadows remain relevant. */
    private boolean cameraLooksDown() {
        return Minecraft.getInstance().gameRenderer.mainCamera().forwardVector().y() < -0.20f;
    }

    /**
     * Conservative view-cone test against the cloud slab. The diagonal half-angle from the unjittered
     * projection covers every screen corner; a ray that cannot reach the slab inside the dissipation
     * distance means the visible layer can be compiled out this frame. The test is intentionally
     * conservative: a false positive keeps the full path, a false negative would drop visible clouds.
     */
    private boolean cloudSlabVisible(float fadeDist, float bottom, float top) {
        float m00 = Math.abs(frameProjection.m00());
        float m11 = Math.abs(frameProjection.m11());
        if (m00 <= 1.0e-6f || m11 <= 1.0e-6f) {
            return true; // unknown projection: keep the visible layer
        }
        float halfX = (float) Math.atan(1.0 / m00);
        float halfY = (float) Math.atan(1.0 / m11);
        float halfCone = (float) Math.min(Math.PI / 2.0 - 1.0e-3,
                Math.sqrt(halfX * halfX + halfY * halfY));
        float forwardY = Mth.clamp(
                Minecraft.getInstance().gameRenderer.mainCamera().forwardVector().y(), -1.0f, 1.0f);
        float radial = (float) Math.sqrt(Math.max(0.0f, 1.0f - forwardY * forwardY));
        float cosHalf = (float) Math.cos(halfCone);
        float sinHalf = (float) Math.sin(halfCone);
        float maxY = Mth.clamp(forwardY * cosHalf + radial * sinHalf, -1.0f, 1.0f);
        float minY = Mth.clamp(forwardY * cosHalf - radial * sinHalf, -1.0f, 1.0f);
        float eyeY = (float) camY;
        if (eyeY >= bottom && eyeY <= top) {
            return true;
        }
        if (eyeY < bottom) {
            return maxY > 1.0e-3f && (bottom - eyeY) / maxY < fadeDist;
        }
        return minY < -1.0e-3f && (top - eyeY) / minY < fadeDist;
    }

    /**
     * This frame's sky state: Minecraft's four eased celestial angles, its star brightness, the moon
     * phase, and the look package's sky constants. Nothing else.
     *
     * <p>Every direction, colour, level and atmospheric transmittance is derived in {@code sky.slang}
     * from these values, keeping atmospheric evaluation in one implementation.
     *
     * <p>The angles come from the camera's {@link EnvironmentAttributeProbe} rather than from the tick:
     * in 26.2 they are timeline tracks driven through a cubic-bezier ease, and a datapack can replace the
     * track outright, so the probe is the only source that stays correct for a custom dimension.
     *
     * <p>The sky-view LUT's viewer altitude tracks the camera's real world height above sea level, not
     * the look package's fixed reference altitude: a build-limit mod or a rocket/space mod climbing
     * toward the 100 km shell should see the atmosphere actually thin out. The block-to-km scale is
     * exaggerated 10x (100 blocks = 1 km, not the literal 1000) 鈥?vanilla's build range is under half a
     * real km, which would put the whole playable height range within a rounding error of one LUT texel
     * row; at 100:1 the same climb is a few km, enough to see the horizon and zenith actually shift.
     * Clamped to [0, 99] km so an absurd Y (or one beyond the modelled 100 km shell) degrades to the
     * shell edge instead of an LUT sample outside its baked domain. The shader applies its own lower
     * floor 鈥?see {@code sky.MIN_VIEWER_ALTITUDE_KM}, which is set by what fp32 can resolve at planet
     * radius, not by anything visual 鈥?so zero here is safe and means "at or below sea level".
     */
    /**
     * How dark the world's sky is: 0 from sunrise to sunset, 1 through the middle of the night, ramping
     * across {@link #NIGHT_RAMP} of a day at either end.
     *
     * <p>Derived from the dimension's own clock rather than from an attribute, because the attributes that
     * look like they carry it do not: {@code STAR_BRIGHTNESS} measured 0.24 at midnight instead of 1, and
     * {@code SKY_LIGHT_LEVEL} moves with where the camera stands. A control the player dials in EV has to
     * reach the EV it says, so the ramp is computed here.
     *
     * <p>{@code hasSkyLight} is the dimension gate. The Nether fixes its clock, so without it a Nether
     * session would sit at whatever the frozen time happens to read 鈥?permanently lifted, or never.
     */
    private float nightFactor() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimensionType().hasSkyLight()) {
            return 0.0f;
        }
        // Minecraft's clock: 0 sunrise, 6000 noon, 12000 sunset, 18000 midnight.
        float timeOfDay = (float) (Math.floorMod(mc.level.getDefaultClockTime(), DAY_TICKS) / (double) DAY_TICKS);
        // Distance from midnight, so the two horizon crossings are the same distance and noon is furthest.
        float fromMidnight = Math.abs(timeOfDay - 0.75f);
        float distance = Math.min(fromMidnight, 1.0f - fromMidnight);
        return Math.clamp((0.25f - distance) / NIGHT_RAMP, 0.0f, 1.0f);
    }

    /**
     * The exposure shift this frame's weather asks for, in EV, negative in a storm 鈥?see
     * {@link CausticaConfig.Rt.Sky#stormExposureStops}. It arrives from here rather than from the
     * exposure controller for the same reason the night factor does: the weather is world state, and that
     * class owns the controller.
     */
    private float stormExposureStops() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.canHaveWeather()) {
            return 0.0f;
        }
        float partialTick = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        return CausticaConfig.Rt.Sky.stormExposureStops(mc.level.getRainLevel(partialTick),
                mc.level.getThunderLevel(partialTick));
    }

    private SkyPush skyPush(float dtSeconds) {
        Minecraft mc = Minecraft.getInstance();
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        var probe = mc.gameRenderer.mainCamera().attributeProbe();
        int seaLevel = mc.level != null ? mc.level.getSeaLevel() : 0;
        float viewerAltitudeKm = Math.clamp((float) ((camY - seaLevel) / 100.0), 0.0f, 99.0f);
        float toRadians = (float) (Math.PI / 180.0);
        float sunAngle = probe.getValue(EnvironmentAttributes.SUN_ANGLE, partial) * toRadians;
        float moonAngle = probe.getValue(EnvironmentAttributes.MOON_ANGLE, partial) * toRadians;
        // Stars use Minecraft's own celestial rotation and brightness (the values vanilla's SkyRenderer
        // uses), so the field wheels about the celestial pole tied to world time and fades in and out at
        // dusk/dawn exactly like vanilla's.
        float starAngle = probe.getValue(EnvironmentAttributes.STAR_ANGLE, partial) * toRadians;
        float starBrightness = probe.getValue(EnvironmentAttributes.STAR_BRIGHTNESS, partial);
        float moonPhase = probe.getValue(EnvironmentAttributes.MOON_PHASE, partial).index(); // 0 full .. 4 new
        // Whether this dimension is lit by its sky at all, and what colour that sky carries. The Nether and
        // the End report a zero factor: no sun, no moon, no stars, no atmosphere. Reading it from the probe
        // rather than from a dimension id keeps a datapack-authored dimension correct for free, and a
        // partial value is honoured because the shader blends on it.
        float skyLightFactor = probe.getValue(EnvironmentAttributes.SKY_LIGHT_FACTOR, partial);
        int skyColor = probe.getValue(EnvironmentAttributes.SKY_COLOR, partial);
        Float4 skyEnvironment = new Float4(skyLightFactor,
                (float) srgbToLinear(((skyColor >> 16) & 0xFF) / 255.0),
                (float) srgbToLinear(((skyColor >> 8) & 0xFF) / 255.0),
                (float) srgbToLinear((skyColor & 0xFF) / 255.0));

        // Which sky a sky-light-free dimension renders, and what the End layers on top of it. The Skybox
        // ordinal is the only thing that can tell the Nether from the End 鈥?skyLightFactor is zero in
        // both, and they need opposite skies. The flash state is exactly what vanilla's SkyRenderer
        // consumes (eased intensity plus the two raw angles), gated on the dimension's own
        // hasEndFlashes and the player's lightning-flash option. The three attribute colours are the
        // same ones vanilla's lightmap tints the end flash and its ambient floor with; a datapack
        // dimension's custom values arrive here untouched.
        var dimensionType = mc.level.dimensionType();
        boolean flashEnabled = dimensionType.hasEndFlashes() && !mc.options.hideLightningFlash().get();
        // Explicit mapping rather than ordinal(): the shader's SKYBOX_* constants are the contract, not
        // Mojang's declaration order.
        int skyboxOrdinal = switch (dimensionType.skybox()) {
            case NONE -> 0;
            case OVERWORLD -> 1;
            case END -> 2;
        };
        // Vanilla only constructs and consumes the flash state for an END skybox 鈥?ClientLevel
        // .endFlashState() is null in every other dimension 鈥?so the reads are gated the same way.
        float flashIntensity = 0.0f;
        float flashXAngle = 0.0f;
        float flashYAngle = 0.0f;
        if (skyboxOrdinal == 2 && flashEnabled) {
            EndFlashState endFlash = mc.level.endFlashState();
            if (endFlash != null) {
                flashIntensity = Math.clamp(endFlash.getIntensity(partial), 0.0f, 1.0f);
                flashXAngle = endFlash.getXAngle() * toRadians;
                flashYAngle = endFlash.getYAngle() * toRadians;
            }
        }
        Float4 skyboxState = new Float4(skyboxOrdinal, flashIntensity, flashXAngle, flashYAngle);
        int skyLightColor = probe.getValue(EnvironmentAttributes.SKY_LIGHT_COLOR, partial);
        int ambientLightColor = probe.getValue(EnvironmentAttributes.AMBIENT_LIGHT_COLOR, partial);
        int fogColor = probe.getValue(EnvironmentAttributes.FOG_COLOR, partial);
        Float4 dimensionLight = new Float4(
                (float) srgbToLinear(((skyLightColor >> 16) & 0xFF) / 255.0),
                (float) srgbToLinear(((skyLightColor >> 8) & 0xFF) / 255.0),
                (float) srgbToLinear((skyLightColor & 0xFF) / 255.0),
                dimensionType.ambientLight());
        Float4 dimensionAmbient = new Float4(
                (float) srgbToLinear(((ambientLightColor >> 16) & 0xFF) / 255.0),
                (float) srgbToLinear(((ambientLightColor >> 8) & 0xFF) / 255.0),
                (float) srgbToLinear((ambientLightColor & 0xFF) / 255.0),
                0f);
        Float4 dimensionFog = new Float4(
                (float) srgbToLinear(((fogColor >> 16) & 0xFF) / 255.0),
                (float) srgbToLinear(((fogColor >> 8) & 0xFF) / 255.0),
                (float) srgbToLinear((fogColor & 0xFF) / 255.0),
                0f);

        RtLookPackage.Sky sky = LOOK.sky();
        RtLookPackage.Lighting lighting = LOOK.lighting();
        RtLookPackage.End end = LOOK.end();
        // The aurora is the biome's, not the storm's: cameraPrecipitationType() reports SNOW from the
        // biome's temperature whether or not anything is falling, so a clear snowy night shows the
        // curtains and the storm itself only dims what is drawn (through the sky's weather factor).
        float auroraTarget = CausticaConfig.Rt.Sky.AURORA.value()
                && cameraPrecipitationType() == Biome.Precipitation.SNOW ? 1f : 0f;
        float auroraRate = 1f - (float) Math.exp(-Math.max(dtSeconds, 0f) / AURORA_FADE_SECONDS);
        auroraGain += (auroraTarget - auroraGain) * auroraRate;
        if (Math.abs(auroraTarget - auroraGain) < 1.0e-4f) {
            auroraGain = auroraTarget;
        }
        // The bow is the shower's memory: the ground's soak keeps it up after the rain level has
        // fallen back, the rain that is still falling has to have cleared first (the sun has to reach
        // the drops in front of the viewer), and only a liquid-rain biome can make one. The shader
        // applies the sun's own elevation gate on top of this.
        float rainbow = 0f;
        if (CausticaConfig.Rt.Sky.RAINBOW.value() && mc.level.canHaveWeather() && skyLightFactor > 0f
                && cameraPrecipitationType() == Biome.Precipitation.RAIN) {
            float rainNow = mc.level.getRainLevel(partial);
            float cleared = 1f - smoothStep((rainNow - 0.2f) / 0.5f);
            rainbow = Math.min(1f, Math.clamp(rainSoak, 0f, 1f) * 1.5f) * cleared;
        }
        // The sun's own elevation is what decides whether a bow can exist at all: at sin > 0.67
        // (42 degrees) the whole circle sits below the horizon. Logging the transition with both
        // numbers makes "I cannot see it" answerable from the log.
        float sunElevationSin = (float) (Math.cos(sky.sunNoonSouthTiltDegrees() * toRadians)
                * Math.cos(sunAngle));
        if (rainbow > 0.05f && loggedRainbow <= 0.05f) {
            CausticaMod.LOGGER.info("Rainbow active: strength {}, sun elevation sin {}{}",
                    String.format(java.util.Locale.ROOT, "%.2f", rainbow),
                    String.format(java.util.Locale.ROOT, "%.2f", sunElevationSin),
                    sunElevationSin > 0.67f
                            ? " (above 42 degrees: the bow circle is entirely below the horizon)"
                            : "");
        } else if (rainbow <= 0.05f && loggedRainbow > 0.05f) {
            CausticaMod.LOGGER.info("Rainbow ended");
        }
        loggedRainbow = rainbow;
        CelestialUv uv = celestialUv(moonPhase);
        return new SkyPush(
                new Float4(sunAngle, moonAngle, starAngle, starBrightness),
                new Float4(lighting.sunIlluminanceLux(), lighting.moonIlluminanceLux(),
                        lighting.nightAirglowLuminanceCdM2(), lighting.starLuminanceCdM2()),
                new Float4(sky.sunNoonSouthTiltDegrees() * toRadians,
                        sky.sunAngularRadiusDegrees() * toRadians,
                        sky.moonAngularRadiusDegrees() * toRadians,
                        lighting.moonPhaseFixedFraction()),
                new Float4(sky.sunDiscHalfAngleDegrees() * toRadians,
                        sky.moonDiscHalfAngleDegrees() * toRadians,
                        viewerAltitudeKm, moonPhase),
                new Float4(sky.groundAlbedo(), sky.horizonSoftenDegrees() * toRadians,
                        end.flashAngularRadiusDegrees() * toRadians, end.skyGradientGain()),
                skyEnvironment,
                skyboxState,
                dimensionLight,
                dimensionAmbient,
                dimensionFog,
                new Float4(end.flashIlluminanceLux(), end.flashQuadLuminanceCdM2(),
                        end.ambientIlluminanceLux(), end.skyBoxGain()),
                new Float4(lighting.moonDiscLuminanceCdM2(), lighting.auroraLuminanceCdM2(), 0f, 0f),
                new Float4(auroraGain, 0f, 0f, 0f),
                new Float4(rainbow, 0f, 0f, 0f),
                uv.sun(),
                uv.moon(),
                new Float4(endFlashU0, endFlashV0, endFlashU1, endFlashV1));
    }

    /** The shader's smoothstep for an unclamped argument, used where a host-side curve mirrors one. */
    /**
     * Projected sun position and host gate for the glare chain. Independent of god rays' own switch,
     * so turning god rays off never removes solar starburst, ghosts or lens veil.
     */
    private void updateGlareSun(SkyPush sky) {
        glareSunStrength = 0f;
        RtLookPackage.Sky look = LOOK.sky();
        boolean square = CausticaConfig.Rt.Sky.VANILLA_SUN.value();
        float halfAngleDeg = square ? look.sunDiscHalfAngleDegrees() : look.sunAngularRadiusDegrees();
        glareSunHalfTan = (float) Math.tan(Math.toRadians(halfAngleDeg));
        glareSunSquare = square ? 1 : 0;
        if (!CausticaConfig.Rt.Glare.ENABLED.value()) {
            return;
        }
        if (sky.skyEnvironment().x() <= 0f) {
            return;
        }
        float sunAngle = sky.celestial().x();
        float noonTilt = sky.look1().x();
        float peak = (float) Math.cos(sunAngle);
        float dirX = (float) -Math.sin(sunAngle);
        float dirY = (float) (Math.cos(noonTilt) * peak);
        float dirZ = (float) (Math.sin(noonTilt) * peak);
        godRayProjView.set(frameProjection).mul(frameViewRotation);
        godRaySunClip.set(dirX, dirY, dirZ, 0f);
        godRayProjView.transform(godRaySunClip);
        if (godRaySunClip.w <= 1.0e-6f) {
            return;
        }
        glareSunU = 0.5f + 0.5f * godRaySunClip.x / godRaySunClip.w;
        glareSunV = 0.5f + 0.5f * godRaySunClip.y / godRaySunClip.w;
        float edge = Math.min(Math.min(glareSunU, 1f - glareSunU),
                Math.min(glareSunV, 1f - glareSunV));
        float edgeFade = smoothStep((edge + GLARE_EDGE_MARGIN) / (GLARE_EDGE_MARGIN + GLARE_EDGE_FULL));
        float elevationFade = smoothStep((dirY + GLARE_ELEVATION_FADE) / (2f * GLARE_ELEVATION_FADE));
        glareSunStrength = edgeFade * elevationFade;
    }

    private GlareScreenPushData glareScreenPushData() {
        float master = CausticaConfig.Rt.Glare.STRENGTH.value();
        float screenScale = master * CausticaConfig.Rt.Glare.SCREEN_FLARE.value();
        float tanHalfFovY = 1.0f / Math.max(Math.abs(frameProjection.m11()), 1.0e-4f);
        return new GlareScreenPushData(
                new GlareScreenPushData.Float2(glareSunU, glareSunV),
                glareSunStrength,
                CausticaConfig.Rt.Glare.STARBURST.value() * screenScale,
                CausticaConfig.Rt.Glare.GHOSTS.value() * screenScale,
                CausticaConfig.Rt.Glare.STREAK.value() * screenScale,
                CausticaConfig.Rt.Glare.STAR_LENGTH.value(),
                CausticaConfig.Rt.Glare.BLADES.value(),
                CausticaConfig.Rt.Glare.COATING.value(),
                glareSunSquare,
                glareSunHalfTan,
                (float) Math.toRadians(CausticaConfig.Rt.DepthOfField.BLADE_ROTATION.value()),
                tanHalfFovY);
    }

    private GlareCompositePushData glareCompositePushData() {
        float tanHalfFovY = 1.0f / Math.max(Math.abs(frameProjection.m11()), 1.0e-4f);
        float focalMm = 12.0f / tanHalfFovY; // 24 mm full-frame vertical height -> 12 mm half-height
        float apertureRadiusMeters = CausticaConfig.Rt.DepthOfField.APERTURE.value();
        float fNumber = 2.8f;
        if (CausticaConfig.Rt.DepthOfField.MODE.value() != 0 && apertureRadiusMeters > 1.0e-4f) {
            fNumber = Math.clamp(focalMm / (2.0f * apertureRadiusMeters * 1000.0f), 1.2f, 22.0f);
        }
        RtLookPackage.Sky look = LOOK.sky();
        float halfAngleRad = (float) Math.toRadians(glareSunSquare != 0
                ? look.sunDiscHalfAngleDegrees() : look.sunAngularRadiusDegrees());
        float sunOmega = (float) (2.0 * Math.PI * (1.0 - Math.cos(halfAngleRad)));
        return new GlareCompositePushData(
                new GlareCompositePushData.Float2(glareSunU, glareSunV),
                // Reversed-Z depth decode: z_ndc = m32 / d - m22 -> d = m32 / (z_ndc + m22).
                new GlareCompositePushData.Float2(frameProjection.m22(), frameProjection.m32()),
                glareSunStrength,
                glareSunHalfTan,
                glareSunSquare,
                CausticaConfig.Rt.Glare.BLADES.value(),
                CausticaConfig.Rt.Glare.STRENGTH.value(),
                CausticaConfig.Rt.Glare.BLOOM.value(),
                CausticaConfig.Rt.Glare.BLOOM_SPREAD.value(),
                CausticaConfig.Rt.Glare.SOFT_FOCUS.value(),
                CausticaConfig.Rt.Glare.BLOOM_FOG.value(),
                CausticaConfig.Rt.Glare.VEILING_GLARE.value(),
                CausticaConfig.Rt.Glare.POINT_SPREAD.value(),
                CausticaConfig.Rt.Glare.HALATION.value(),
                CausticaConfig.Rt.Glare.STARBURST.value(),
                CausticaConfig.Rt.Glare.GHOSTS.value(),
                CausticaConfig.Rt.Glare.STREAK.value(),
                CausticaConfig.Rt.Glare.COATING.value(),
                CausticaConfig.Rt.Glare.STAR_LENGTH.value(),
                tanHalfFovY,
                (float) Math.toRadians(CausticaConfig.Rt.DepthOfField.BLADE_ROTATION.value()),
                sunOmega,
                fNumber);
    }

    private static float smoothStep(float t) {
        t = Math.clamp(t, 0.0f, 1.0f);
        return t * t * (3f - 2f * t);
    }

    /**
     * This frame's god rays target: the sun's projected display position and the host visibility gate.
     *
     * <p>The direction is rebuilt from the same two sky lanes the shaders use
     * ({@code celestialDirection}), so the gather aims at exactly the body the sky draws. The gate is
     * zero behind the eye, below the horizon, in a dimension without sky light, and once the target has
     * left the frame by more than {@link #GOD_RAY_EDGE_MARGIN}; between that margin and
     * {@link #GOD_RAY_EDGE_FULL} inside the frame it fades, so the pass cannot pop on at the border.
     */
    private void updateGodRaySun(SkyPush sky) {
        godRaySunStrength = 0f;
        if (!CausticaConfig.Rt.GodRays.ENABLED.value()) {
            return;
        }
        // The same gate the fog and the sky LUT use: no sky light, no sun to scatter.
        if (sky.skyEnvironment().x() <= 0f) {
            return;
        }
        float sunAngle = sky.celestial().x();
        float noonTilt = sky.look1().x();
        float peak = (float) Math.cos(sunAngle);
        float dirX = (float) -Math.sin(sunAngle);
        float dirY = (float) (Math.cos(noonTilt) * peak);
        float dirZ = (float) (Math.sin(noonTilt) * peak);
        // World -> clip for a direction (w = 0); the same product the raygen inverts, so the UV below
        // is in the display image's own convention including the projection's Y flip.
        godRayProjView.set(frameProjection).mul(frameViewRotation);
        godRaySunClip.set(dirX, dirY, dirZ, 0f);
        godRayProjView.transform(godRaySunClip);
        if (godRaySunClip.w <= 1.0e-6f) {
            return; // the sun is behind the eye
        }
        godRaySunU = 0.5f + 0.5f * godRaySunClip.x / godRaySunClip.w;
        godRaySunV = 0.5f + 0.5f * godRaySunClip.y / godRaySunClip.w;
        float edge = Math.min(Math.min(godRaySunU, 1f - godRaySunU),
                Math.min(godRaySunV, 1f - godRaySunV));
        float edgeFade = smoothStep((edge + GOD_RAY_EDGE_MARGIN)
                / (GOD_RAY_EDGE_MARGIN + GOD_RAY_EDGE_FULL));
        float elevationFade = smoothStep(
                (dirY + GOD_RAY_ELEVATION_FADE) / (2f * GOD_RAY_ELEVATION_FADE));
        godRaySunStrength = edgeFade * elevationFade;
    }

    /**
     * Push the celestials-atlas UV rects (u0,v0,u1,v1) for the sun sprite and the current moon-phase
     * sprite, so world.rmiss can sample the real vanilla textures on the discs. Atlas-not-ready (early
     * boot / no resources) leaves full-range UVs and the shader's block-atlas fallback covers it.
     */
    private CelestialUv celestialUv(float moonPhaseIndex) {
        if (celestialUvAtlasHandle == 0L) {
            setCelestialUvAtlas(celestialsAtlasView());
        }
        int phase = Math.clamp((int) moonPhaseIndex, 0, MOON_IDS.length - 1);
        if (phase != celestialUvMoonPhase) {
            refreshCelestialUvCache(phase);
        }
        return new CelestialUv(
                new Float4(sunU0, sunV0, sunU1, sunV1),
                new Float4(moonU0, moonV0, moonU1, moonV1));
    }

    private void setCelestialUvAtlas(long atlasHandle) {
        if (celestialUvAtlasHandle == atlasHandle) {
            return;
        }
        celestialUvAtlasHandle = atlasHandle;
        celestialUvMoonPhase = -1;
        sunU0 = 0f; sunV0 = 0f; sunU1 = 1f; sunV1 = 1f;
        moonU0 = 0f; moonV0 = 0f; moonU1 = 1f; moonV1 = 1f;
        endFlashU0 = 0f; endFlashV0 = 0f; endFlashU1 = 1f; endFlashV1 = 1f;
    }

    private void refreshCelestialUvCache(int moonPhase) {
        sunU0 = 0f; sunV0 = 0f; sunU1 = 1f; sunV1 = 1f;
        moonU0 = 0f; moonV0 = 0f; moonU1 = 1f; moonV1 = 1f;
        endFlashU0 = 0f; endFlashV0 = 0f; endFlashU1 = 1f; endFlashV1 = 1f;
        try {
            if (celestialUvAtlasHandle != 0L) {
                TextureAtlas atlas = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.CELESTIALS);
                TextureAtlasSprite sun = atlas.getSprite(SUN_ID);
                sunU0 = sun.getU0(); sunV0 = sun.getV0(); sunU1 = sun.getU1(); sunV1 = sun.getV1();
                TextureAtlasSprite moon = atlas.getSprite(MOON_IDS[moonPhase]);
                moonU0 = moon.getU0(); moonV0 = moon.getV0(); moonU1 = moon.getU1(); moonV1 = moon.getV1();
                TextureAtlasSprite endFlash = atlas.getSprite(END_FLASH_ID);
                endFlashU0 = endFlash.getU0(); endFlashV0 = endFlash.getV0();
                endFlashU1 = endFlash.getU1(); endFlashV1 = endFlash.getV1();
            }
        } catch (Exception ignored) {
            // celestials atlas not yet loaded 鈥?keep full-range UVs (fallback texture is the block atlas)
        }
        celestialUvMoonPhase = moonPhase;
    }

    private static Float4 linearAcesCgFromSrgb(double r, double g, double b, float w) {
        return linearAcesCgFromBt709(
                srgbToLinear(r), srgbToLinear(g), srgbToLinear(b), w);
    }

    /** OCIO cg-config-v4.0.0 ACES 2.0: Linear Rec.709 (sRGB)/D65 to ACEScg/AP1/D60. */
    private static Float4 linearAcesCgFromBt709(double r, double g, double b, float w) {
        return new Float4(
                (float) (0.61309743 * r + 0.33952314 * g + 0.04737945 * b),
                (float) (0.07019372 * r + 0.91635388 * g + 0.01345240 * b),
                (float) (0.02061559 * r + 0.10956977 * g + 0.86981463 * b),
                w);
    }

    private static double srgbToLinear(double value) {
        return value <= 0.04045 ? value / 12.92
                : Math.pow((value + 0.055) / 1.055, 2.4);
    }

    /**
     * The look-package-relative LMT selected by config, or the packaged name when no override is set.
     * The sanitizer in {@code CausticaConfig.Rt.Tonemap} has already rejected anything with a path
     * separator, so this concatenation cannot leave the package directory.
     */
    private static String lookQualifiedLmtName() {
        String override = CausticaConfig.Rt.Tonemap.LOOK_OVERRIDE.get();
        if (override == null || override.isEmpty()) {
            return LOOK.lmtResource();
        }
        String packaged = LOOK.lmtResource();
        return packaged.substring(0, packaged.lastIndexOf('/') + 1) + override;
    }

    /**
     * Loads an LMT, returning null when an override names something unreadable or contract-violating so
     * the caller keeps the LUT it already has. A mistyped file name should cost a warning and one
     * wrong-looking frame, not the whole renderer 鈥?{@code RtToneLut.loadResource} throws on bad magic,
     * version, size or shaper. The packaged LMT is not caught: that failing is a build problem.
     */
    private static RtToneLut tryLoadLookLut(RtContext ctx, String resource) {
        try {
            return RtToneLut.loadResource(ctx, resource);
        } catch (RuntimeException e) {
            CausticaMod.LOGGER.warn("Cannot use tonemap.look-override '{}': {}; keeping the current LMT",
                    resource, e.getMessage());
            return null;
        }
    }

    public void destroy() {
        // Teardown runs after the device is idle (CLIENT_STOPPING waits), so the TLAS ring's slots are no
        // longer in flight and can be freed immediately.
        tlasRing.destroy();
        if (RtDlssRr.enabled()) {
            RtDlssRr.INSTANCE.destroy();
        }
        livePhotoSink = null;
        livePhotoCopyArmed = false;
        livePhotoTokenArmed = false;
        blurPhotoMeanFrame = false;
        photoBlurGuidesReady = false;
        if (livePhotoBuffer != null) {
            livePhotoBuffer.destroy();
            livePhotoBuffer = null;
        }
        if (displayImage != null) {
            displayImage.destroy();
            displayImage = null;
        }
        if (hdrDisplayImage != null) {
            hdrDisplayImage.destroy();
            hdrDisplayImage = null;
        }
        if (displayComposeImage != null) {
            displayComposeImage.destroy();
            displayComposeImage = null;
        }
        if (hdrComposeImage != null) {
            hdrComposeImage.destroy();
            hdrComposeImage = null;
        }
        if (hdrBindingPlaceholder != null) {
            hdrBindingPlaceholder.destroy();
            hdrBindingPlaceholder = null;
        }
        renderSizeHdrEnabled = false;
        destroyBloomLevels();
        destroyLensImages();
        destroyGodRaysImage();
        destroyGlareImages();
        if (fgHudlessImage != null) {
            fgHudlessImage.destroy();
            fgHudlessImage = null;
        }
        if (fgHdrHudlessImage != null) {
            fgHdrHudlessImage.destroy();
            fgHdrHudlessImage = null;
        }
        RtWorldOverlay.INSTANCE.destroy(); // overlay features/pipelines/scratch live on the same device lifetime
        if (output != null) {
            output.destroy();
            output = null;
        }
        if (continuationQueue != null) {
            continuationQueue.destroy();
            continuationQueue = null;
        }
        if (probeGrid != null) {
            probeGrid.destroy();
            probeGrid = null;
        }
        destroyGuideImages();
        if (focusProbe != null) {
            focusProbe.destroy();
            focusProbe = null;
        }
        if (traceStats != null) {
            traceStats.destroy();
            traceStats = null;
        }
        if (neeAtBake != null) {
            neeAtBake.destroy();
            neeAtBake = null;
        }
        if (sppMap != null) {
            sppMap.destroy();
            sppMap = null;
        }
        exposure.destroy();
        if (displayPipeline != null) {
            displayPipeline.destroy();
            displayPipeline = null;
        }
        RtStillRender.INSTANCE.destroy();
        if (rrFireflyClamp != null) {
            rrFireflyClamp.destroy();
            rrFireflyClamp = null;
        }
        if (sharpenPipeline != null) {
            sharpenPipeline.destroy();
            sharpenPipeline = null;
        }
        if (dofPostPipeline != null) {
            dofPostPipeline.destroy();
            dofPostPipeline = null;
        }
        if (bloomPipeline != null) {
            bloomPipeline.destroy();
            bloomPipeline = null;
        }
        if (lensPipeline != null) {
            lensPipeline.destroy();
            lensPipeline = null;
        }
        if (godRaysPipeline != null) {
            godRaysPipeline.destroy();
            godRaysPipeline = null;
        }
        if (motionBlurPipeline != null) {
            motionBlurPipeline.destroy();
            motionBlurPipeline = null;
        }
        if (rainPipeline != null) {
            rainPipeline.destroy();
            rainPipeline = null;
        }
        if (skyLut != null) {
            skyLut.destroy();
            skyLut = null;
        }
        if (cloudNoise != null) {
            cloudNoise.destroy();
            cloudNoise = null;
        }
        if (debugPresentPipeline != null) {
            debugPresentPipeline.destroy();
            debugPresentPipeline = null;
        }
        if (sdrToneLut != null) {
            sdrToneLut.destroy();
            sdrToneLut = null;
        }
        if (hdrToneLut != null) {
            hdrToneLut.destroy();
            hdrToneLut = null;
        }
        if (lookLut != null) {
            lookLut.destroy();
            lookLut = null;
        }
        loadedLookLutName = null;
        loadedHdrLutNits = -1;
        if (hdrCompositePipeline != null) {
            hdrCompositePipeline.destroy();
            hdrCompositePipeline = null;
        }
        if (hdrUiSampler != 0L) {
            RtContext hdrCtx = RtContext.currentOrNull();
            if (hdrCtx != null) {
                VK10.vkDestroySampler(hdrCtx.vk(), hdrUiSampler, null);
            }
            hdrUiSampler = 0L;
        }
        if (sdrPresentPipeline != null) {
            sdrPresentPipeline.destroy();
            sdrPresentPipeline = null;
        }
        if (sdrPresentImage != null) {
            sdrPresentImage.destroy();
            sdrPresentImage = null;
        }
        for (RtImage img : fgInterp) {
            if (img != null) {
                img.destroy();
            }
        }
        fgInterp = new RtImage[0];
        fgInterpW = -1;
        fgInterpH = -1;
        fgInterpFormat = Integer.MIN_VALUE;
        if (fgInterpPipeline != null) {
            fgInterpPipeline.destroy();
            fgInterpPipeline = null;
        }
        if (fgSelfInterp != null) {
            fgSelfInterp.destroy();
            fgSelfInterp = null;
        }
        if (fgSelfHistory != null) {
            fgSelfHistory.destroy();
            fgSelfHistory = null;
        }
        fgSelfHistoryWritten = false;
        if (worldPipeline != null) {
            worldPipeline.destroy();
            worldPipeline = null;
        }
        bindlessTextureCapacity = 0;
        materialBindingsReady = false;
        materialEpochTraceGate = false;
        RtMaterialRegistry.INSTANCE.destroy();
        if (volumeDebugPlaceholder != null) {
            volumeDebugPlaceholder.destroy();
            volumeDebugPlaceholder = null;
        }
        if (pushRing != null) {
            for (PushSlot slot : pushRing) {
                if (slot != null) {
                    slot.buffer.destroy();
                }
            }
            pushRing = null;
        }
        if (atlasSampler != 0L) {
            RtContext ctx = RtContext.currentOrNull();
            if (ctx != null) {
                VK10.vkDestroySampler(ctx.vk(), atlasSampler, null);
            }
            atlasSampler = 0L;
        }
        if (endSkySampler != 0L) {
            RtContext ctx = RtContext.currentOrNull();
            if (ctx != null) {
                VK10.vkDestroySampler(ctx.vk(), endSkySampler, null);
            }
            endSkySampler = 0L;
        }
    }

    private long atlasSampler(RtContext ctx) {
        if (atlasSampler == 0L) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                        .magFilter(VK10.VK_FILTER_NEAREST).minFilter(VK10.VK_FILTER_NEAREST)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .minLod(0f).maxLod(16f);
                LongBuffer p = stack.mallocLong(1);
                if (VK10.vkCreateSampler(ctx.vk(), sci, null, p) != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateSampler(block atlas) failed");
                }
                atlasSampler = p.get(0);
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, atlasSampler, "block atlas sampler");
            }
        }
        return atlasSampler;
    }

    /**
     * Linear + wrapping sampler for the end-sky cube: vanilla's buildEndSky() tiles end_sky.png 16x16
     * per face and magnifies it heavily, so REPEAT addressing is load-bearing and NEAREST (the atlas
     * sampler) would render it as hard pixels rather than vanilla's soft cloudscape.
     */
    private long endSkySampler(RtContext ctx) {
        if (endSkySampler == 0L) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                        .magFilter(VK10.VK_FILTER_LINEAR).minFilter(VK10.VK_FILTER_LINEAR)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .minLod(0f).maxLod(0.25f);
                LongBuffer p = stack.mallocLong(1);
                if (VK10.vkCreateSampler(ctx.vk(), sci, null, p) != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateSampler(end sky) failed");
                }
                endSkySampler = p.get(0);
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, endSkySampler, "end sky sampler");
            }
        }
        return endSkySampler;
    }

    private static long blockAlbedoAtlasView() {
        GpuTextureView view = Minecraft.getInstance().getTextureManager()
                .getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
        return vkImageView(view);
    }

    private static long vkImageView(GpuTextureView view) {
        if (view instanceof VulkanGpuTextureView vulkanView) {
            return vulkanView.vkImageView();
        }
        throw new IllegalStateException("cannot resolve VkImageView for " + view);
    }

    private static long vkImage(GpuTexture texture) {
        if (texture instanceof VulkanGpuTexture vulkanTexture) {
            return vulkanTexture.vkImage();
        }
        throw new IllegalStateException("cannot resolve VkImage for " + texture);
    }

    private static VkImageCopy.Buffer copyRegion(MemoryStack stack, int width, int height) {
        VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
        region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).extent().set(width, height, 1);
        return region;
    }

    /** Whether the HDR present path (HDR image + combined UI -> PQ swapchain) should replace the vanilla SDR blit. */
    public boolean isHdrPresentActive() {
        return CausticaConfig.Rt.Hdr.enabled()
                && hdrWrittenThisFrame
                && hdrDisplayImage != null;
    }

    /**
     * DLSS-FG: the PQ-encoded HDR backbuffer (view/image), valid only right after {@link #presentHdr} has run
     * this frame (it's the same image {@code presentHdr} just composited UI into and blitted to the
     * swapchain) 鈥?used as the interpolation source for HDR frame generation instead of the SDR main target.
     * Already display-ready PQ, so it's fed to DLSSG directly with no extra encode step. 0 if HDR isn't
     * active this frame.
     */
    public long hdrBackbufferView() {
        return hdrDisplayImage != null ? hdrDisplayImage.view : 0L;
    }

    public long hdrBackbufferImage() {
        return hdrDisplayImage != null ? hdrDisplayImage.image : 0L;
    }

    /**
     * The HDR backbuffer's own extent, which is what frame generation must be told. A swapchain extent can
     * differ from this image by a pixel in either axis, and describing a shorter image as the taller size
     * puts the generated frame on a different vertical scale from the real one 鈥?the two are presented on
     * alternate frames, so that reads as the whole screen vibrating. 0 when the HDR image is absent.
     */
    public int hdrBackbufferWidth() {
        return hdrDisplayImage != null ? hdrDisplayImage.width : 0;
    }

    public int hdrBackbufferHeight() {
        return hdrDisplayImage != null ? hdrDisplayImage.height : 0;
    }

    /**
     * Blit this frame's PQ-encoded HDR image straight into the swapchain image, replacing Minecraft's SDR
     * blit. Replicates {@code VulkanGpuSurface.blitFromTexture}'s barrier + acquire-wait/present-signal
     * sequence with the HDR {@link RtImage} as the (GENERAL-layout) source; an added memory barrier makes the
     * display-compute writes visible to the blit read. The SDR main target is bypassed; the combined UI image
     * is blended over the HDR image here at paper white before the swapchain blit. The magic stage/access
     * values mirror vanilla {@code blitFromTexture} exactly. Y is flipped to match the vanilla swapchain blit.
     */
    public void presentHdr(VulkanCommandEncoder enc, long swapchainImage, int swapW, int swapH, long acquireSem, long presentSem) {
        RtImage src = hdrDisplayImage;
        int copyW = Math.min(swapW, src.width);
        int copyH = Math.min(swapH, src.height);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();

            // DLSS-FG "hudless" capture: hdrDisplayImage right now holds the RT world before the combined
            // UI overlay is blended in. Snapshot it before that composite overwrites it in place, mirroring
            // captureFgHudless's SDR pattern (pre-UI copy) but reusing this frame's already-open command
            // buffer.
            if (RtDlssFg.enabled()) {
                captureFgHdrHudless(cmd, stack, src);
            }

            // Step C.2: composite the combined UI overlay over the HDR world image (in place) at paper white,
            // before the swapchain blit. The overlay is an MC render target kept in GENERAL layout, sampled by
            // the compute pass. A memory barrier first makes the overlay writes + the world HDR writes visible
            // to the compute; the dep1 barrier below (ALL writes -> transfer read) then covers the compute's
            // HDR write for the blit.
            long overlayView = RtUiOverlay.populatedThisFrame() ? RtUiOverlay.overlayColorView() : 0L;
            if (overlayView != 0L) {
                ensureHdrUiResources();
                if (hdrCompositePipeline != null) {
                    VkMemoryBarrier2.Buffer pre = VkMemoryBarrier2.calloc(1, stack).sType$Default();
                    pre.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(2048L).dstAccessMask(98304L);
                    VkDependencyInfo preDep = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(pre);
                    KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, preDep);
                    hdrCompositePipeline.setImages(hdrDisplayImage.view, overlayView, hdrUiSampler);
                    hdrCompositePipeline.dispatch(cmd, src.width, src.height, CausticaConfig.Rt.Hdr.uiNits());
                }
                RtUiOverlay.markConsumed();
            }
            // Swapchain UNDEFINED -> TRANSFER_DST, plus make the HDR compute writes visible to the blit read.
            VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toDst.get(0).srcStageMask(0L).srcAccessMask(0L).dstStageMask(4096L).dstAccessMask(4096L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            srcVis.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(4096L).dstAccessMask(2048L);
            VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

            // Blit HDR (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).srcOffsets(1).set(copyW, copyH, 1); // srcOffsets[0] = (0,0,0) from calloc
            region.get(0).dstOffsets(0).set(0, copyH, 0);
            region.get(0).dstOffsets(1).set(copyW, 0, 1);
            VK10.vkCmdBlitImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR (1000001002).
            VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toPresent.get(0).srcStageMask(4096L).srcAccessMask(4096L).dstStageMask(65536L).dstAccessMask(0L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(1000001002)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem2.get(0).srcStageMask(4096L).srcAccessMask(2048L).dstStageMask(65536L).dstAccessMask(98304L);
            VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);

            if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer(hdr present) failed");
            }
            enc.waitSemaphore(acquireSem, 0L, 65536L);
            enc.execute(cmd);
            enc.signalSemaphore(presentSem, 0L, 4096L);
        }
    }

    /** Lazily create the HDR UI-composite compute pipeline + its nearest/clamp sampler (first HDR present). */
    private void ensureHdrUiResources() {
        if (hdrCompositePipeline != null) {
            return;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null || !ensureUiSampler(ctx)) {
            return;
        }
        hdrCompositePipeline = RtHdrCompositePipeline.create(ctx);
    }

    /** Ensure the shared nearest/clamp sampler used to sample SDR/overlay targets in the present compute. */
    private boolean ensureUiSampler(RtContext ctx) {
        if (hdrUiSampler != 0L) {
            return true;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK10.VK_FILTER_NEAREST).minFilter(VK10.VK_FILTER_NEAREST)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            var p = stack.mallocLong(1);
            if (VK10.vkCreateSampler(ctx.vk(), sci, null, p) != VK10.VK_SUCCESS) {
                return false;
            }
            hdrUiSampler = p.get(0);
        }
        return true;
    }

    /**
     * Whether a non-RT frame (menu, title panorama, loading screen) should be SDR-&gt;PQ converted for
     * present instead of vanilla's raw SDR blit. True when the PQ swapchain is active but this frame did
     * not produce an HDR image ({@link #isHdrPresentActive()} false).
     */
    public boolean isPqSdrPresentActive() {
        // The conversion is needed only while the CURRENT swapchain is PQ and this frame has no HDR
        // image (menus/loading, or the short interval after the toggle changed but before configure()).
        // Once configure recreates a native-SDR swapchain, vanilla's ordinary blit is correct.
        return CausticaConfig.Rt.Hdr.swapchainPqActive()
                && !isHdrPresentActive();
    }

    /**
     * Present a non-RT (menu/loading) frame to the PQ swapchain: convert the SDR main target (sRGB-encoded
     * rgba8, GENERAL layout, already holding the composited panorama + UI) to PQ-encoded at paper white via
     * a compute pass into {@link #sdrPresentImage}, then blit that into the swapchain. Mirrors
     * {@link #presentHdr} barrier-for-barrier; returns false (keep vanilla SDR blit) if resources are
     * unavailable.
     */
    public boolean presentSdrToPq(VulkanCommandEncoder enc, long swapchainImage, int swapW, int swapH,
            long sdrMainView, long acquireSem, long presentSem) {
        if (sdrMainView == 0L || failed) {
            return false;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null || !ensureUiSampler(ctx)) {
            return false;
        }
        if (sdrPresentPipeline == null) {
            sdrPresentPipeline = RtSdrPresentPipeline.create(ctx);
        }
        if (sdrPresentImage == null || sdrPresentImage.width != swapW || sdrPresentImage.height != swapH) {
            if (sdrPresentImage != null) {
                sdrPresentImage.destroy();
            }
            sdrPresentImage = ctx.createStorageImage(swapW, swapH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT SDR->PQ present image " + swapW + "x" + swapH);
        }
        RtImage dst = sdrPresentImage;
        int copyW = Math.min(swapW, dst.width);
        int copyH = Math.min(swapH, dst.height);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();

            // Make the prior GUI/overlay writes to the SDR main target visible to the compute sample.
            VkMemoryBarrier2.Buffer pre = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            pre.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(2048L).dstAccessMask(98304L);
            VkDependencyInfo preDep = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(pre);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, preDep);

            sdrPresentPipeline.setImages(dst.view, sdrMainView, hdrUiSampler);
            sdrPresentPipeline.dispatch(cmd, dst.width, dst.height, CausticaConfig.Rt.Hdr.uiNits());

            // Swapchain UNDEFINED -> TRANSFER_DST, plus make the compute write visible to the blit read.
            VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toDst.get(0).srcStageMask(0L).srcAccessMask(0L).dstStageMask(4096L).dstAccessMask(4096L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            srcVis.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(4096L).dstAccessMask(2048L);
            VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

            // Blit converted PQ image (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).srcOffsets(1).set(copyW, copyH, 1); // srcOffsets[0] = (0,0,0) from calloc
            region.get(0).dstOffsets(0).set(0, copyH, 0);
            region.get(0).dstOffsets(1).set(copyW, 0, 1);
            VK10.vkCmdBlitImage(cmd, dst.image, VK10.VK_IMAGE_LAYOUT_GENERAL, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR (1000001002).
            VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toPresent.get(0).srcStageMask(4096L).srcAccessMask(4096L).dstStageMask(65536L).dstAccessMask(0L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(1000001002)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem2.get(0).srcStageMask(4096L).srcAccessMask(2048L).dstStageMask(65536L).dstAccessMask(98304L);
            VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);

            if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer(sdr present) failed");
            }
            enc.waitSemaphore(acquireSem, 0L, 65536L);
            enc.execute(cmd);
            enc.signalSemaphore(presentSem, 0L, 4096L);
        }
        return true;
    }

    /**
     * Linear-filtered blit of the full render-res image into the full display-res image. Used as the
     * non-RR / fallback upscale so display mapping always sees a display-res RT image; a no-op stretch when
     * the two are the same size (RR disabled -> render == display).
     */
    private static void blitUpscale(VkCommandBuffer cmd, MemoryStack stack, RtImage src, RtImage dst) {
        VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
        region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).srcOffsets(1).set(src.width, src.height, 1); // srcOffsets[0] zeroed by calloc
        region.get(0).dstOffsets(1).set(dst.width, dst.height, 1);
        VK10.vkCmdBlitImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                dst.image, VK10.VK_IMAGE_LAYOUT_GENERAL, region, VK10.VK_FILTER_LINEAR);
    }

    /**
     * Copy the live display-res image into the display chain's source when no still run is active. Both
     * are rgba16f and stay in GENERAL; the frame's usual full barrier on either side orders the trace's
     * write before the copy and the copy before the chain's reads.
     */
    private static void copyImage(VkCommandBuffer cmd, MemoryStack stack, RtImage src, RtImage dst) {
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
        VK10.vkCmdCopyImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                dst.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, dst.width, dst.height));
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
    }

    /**
     * DLSS Frame Generation quality: capture a copy of {@code main} (the main render target) into
     * {@link #fgHudlessImage} for {@link #fgInterpolate} to feed DLSSG as the "hudless" resource. Call from
     * {@code GameRendererMixin} right after {@code GuiRenderer.render()} but BEFORE
     * {@link RtUiOverlay#compositeIfUsed()} 鈥?at that point, when the UI overlay redirect is active, {@code
     * main} still has no combined UI baked in (world overlays, hand/screen effects and GUI went to the
     * overlay target instead). No-op (and {@link #fgInterpolate} passes 0/0/0 for hudless, same as always)
     * unless both FG and the UI overlay redirect are active 鈥?capturing this without the redirect would just
     * copy the ALREADY-composited backbuffer, which is useless as a distinct hudless input.
     */

    public void captureFgHudless(RenderTarget main) {
        if (!RtDlssFg.enabled() || !RtFramePresenter.hudlessInputWanted() || !RtUiOverlay.enabled()
                || main == null || main.getColorTexture() == null) {
            return;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return;
        }
        long srcImage;
        try {
            srcImage = vkImage(main.getColorTexture());
        } catch (IllegalStateException e) {
            return; // not a Vulkan-backed texture (shouldn't happen on this backend)
        }
        if (fgHudlessImage == null || fgHudlessImage.width != main.width || fgHudlessImage.height != main.height) {
            if (fgHudlessImage != null) {
                fgHudlessImage.destroy();
            }
            fgHudlessImage = ctx.createStorageImage(main.width, main.height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    "FG hudless capture " + main.width + "x" + main.height);
        }
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice().createCommandEncoder()).caustica$getBackend();
        VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Make writes into `main` visible to the copy (the combined UI has not touched `main` yet this
            // frame 鈥?it went to the UI overlay target instead).
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
            VK10.vkCmdCopyImage(cmd, srcImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    fgHudlessImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, main.width, main.height));
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fg hudless capture) failed");
        }
        encoder.execute(cmd);
    }

    /**
     * HDR counterpart of {@link #captureFgHudless} 鈥?copies {@code src} (this frame's {@code hdrDisplayImage},
     * before the combined UI overlay is blended in) into {@link #fgHdrHudlessImage} for {@link
     * #fgInterpolate}'s HDR path to feed DLSSG as the "hudless" resource. A plain copy, not a format
     * conversion: both images are
     * already PQ-encoded (the display-ready EOTF-encoded [0,1] signal DLSS-FG's programming guide requires),
     * so no encode step is needed. Called from {@link #presentHdr} using its already-open {@code cmd}/
     * {@code stack}, right before that method's own combined-UI composite dispatch overwrites
     * {@code hdrDisplayImage} in place 鈥?same "capture before the UI gets baked back in" timing as the SDR
     * version, just within a single method instead of split across a mixin hook.
     */
    private void captureFgHdrHudless(VkCommandBuffer cmd, MemoryStack stack, RtImage src) {
        if (!RtFramePresenter.hudlessInputWanted()) {
            return;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return;
        }
        if (fgHdrHudlessImage == null || fgHdrHudlessImage.width != src.width || fgHdrHudlessImage.height != src.height) {
            if (fgHdrHudlessImage != null) {
                fgHdrHudlessImage.destroy();
            }
            fgHdrHudlessImage = ctx.createStorageImage(src.width, src.height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "FG HDR hudless capture (PQ) " + src.width + "x" + src.height);
        }
        // Make composite()'s writes to hdrDisplayImage (an earlier submit this frame) visible to this copy;
        // the copy's write is then made visible to the UI-composite dispatch that follows (and to DLSSG's
        // read, in a later command buffer) by the same idiom.
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
        VK10.vkCmdCopyImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                fgHdrHudlessImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, src.width, src.height));
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
    }

    /**
     * DLSS Frame Generation: record the DLSSG evaluate for generated frame {@code index} of {@code count}
     * (backbuffer = the final frame; HW depth = {@code gDepth}; motion = {@code gMotion}) into Minecraft's
     * command encoder, returning the interpolated output image (backbuffer size) for {@link RtFramePresenter}
     * to blit into a generated swapchain image. On {@code index == 1} it ensures the feature (created in its
     * own synchronous submit), the per-index output images, and the jitter-free reprojection matrices.
     * Returns {@code null} (caller falls back to duplicating the real frame for this one frame, no session
     * impact) when there's simply no captured RT frame to interpolate from right now 鈥?routine and expected
     * on menu/loading/transition frames, since {@link RtFramePresenter#isActive} only gates on being in a
     * world, not on RT having actually produced a frame this tick. A DLSSG feature that cannot be
     * created (unsupported hardware or driver) also returns null: the rendered frame is presented
     * as-is, the backend reports itself unavailable, and a different generator can be selected without
     * a restart. Throws instead for failures that should never happen once RT is actively producing
     * frames (an out-of-range index, the evaluate itself failing) 鈥?the caller treats those as fatal
     * and disables FG for the session, same as any other FG present-record failure. Rotation-only
     * matrices; camera translation is carried by the mvecs (cameraMotionIncluded).
     *
     * <p>{@code hdrBackbuffer} selects the HDR path. Per the DLSS-FG programming guide's HDR section, scRGB is
     * explicitly unsupported as a DLSS-FG input ("not suitable as inputs to DLSS-FG" 鈥?it wants a
     * display-ready, EOTF-encoded [0,1] signal, recommending HDR10/ST.2084) 鈥?since the renderer's whole HDR
     * pipeline is natively PQ-encoded, every image fed to {@code RtDlssFg.evaluate} in HDR mode is already in
     * that format with no extra conversion needed: the backbuffer is the raw {@code backbufferView}/
     * {@code backbufferImage} the caller passed in ({@link #hdrBackbufferView()}, already PQ + UI-composited
     * by {@link #presentHdr}); the hudless resource is {@link #fgHdrHudlessImage} (copied by {@link
     * #presentHdr} <em>before</em> its own UI composite ran, mirroring {@link #captureFgHudless}'s pre-UI
     * timing); and DLSSG's own (also PQ-encoded) output is returned as-is, since the swapchain itself is
     * PQ-native and can blit it directly. The UI resource itself needs no HDR-specific handling 鈥?it's the
     * same combined {@link RtUiOverlay} texture used by both present paths (only the *compositing* math that
     * consumes it differs, done separately by {@code presentHdr}/{@code RtUiOverlay}, not here).
     */
    public RtImage fgInterpolate(VulkanCommandEncoder enc, long backbufferView, long backbufferImage,
            int swapW, int swapH, int index, int count, boolean hdrBackbuffer) {
        if (failed || gDepth == null || gMotion == null || !frameCaptured) {
            return null;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return null;
        }
        final int fmt = hdrBackbuffer ? VK10.VK_FORMAT_R16G16B16A16_SFLOAT : VK10.VK_FORMAT_R8G8B8A8_UNORM;
        if (index == 1) {
            if (!ensureFgFeature(ctx, swapW, swapH, renderW, renderH, fmt)) {
                // A backend that cannot come up on this hardware or driver leaves the rendered frame to
                // be presented as-is; RtDlssFg has already logged the cause once and reports itself
                // unavailable, so the extra-present loop stops on the next frame instead of repeating
                // this, and the present loop stays healthy for everything else the frame does.
                return null;
            }
            ensureFgInterp(ctx, count, swapW, swapH, fmt);
            // clipToPrevClip = prevVP * inverse(curVP); prevClipToClip = curVP * inverse(prevVP). Both from
            // the (rotation-only, camera-relative) MV view-projections, so jitter-free.
            fgMatTmp.set(mvCurProjView).invert();
            fgClipToPrev.set(mvPrevProjView).mul(fgMatTmp);
            fgMatTmp.set(mvPrevProjView).invert();
            fgPrevToClip.set(mvCurProjView).mul(fgMatTmp);
        }
        if (index < 1 || index > fgInterp.length || fgInterp[index - 1] == null) {
            throw new IllegalStateException(
                    "fgInterpolate index " + index + " out of range for fgInterp[" + fgInterp.length + "]");
        }
        RtImage out = fgInterp[index - 1];
        // Only feed hudless/ui when they exist AND match this frame's backbuffer size 鈥?a stale or mismatched
        // size (e.g. mid-resize) is worse than skipping, so fall back to 0/0/0 (DLSSG just does without).
        RtImage hudlessSrc = hdrBackbuffer ? fgHdrHudlessImage : fgHudlessImage;
        boolean hudlessReady = hudlessSrc != null && hudlessSrc.width == swapW && hudlessSrc.height == swapH;
        long hudlessView = hudlessReady ? hudlessSrc.view : 0L;
        long hudlessImg = hudlessReady ? hudlessSrc.image : 0L;
        int hudlessFmt = hdrBackbuffer ? VK10.VK_FORMAT_R16G16B16A16_SFLOAT : VK10.VK_FORMAT_R8G8B8A8_UNORM;
        boolean uiReady = RtUiOverlay.overlayWidth() == swapW && RtUiOverlay.overlayHeight() == swapH
                && RtUiOverlay.overlayColorView() != 0L && RtUiOverlay.overlayColorImage() != 0L;
        long uiView = uiReady ? RtUiOverlay.overlayColorView() : 0L;
        long uiImg = uiReady ? RtUiOverlay.overlayColorImage() : 0L;

        VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();
        boolean ok = RtDlssFg.INSTANCE.evaluate(cmd.address(),
                backbufferView, backbufferImage, fmt,
                gDepth.view, gDepth.image, VK10.VK_FORMAT_R32_SFLOAT,
                gMotion.view, gMotion.image, VK10.VK_FORMAT_R16G16_SFLOAT,
                hudlessView, hudlessImg, hudlessReady ? hudlessFmt : 0,
                uiView, uiImg, uiReady ? VK10.VK_FORMAT_R8G8B8A8_UNORM : 0,
                out.view, out.image, fmt,
                swapW, swapH, renderW, renderH, count, index, 1.0f, 1.0f,
                true /* depthInverted (reversed-Z) */, hdrBackbuffer /* colorBuffersHDR */,
                true /* cameraMotionIncluded (in mvecs) */, fgReset,
                fgClipToPrev, fgPrevToClip);
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fg interpolate) failed");
        }
        fgReset = false;
        if (!ok) {
            throw new IllegalStateException("ngxshim_evaluate_dlssg failed (RtDlssFg.evaluate returned false)");
        }
        enc.execute(cmd);
        return out;
    }

    /**
     * Generate the next frame with AMD FidelityFX. Returns {@code null} when this frame has no
     * traced guides, when the context could not come up, or when the dispatch failed; the caller
     * then duplicates the rendered frame instead.
     *
     * <p>Only image handles cross the shim boundary. ffx-api builds its own image views from the
     * {@code VkImage} and the format, so unlike the DLSS path no view handle is needed here, and
     * every buffer it reads has to be in {@code VK_IMAGE_LAYOUT_GENERAL} - which is what
     * {@link RtContext#createStorageImage} produces.
     *
     * <p>{@code srcW}/{@code srcH} are the extent of {@code backbufferImage} itself and are what the backend
     * is told to treat as the display size. The swapchain extent is not usable for that: the window system
     * can make it a pixel different from the render target (a 2560x1441 swapchain over a 2560x1440 target),
     * and describing a 1440-row image as 1441 rows puts the generated frame on a slightly different
     * vertical scale from the real one. The two are then presented on alternate frames, which reads as the
     * whole screen, user interface included, vibrating up and down.
     */
    public RtImage fgInterpolateFsr(VulkanCommandEncoder enc, long backbufferImage,
            int srcW, int srcH, boolean hdrBackbuffer) {
        if (failed || gDepth == null || gMotion == null || !frameCaptured) {
            return fgFsrSkip(FG_FSR_SKIP_GUIDES,
                    () -> "no traced guides yet (depth=" + (gDepth != null) + " motion=" + (gMotion != null)
                            + " cameraCaptured=" + frameCaptured + ")");
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return fgFsrSkip(FG_FSR_SKIP_NO_CONTEXT, () -> "no RT context");
        }
        final int fmt = hdrBackbuffer ? VK10.VK_FORMAT_R16G16B16A16_SFLOAT : VK10.VK_FORMAT_R8G8B8A8_UNORM;
        if (!RtFsrFg.INSTANCE.ensureContext(srcW, srcH, renderW, renderH, fmt)) {
            // A refused ensureContext is either a context that could not be built (already reported once at
            // creation) or the debounce that holds a rebuild until a window drag settles. Only the first is
            // worth a warning; the second is routine and resolves on its own.
            return RtFsrFg.INSTANCE.isReady()
                    ? fgFsrSkip(FG_FSR_SKIP_SETTLING,
                            () -> "context rebuild is waiting for the resize to settle at " + srcW + "x" + srcH)
                    : fgFsrSkip(FG_FSR_SKIP_NO_CONTEXT, () -> "FidelityFX context could not be brought up");
        }
        // The output is allocated at the colour input's extent too, so the backend writes one image whose
        // geometry matches its input; the extra present stretches it to the swapchain the same way
        // Minecraft's own blit stretches the render target.
        ensureFgInterp(ctx, 1, srcW, srcH, fmt);
        RtImage out = fgInterp[0];
        // A hudless target that is missing or the wrong size is worse than none: pass 0 and FSR
        // separates screen-fixed content by itself.
        RtImage hudlessSrc = hdrBackbuffer ? fgHdrHudlessImage : fgHudlessImage;
        // The HUD-less copy is sized by the main render target, and a pixel of disagreement between the two
        // is a resize in progress rather than a reason to drop the input. Without it FSR interpolates the
        // presented image - smearing the UI into the world motion and putting a static HUD into the
        // optical-flow input - so only a real mismatch is worth giving up over; the buffer is described by
        // its own size either way, so nothing is read out of bounds.
        boolean hudlessReady = hudlessSrc != null
                && Math.abs(hudlessSrc.width - srcW) <= 2
                && Math.abs(hudlessSrc.height - srcH) <= 2;
        if (!hudlessReady && fgHudlessMismatch != srcW * 100000 + srcH) {
            fgHudlessMismatch = srcW * 100000 + srcH;
            CausticaMod.LOGGER.warn("FSR-FG has no usable HUD-less source: color input {}x{}, captured hudless {} "
                            + "(the presented image becomes the interpolation source, so the UI is interpolated too)",
                    srcW, srcH, hudlessSrc == null ? "was never captured"
                            : hudlessSrc.width + "x" + hudlessSrc.height);
        }

        VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();
        boolean ok = RtFsrFg.INSTANCE.frame(cmd.address(),
                backbufferImage, fmt,
                hudlessReady ? hudlessSrc.image : 0L,
                hudlessReady ? (hdrBackbuffer ? VK10.VK_FORMAT_R16G16B16A16_SFLOAT
                        : VK10.VK_FORMAT_R8G8B8A8_UNORM) : 0,
                hudlessReady ? hudlessSrc.width : 0,
                hudlessReady ? hudlessSrc.height : 0,
                out.image, fmt,
                gDepth.image, VK10.VK_FORMAT_R32_SFLOAT,
                gMotion.image, VK10.VK_FORMAT_R16G16_SFLOAT,
                fgReset);
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fsr interpolate) failed");
        }
        fgReset = false;
        if (!ok) {
            return fgFsrSkip(FG_FSR_SKIP_DISPATCH_FAILED,
                    () -> "ffxshim_frame returned non-OK at " + srcW + "x" + srcH);
        }
        enc.execute(cmd);
        return out;
    }

    /**
     * Record that this call produced no generated frame, and hand the caller the {@code null} that means
     * "duplicate the rendered frame instead". Causes that mean frame generation was asked for and could not
     * deliver are reported at most once per {@link #FG_FSR_SKIP_RELOG_NS} while they persist; the two routine
     * ones (no traced guides yet, a resize still settling) are counted without a line, because they resolve
     * themselves and would otherwise fill the log at every menu frame and every window drag. {@code detail}
     * is a supplier so nothing is built on the frames that are not logged.
     */
    private RtImage fgFsrSkip(int reason, Supplier<String> detail) {
        fgFsrSkipStreak++;
        boolean reportable = reason == FG_FSR_SKIP_NO_CONTEXT || reason == FG_FSR_SKIP_DISPATCH_FAILED;
        long now = System.nanoTime();
        if (reportable && (reason != fgFsrSkipReason || now - fgFsrSkipLoggedNs >= FG_FSR_SKIP_RELOG_NS)) {
            fgFsrSkipReason = reason;
            fgFsrSkipLoggedNs = now;
            CausticaMod.LOGGER.warn("FSR-FG produced no generated frame ({} consecutive calls): {}",
                    fgFsrSkipStreak, detail.get());
        }
        return null;
    }

    /**
     * Generate the frame halfway between the previous and current displayed frames from the ray-traced
     * motion guide, for {@link RtFramePresenter} to present as its generated frame. Returns {@code null} 鈥?     * the caller then duplicates the real frame 鈥?when this frame has no traced motion guide, when the HDR
     * backbuffer is in use, or on the first frame after the history is allocated or resized. The history
     * copy is recorded on every call regardless, so a frame that cannot be interpolated still feeds the next
     * one that can.
     */
    public RtImage fgInterpolateSelf(VulkanCommandEncoder enc, long backbufferView, long backbufferImage,
            int swapW, int swapH, boolean hdrBackbuffer) {
        if (failed || hdrBackbuffer || gMotion == null || !frameCaptured) {
            return null;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return null;
        }
        if (!ensureFgSelfImages(ctx, swapW, swapH)) {
            return null;
        }
        boolean hasHistory = fgSelfHistoryWritten;
        VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
            if (hasHistory) {
                fgInterpPipeline.setImages(fgSelfInterp.view, backbufferView, fgSelfHistory.view, gMotion.view);
                fgInterpPipeline.dispatch(cmd, swapW, swapH, CausticaConfig.Rt.Fg.DEBUG_VIEW.value());
            }
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
            VK10.vkCmdCopyImage(cmd, backbufferImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    fgSelfHistory.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, swapW, swapH));
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fg self interpolate) failed");
        }
        enc.execute(cmd);
        fgSelfHistoryWritten = true;
        return hasHistory ? fgSelfInterp : null;
    }

    /**
     * Create the interpolated output and the history image at backbuffer size, and report whether they are
     * usable. A fresh pair is not: it has no previous frame in it yet. Resizing discards the history, and
     * the pipeline is rebuilt with the images because its descriptor set refers to them.
     */
    private boolean ensureFgSelfImages(RtContext ctx, int w, int h) {
        final int fmt = VK10.VK_FORMAT_R8G8B8A8_UNORM;
        if (fgSelfInterp != null && fgSelfHistory != null && fgInterpPipeline != null
                && fgSelfInterp.width == w && fgSelfInterp.height == h) {
            return true;
        }
        // Both images may still be read by an interpolation queued for the frame being replaced.
        ctx.waitIdle();
        if (fgInterpPipeline != null) {
            fgInterpPipeline.destroy();
            fgInterpPipeline = null;
        }
        if (fgSelfInterp != null) {
            fgSelfInterp.destroy();
        }
        if (fgSelfHistory != null) {
            fgSelfHistory.destroy();
        }
        fgSelfInterp = ctx.createStorageImage(w, h, fmt, "FG self interp " + w + "x" + h);
        fgSelfHistory = ctx.createStorageImage(w, h, fmt, "FG history " + w + "x" + h);
        fgInterpPipeline = RtFgInterpPipeline.create(ctx);
        fgSelfHistoryWritten = false;
        return false;
    }

    private boolean ensureFgFeature(RtContext ctx, int w, int h, int rw, int rh, int fmt) {
        if (RtDlssFg.INSTANCE.featureReadyFor(w, h, rw, rh, fmt)) {
            return true;
        }
        // Create the feature in its own submit + wait (not folded into MC's frame submit).
        ctx.submitSync(c -> RtDlssFg.INSTANCE.ensureFeature(c.address(), w, h, rw, rh, fmt));
        fgReset = true; // fresh feature has no temporal history
        return RtDlssFg.INSTANCE.featureReadyFor(w, h, rw, rh, fmt);
    }

    private void ensureFgInterp(RtContext ctx, int count, int w, int h, int fmt) {
        if (fgInterp.length == count && fgInterpW == w && fgInterpH == h && fgInterpFormat == fmt
                && (count == 0 || fgInterp[0] != null)) {
            return;
        }
        for (RtImage img : fgInterp) {
            if (img != null) {
                img.destroy();
            }
        }
        fgInterp = new RtImage[count];
        for (int i = 0; i < count; i++) {
            fgInterp[i] = ctx.createStorageImage(w, h, fmt, "FG interp " + i + " " + w + "x" + h);
        }
        fgInterpW = w;
        fgInterpH = h;
        fgInterpFormat = fmt;
    }
}
