package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.gen.GlareCompositePushData;
import dev.comfyfluffy.caustica.rt.gen.GlareDownsamplePushData;
import dev.comfyfluffy.caustica.rt.gen.GlareScreenPushData;
import dev.comfyfluffy.caustica.rt.pipeline.RtComputePipelineSupport.SingleSet;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static dev.comfyfluffy.caustica.rt.RtContext.check;
import static dev.comfyfluffy.caustica.rt.pipeline.RtBindings.*;

/**
 * The Glare chain: lens scattering, energy-conserving physical bloom and film halation, plus
 * bright-pixel and solar lens flare artifacts. Clean-room optical implementation (see
 * {@code tools/glare_ghost_model.py} for the prescription behind the ghost constants).
 *
 * <p>Three stages, all reading/writing scene-referred images before the display mapper so the display
 * pass itself needs no new bindings or push fields:
 * <ol>
 *   <li>An unthresholded per-octave pyramid of exposed scene light into {@code glareLevels[0..6]}
 *       (half resolution down to 1/128). Unlike the bloom pyramid no upsample accumulation is done,
 *       so each level holds only its own octave and band averages never double-count coarse light.
 *       Level alpha holds above-white excess luminance for point spread.</li>
 *   <li>One low-resolution gather of bright-pixel starbursts, coating ghosts and horizontal blue
 *       streaks into {@code glareScreenImage} (display size / {@code glare.resolution}).</li>
 *   <li>One full-resolution composite into {@code glareComposedImage}, from which the display mapper
 *       maps to the display. The input image is left untouched, so nothing feeds back into exposure,
 *       existing bloom or accumulation.</li>
 * </ol>
 */
public final class RtGlarePipeline {
    /** Number of unthresholded pyramid levels: 1/2, 1/4 ... 1/128 of display size. */
    public static final int LEVELS = 7;

    private static final String DOWNSAMPLE_SHADER = "/bettercaustica/shaders/pipelines/glare/downsample.comp.spv";
    private static final String SCREEN_SHADER = "/bettercaustica/shaders/pipelines/glare/screen_flare.comp.spv";
    private static final String COMPOSITE_SHADER = "/bettercaustica/shaders/pipelines/glare/composite.comp.spv";
    // Half-precision storage ceiling headroom: keeps extreme sun radiance finite in rgba16f without
    // thresholding ordinary scene radiance.
    private static final float MAX_PYRAMID_VALUE = 16000.0f;

    private final RtContext ctx;
    private final long dsSetLayout;
    private final long dsPool;
    private final long[] dsSets;
    private final long dsPipelineLayout;
    private final long dsPipeline;
    private final SingleSet screenGpu;
    private final SingleSet compositeGpu;
    private final long sampler;

    private long boundDsSourceView;
    private long boundDsExposureView;
    private long[] boundLevelViews = new long[0];
    private long boundScreenOutView;
    private long boundSceneInView;
    private long boundComposedOutView;
    private long boundCompExposureView;
    private long boundDepthView;
    private long boundScreenReadView;
    private boolean destroyed;

    private RtGlarePipeline(RtContext ctx, long dsSetLayout, long dsPool, long[] dsSets,
                            long dsPipelineLayout, long dsPipeline, SingleSet screenGpu,
                            SingleSet compositeGpu, long sampler) {
        this.ctx = ctx;
        this.dsSetLayout = dsSetLayout;
        this.dsPool = dsPool;
        this.dsSets = dsSets;
        this.dsPipelineLayout = dsPipelineLayout;
        this.dsPipeline = dsPipeline;
        this.screenGpu = screenGpu;
        this.compositeGpu = compositeGpu;
        this.sampler = sampler;
    }

    public static RtGlarePipeline create(RtContext ctx) {
        long dsSetLayout = 0;
        long dsPool = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer dsBindings =
                    VkDescriptorSetLayoutBinding.calloc(GLARE_DOWNSAMPLE_BINDING_COUNT, stack);
            dsBindings.get(GLARE_DOWNSAMPLE_OUTPUT).binding(GLARE_DOWNSAMPLE_OUTPUT)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            dsBindings.get(GLARE_DOWNSAMPLE_SOURCE).binding(GLARE_DOWNSAMPLE_SOURCE)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            dsBindings.get(GLARE_DOWNSAMPLE_EXPOSURE).binding(GLARE_DOWNSAMPLE_EXPOSURE)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);

            dsSetLayout = RtComputePipelineSupport.createDescriptorSetLayout(ctx, stack, dsBindings, "glare downsample");
            VkDescriptorPoolSize.Buffer dsPoolSizes = VkDescriptorPoolSize.calloc(2, stack);
            // Every step reads dst storage + exposure storage + src sampled image.
            dsPoolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(LEVELS * 2);
            dsPoolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(LEVELS);
            dsPool = RtComputePipelineSupport.createDescriptorPool(ctx, stack, dsPoolSizes, LEVELS, "glare downsample");
            long[] dsSets = RtComputePipelineSupport.allocateDescriptorSets(ctx, stack, dsPool, dsSetLayout,
                    LEVELS, "glare downsample");
            long dsPipelineLayout = RtComputePipelineSupport.createPipelineLayout(ctx, stack, dsSetLayout,
                    GlareDownsamplePushData.BYTE_SIZE, "glare downsample");
            long dsPipeline = RtComputePipelineSupport.createComputePipeline(ctx, stack, dsPipelineLayout,
                    DOWNSAMPLE_SHADER, "glare downsample");

            SingleSet screenGpu = createScreenPipeline(ctx, stack);
            SingleSet compositeGpu = createCompositePipeline(ctx, stack);
            long sampler = createSampler(ctx);
            return new RtGlarePipeline(ctx, dsSetLayout, dsPool, dsSets, dsPipelineLayout, dsPipeline,
                    screenGpu, compositeGpu, sampler);
        } catch (Throwable t) {
            if (dsPool != 0L) {
                VK10.vkDestroyDescriptorPool(ctx.vk(), dsPool, null);
            }
            if (dsSetLayout != 0L) {
                VK10.vkDestroyDescriptorSetLayout(ctx.vk(), dsSetLayout, null);
            }
            throw t;
        }
    }

    private static SingleSet createScreenPipeline(RtContext ctx, MemoryStack stack) {
        VkDescriptorSetLayoutBinding.Buffer binds =
                VkDescriptorSetLayoutBinding.calloc(GLARE_SCREEN_BINDING_COUNT, stack);
        binds.get(GLARE_SCREEN_OUTPUT).binding(GLARE_SCREEN_OUTPUT)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
                .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
        int[] bandBindings = {GLARE_SCREEN_BAND0, GLARE_SCREEN_BAND1, GLARE_SCREEN_BAND2,
                GLARE_SCREEN_BAND3, GLARE_SCREEN_BAND4, GLARE_SCREEN_BAND5};
        for (int b : bandBindings) {
            binds.get(b).binding(b).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
        }
        VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
        poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);
        poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(bandBindings.length);
        return RtComputePipelineSupport.createSingleSetPipeline(ctx, stack, "glare screen flare",
                binds, poolSizes, GlareScreenPushData.BYTE_SIZE, SCREEN_SHADER);
    }

    private static SingleSet createCompositePipeline(RtContext ctx, MemoryStack stack) {
        VkDescriptorSetLayoutBinding.Buffer binds =
                VkDescriptorSetLayoutBinding.calloc(GLARE_COMPOSITE_BINDING_COUNT, stack);
        int[] storage = {GLARE_COMPOSITE_SCENE, GLARE_COMPOSITE_OUTPUT,
                GLARE_COMPOSITE_EXPOSURE, GLARE_COMPOSITE_DEPTH};
        for (int b : storage) {
            binds.get(b).binding(b).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
        }
        int[] sampled = {GLARE_COMPOSITE_BAND0, GLARE_COMPOSITE_BAND1, GLARE_COMPOSITE_BAND2,
                GLARE_COMPOSITE_BAND3, GLARE_COMPOSITE_BAND4, GLARE_COMPOSITE_BAND5,
                GLARE_COMPOSITE_BAND6, GLARE_COMPOSITE_SCREEN};
        for (int b : sampled) {
            binds.get(b).binding(b).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
        }
        VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
        poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(storage.length);
        poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(sampled.length);
        return RtComputePipelineSupport.createSingleSetPipeline(ctx, stack, "glare composite",
                binds, poolSizes, GlareCompositePushData.BYTE_SIZE, COMPOSITE_SHADER);
    }

    private static long createSampler(RtContext ctx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer handle = stack.mallocLong(1);
            VkSamplerCreateInfo info = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK10.VK_FILTER_LINEAR)
                    .minFilter(VK10.VK_FILTER_LINEAR)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .minLod(0.0f)
                    .maxLod(0.0f);
            check(VK10.vkCreateSampler(ctx.vk(), info, null, handle), "vkCreateSampler(glare linear)");
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, handle.get(0), "glare linear sampler");
            return handle.get(0);
        }
    }

    /** Bind every descriptor set to this frame's images; no-op when the views are unchanged. */
    public void setImages(long pyramidSourceView, long exposureView, long depthView,
                          RtImage[] levels, RtImage screenImage, RtImage sceneIn, RtImage composedOut) {
        if (levels.length != LEVELS) {
            throw new IllegalArgumentException("glare pyramid must have " + LEVELS + " levels: " + levels.length);
        }
        boolean levelsSame = boundLevelViews.length == LEVELS;
        if (levelsSame) {
            for (int i = 0; i < LEVELS; i++) {
                if (boundLevelViews[i] != levels[i].view) {
                    levelsSame = false;
                    break;
                }
            }
        }
        boolean screenBoundViewsSame = boundScreenOutView == screenImage.view && levelsSame;
        if (boundDsSourceView != pyramidSourceView || boundDsExposureView != exposureView || !levelsSame) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(LEVELS * 3, stack);
                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(LEVELS * 3, stack);
                int index = 0;
                for (int level = 0; level < LEVELS; level++) {
                    long srcView = level == 0 ? pyramidSourceView : levels[level - 1].view;
                    images.get(index).imageView(levels[level].view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(index).sType$Default().dstSet(dsSets[level])
                            .dstBinding(GLARE_DOWNSAMPLE_OUTPUT).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(images.address(index), 1));
                    index++;
                    images.get(index).imageView(srcView).sampler(sampler).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(index).sType$Default().dstSet(dsSets[level])
                            .dstBinding(GLARE_DOWNSAMPLE_SOURCE).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(images.address(index), 1));
                    index++;
                    images.get(index).imageView(exposureView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(index).sType$Default().dstSet(dsSets[level])
                            .dstBinding(GLARE_DOWNSAMPLE_EXPOSURE).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(images.address(index), 1));
                    index++;
                }
                VK10.vkUpdateDescriptorSets(ctx.vk(), VkWriteDescriptorSet.create(writes.address(), index), null);
            }
            boundDsSourceView = pyramidSourceView;
            boundDsExposureView = exposureView;
        }
        if (!screenBoundViewsSame) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(7, stack);
                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(7, stack);
                images.get(0).imageView(screenImage.view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                writes.get(0).sType$Default().dstSet(screenGpu.descriptorSet())
                        .dstBinding(GLARE_SCREEN_OUTPUT).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(VkDescriptorImageInfo.create(images.address(0), 1));
                int[] b = {GLARE_SCREEN_BAND0, GLARE_SCREEN_BAND1, GLARE_SCREEN_BAND2,
                        GLARE_SCREEN_BAND3, GLARE_SCREEN_BAND4, GLARE_SCREEN_BAND5};
                for (int i = 0; i < b.length; i++) {
                    int row = i + 1;
                    images.get(row).imageView(levels[i].view).sampler(sampler)
                            .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(row).sType$Default().dstSet(screenGpu.descriptorSet())
                            .dstBinding(b[i]).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(images.address(row), 1));
                }
                VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
            }
            boundScreenOutView = screenImage.view;
        }
        if (boundSceneInView != sceneIn.view || boundComposedOutView != composedOut.view
                || boundCompExposureView != exposureView || boundDepthView != depthView
                || boundScreenReadView != screenImage.view || !levelsSame) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(12, stack);
                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(12, stack);
                long[] storageViews = {sceneIn.view, composedOut.view, exposureView, depthView};
                int[] storageBindings = {GLARE_COMPOSITE_SCENE, GLARE_COMPOSITE_OUTPUT,
                        GLARE_COMPOSITE_EXPOSURE, GLARE_COMPOSITE_DEPTH};
                for (int i = 0; i < storageViews.length; i++) {
                    images.get(i).imageView(storageViews[i]).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(i).sType$Default().dstSet(compositeGpu.descriptorSet())
                            .dstBinding(storageBindings[i]).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.create(images.address(i), 1));
                }
                int[] sampleBindings = {GLARE_COMPOSITE_BAND0, GLARE_COMPOSITE_BAND1, GLARE_COMPOSITE_BAND2,
                        GLARE_COMPOSITE_BAND3, GLARE_COMPOSITE_BAND4, GLARE_COMPOSITE_BAND5,
                        GLARE_COMPOSITE_BAND6, GLARE_COMPOSITE_SCREEN};
                for (int i = 0; i < sampleBindings.length; i++) {
                    int row = 4 + i;
                    long view = i < LEVELS ? levels[i].view : screenImage.view;
                    images.get(row).imageView(view).sampler(sampler).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(row).sType$Default().dstSet(compositeGpu.descriptorSet())
                            .dstBinding(sampleBindings[i]).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(VkDescriptorImageInfo.create(images.address(row), 1));
                }
                VK10.vkUpdateDescriptorSets(ctx.vk(), writes, null);
            }
            boundSceneInView = sceneIn.view;
            boundComposedOutView = composedOut.view;
            boundCompExposureView = exposureView;
            boundDepthView = depthView;
            boundScreenReadView = screenImage.view;
        }
        boundLevelViews = new long[LEVELS];
        for (int i = 0; i < LEVELS; i++) {
            boundLevelViews[i] = levels[i].view;
        }
    }

    /** Run downsample pyramid, bright-pixel screen gather and full-resolution composite. */
    public void dispatch(VkCommandBuffer cmd, RtImage[] levels, RtImage screenOut, RtImage composedOut,
                         GlareScreenPushData screenPush, GlareCompositePushData compositePush) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "glare")) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, dsPipeline);
            for (int level = 0; level < LEVELS; level++) {
                RtImage dst = levels[level];
                VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, dsPipelineLayout,
                        0, stack.longs(dsSets[level]), null);
                ByteBuffer push = stack.malloc(GlareDownsamplePushData.BYTE_SIZE);
                new GlareDownsamplePushData(level == 0 ? 1 : 0, MAX_PYRAMID_VALUE, 0f, 0f).write(push);
                VK10.vkCmdPushConstants(cmd, dsPipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
                VK10.vkCmdDispatch(cmd, (dst.width + 7) / 8, (dst.height + 7) / 8, 1);
                VulkanCommandEncoder.memoryBarrier(cmd, stack);
            }

            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, screenGpu.pipeline());
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    screenGpu.pipelineLayout(), 0, stack.longs(screenGpu.descriptorSet()), null);
            ByteBuffer screenBytes = stack.malloc(GlareScreenPushData.BYTE_SIZE);
            screenPush.write(screenBytes);
            VK10.vkCmdPushConstants(cmd, screenGpu.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, screenBytes);
            VK10.vkCmdDispatch(cmd, (screenOut.width + 7) / 8, (screenOut.height + 7) / 8, 1);
            VulkanCommandEncoder.memoryBarrier(cmd, stack);

            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, compositeGpu.pipeline());
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                    compositeGpu.pipelineLayout(), 0, stack.longs(compositeGpu.descriptorSet()), null);
            ByteBuffer compBytes = stack.malloc(GlareCompositePushData.BYTE_SIZE);
            compositePush.write(compBytes);
            VK10.vkCmdPushConstants(cmd, compositeGpu.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, compBytes);
            VK10.vkCmdDispatch(cmd, (composedOut.width + 15) / 16, (composedOut.height + 15) / 16, 1);
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        VkDevice vk = ctx.vk();
        VK10.vkDestroyPipeline(vk, dsPipeline, null);
        VK10.vkDestroyPipelineLayout(vk, dsPipelineLayout, null);
        VK10.vkDestroyDescriptorPool(vk, dsPool, null);
        VK10.vkDestroyDescriptorSetLayout(vk, dsSetLayout, null);
        screenGpu.destroy(vk);
        compositeGpu.destroy(vk);
        VK10.vkDestroySampler(vk, sampler, null);
        destroyed = true;
    }
}
