package dev.comfyfluffy.caustica.rt.pipeline;

import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.gen.NeeAtBakePushData;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;

import static dev.comfyfluffy.caustica.rt.pipeline.RtBindings.*;

/**
 * The NEE-AT bake's compute pipeline and its two bound images.
 *
 * <p>Everything the bake reads besides these images — the distribution buffers, the light buffer, the
 * previous generation's translation table — arrives through device addresses in the push block, so the
 * descriptor set is two storage images and never has to be rebuilt when the light count changes. The
 * images are the two guide targets the world pass already writes, bound as storage because the bake both
 * reads the motion buffer and writes the depth-history half that is not this frame's history.
 *
 * <p>One module, six phases, one pipeline: the phase rides the push block so all six dispatches share the
 * same descriptor set, and the host only rewrites the push bytes between them.
 */
public final class RtNeeAtBakePipeline {
    private static final String SHADER = "/bettercaustica/shaders/pipelines/nee_at/bake.comp.spv";

    private final RtContext ctx;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long descriptorSet;
    private final long pipelineLayout;
    private final long pipeline;
    private long boundDepthView;
    private long boundMotionView;
    private boolean destroyed;

    private RtNeeAtBakePipeline(RtContext ctx, long descriptorSetLayout, long descriptorPool,
                                long descriptorSet, long pipelineLayout, long pipeline) {
        this.ctx = ctx;
        this.descriptorSetLayout = descriptorSetLayout;
        this.descriptorPool = descriptorPool;
        this.descriptorSet = descriptorSet;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
    }

    public static RtNeeAtBakePipeline create(RtContext ctx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(NEE_AT_BINDING_COUNT, stack);
            bindings.get(NEE_AT_DEPTH).binding(NEE_AT_DEPTH)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(NEE_AT_MOTION).binding(NEE_AT_MOTION)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);

            long descriptorSetLayout = RtComputePipelineSupport.createDescriptorSetLayout(
                    ctx, stack, bindings, "rt nee-at");

            VkDescriptorPoolSize.Buffer poolSize = VkDescriptorPoolSize.calloc(1, stack);
            poolSize.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(2);
            long descriptorPool = RtComputePipelineSupport.createDescriptorPool(
                    ctx, stack, poolSize, 1, "rt nee-at");

            long[] sets = RtComputePipelineSupport.allocateDescriptorSets(
                    ctx, stack, descriptorPool, descriptorSetLayout, 1, "rt nee-at");

            long pipelineLayout = RtComputePipelineSupport.createPipelineLayout(
                    ctx, stack, descriptorSetLayout, NeeAtBakePushData.BYTE_SIZE, "rt nee-at");
            long pipeline = RtComputePipelineSupport.createComputePipeline(
                    ctx, stack, pipelineLayout, SHADER, "rt nee-at");

            return new RtNeeAtBakePipeline(ctx, descriptorSetLayout, descriptorPool, sets[0],
                    pipelineLayout, pipeline);
        }
    }

    /** Bind this frame's guide images. A resize replaces both views, so the comparison spans both. */
    public void setImages(long depthView, long motionView) {
        if (depthView == boundDepthView && motionView == boundMotionView) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(2, stack);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            images.get(0).imageView(depthView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(0).sType$Default().dstSet(descriptorSet).dstBinding(NEE_AT_DEPTH)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(images.address(0), 1));
            images.get(1).imageView(motionView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(1).sType$Default().dstSet(descriptorSet).dstBinding(NEE_AT_MOTION)
                    .descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.create(images.address(1), 1));
            VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
        }
        boundDepthView = depthView;
        boundMotionView = motionView;
    }

    /**
     * Record one phase. Every phase reads what the previous one wrote across the whole image, so each is
     * followed by a barrier; a workgroup-local barrier cannot order a global scan.
     */
    public void dispatchPhase(VkCommandBuffer cmd, MemoryStack stack, NeeAtBakePushData push,
                              int groupsX) {
        VkCommandBuffer commandBuffer = cmd;
        VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
        VK10.vkCmdBindDescriptorSets(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                pipelineLayout, 0, stack.longs(descriptorSet), null);
        ByteBuffer bytes = stack.malloc(NeeAtBakePushData.BYTE_SIZE);
        push.write(bytes);
        VK10.vkCmdPushConstants(commandBuffer, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                bytes);
        VK10.vkCmdDispatch(commandBuffer, Math.max(groupsX, 1), 1, 1);
        VulkanCommandEncoder.memoryBarrier(commandBuffer, stack);
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        VkDevice vk = ctx.vk();
        VK10.vkDestroyPipeline(vk, pipeline, null);
        VK10.vkDestroyPipelineLayout(vk, pipelineLayout, null);
        VK10.vkDestroyDescriptorPool(vk, descriptorPool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, descriptorSetLayout, null);
        destroyed = true;
    }
}
