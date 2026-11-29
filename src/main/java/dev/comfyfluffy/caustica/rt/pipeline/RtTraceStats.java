package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkMemoryBarrier;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The indirect trace's per-frame counters: how many pixels it traced, how many emitter shadow rays those
 * pixels cast, and how the two reservoir layers fared. The shaders update a small device buffer with
 * atomics; this class copies it into a ring slot and latches the slot once its frame's graphics timeline
 * value has completed, the same one-frame-delayed readback {@link RtFocusProbe} uses for its meter.
 *
 * <p>The counters answer questions the CPU-side frame stats cannot: the primary layer's failure rate (a
 * shadow ray traced and fully occluded), how often the backup layer rescued such a pixel, and the mean
 * shadow rays per traced pixel. The last one is the honest cost of the emitter NEE: it counts the rays
 * actually cast, including the ones {@code lights.shadow-skip-depth} removes, rather than deriving a
 * count from the configured sample budget.
 */
public final class RtTraceStats {
    /** Counter order shared with {@code bindings.slang}'s TRACE_STAT_* constants. */
    public static final int PIXELS = 0;
    public static final int SHADOW_RAYS = 1;
    public static final int PRIMARY_TESTED = 2;
    public static final int PRIMARY_FAILED = 3;
    public static final int BACKUP_RESCUED = 4;

    private static final int COUNTERS = 5;
    private static final long BYTES = (long) COUNTERS * Integer.BYTES;
    private static final int RING = 6;

    private static final class ReadbackSlot {
        final RtBuffer buffer;
        final RtGpuExecutor.TrackedGraphicsUse graphicsUse = new RtGpuExecutor.TrackedGraphicsUse();
        boolean armed;

        ReadbackSlot(RtBuffer buffer) {
            this.buffer = buffer;
        }
    }

    private final RtBuffer device;
    private final ReadbackSlot[] readbacks;
    private int readbackIndex;
    private ReadbackSlot pending;
    /** Whether this frame's copy was recorded, so a frame that skipped the trace never arms a slot. */
    private boolean copied;
    private final long[] completed = new long[COUNTERS];

    private RtTraceStats(RtBuffer device, ReadbackSlot[] readbacks) {
        this.device = device;
        this.readbacks = readbacks;
    }

    public static RtTraceStats create(RtContext ctx) {
        RtBuffer deviceBuffer = ctx.createBuffer(BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                        | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                        | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                false, "trace stats");
        ReadbackSlot[] slots = new ReadbackSlot[RING];
        for (int i = 0; i < RING; i++) {
            slots[i] = new ReadbackSlot(ctx.createReadbackBuffer(BYTES, "trace stats readback " + i));
        }
        return new RtTraceStats(deviceBuffer, slots);
    }

    /** Device address the trace writes its counters through. */
    public long deviceAddress() {
        return device.deviceAddress;
    }

    /** Zero this frame's counters. The fill must complete before the indirect raygen's atomics land. */
    public void recordClear(VkCommandBuffer cmd, MemoryStack stack) {
        VK10.vkCmdFillBuffer(cmd, device.handle, 0L, BYTES, 0);
        VkMemoryBarrier.Buffer cleared = VkMemoryBarrier.calloc(1, stack);
        cleared.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, cleared, null, null);
    }

    /**
     * Copy this frame's counters into its ring slot. Raygen writes are shader writes like any other, but no
     * compute stage covers them, so the source stage is ALL_COMMANDS and the access is SHADER_WRITE.
     */
    public void recordReadback(VkCommandBuffer cmd, MemoryStack stack) {
        if (pending == null) {
            return;
        }
        VkBufferMemoryBarrier.Buffer toTransfer = VkBufferMemoryBarrier.calloc(1, stack);
        toTransfer.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .buffer(device.handle).offset(0L).size(BYTES);
        VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, toTransfer, null);
        VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack)
                .srcOffset(0L).dstOffset(0L).size(BYTES);
        VK10.vkCmdCopyBuffer(cmd, device.handle, pending.buffer.handle, copy);
        copied = true;
    }

    /** Arm the slot this frame copied into, once the command buffer has been accepted for submission. */
    public void markReadbackUse(RtGpuExecutor.GraphicsUse graphicsUse) {
        if (pending == null || !copied) {
            return;
        }
        pending.armed = true;
        pending.graphicsUse.mark(graphicsUse);
        pending = null;
        copied = false;
    }

    /** Advance the ring and latch whichever completed slot holds the previous frame's counters. */
    public void beginFrame(RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter) {
        pending = null;
        copied = false;
        readbackIndex = (readbackIndex + 1) % readbacks.length;
        ReadbackSlot slot = readbacks[readbackIndex];
        graphicsUseWaiter.await(slot.graphicsUse);
        if (slot.armed) {
            slot.buffer.invalidate();
            ByteBuffer read = MemoryUtil.memByteBuffer(slot.buffer.mapped, (int) BYTES)
                    .order(ByteOrder.nativeOrder());
            for (int i = 0; i < COUNTERS; i++) {
                completed[i] = Integer.toUnsignedLong(read.getInt(i * Integer.BYTES));
            }
        }
        slot.armed = false;
        pending = slot;
    }

    /**
     * Pixels the indirect dispatch traced to the end of their queue. Pixels dropped by the subsample gate
     * or ended by the probe early-out record nothing, so the mean below stays per traced pixel.
     */
    public long pixels() {
        return completed[PIXELS];
    }

    /** Shadow rays cast by those pixels, including the RIS layers' and the celestial NEE's. */
    public long shadowRays() {
        return completed[SHADOW_RAYS];
    }

    /**
     * Write-back pixels whose primary-layer shadow ray was traced and fully occluded, in basis points of
     * those pixels. Zero when no primary ray was traced, so a frame with no emitters reports no failure
     * rather than 100%.
     */
    public long primaryFailBasisPoints() {
        long tested = completed[PRIMARY_TESTED];
        return tested == 0L ? 0L : Math.round(10000.0 * completed[PRIMARY_FAILED] / tested);
    }

    /**
     * Primary failures the backup layer turned into visible light, in basis points of those failures.
     * Zero when the primary never failed: there was nothing to rescue.
     */
    public long backupRescueBasisPoints() {
        long failed = completed[PRIMARY_FAILED];
        return failed == 0L ? 0L : Math.round(10000.0 * completed[BACKUP_RESCUED] / failed);
    }

    /** Mean shadow rays per traced pixel, in thousandths, so the CSV column stays an integer. */
    public long shadowRaysMilliPerPixel() {
        long traced = completed[PIXELS];
        return traced == 0L ? 0L : Math.round(1000.0 * completed[SHADOW_RAYS] / traced);
    }

    /** Forget every completed sample: used when the render size or the trace itself is rebuilt. */
    public void reset() {
        for (ReadbackSlot slot : readbacks) {
            slot.armed = false;
        }
        pending = null;
        copied = false;
        java.util.Arrays.fill(completed, 0L);
    }

    public void destroy() {
        device.destroy();
        for (ReadbackSlot slot : readbacks) {
            slot.buffer.destroy();
        }
    }
}
