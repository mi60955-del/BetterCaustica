package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.material.RtMaterialAbi;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher.PackedSection;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;

import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.vkCmdPipelineBarrier2KHR;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;

/** Worker-owned terrain buffer allocation/fill and BLAS preparation. */
final class RtSectionBuilder {
    /** Vertices of one section's foliage geometry are 4-byte aligned and padded to this stride per ring slot. */
    static final long FOLIAGE_RING_STRIDE_ALIGN = 256L;

    private RtSectionBuilder() {
    }

    /** Upload a non-empty packed section and prepare, but do not record, its BLAS build. */
    static PreparedSection prepare(RtContext ctx, PackedSection packed,
                                   RtAccel.OpacityMicromapInput ommInput,
                                   boolean compactBlas,
                                   long key, int sox, int soy, int soz) {
        RtMaterialAbi.requireTriangleParity(packed.material().length,
                packed.indices().length + packed.foliageIndices().length);
        int vertCount = packed.positions().length / 3;
        int asInput = org.lwjgl.vulkan.KHRAccelerationStructure
                .VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
        int storage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        String label = "terrain section " + sox + "," + soy + "," + soz;
        // Resident geometry is device-local. A single mapped staging allocation exists only until
        // the async copy/build completes, avoiding a render-distance-sized host-visible working set.
        RtBuffer positions = null;
        RtBuffer indices = null;
        RtBuffer uvs = null;
        RtBuffer material = null;
        RtBuffer upload = null;
        RtAccel.PreparedBlas blas = null;
        FoliageBlas foliage = null;
        try {
            long positionsBytes = (long) packed.positions().length * Float.BYTES;
            long indicesBytes = (long) packed.indices().length * Integer.BYTES;
            long uvsBytes = (long) packed.uvs().length * Float.BYTES;
            long materialBytes = (long) packed.material().length * Float.BYTES;
            long foliageIdxBytes = (long) packed.foliageIndices().length * Integer.BYTES;
            int transferDst = VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

            positions = ctx.createAsyncBuffer(positionsBytes, asInput | transferDst, false,
                    label + " positions");
            indices = ctx.createAsyncBuffer(indicesBytes, asInput | transferDst, false,
                    label + " indices");
            uvs = ctx.createAsyncBuffer(uvsBytes, storage | transferDst, false, label + " uvs");
            material = ctx.createAsyncBuffer(materialBytes, storage | transferDst, false, label + " material");
            upload = ctx.createUploadBuffer(positionsBytes + indicesBytes + uvsBytes + materialBytes
                            + foliageIdxBytes, label + " upload");

            long cursor = upload.mapped;
            MemoryUtil.memFloatBuffer(cursor, packed.positions().length).put(packed.positions());
            cursor += positionsBytes;
            MemoryUtil.memIntBuffer(cursor, packed.indices().length).put(packed.indices());
            cursor += indicesBytes;
            MemoryUtil.memFloatBuffer(cursor, packed.uvs().length).put(packed.uvs());
            cursor += uvsBytes;
            MemoryUtil.memFloatBuffer(cursor, packed.material().length).put(packed.material());
            cursor += materialBytes;
            MemoryUtil.memIntBuffer(cursor, packed.foliageIndices().length).put(packed.foliageIndices());
            upload.flush();

            // A section that could not be split (nothing but plants in it) still carries its cutout
            // geometry here, so it keeps the micromap the mesher classified.
            RtAccel.OpacityMicromapInput terrainOmm =
                    packed.foliageTris() > 0 ? null : ommInput;
            blas = RtAccel.prepareTerrainBlas(ctx, positions, vertCount, indices,
                    packed.asTris(), terrainOmm, compactBlas, label + " BLAS");
            if (packed.foliageTris() > 0) {
                foliage = prepareFoliage(ctx, packed, upload, label, asInput, transferDst, ommInput);
            }
            return new PreparedSection(key, positions, indices, uvs, material, upload, blas, foliage,
                    packed.triBase(), sox, soy, soz, packed.lights());
        } catch (Throwable t) {
            if (blas != null) {
                destroy(new PreparedSection(key, positions, indices, uvs, material, upload, blas, foliage,
                        packed.triBase(), sox, soy, soz, packed.lights()));
            } else {
                if (foliage != null) foliage.destroy();
                if (upload != null) upload.destroy();
                if (material != null) material.destroy();
                if (uvs != null) uvs.destroy();
                if (indices != null) indices.destroy();
                if (positions != null) positions.destroy();
            }
            throw t;
        }
    }

    /**
     * The cutout geometry's own buffers and the structure that traces it while it stands still. Its
     * vertices are host-visible: the wind rewrites them, and a ring of
     * {@link RtAccel#FOLIAGE_VERTEX_RING} copies keeps a frame from writing the positions its
     * predecessor is still tracing. The index buffer never changes, so it is device-local like the rest
     * of the section. The moving ring slots have no structure yet; the wind allocates each one the first
     * time it writes it, persistently and refittable.
     */
    private static FoliageBlas prepareFoliage(RtContext ctx, PackedSection packed, RtBuffer upload,
                                              String label, int asInput, int transferDst,
                                              RtAccel.OpacityMicromapInput ommInput) {
        int verts = packed.foliagePositions().length / 3;
        long slotBytes = align((long) packed.foliagePositions().length * Float.BYTES,
                FOLIAGE_RING_STRIDE_ALIGN);
        // This structure holds the cutout bucket alone, over its own buffers, but keeps the fixed
        // four-geometry layout: the geometry index is the material index the hit shader reads, so cutout
        // must stay bucket 1 even when the other three are empty.
        int[] foliageTris = new int[RtAccel.TERRAIN_BUCKETS];
        foliageTris[RtAccel.BUCKET_CUTOUT] = packed.foliageTris();
        RtBuffer positions = null;
        RtBuffer indices = null;
        RtAccel.PreparedBlas blas = null;
        try {
            positions = ctx.createBuffer(slotBytes * RtAccel.FOLIAGE_VERTEX_RING, asInput, true,
                    label + " foliage positions");
            indices = ctx.createAsyncBuffer((long) packed.foliageIndices().length * Integer.BYTES,
                    asInput | transferDst, false, label + " foliage indices");
            // Slot 0 starts as the meshed geometry; the static foliage BLAS below traces it, so the wind
            // never writes that slot. Every later frame writes the next slot of the ring.
            MemoryUtil.memFloatBuffer(positions.mapped, packed.foliagePositions().length)
                    .put(packed.foliagePositions());
            positions.flush(0L, slotBytes);
            blas = RtAccel.prepareFoliageBlas(ctx, positions.deviceAddress, verts, indices.deviceAddress,
                    foliageTris, ommInput, label + " foliage BLAS");
            boolean sways = false;
            for (int i = 0, n = packed.foliageSway().length; i < n; i += 2) {
                if (packed.foliageSway()[i] > 0f) {
                    sways = true;
                    break;
                }
            }
            return new FoliageBlas(blas, positions, indices, slotBytes, foliageTris,
                    sways ? packed.foliagePositions() : null,
                    sways ? packed.foliageSway() : null, verts,
                    new FoliageSlot[RtAccel.FOLIAGE_VERTEX_RING], new long[3]);
        } catch (Throwable t) {
            if (blas != null) {
                RtAccel.freeBlasScratch(java.util.List.of(blas));
                blas.accel.destroy();
            }
            if (indices != null) indices.destroy();
            if (positions != null) positions.destroy();
            throw t;
        }
    }

    private static long align(long value, long alignment) {
        return (value + alignment - 1L) & ~(alignment - 1L);
    }

    /** Copy the packed staging allocation into device-local section buffers before the BLAS build. */
    static void recordUpload(VkCommandBuffer cmd, PreparedSection prepared) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
            long srcOffset = 0L;
            copy(cmd, prepared.upload, prepared.positions, srcOffset, region);
            srcOffset += prepared.positions.size;
            copy(cmd, prepared.upload, prepared.indices, srcOffset, region);
            srcOffset += prepared.indices.size;
            copy(cmd, prepared.upload, prepared.uvs, srcOffset, region);
            srcOffset += prepared.uvs.size;
            copy(cmd, prepared.upload, prepared.material, srcOffset, region);
            srcOffset += prepared.material.size;
            if (prepared.foliage != null) {
                copy(cmd, prepared.upload, prepared.foliage.indices, srcOffset, region);
            }

            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack);
            barrier.get(0).sType$Default()
                    .srcStageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                    .srcAccessMask(VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR)
                    // Vertex/index build inputs are shader reads at the AS-build stage. The
                    // ACCELERATION_STRUCTURE_READ access class is for reading AS objects themselves.
                    .dstAccessMask(VK_ACCESS_2_SHADER_READ_BIT);
            VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
            vkCmdPipelineBarrier2KHR(cmd, dependency);
        }
    }

    private static void copy(VkCommandBuffer cmd, RtBuffer upload, RtBuffer destination,
                             long srcOffset, VkBufferCopy.Buffer region) {
        region.get(0).srcOffset(srcOffset).dstOffset(0L).size(destination.size);
        VK10.vkCmdCopyBuffer(cmd, upload.handle, destination.handle, region);
    }

    static void destroy(PreparedSection prepared) {
        if (prepared.foliage != null) {
            prepared.foliage.destroy();
        }
        RtAccel.freeBlasScratch(java.util.List.of(prepared.blas));
        prepared.blas.accel.destroy();
        prepared.upload.destroy();
        prepared.material.destroy();
        prepared.uvs.destroy();
        prepared.indices.destroy();
        prepared.positions.destroy();
    }

    /** Worker-owned native section state paired with its prepared BLAS. {@code lights} = packed
     *  section-local RIS light records (CPU-side, flattened into the global buffer at publish). */
    record PreparedSection(long key, RtBuffer positions, RtBuffer indices, RtBuffer uvs,
                           RtBuffer material, RtBuffer upload, RtAccel.PreparedBlas blas, FoliageBlas foliage,
                           int[] triBase, int sx, int sy, int sz, float[] lights) {
        void releaseUpload() {
            upload.destroy();
        }

        void releaseBuildInputs() {
            indices.destroy();
            positions.destroy();
        }

        PreparedSection withBlas(RtAccel.PreparedBlas replacement) {
            return new PreparedSection(key, positions, indices, uvs, material, upload, replacement, foliage,
                    triBase, sx, sy, sz, lights);
        }
    }

    /**
     * One section's cutout geometry. {@code base} is the meshed (slot-0) vertex array and {@code sway} the
     * matching per-vertex lanes — bend weight and plant wind phase, interleaved — with both null when no
     * vertex of the section can move. {@code slots} holds the persistent updatable structure of each
     * moving ring slot (index 0 is the static meshed slot and stays null), and {@code slotSizes} caches
     * the {structure, build scratch, update scratch} sizes their topology is allocated from.
     */
    record FoliageBlas(RtAccel.PreparedBlas blas, RtBuffer positions, RtBuffer indices, long slotBytes,
                       int[] asTris, float[] base, float[] sway, int verts,
                       FoliageSlot[] slots, long[] slotSizes) {
        void destroy() {
            // The slot structures borrow this section's micromap; release them before its owner.
            for (FoliageSlot slot : slots) {
                if (slot != null) {
                    slot.destroy();
                }
            }
            RtAccel.freeBlasScratch(java.util.List.of(blas));
            blas.accel.destroy();
            indices.destroy();
            positions.destroy();
        }
    }

    /**
     * One ring slot's persistent cutout structure. It is built once with ALLOW_UPDATE and refit in place
     * on every later frame that writes the slot, so a swaying section costs an UPDATE per frame instead
     * of an allocation and a full BUILD. The update scratch lives with the structure: only one frame at a
     * time records a refit into a given slot, and the ring's slot wait guarantees its predecessor has
     * finished reading it. A periodic full BUILD bounds the BVH-quality loss repeated refits cause.
     */
    static final class FoliageSlot {
        /** Updates a slot accepts before it is rebuilt from scratch; each slot is refit once per ring turn. */
        static final int REBUILD_AFTER_UPDATES = 512;

        final RtAccel accel;
        final RtBuffer updateScratch;
        final long buildScratchSize;
        int updatesSinceBuild;

        FoliageSlot(RtAccel.FoliageSlotBuild build) {
            this.accel = build.accel();
            this.updateScratch = build.updateScratch();
            this.buildScratchSize = build.buildScratchSize();
        }

        void destroy() {
            updateScratch.destroy();
            accel.destroy();
        }
    }
}
