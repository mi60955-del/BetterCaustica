package dev.comfyfluffy.caustica.photo.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import dev.comfyfluffy.caustica.photo.CameraClient;
import dev.comfyfluffy.caustica.photo.GroundEquipmentPass;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs a photograph's world frame at the photo's own resolution.
 *
 * <p>The main target is swapped for an image of the photo size and the camera's projection is rebuilt for
 * the photographic gate, so the world is rasterised at the resolution the sensor will read instead of being
 * cropped out of the window image. The screen target, the window size and the projection are put back as
 * soon as the frame has been copied, and the deferred hand pass draws the camera over the window frame.
 *
 * <p>The copy happens immediately before the GUI draws, which is the first point after the world's post
 * effects where the frame is complete and nothing authored for the screen has been added on top.
 */
@Mixin(GameRenderer.class)
abstract class Z8HudHandsMixin {
    @Shadow @Final @Mutable private RenderTarget mainRenderTarget;
    @Shadow @Final private GameRenderState gameRenderState;
    @Unique private GroundEquipmentPass physicalCamera$drops;
    @Unique private Runnable physicalCamera$deferredHud;
    @Unique private boolean physicalCamera$postHookAvailable;
    @Unique private boolean physicalCamera$capturingFrame;
    @Unique private float physicalCamera$farMetres;
    @Unique private RenderTarget physicalCamera$screenTarget;
    @Unique private Matrix4f physicalCamera$screenProjection;
    @Unique private double physicalCamera$photoHalfTan;
    @Unique private double physicalCamera$liveHalfTan;
    @Unique private int physicalCamera$screenWidth, physicalCamera$screenHeight;

    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void physicalCamera$beginRender(CallbackInfo callback) {
        boolean world = Minecraft.getInstance().level != null;
        physicalCamera$drops = physicalCamera$postHookAvailable && world
                && mainRenderTarget.getDepthTextureView() != null ? GroundEquipmentPass.begin() : null;
        if (!physicalCamera$postHookAvailable || !world
                || !(CameraClient.needsCleanWorldFrame() || CameraClient.deferIrisCameraHands())) {
            return;
        }
        physicalCamera$capturingFrame = true;
        physicalCamera$beginFullPhoto();
        CameraClient.enterCleanWorldFrame();
    }

    @Inject(method = "render", at = @At("RETURN"), require = 0)
    private void physicalCamera$endRender(CallbackInfo callback) {
        physicalCamera$release();
    }

    @Unique
    private void physicalCamera$release() {
        if (physicalCamera$capturingFrame) {
            physicalCamera$capturingFrame = false;
            CameraClient.exitCleanWorldFrame();
            if (physicalCamera$screenTarget != null) {
                physicalCamera$restoreScreen();
                CameraClient.fallbackToViewport(new IllegalStateException("Photo frame ended before world readback"));
            }
            physicalCamera$liveHalfTan = 0;
        }
        physicalCamera$deferredHud = null;
        if (physicalCamera$drops != null) {
            physicalCamera$drops.close();
            physicalCamera$drops = null;
        }
    }

    @WrapOperation(method = "render", require = 0, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
    private void physicalCamera$copyWorldFrame(GuiRenderer gui, Operation<Void> drawGui) {
        physicalCamera$postHookAvailable = true;
        GroundEquipmentPass.draw((GameRenderer)(Object)this,mainRenderTarget);
        if (physicalCamera$capturingFrame) {
            try {
                boolean fullPhoto = physicalCamera$screenTarget != null;
                CameraClient.onRenderedFrame(mainRenderTarget,physicalCamera$farMetres,
                        fullPhoto ? physicalCamera$photoHalfTan : physicalCamera$liveHalfTan,fullPhoto);
            } finally {
                physicalCamera$restoreScreen();
            }
            if (physicalCamera$deferredHud != null) {
                Runnable hud = physicalCamera$deferredHud;
                physicalCamera$deferredHud = null;
                CameraClient.drawDeferredHands(hud);
            }
        }
        drawGui.call(gui);
    }

    @WrapOperation(method = "renderLevel", require = 0, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;FLorg/joml/Matrix4fc;)V"))
    private void physicalCamera$deferHands(GameRenderer renderer, CameraRenderState camera, float partial,
                                           Matrix4fc projection, Operation<Void> drawHands) {
        if (physicalCamera$capturingFrame) {
            physicalCamera$farMetres = camera.depthFar;
            // The world frame is copied in physicalCamera$copyWorldFrame before this runs, so the hand and
            // the camera body it holds never reach the copied frame and must still be drawn afterwards:
            // the monitor view is built around the body, with the rear LCD laid over its screen.
            physicalCamera$deferredHud = () -> drawHands.call(renderer,camera,partial,projection);
        } else {
            drawHands.call(renderer,camera,partial,projection);
        }
    }

    @WrapOperation(method = "renderLevel", require = 0, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lorg/joml/Matrix4fc;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Lorg/joml/Vector4f;Z)V"))
    private void physicalCamera$rememberWorldProjection(LevelRenderer level, GraphicsResourceAllocator allocator,
            DeltaTracker delta, boolean outline, CameraRenderState camera, Matrix4fc projection,
            GpuBufferSlice fog, Vector4f fogColor, boolean sky, Operation<Void> render) {
        GroundEquipmentPass.worldProjection(fog);
        render.call(level,allocator,delta,outline,camera,projection,fog,fogColor,sky);
    }

    @WrapMethod(method = "renderLevel", require = 0)
    private void physicalCamera$projectLiveView(DeltaTracker delta, Operation<Void> render) {
        if (!physicalCamera$capturingFrame || physicalCamera$screenTarget != null) {
            render.call(delta);
            return;
        }
        double aspect = mainRenderTarget.width/(double)mainRenderTarget.height;
        double halfTan = CameraClient.liveProjectionHalfTan(aspect);
        if (halfTan <= 0) {
            render.call(delta);
            return;
        }
        var projection = gameRenderState.levelRenderState.cameraRenderState.projectionMatrix;
        var saved = new Matrix4f(projection);
        try {
            physicalCamera$liveHalfTan = halfTan;
            projection.m00((float)(1/(aspect*halfTan))).m11((float)(1/halfTan));
            render.call(delta);
        } finally {
            projection.set(saved);
        }
    }

    @Unique
    private void physicalCamera$beginFullPhoto() {
        double halfTan = CameraClient.pendingFullPhotoHalfTan();
        if (halfTan <= 0 || Minecraft.getInstance().level == null) {
            return;
        }
        var size = CameraClient.pendingNativePhotoSize();
        var device = RenderSystem.getDevice().getDeviceInfo();
        var colorTexture = mainRenderTarget.getColorTexture();
        var depthTexture = mainRenderTarget.getDepthTexture();
        if (colorTexture == null || depthTexture == null) {
            CameraClient.fallbackToViewport(new IllegalStateException("The active renderer has no colour or depth attachment"));
            return;
        }
        GpuFormat color = colorTexture.getFormat();
        int limit = Math.min(device.limits().maxTextureSizeForFormat(color),
                device.limits().maxTextureSizeForFormat(depthTexture.getFormat()));
        if (limit < Math.max(size.width,size.height)) {
            CameraClient.fallbackToViewport(new IllegalStateException("The GPU texture size limit is "+limit));
            return;
        }
        TextureTarget photo;
        try {
            // The depth format is the target's own; only the colour format and the presence of a depth
            // attachment are chosen here.
            photo = new TextureTarget("Dream Studio photo",size.width,size.height,true,color);
        } catch (RuntimeException error) {
            CameraClient.fallbackToViewport(error);
            return;
        }
        var window = gameRenderState.windowRenderState;
        var camera = gameRenderState.levelRenderState.cameraRenderState;
        physicalCamera$screenTarget = mainRenderTarget;
        physicalCamera$screenWidth = window.width;
        physicalCamera$screenHeight = window.height;
        physicalCamera$screenProjection = new Matrix4f(camera.projectionMatrix);
        physicalCamera$photoHalfTan = halfTan;
        mainRenderTarget = photo;
        camera.projectionMatrix.setPerspective((float)(2*Math.atan(physicalCamera$photoHalfTan)),
                size.width/(float)size.height,camera.depthFar,Camera.PROJECTION_Z_NEAR,device.isZZeroToOne());
        window.width = size.width;
        window.height = size.height;
    }

    @ModifyExpressionValue(method = "renderItemInHand", require = 0, at = @At(value = "FIELD",
            target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;isHudHidden:Z"))
    private boolean physicalCamera$showMonitorHands(boolean hudHidden) {
        return hudHidden && !CameraClient.showZ8Monitor();
    }

    @Unique
    private void physicalCamera$restoreScreen() {
        if (physicalCamera$screenTarget == null) {
            return;
        }
        var photo = mainRenderTarget;
        mainRenderTarget = physicalCamera$screenTarget;
        gameRenderState.windowRenderState.width = physicalCamera$screenWidth;
        gameRenderState.windowRenderState.height = physicalCamera$screenHeight;
        gameRenderState.levelRenderState.cameraRenderState.projectionMatrix.set(physicalCamera$screenProjection);
        physicalCamera$screenTarget = null;
        physicalCamera$screenProjection = null;
        physicalCamera$photoHalfTan = 0;
        photo.destroyBuffers();
    }
}
