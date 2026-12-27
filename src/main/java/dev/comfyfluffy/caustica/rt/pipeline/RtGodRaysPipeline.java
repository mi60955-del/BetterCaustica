package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.gen.GodRaysPushData;
import dev.comfyfluffy.caustica.rt.pipeline.RtComputePipelineSupport.SingleSet;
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
 * The screen-space god rays chain: one dispatch that gathers the frame's over-bright sky light along
 * each texel's line to the sun and writes the scene-referred result the display mapper adds before the
 * tone curve.
 *
 * <p>The output runs at the display size divided by a resolution divisor (a quarter by default), which
 * is what makes a few dozen bilinear taps per texel affordable. The taps read the display image through
 * a clamp-to-edge sampler and the render-res depth guide as a storage image; the depth gate is what
 * confines the light to sky, so a sunlit wall can never launch a beam even when it over-exposes.
 *
 * <p>The pass runs only while the sun is up and on (or just outside) the frame: the host folds that gate
 * into {@code sunStrength}, and the display mapper's own fetch is gated by the same zero. The image is
 * still allocated while the effect is off so the display descriptor always has a legal binding.
 */
public final class RtGodRaysPipeline {
    private static final String SHADER = "/bettercaustica/shaders/pipelines/god_rays/main.comp.spv";

    private final RtContext ctx;
    private final SingleSet pipeline;
    private final long sampler;
    private long boundOutputView;
    private long boundSceneView;
    private long boundDepthView;
    private long boundExposureView;
    private boolean destroyed;

    private RtGodRaysPipeline(RtContext ctx, SingleSet pipeline, long sampler) {
        this.ctx = ctx;
        this.pipeline = pipeline;
        this.sampler = sampler;
    }

    public static RtGodRaysPipeline create(RtContext ctx) {
        SingleSet pipeline = createPipeline(ctx);
        long sampler = createSampler(ctx);
        return new RtGodRaysPipeline(ctx, pipeline, sampler);
    }

    private static SingleSet createPipeline(RtContext ctx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(GOD_RAYS_BINDING_COUNT, stack);
            bindings.get(GOD_RAYS_OUTPUT).binding(GOD_RAYS_OUTPUT)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(GOD_RAYS_SOURCE).binding(GOD_RAYS_SOURCE)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(GOD_RAYS_DEPTH).binding(GOD_RAYS_DEPTH)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(GOD_RAYS_EXPOSURE).binding(GOD_RAYS_EXPOSURE)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(3);
            poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1);
            return RtComputePipelineSupport.createSingleSetPipeline(ctx, stack, "god rays",
                    bindings, poolSizes, GodRaysPushData.BYTE_SIZE, SHADER);
        }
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
            check(VK10.vkCreateSampler(ctx.vk(), samplerInfo, null, handle), "vkCreateSampler(god rays)");
            long sampler = handle.get(0);
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, sampler, "god rays sampler");
            return sampler;
        }
    }

    /**
     * The sampler the display mapper uses for the god rays image. Clamp-to-edge: the mapper samples
     * well inside the image, and this keeps both passes on one sampler object.
     */
    public long sampler() {
        return sampler;
    }

    /** Point the pass at this frame's scene, depth guide, exposure and output image. */
    public void setImages(long sceneView, long depthView, long exposureView, RtImage output) {
        if (boundOutputView == output.view && boundSceneView == sceneView
                && boundDepthView == depthView && boundExposureView == exposureView) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(4, stack);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(4, stack);
            int index = 0;

            images.get(index).imageView(output.view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(index).sType$Default().dstSet(pipeline.descriptorSet())
                    .dstBinding(GOD_RAYS_OUTPUT).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(images.address(index), 1));
            index++;
            images.get(index).imageView(sceneView).sampler(sampler)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(index).sType$Default().dstSet(pipeline.descriptorSet())
                    .dstBinding(GOD_RAYS_SOURCE).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.create(images.address(index), 1));
            index++;
            images.get(index).imageView(depthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(index).sType$Default().dstSet(pipeline.descriptorSet())
                    .dstBinding(GOD_RAYS_DEPTH).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(images.address(index), 1));
            index++;
            images.get(index).imageView(exposureView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(index).sType$Default().dstSet(pipeline.descriptorSet())
                    .dstBinding(GOD_RAYS_EXPOSURE).descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(images.address(index), 1));
            index++;

            VkWriteDescriptorSet.Buffer used = VkWriteDescriptorSet.create(writes.address(), index);
            VK10.vkUpdateDescriptorSets(ctx.vk(), used, null);
        }
        boundOutputView = output.view;
        boundSceneView = sceneView;
        boundDepthView = depthView;
        boundExposureView = exposureView;
    }

    /** Gather one frame's beams. */
    public void dispatch(VkCommandBuffer cmd, RtImage output, GodRaysPushData pushData) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "god rays")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.pipeline());
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    pipeline.pipelineLayout(), 0, stack.longs(pipeline.descriptorSet()), null);
            ByteBuffer push = stack.malloc(GodRaysPushData.BYTE_SIZE);
            pushData.write(push);
            VK10.vkCmdPushConstants(cmd, pipeline.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            VK10.vkCmdDispatch(cmd, (output.width + 7) / 8, (output.height + 7) / 8, 1);
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        pipeline.destroy(ctx.vk());
        VK10.vkDestroySampler(ctx.vk(), sampler, null);
        destroyed = true;
    }
}
