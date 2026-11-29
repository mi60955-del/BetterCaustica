package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.client.DhUploadSkip;
import dev.comfyfluffy.caustica.client.DistantHorizonsCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps DH's quadtree updates, task draining and mesh building, and skips only the legacy terrain draw:
 * with Caustica's ray tracer running there is nothing on screen that draw could contribute to.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.render.blaze.BlazeDhTerrainRenderer", remap = false)
public abstract class DhHardwareTerrainMixin {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void caustica$skipDuplicateTerrainDraw(CallbackInfo ci) {
        if (DistantHorizonsCompat.hardwareOnly() || DistantHorizonsCompat.rasterUnused()
                || DhUploadSkip.blockRasterDraw()) {
            ci.cancel();
        }
    }
}
