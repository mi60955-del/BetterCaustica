package dev.comfyfluffy.caustica.photo.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.comfyfluffy.caustica.photo.CameraClient;
import dev.comfyfluffy.caustica.photo.Z8Presentation;
import dev.comfyfluffy.caustica.photo.Z8ZoomModel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces the vanilla first-person item with the camera body, so the body and its fitted lens are held
 * where the hand points instead of being drawn as an ordinary item.
 *
 * <p>The body is submitted at the pose the vanilla item would have used for that hand, and the vanilla arm
 * is then drawn from its grip to that pose, so the hand stays attached to the body.
 */
@Mixin(ItemInHandRenderer.class)
abstract class Z8HandsMixin {
    @Shadow @Final private ItemStack mainHandItem;
    @Shadow @Final private float mainHandHeight;
    @Shadow @Final private float oMainHandHeight;
    @Shadow @Final private float offHandHeight;
    @Shadow @Final private float oOffHandHeight;

    @Shadow private void renderPlayerArm(PoseStack pose, SubmitNodeCollector collector, int light,
                                         float equippedProgress, float swingProgress, HumanoidArm arm) {}

    @Shadow public abstract void renderItem(net.minecraft.world.entity.LivingEntity entity, ItemStack stack,
                                            ItemDisplayContext context, PoseStack pose,
                                            SubmitNodeCollector collector, int light);

    @Inject(method = "submitArmWithItem", at = @At("HEAD"), cancellable = true, require = 0)
    private void physicalCamera$holdZ8(AbstractClientPlayer player, float partial, float pitch, InteractionHand hand,
                                       float swing, ItemStack stack, float equippedOffset, PoseStack pose,
                                       SubmitNodeCollector collector, int light, CallbackInfo callback) {
        int focal = CameraClient.focalOf(stack);
        if (focal < 0 || player == null || player.isInvisible() || player.isScoping()) return;
        callback.cancel();
        boolean main = hand == InteractionHand.MAIN_HAND;
        if (!main && CameraClient.focalOf(mainHandItem) >= 0) return;
        float height = main ? mainHandHeight : offHandHeight;
        float previous = main ? oMainHandHeight : oOffHandHeight;
        float equip = Math.clamp(previous + partial*(height-previous),0,1);
        float lift = CameraClient.z8Lift()*equip;

        boolean monitor = CameraClient.showZ8Monitor();
        pose.pushPose();
        if (monitor) {
            // Keep the glass and its mouse targets aligned despite view bob and hurt roll.
            pose.setIdentity();
            var view = Minecraft.getInstance().gameRenderer.mainCamera().getViewRotationMatrix(new Matrix4f());
            pose.mulPose(view.invert());
        }
        var sensor = CameraClient.viewfinderSensor();
        float scale = monitor ? Z8Presentation.MONITOR_SCALE*Z8Presentation.SCALE : Z8Presentation.SCALE;
        float tx = monitor ? Z8Presentation.monitorX(lift,sensor) : Z8Presentation.x(lift);
        float ty = monitor ? Z8Presentation.monitorY(lift,sensor) : Z8Presentation.y(lift);
        pose.translate(tx,ty,0);
        pose.pushPose();
        pose.translate(0,0,monitor ? Z8Presentation.monitorZ(sensor) : Z8Presentation.DEPTH);
        pose.scale(scale,scale,scale);
        if (focal > 0) {
            Z8ZoomModel.submit(pose,collector,light,focal,CameraClient.zoomFraction(focal));
        } else {
            renderItem(player,stack,main ? ItemDisplayContext.FIRST_PERSON_RIGHT_HAND
                    : ItemDisplayContext.FIRST_PERSON_LEFT_HAND,pose,collector,light);
        }
        pose.popPose();

        // Put the end of the vanilla arm next to the grip, with its shoulder below the viewport.
        float armScale = monitor ? Z8Presentation.MONITOR_SCALE : 1.0f;
        float armZ = monitor ? Z8Presentation.glassDepth(sensor) : -.492f;
        pose.translate(armScale*.380f,monitor ? -.22f : -.035f,armZ);
        pose.mulPose(new Matrix4f().rotation(new Quaternionf().rotationTo(0,1,0,-.22f,.63f,-.74f)));
        pose.scale(.78f,.78f,.78f);
        pose.translate(.375f,-.75f,0);
        renderPlayerArm(pose,collector,light,equip,swing,HumanoidArm.RIGHT);
        pose.popPose();
    }
}
