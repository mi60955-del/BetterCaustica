package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.comfyfluffy.caustica.client.DistantHorizonsCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * DH draws its own vanilla-style cloud boxes inside the LOD pass. Caustica's sky already owns the
 * clouds, so the draw is suppressed while capturing — but the visibility update around it is kept,
 * because cancelling the whole method would leave the previously visible cached groups alive.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.core.render.renderer.CloudRenderHandler", remap = false)
public abstract class DhCloudMixin {
    @ModifyExpressionValue(method = "preRender",
            at = @At(value = "INVOKE", target = "Ljava/lang/Boolean;booleanValue()Z", ordinal = 0),
            require = 0, remap = false)
    private boolean caustica$onlyRtClouds(boolean enabled) {
        return enabled && !DistantHorizonsCompat.capturing();
    }
}
