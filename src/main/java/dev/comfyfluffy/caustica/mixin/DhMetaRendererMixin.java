package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.client.DistantHorizonsCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * DH's offscreen color/depth targets, their clears and the copy into Minecraft's texture are all for
 * its rasterizer. Nothing reads them while the ray tracer draws the world, so the targets are never
 * created or resized — about 13 screen-sized images per frame at 1440p, plus their passes.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer", remap = false)
public abstract class DhMetaRendererMixin {
    @Inject(method = {"copyToMcTexture", "applyToMcTexture"}, at = @At("HEAD"), cancellable = true,
            require = 0, remap = false)
    private void caustica$offscreen(CallbackInfo ci) {
        if (DistantHorizonsCompat.rasterUnused()) {
            ci.cancel();
        }
    }

    @Inject(method = "clearDhDepthAndColorTextures", at = @At("HEAD"), cancellable = true,
            require = 0, remap = false)
    private void caustica$fresh(CallbackInfo ci) {
        if (DistantHorizonsCompat.rasterUnused()) {
            ci.cancel();
        }
    }

    @Inject(method = {"runRenderPassSetup", "runRenderPassCleanup"}, at = @At("HEAD"), cancellable = true,
            require = 0, remap = false)
    private void caustica$noRasterTargets(CallbackInfo ci) {
        if (DistantHorizonsCompat.rasterUnused()) {
            ci.cancel();
        }
    }
}
