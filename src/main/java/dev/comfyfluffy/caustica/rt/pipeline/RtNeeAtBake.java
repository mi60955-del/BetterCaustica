package dev.comfyfluffy.caustica.rt.pipeline;

import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.gen.NeeAtBakePushData;
import dev.comfyfluffy.caustica.rt.gen.NeeAtStateData;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * NEE-AT's adaptive emitter distributions: the buffers that hold them and the six-phase bake that rebuilds
 * them once per frame.
 *
 * <p>What is being built, from the previous frame's own shading results:
 *
 * <ul>
 *   <li>a global proxy distribution over every published emitter, weighted by a blend of the emitter's
 *       power (the static prior, so a frame with no history reproduces the distribution the renderer
 *       already used) and how much feedback that emitter accumulated;
 *   <li>a per-tile distribution over the emitters that lit that 8x8 screen tile last frame.
 * </ul>
 *
 * <p>Neither distribution biases the image. The candidate sampler reports the probability of the mixture
 * it drew from and the reservoir divides by it, so the estimate is the same integral the static alias
 * sampler estimated; the distributions only decide how the fixed candidate budget is spent.
 *
 * <p><b>Why stale reads are harmless.</b> The bake reads the feedback and the depth the raygen wrote a
 * frame earlier, and nothing here waits for that frame to finish on the GPU. That is deliberate: the
 * sampler's probability always comes from the same baked distribution it drew from, so a distribution
 * built from slightly stale feedback is still an unbiased distribution, just a slightly worse-informed
 * one. The one real hazard — reading a depth half while another frame writes it — is ruled out by
 * alternating the two halves, so a frame's read source is never its own write target.
 *
 * <p>What is <i>not</i> harmless is the host racing the GPU over memory it has already been handed: the
 * state struct is written by the CPU every frame and read by the GPU several frames later, and the
 * distribution buffers are reallocated when the light count grows. The state therefore comes from a ring
 * of slots ({@link #STATE_RING}, matching the push ring the renderer publishes per frame), and the
 * buffers are only freed once the last frame that could read them has completed.
 */
public final class RtNeeAtBake {
    /** Proxies per light. Mirrored by NEE_AT_PROXY_RATIO in bake.comp.slang. */
    public static final int PROXY_RATIO = 12;
    private static final int TILE_SIZE = 8;
    private static final int LOCAL_SLOTS = 128;
    private static final int SCAN_BLOCK = 64;
    private static final int LIGHT_CAPACITY_STEP = 1024;
    /** Frames the host may write ahead of the GPU; matches RtComposite's push ring. */
    private static final int STATE_RING = 6;
    // NeeAtState.flags bits, mirrored from nee_at.slang.
    private static final int FLAG_LOCAL_HISTORY_VALID = 1;
    // nee_at.slang's phase order. Each phase is a separate dispatch with a barrier between them.
    private static final int PHASE_COLLECT_GLOBAL = 0;
    private static final int PHASE_PROXY_COUNTS = 1;
    private static final int PHASE_SCAN_BLOCKS = 2;
    private static final int PHASE_PROXY_BASES = 3;
    private static final int PHASE_FILL_PROXIES = 4;
    private static final int PHASE_BAKE_LOCAL = 5;

    /** Screen-resolution half of the resources: everything that is rebuilt when the render extent changes. */
    private static final class Screen {
        RtBuffer local;
        RtBuffer pixelFeedback;
        /** Two halves of one allocation: the history this frame reprojects, and the one it writes. */
        RtBuffer depth;
        int width;
        int height;
        int tilesX;
        int tilesY;

        long bytes() {
            return (long) width * height;
        }
    }

    private final RtContext ctx;
    private final RtNeeAtBakePipeline pipeline;
    /**
     * State ring. The raygen reads the published state several frames after the host wrote it, so each
     * frame in flight owns a slot; a single buffer would be overwritten while it is still being read, and
     * a half-updated struct pairs one frame's light count with another frame's addresses.
     */
    private final RtBuffer[] states = new RtBuffer[STATE_RING];
    private int stateSlot;
    private RtBuffer global;
    private RtBuffer blockSums;
    private RtBuffer proxies;
    private RtBuffer lightFeedback;
    private Screen screen;
    private int lightCapacity;
    private int historyFrame = -1;
    private int historyWidth;
    private int historyHeight;
    private int depthParity;
    private boolean historyValid;
    /** Set when the screen buffers were just allocated and hold no usable hand-off state. */
    private boolean screenNeedsClear;
    private int frameIndex;
    private int lightCount;
    private int candidateCount;
    private boolean localEnabled;
    private long stateAddress;
    private boolean destroyed;

    private RtNeeAtBake(RtContext ctx, RtNeeAtBakePipeline pipeline) {
        this.ctx = ctx;
        this.pipeline = pipeline;
    }

    public static RtNeeAtBake create(RtContext ctx) {
        return new RtNeeAtBake(ctx, RtNeeAtBakePipeline.create(ctx));
    }

    /**
     * Publish this frame's distribution state and return the address the raygen reads it through, or 0
     * when there is nothing to distribute.
     */
    public long prepare(int renderW, int renderH, int lightCount, long lightBufferAddress,
                        int candidateCount, boolean localEnabled, float feedbackWeight, int frameIndex) {
        this.frameIndex = frameIndex;
        this.lightCount = lightCount;
        this.candidateCount = candidateCount;
        this.localEnabled = localEnabled;
        if (renderW <= 0 || renderH <= 0 || lightCount <= 0 || lightBufferAddress == 0L) {
            historyValid = false;
            historyFrame = -1;
            stateAddress = 0L;
            return 0L;
        }
        // Feedback describes the pixel's own surface, so it survives a frame only while the extent it was
        // written at is still the extent being sampled.
        historyValid = frameIndex == historyFrame + 1 && renderW == historyWidth
                && renderH == historyHeight;
        historyFrame = frameIndex;
        historyWidth = renderW;
        historyHeight = renderH;

        ensureCapacity(renderW, renderH, lightCount);
        int tilesX = (renderW + TILE_SIZE - 1) / TILE_SIZE;
        int tilesY = (renderH + TILE_SIZE - 1) / TILE_SIZE;
        // Alternating halves: this frame reprojects the one the previous frame wrote.
        depthParity ^= 1;
        stateSlot = (stateSlot + 1) % STATE_RING;
        RtBuffer state = states[stateSlot];

        int flags = localEnabled && historyValid ? FLAG_LOCAL_HISTORY_VALID : 0;
        ByteBuffer bytes = MemoryUtil.memByteBuffer(state.mapped, NeeAtStateData.BYTE_SIZE)
                .order(ByteOrder.nativeOrder());
        new NeeAtStateData(
                global.deviceAddress,
                blockSums.deviceAddress,
                proxies.deviceAddress,
                screen.local.deviceAddress,
                lightFeedback.deviceAddress,
                screen.pixelFeedback.deviceAddress,
                lightCount,
                renderW,
                renderH,
                tilesX,
                tilesY,
                TILE_SIZE,
                LOCAL_SLOTS,
                candidateCount,
                flags,
                LOCAL_TO_GLOBAL_RATIO,
                feedbackWeight,
                frameIndex).write(bytes);
        state.flush(0L, NeeAtStateData.BYTE_SIZE);
        stateAddress = state.deviceAddress;
        return stateAddress;
    }

    /** Fractions of a vertex's candidates taken from the tile distribution, leaving at least one global. */
    private static final float LOCAL_TO_GLOBAL_RATIO = 0.65f;

    public long stateAddress() {
        return stateAddress;
    }

    private void ensureCapacity(int renderW, int renderH, int lightCount) {
        if (states[0] == null) {
            for (int i = 0; i < STATE_RING; i++) {
                states[i] = ctx.createBuffer(NeeAtStateData.BYTE_SIZE, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                        true, "nee-at state " + i);
            }
        }
        if (lightCount > lightCapacity) {
            int capacity = Math.max(LIGHT_CAPACITY_STEP,
                    (lightCount + LIGHT_CAPACITY_STEP - 1) / LIGHT_CAPACITY_STEP * LIGHT_CAPACITY_STEP);
            destroyLightBuffers();
            lightCapacity = capacity;
            // One entry past the last light holds the proxy total, so every light-indexed buffer has one
            // spare entry. Two past it, the feedback buffer holds the unusable picks and the usable total.
            global = ctx.createBuffer((long) (capacity + 1) * 2L * Integer.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false, "nee-at global distribution");
            blockSums = ctx.createBuffer((long) ((capacity + SCAN_BLOCK - 1) / SCAN_BLOCK) * Integer.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false, "nee-at block sums");
            proxies = ctx.createBuffer((long) capacity * PROXY_RATIO * Integer.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false, "nee-at proxies");
            lightFeedback = ctx.createBuffer((long) (capacity + 2) * Integer.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    false, "nee-at light feedback");
        }
        if (screen == null || screen.width != renderW || screen.height != renderH) {
            destroyScreen();
            screen = new Screen();
            screen.width = renderW;
            screen.height = renderH;
            screen.tilesX = (renderW + TILE_SIZE - 1) / TILE_SIZE;
            screen.tilesY = (renderH + TILE_SIZE - 1) / TILE_SIZE;
            long tiles = (long) screen.tilesX * screen.tilesY;
            screen.local = ctx.createBuffer(tiles * LOCAL_SLOTS * 2L * Integer.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false, "nee-at local distributions");
            screen.pixelFeedback = ctx.createBuffer(screen.bytes() * 2L * Integer.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    false, "nee-at pixel feedback");
            screen.depth = ctx.createBuffer(screen.bytes() * 2L * Float.BYTES,
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    false, "nee-at depth history");
            screenNeedsClear = true;
        }
    }

    /**
     * Free a buffer once the last recorded frame that may still read it has completed. The raygen and the
     * bake read these through device addresses a frame or more old, so destroying them here would pull the
     * memory out from under work the GPU has already been handed.
     */
    private void retire(RtBuffer buffer) {
        ctx.gpuExecutor().retireAfterGraphics(ctx.gpuExecutor().latestGraphicsUse(), buffer::destroy);
    }

    private void destroyLightBuffers() {
        if (global != null) {
            retire(global);
            global = null;
        }
        if (blockSums != null) {
            retire(blockSums);
            blockSums = null;
        }
        if (proxies != null) {
            retire(proxies);
            proxies = null;
        }
        if (lightFeedback != null) {
            retire(lightFeedback);
            lightFeedback = null;
        }
        lightCapacity = 0;
    }

    private void destroyScreen() {
        if (screen == null) {
            return;
        }
        retire(screen.local);
        retire(screen.pixelFeedback);
        retire(screen.depth);
        screen = null;
    }

    /**
     * Record the bake. Call once per frame, after whatever writes the guide depth and motion and before
     * the pass that samples the distributions.
     *
     * <p>The feedback buffers are hand-off state, not per-frame scratch: {@code pixelFeedback} is never
     * cleared because the raygen overwrites entries stochastically and a stale entry only ever names a
     * light this frame's sampler can still charge correctly. {@code lightFeedback} is per-frame counts and
     * is cleared here.
     */
    public void record(VkCommandBuffer cmd, MemoryStack stack, RtImage depth, RtImage motion,
                       long lightBufferAddress, long translationAddress, int translationCount,
                       float invGlobalPowerSum) {
        if (screen == null || global == null) {
            return;
        }
        pipeline.setImages(depth.view, motion.view);
        long depthBytes = screen.bytes() * Float.BYTES;
        long historyAddress = screen.depth.deviceAddress + (depthParity == 0 ? depthBytes : 0L);
        long targetAddress = screen.depth.deviceAddress + (depthParity == 0 ? 0L : depthBytes);
        // The counts phase 1 normalises are this frame's, so the buffer starts empty every frame.
        VK10.vkCmdFillBuffer(cmd, lightFeedback.handle, 0L, lightFeedback.size, 0);
        // The hand-off buffers hold their previous contents on purpose, but a freshly allocated set has none:
        // an uninitialised feedback word would name a random light with arbitrary mass, and the tile CDF
        // built from it would wrap its running total.
        if (screenNeedsClear) {
            VK10.vkCmdFillBuffer(cmd, screen.pixelFeedback.handle, 0L, screen.pixelFeedback.size, 0);
            VK10.vkCmdFillBuffer(cmd, screen.depth.handle, 0L, screen.depth.size, 0);
            screenNeedsClear = false;
        }
        // Both fills are transfer-domain writes the first compute phase reads.
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
        int pixels = screen.width * screen.height;
        int tiles = screen.tilesX * screen.tilesY;
        NeeAtBakePushData base = new NeeAtBakePushData(stateAddress, lightBufferAddress,
                translationAddress, historyAddress, targetAddress, PHASE_COLLECT_GLOBAL,
                translationCount, invGlobalPowerSum);
        int lightGroups = (lightCount + SCAN_BLOCK - 1) / SCAN_BLOCK;
        pipeline.dispatchPhase(cmd, stack, atPhase(base, PHASE_COLLECT_GLOBAL), (pixels + SCAN_BLOCK - 1) / SCAN_BLOCK);
        pipeline.dispatchPhase(cmd, stack, atPhase(base, PHASE_PROXY_COUNTS), lightGroups);
        pipeline.dispatchPhase(cmd, stack, atPhase(base, PHASE_SCAN_BLOCKS), 1);
        pipeline.dispatchPhase(cmd, stack, atPhase(base, PHASE_PROXY_BASES), 1);
        pipeline.dispatchPhase(cmd, stack, atPhase(base, PHASE_FILL_PROXIES),
                (lightCount * PROXY_RATIO + SCAN_BLOCK - 1) / SCAN_BLOCK);
        pipeline.dispatchPhase(cmd, stack, atPhase(base, PHASE_BAKE_LOCAL), tiles);
    }

    private static NeeAtBakePushData atPhase(NeeAtBakePushData base, int phase) {
        return new NeeAtBakePushData(base.stateAddress(), base.lightBufferAddress(),
                base.translationAddress(), base.depthHistoryAddress(), base.depthTargetAddress(),
                phase, base.translationCount(), base.invGlobalPowerSum());
    }

    /** Whether the distribution is live this frame, i.e. the raygen should take its candidates from it. */
    public boolean active() {
        return stateAddress != 0L && lightCount > 0;
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        for (int i = 0; i < STATE_RING; i++) {
            if (states[i] != null) {
                states[i].destroy();
                states[i] = null;
            }
        }
        stateAddress = 0L;
        destroyLightBuffers();
        destroyScreen();
        pipeline.destroy();
        destroyed = true;
    }
}
