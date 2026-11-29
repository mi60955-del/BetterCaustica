package dev.comfyfluffy.caustica.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.entity.RtEntityTextures;
import java.lang.reflect.Method;

/**
 * Binds DH's own block-ratio atlas into the bindless entity texture array, so a far LOD face gets the
 * block's texture instead of a flat average colour. No duplicate image and no extra pass: DH builds this
 * atlas for its rasterizer, and its own tiles are exactly what the captured quads name.
 *
 * <p>The upload normally runs inside DH's draw, which is cancelled here, so it is driven explicitly
 * before Caustica records its commands. A handle change means DH resized or recreated the atlas: the
 * previous image must be idle before its bindless slot is rewritten.
 */
public final class DhLodTextures {
    private static Object atlas;
    private static Method upload;
    private static Method wrapper;
    private static Method view;
    private static boolean unavailable;
    private static long lastView;
    private static int slot;

    private DhLodTextures() {
    }

    /** Bindless slot of the atlas, or 0 when it is unavailable (LOD faces then keep their flat colour). */
    public static int slot() {
        return slot;
    }

    public static void prepare(RtContext ctx) {
        slot = 0;
        if (!CausticaConfig.Rt.Dh.TEXTURES.value() || unavailable) {
            return;
        }
        try {
            if (atlas == null) {
                var type = Class.forName(
                        "com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeBlockTextureAtlas");
                atlas = type.getField("INSTANCE").get(null);
                upload = type.getMethod("uploadPendingTiles");
                wrapper = type.getMethod("getTextureWrapper");
                view = wrapper.getReturnType().getMethod("getTextureView");
            }
            upload.invoke(atlas);
            Object texture = wrapper.invoke(atlas);
            if (texture == null) {
                return;
            }
            Object result = view.invoke(texture);
            if (!(result instanceof VulkanGpuTextureView textureView) || textureView.isClosed()) {
                return;
            }
            long handle = textureView.vkImageView();
            if (lastView != 0 && lastView != handle) {
                RenderSystem.getDevice().createCommandEncoder().submit();
                ctx.waitIdle();
            }
            slot = RtEntityTextures.INSTANCE.externalSlot("dh.block-ratios", handle);
            lastView = handle;
        } catch (ReflectiveOperationException | LinkageError e) {
            unavailable = true;
            CausticaMod.LOGGER.warn("DH block-ratio atlas unavailable; far LODs keep flat colours", e);
        }
    }
}
