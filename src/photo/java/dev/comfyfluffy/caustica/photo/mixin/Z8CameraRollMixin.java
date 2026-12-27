package dev.comfyfluffy.caustica.photo.mixin;

import dev.comfyfluffy.caustica.photo.CameraClient;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies the camera's handheld lens roll directly to the optical quaternion right after entity
 * alignment, so vanilla's view matrix, culling frustum, bettercaustica's ray-traced rays and the
 * gathered photo path all see the same tilted horizon. Roll is around the optical axis, so yaw/pitch
 * aim does not shift.
 */
@Mixin(Camera.class)
abstract class Z8CameraRollMixin {
    private static final Vector3fc BASE_FORWARDS = new Vector3f(0, 0, -1);
    private static final Vector3fc BASE_UP = new Vector3f(0, 1, 0);
    private static final Vector3fc BASE_LEFT = new Vector3f(-1, 0, 0);

    @Shadow private Quaternionf rotation;
    @Shadow private Vector3f forwards;
    @Shadow private Vector3f up;
    @Shadow private Vector3f left;
    @Shadow private int matrixPropertiesDirty;

    @Inject(method = "update(Lnet/minecraft/client/DeltaTracker;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/Camera;alignWithEntity(F)V",
                    shift = At.Shift.AFTER))
    private void physicalCamera$applyLensRoll(DeltaTracker deltaTracker, CallbackInfo ci) {
        float roll = CameraClient.cameraRollDegrees();
        if (roll == 0.0f) {
            return;
        }
        rotation.rotateZ((float)Math.toRadians(-roll)).normalize();
        BASE_FORWARDS.rotate(rotation,forwards);
        BASE_UP.rotate(rotation,up);
        BASE_LEFT.rotate(rotation,left);
        matrixPropertiesDirty |= 3;
    }
}
