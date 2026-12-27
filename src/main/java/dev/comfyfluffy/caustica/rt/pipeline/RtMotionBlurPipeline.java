package dev.comfyfluffy.caustica.rt.pipeline;

import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.gen.MotionBlurPushData;
import dev.comfyfluffy.caustica.rt.pipeline.RtComputePipelineSupport.SingleSet;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static dev.comfyfluffy.caustica.rt.RtContext.check;
import static dev.comfyfluffy.caustica.rt.pipeline.RtBindings.*;

/**
 * Shutter-interval motion blur in scene-linear HDR, ahead of the display mapper and of the UI overlay.
 *
 * <p>Three dispatches run in sequence, each reading the previous one's completed writes:
 * <ol>
 *   <li>weighted velocity at display resolution: separates camera from object motion out of the guide
 *       motion vector using the frame's previous view-projection and inverse current view-projection,
 *       scales each by its strength dial and caps the combined vector at the blur-length ceiling;</li>
 *   <li>tile-max reduction over 16x16 display-pixel tiles, so the gather also marches along the motion
 *       of a fast object entering from just outside a background pixel's own velocity;</li>
 *   <li>depth-aware gather along the shutter line into a display-resolution linear colour image, which
 *       the display mapper then reads in place of its usual source so SDR and PQ HDR both carry the blur.</li>
 * </ol>
 *
 * <p>All images are allocated and bound by the caller at output-rebuild cadence; toggling the setting
 * changes only whether {@link #dispatch} is called and which view the display mapper reads.
 */
public final class RtMotionBlurPipeline {
    private static final String SHADER_DIR = "/bettercaustica/shaders/pipelines/motion_blur/";
    /** Tile edge in display pixels; matches the coarse grid size the caller allocates. */
    public static final int TILE_SIZE = 16;

    private final RtContext ctx;
    private final SingleSet velocityPipeline;
    private final SingleSet tilePipeline;
    private final SingleSet gatherPipeline;
    private final long sampler;
    private long boundVelocityOutView;
    private long boundMotionView;
    private long boundDepthView;
    private long boundTileOutView;
    private long boundGatherOutView;
    private long boundSceneView;
    private boolean destroyed;

    private RtMotionBlurPipeline(RtContext ctx, SingleSet velocityPipeline, SingleSet tilePipeline,
                                 SingleSet gatherPipeline, long sampler) {
        this.ctx = ctx;
        this.velocityPipeline = velocityPipeline;
        this.tilePipeline = tilePipeline;
        this.gatherPipeline = gatherPipeline;
        this.sampler = sampler;
    }

    public static RtMotionBlurPipeline create(RtContext ctx) {
        SingleSet velocity = createVelocityPipeline(ctx);
        SingleSet tile = createTilePipeline(ctx);
        SingleSet gather = createGatherPipeline(ctx);
        long sampler = createSampler(ctx);
        return new RtMotionBlurPipeline(ctx, velocity, tile, gather, sampler);
    }

    private static SingleSet createVelocityPipeline(RtContext ctx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(MOTION_BLUR_VELOCITY_BINDING_COUNT, stack);
            storageBinding(bindings, MOTION_BLUR_VELOCITY_OUTPUT);
            storageBinding(bindings, MOTION_BLUR_VELOCITY_MOTION);
            storageBinding(bindings, MOTION_BLUR_VELOCITY_DEPTH);
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(1, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(3);
            return RtComputePipelineSupport.createSingleSetPipeline(ctx, stack, "motion blur velocity",
                    bindings, poolSizes, MotionBlurPushData.BYTE_SIZE,
                    SHADER_DIR + "velocity.comp.spv");
        }
    }

    private static SingleSet createTilePipeline(RtContext ctx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(MOTION_BLUR_TILE_BINDING_COUNT, stack);
            storageBinding(bindings, MOTION_BLUR_TILE_OUTPUT);
            storageBinding(bindings, MOTION_BLUR_TILE_VELOCITY);
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(1, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(2);
            return RtComputePipelineSupport.createSingleSetPipeline(ctx, stack, "motion blur tile max",
                    bindings, poolSizes, MotionBlurPushData.BYTE_SIZE,
                    SHADER_DIR + "tile_max.comp.spv");
        }
    }

    private static SingleSet createGatherPipeline(RtContext ctx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(MOTION_BLUR_GATHER_BINDING_COUNT, stack);
            storageBinding(bindings, MOTION_BLUR_GATHER_OUTPUT);
            bindings.get(MOTION_BLUR_GATHER_SOURCE).binding(MOTION_BLUR_GATHER_SOURCE)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            storageBinding(bindings, MOTION_BLUR_GATHER_VELOCITY);
            storageBinding(bindings, MOTION_BLUR_GATHER_TILE_VELOCITY);
            storageBinding(bindings, MOTION_BLUR_GATHER_DEPTH);
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(4);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1);
            return RtComputePipelineSupport.createSingleSetPipeline(ctx, stack, "motion blur gather",
                    bindings, poolSizes, MotionBlurPushData.BYTE_SIZE,
                    SHADER_DIR + "gather.comp.spv");
        }
    }

    private static void storageBinding(VkDescriptorSetLayoutBinding.Buffer bindings, int index) {
        bindings.get(index).binding(index).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
    }

    private static long createSampler(RtContext ctx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer handle = stack.mallocLong(1);
            VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK10.VK_FILTER_LINEAR)
                    .minFilter(VK10.VK_FILTER_LINEAR)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .minLod(0.0f)
                    .maxLod(0.0f);
            check(VK10.vkCreateSampler(ctx.vk(), samplerInfo, null, handle),
                    "vkCreateSampler(motion blur)");
            long sampler = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, sampler, "motion blur sampler");
            return sampler;
        }
    }

    /**
     * Points all three stages at this frame's images (all in GENERAL layout). Descriptors are rewritten
     * only when a view handle changes, i.e. on output resize/recreation.
     */
    public void setImages(long velocityOutView, long motionView, long depthView, long tileOutView,
                          long gatherOutView, long sceneView) {
        if (boundVelocityOutView == velocityOutView && boundMotionView == motionView
                && boundDepthView == depthView && boundTileOutView == tileOutView
                && boundGatherOutView == gatherOutView && boundSceneView == sceneView) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Velocity stage: 3 storage images.
            VkDescriptorImageInfo.Buffer velocityInfos = VkDescriptorImageInfo.calloc(3, stack);
            VkWriteDescriptorSet.Buffer velocityWrites =
                    VkWriteDescriptorSet.calloc(MOTION_BLUR_VELOCITY_BINDING_COUNT, stack);
            long[] velocityViews = { velocityOutView, motionView, depthView };
            for (int i = 0; i < velocityViews.length; i++) {
                putImage(velocityInfos, i, velocityViews[i], 0L);
                putWrite(velocityWrites, i, velocityPipeline.descriptorSet(), i,
                        VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, velocityInfos, i);
            }
            VK10.vkUpdateDescriptorSets(ctx.vk(), velocityWrites, null);

            // Tile-max stage: 2 storage images.
            VkDescriptorImageInfo.Buffer tileInfos = VkDescriptorImageInfo.calloc(2, stack);
            VkWriteDescriptorSet.Buffer tileWrites =
                    VkWriteDescriptorSet.calloc(MOTION_BLUR_TILE_BINDING_COUNT, stack);
            putImage(tileInfos, 0, tileOutView, 0L);
            putImage(tileInfos, 1, velocityOutView, 0L);
            putWrite(tileWrites, 0, tilePipeline.descriptorSet(), MOTION_BLUR_TILE_OUTPUT,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, tileInfos, 0);
            putWrite(tileWrites, 1, tilePipeline.descriptorSet(), MOTION_BLUR_TILE_VELOCITY,
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, tileInfos, 1);
            VK10.vkUpdateDescriptorSets(ctx.vk(), tileWrites, null);

            // Gather stage: output + 3 storage inputs + 1 combined scene sampler.
            VkDescriptorImageInfo.Buffer gatherInfos = VkDescriptorImageInfo.calloc(5, stack);
            VkWriteDescriptorSet.Buffer gatherWrites =
                    VkWriteDescriptorSet.calloc(MOTION_BLUR_GATHER_BINDING_COUNT, stack);
            putImage(gatherInfos, 0, gatherOutView, 0L);
            putImage(gatherInfos, 1, sceneView, sampler);
            putImage(gatherInfos, 2, velocityOutView, 0L);
            putImage(gatherInfos, 3, tileOutView, 0L);
            putImage(gatherInfos, 4, depthView, 0L);
            putWrite(gatherWrites, MOTION_BLUR_GATHER_OUTPUT, gatherPipeline.descriptorSet(),
                    MOTION_BLUR_GATHER_OUTPUT, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, gatherInfos, 0);
            putWrite(gatherWrites, MOTION_BLUR_GATHER_SOURCE, gatherPipeline.descriptorSet(),
                    MOTION_BLUR_GATHER_SOURCE, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, gatherInfos, 1);
            putWrite(gatherWrites, MOTION_BLUR_GATHER_VELOCITY, gatherPipeline.descriptorSet(),
                    MOTION_BLUR_GATHER_VELOCITY, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, gatherInfos, 2);
            putWrite(gatherWrites, MOTION_BLUR_GATHER_TILE_VELOCITY, gatherPipeline.descriptorSet(),
                    MOTION_BLUR_GATHER_TILE_VELOCITY, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, gatherInfos, 3);
            putWrite(gatherWrites, MOTION_BLUR_GATHER_DEPTH, gatherPipeline.descriptorSet(),
                    MOTION_BLUR_GATHER_DEPTH, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, gatherInfos, 4);
            VK10.vkUpdateDescriptorSets(ctx.vk(), gatherWrites, null);
        }
        boundVelocityOutView = velocityOutView;
        boundMotionView = motionView;
        boundDepthView = depthView;
        boundTileOutView = tileOutView;
        boundGatherOutView = gatherOutView;
        boundSceneView = sceneView;
    }

    private static void putImage(VkDescriptorImageInfo.Buffer infos, int index, long view, long samplerHandle) {
        VkDescriptorImageInfo info = infos.get(index);
        info.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).imageView(view);
        if (samplerHandle != 0L) {
            info.sampler(samplerHandle);
        }
    }

    private static void putWrite(VkWriteDescriptorSet.Buffer writes, int index, long set, int binding,
                                 int type, VkDescriptorImageInfo.Buffer infos, int infoIndex) {
        writes.get(index).sType$Default().dstSet(set).dstBinding(binding)
                .descriptorCount(1).descriptorType(type)
                .pImageInfo(VkDescriptorImageInfo.create(infos.address(infoIndex), 1));
    }

    /**
     * Records the velocity, tile-max and gather dispatches separated by compute memory barriers, and a
     * closing barrier so the display mapper can sample the blurred image. Does not push debug labels of
     * its own around the barriers; the caller wraps the whole pass in a scope.
     */
    public void dispatch(VkCommandBuffer cmd, int displayW, int displayH, int renderW, int renderH,
                         float cameraStrength, float objectStrength, float maxBlurPixels, int samples,
                         Matrix4fc invCurViewProj, Matrix4fc prevViewProj,
                         float camDeltaX, float camDeltaY, float camDeltaZ) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "motion blur passes")) {
            MotionBlurPushData pushData = new MotionBlurPushData(
                    invCurViewProj, prevViewProj,
                    new MotionBlurPushData.Float4(camDeltaX, camDeltaY, camDeltaZ, 0.0f),
                    new MotionBlurPushData.Float2(displayW, displayH),
                    new MotionBlurPushData.Float2(renderW, renderH),
                    cameraStrength, objectStrength, maxBlurPixels, samples);
            ByteBuffer push = stack.malloc(MotionBlurPushData.BYTE_SIZE);
            pushData.write(push);

            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, velocityPipeline.pipeline());
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    velocityPipeline.pipelineLayout(), 0, stack.longs(velocityPipeline.descriptorSet()), null);
            VK10.vkCmdPushConstants(cmd, velocityPipeline.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                    0, push);
            VK10.vkCmdDispatch(cmd, (displayW + 15) / 16, (displayH + 15) / 16, 1);
            VulkanCommandEncoder.memoryBarrier(cmd, stack);

            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, tilePipeline.pipeline());
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    tilePipeline.pipelineLayout(), 0, stack.longs(tilePipeline.descriptorSet()), null);
            VK10.vkCmdPushConstants(cmd, tilePipeline.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                    0, push);
            int tilesW = (displayW + TILE_SIZE - 1) / TILE_SIZE;
            int tilesH = (displayH + TILE_SIZE - 1) / TILE_SIZE;
            VK10.vkCmdDispatch(cmd, (tilesW + 7) / 8, (tilesH + 7) / 8, 1);
            VulkanCommandEncoder.memoryBarrier(cmd, stack);

            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, gatherPipeline.pipeline());
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    gatherPipeline.pipelineLayout(), 0, stack.longs(gatherPipeline.descriptorSet()), null);
            VK10.vkCmdPushConstants(cmd, gatherPipeline.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                    0, push);
            VK10.vkCmdDispatch(cmd, (displayW + 15) / 16, (displayH + 15) / 16, 1);
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        velocityPipeline.destroy(ctx.vk());
        tilePipeline.destroy(ctx.vk());
        gatherPipeline.destroy(ctx.vk());
        VK10.vkDestroySampler(ctx.vk(), sampler, null);
        destroyed = true;
    }
}
