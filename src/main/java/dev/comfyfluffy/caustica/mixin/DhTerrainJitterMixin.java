package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.comfyfluffy.caustica.client.DistantHorizonsCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * DH jitters its projection for its own TAA. Caustica's jitter is already in the projection handed to
 * DH's pass, so DH must not add a second one — the two would disagree by the jitter amplitude.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.render.blaze.BlazeDhTerrainRenderer", remap = false)
public abstract class DhTerrainJitterMixin {
    @ModifyExpressionValue(method = "render",
            at = @At(value = "INVOKE", target = "Ljava/lang/Boolean;booleanValue()Z", ordinal = 0),
            require = 0, remap = false)
    private boolean caustica$singleJitter(boolean enabled) {
        return enabled && !DistantHorizonsCompat.capturing();
    }
}
