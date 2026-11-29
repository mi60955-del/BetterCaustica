package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.client.DistantHorizonsCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * DH's post-processing chain (fog, TAA, SSAO, far fade, vanilla fade, sharpen, generic objects) exists to
 * composite its raster output. With that output unused every pass is a screen-sized no-op, so the whole
 * set is skipped.
 */
@Pseudo
@Mixin(targets = {
        "com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhFogRenderer",
        "com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhTaaRenderer",
        "com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhSsaoRenderer",
        "com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhFarFadeRenderer",
        "com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeVanillaFadeRenderer",
        "com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhSharpenRenderer",
        "com.seibel.distanthorizons.common.render.blaze.BlazeDhGenericObjectRenderer"
}, remap = false)
public abstract class DhPostProcessingMixin {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void caustica$sharedFogAndReconstruction(CallbackInfo ci) {
        if (DistantHorizonsCompat.rasterUnused()) {
            ci.cancel();
        }
    }
}
