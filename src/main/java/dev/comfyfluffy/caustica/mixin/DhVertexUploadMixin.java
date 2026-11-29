package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.client.DhUploadSkip;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * While Caustica traces DH's geometry, DH's raster draw is cancelled and its per-section vertex buffers
 * are never read. DH's bookkeeping (counts, uploaded flag) is kept — its own readiness logic depends on
 * it — while the GPU copy is skipped. Only first uploads are skipped; a buffer that already exists keeps
 * DH's update path, because that section is still being drawn by something.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.render.blaze.wrappers.buffer.BlazeVertexBufferWrapper",
        remap = false)
public abstract class DhVertexUploadMixin {
    @Shadow(remap = false)
    public int vertexCount;
    @Shadow(remap = false)
    public int indexCount;
    @Shadow(remap = false)
    public boolean uploaded;
    @Shadow(remap = false)
    public com.mojang.blaze3d.buffers.GpuBuffer vertexGpuBuffer;

    @Inject(method = "uploadVertexBuffer", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void caustica$skipUnusedUpload(java.nio.ByteBuffer data, int count, CallbackInfo ci) {
        if (vertexGpuBuffer != null || !DhUploadSkip.active()) {
            return;
        }
        vertexCount = count;
        indexCount = (int) (count * 1.5d); // the same bookkeeping DH's own upload performs
        uploaded = true;
        DhUploadSkip.markSkipped();
        ci.cancel();
    }
}
