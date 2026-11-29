package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionBuilder.PreparedSection;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Mutable GPU section-table state owned by the render thread. This class centralizes the table buffer, slot
 * registry, and published static-instance list here while {@link RtTerrain} retains publication order.
 */
final class RtSectionTable {
    /**
     * Section record: {u64 primAddr, u64 uvAddr, u32 triBase[4], u64 foliageVerts, u64 foliageIdx,
     * u32 foliageStride, u32 foliageSlot, u32 foliagePrevSlot, u32 reserved}. The last four lanes are the
     * wind: the cutout vertex ring and the two slots a hit shader reads a plant's previous-frame position
     * from.
     */
    private static final int SECTION_ENTRY_BYTES = 64;
    RtBuffer buffer;
    int capacity;
    int nextSlot;
    final LongArrayList freeSlots = new LongArrayList();
    final ArrayList<SectionGeom> slots = new ArrayList<>();
    final ArrayList<RtAccel.Instance> instanceList = new ArrayList<>();
    /** One extra instance per section whose cutout geometry lives in its own (movable) BLAS. */
    final ArrayList<RtAccel.Instance> foliageInstances = new ArrayList<>();
    /**
     * The two instance lists as one list, without copying them: the TLAS build and the entity path read
     * this every frame, and both lists change only when sections stream in or out.
     */
    final List<RtAccel.Instance> liveInstances = new java.util.AbstractList<>() {
        @Override
        public RtAccel.Instance get(int index) {
            int base = instanceList.size();
            return index < base ? instanceList.get(index) : foliageInstances.get(index - base);
        }

        @Override
        public int size() {
            return instanceList.size() + foliageInstances.size();
        }
    };
    private final ConcurrentLinkedQueue<Generation> recycledGenerations = new ConcurrentLinkedQueue<>();
    List<RtAccel.Instance> instances;
    private long dirtyStart = Long.MAX_VALUE;
    private long dirtyEnd;

    long address() {
        return buffer.deviceAddress;
    }

    int liveSlotCapacity(List<PreparedSection> prepared,
                         Long2ObjectOpenHashMap<SectionGeom> resident) {
        int needed = nextSlot;
        int free = freeSlots.size();
        for (PreparedSection ps : prepared) {
            SectionGeom prev = resident.get(ps.key());
            if (prev != null && prev.slot >= 0) {
                needed = Math.max(needed, prev.slot + 1);
            } else if (free > 0) {
                free--;
            } else {
                needed++;
            }
        }
        return needed;
    }

    /** Acquire a writable copy-on-write generation and return the previous graphics-owned generation. */
    Generation beginWriteGeneration(RtContext ctx, int minCapacity) {
        int newCapacity = CausticaConfig.Rt.Terrain.SECTION_TABLE_INITIAL_CAPACITY.value();
        newCapacity = Math.max(newCapacity, capacity);
        while (newCapacity < minCapacity) {
            newCapacity <<= 1;
        }
        Generation writable = acquireGeneration(ctx, newCapacity);
        RtBuffer newTable = writable.buffer;
        newCapacity = writable.capacity;
        Generation oldGeneration = buffer == null ? null : new Generation(buffer, capacity);
        int oldCapacity = capacity;
        buffer = newTable;
        capacity = newCapacity;
        if (oldGeneration != null && oldCapacity > 0) {
            MemoryUtil.memCopy(oldGeneration.buffer.mapped, newTable.mapped,
                    (long) oldCapacity * SECTION_ENTRY_BYTES);
            markDirty(0L, (long) oldCapacity * SECTION_ENTRY_BYTES);
        }
        return oldGeneration;
    }

    void ensureEmpty(RtContext ctx) {
        if (buffer == null) {
            int initialCapacity = CausticaConfig.Rt.Terrain.SECTION_TABLE_INITIAL_CAPACITY.value();
            Generation generation = acquireGeneration(ctx, initialCapacity);
            buffer = generation.buffer;
            capacity = generation.capacity;
        }
        if (instances == null) {
            instances = liveInstances;
        }
    }

    Generation detachGeneration() {
        if (buffer == null) {
            return null;
        }
        Generation generation = new Generation(buffer, capacity);
        buffer = null;
        capacity = 0;
        return generation;
    }

    /** Called after this generation's graphics timeline value completes. */
    void recycleGeneration(Generation generation) {
        recycledGenerations.add(generation);
    }

    void destroyRecycledGenerations() {
        Generation generation;
        while ((generation = recycledGenerations.poll()) != null) {
            generation.buffer.destroy();
        }
    }

    private Generation acquireGeneration(RtContext ctx, int minCapacity) {
        Generation generation;
        while ((generation = recycledGenerations.poll()) != null) {
            if (generation.capacity >= minCapacity) {
                return generation;
            }
            ctx.gpuExecutor().retireUnpublished(generation.buffer::destroy);
        }
        int storage = org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        RtBuffer buffer = ctx.createBuffer((long) minCapacity * SECTION_ENTRY_BYTES, storage, true,
                "terrain section table " + minCapacity + " slots");
        return new Generation(buffer, minCapacity);
    }

    record Generation(RtBuffer buffer, int capacity) {
    }

    int allocateSlot() {
        int slot = !freeSlots.isEmpty()
                ? (int) freeSlots.removeLong(freeSlots.size() - 1)
                : nextSlot++;
        while (slots.size() <= slot) {
            slots.add(null);
        }
        return slot;
    }

    void removePublished(Long2ObjectOpenHashMap<SectionGeom> resident,
                         LongOpenHashSet published, SectionGeom geom) {
        SectionGeom current = resident.get(geom.key);
        if (current == geom) {
            resident.remove(geom.key);
        }
        published.remove(geom.key);
        if (geom.instanceIndex >= 0) {
            int removeIndex = geom.instanceIndex;
            int lastIndex = instanceList.size() - 1;
            // A table reset (transient-empty rebuild, or a world teardown that empties the instance list
            // before its owners are cleared) leaves indices that no longer name an entry. The geometry is
            // not in the list any more, so dropping the index is all that remains to do.
            if (removeIndex <= lastIndex) {
                if (removeIndex != lastIndex) {
                    RtAccel.Instance moved = instanceList.get(lastIndex);
                    instanceList.set(removeIndex, moved);
                    slots.get(moved.customIndex()).instanceIndex = removeIndex;
                }
                instanceList.remove(lastIndex);
            }
            geom.instanceIndex = -1;
        }
        // Before the slot is released: the swap-remove resolves the moved instance back through it.
        dropFoliageInstance(geom);
        if (geom.slot >= 0) {
            slots.set(geom.slot, null);
            freeSlots.add(geom.slot);
            geom.slot = -1;
        }
    }

    /**
     * Remove a section's cutout instance. The list is kept dense by moving the last entry into the hole,
     * so the owner of the moved entry has to learn its new index.
     */
    void dropFoliageInstance(SectionGeom geom) {
        int removeIndex = geom.foliageInstanceIndex;
        if (removeIndex < 0) {
            return;
        }
        int lastIndex = foliageInstances.size() - 1;
        if (removeIndex <= lastIndex) {
            if (removeIndex != lastIndex) {
                RtAccel.Instance moved = foliageInstances.get(lastIndex);
                SectionGeom movedGeom = slots.get(moved.customIndex());
                if (movedGeom != null) {
                    movedGeom.foliageInstanceIndex = removeIndex;
                }
                foliageInstances.set(removeIndex, moved);
            }
            foliageInstances.remove(lastIndex);
        }
        geom.foliageInstanceIndex = -1;
    }

    void write(SectionGeom geom) {
        long offset = (long) geom.slot * SECTION_ENTRY_BYTES;
        long base = buffer.mapped + offset;
        MemoryUtil.memPutLong(base, geom.material.deviceAddress);
        MemoryUtil.memPutLong(base + 8, geom.uvs.deviceAddress);
        MemoryUtil.memPutInt(base + 16, geom.triBase[0]);
        MemoryUtil.memPutInt(base + 20, geom.triBase[1]);
        MemoryUtil.memPutInt(base + 24, geom.triBase[2]);
        MemoryUtil.memPutInt(base + 28, geom.triBase[3]);
        RtSectionBuilder.FoliageBlas foliage = geom.foliage;
        MemoryUtil.memPutLong(base + 32, foliage != null ? foliage.positions().deviceAddress : 0L);
        MemoryUtil.memPutLong(base + 40, foliage != null ? foliage.indices().deviceAddress : 0L);
        MemoryUtil.memPutInt(base + 48, foliage != null ? (int) foliage.slotBytes() : 0);
        MemoryUtil.memPutInt(base + 52, geom.swaySlot);
        MemoryUtil.memPutInt(base + 56, geom.swayPrevSlot);
        MemoryUtil.memPutInt(base + 60, 0);
        markDirty(offset, SECTION_ENTRY_BYTES);
    }

    /**
     * Repoint a section's wind lanes at the ring slots its plants were written into this frame and last
     * frame. Called per frame for every section the wind moves, so it touches only those two lanes.
     */
    void writeSway(SectionGeom geom) {
        if (buffer == null || geom.slot < 0) {
            return;
        }
        long offset = (long) geom.slot * SECTION_ENTRY_BYTES + 52L;
        long base = buffer.mapped + offset;
        MemoryUtil.memPutInt(base, geom.swaySlot);
        MemoryUtil.memPutInt(base + 4, geom.swayPrevSlot);
        markDirty(offset, 8L);
    }

    /** Publish every copy/patch made to the writable generation with one VMA flush. */
    void flushWrites() {
        if (dirtyStart == Long.MAX_VALUE) {
            return;
        }
        buffer.flush(dirtyStart, dirtyEnd - dirtyStart);
        dirtyStart = Long.MAX_VALUE;
        dirtyEnd = 0L;
    }

    private void markDirty(long offset, long length) {
        dirtyStart = Math.min(dirtyStart, offset);
        dirtyEnd = Math.max(dirtyEnd, offset + length);
    }

    RtAccel.Instance instanceFor(SectionGeom geom, int rbx, int rby, int rbz) {
        float[] xform = {1, 0, 0, geom.sx - rbx, 0, 1, 0, geom.sy - rby,
                0, 0, 1, geom.sz - rbz};
        return new RtAccel.Instance(xform, geom.blas.deviceAddress, geom.slot);
    }

    /** The same transform as {@link #instanceFor}, over the section's cutout acceleration structure. */
    RtAccel.Instance foliageInstanceFor(SectionGeom geom, int rbx, int rby, int rbz) {
        float[] xform = {1, 0, 0, geom.sx - rbx, 0, 1, 0, geom.sy - rby,
                0, 0, 1, geom.sz - rbz};
        return new RtAccel.Instance(xform, geom.foliageAddress, geom.slot);
    }

    /** Point a section's foliage instance at the acceleration structure that currently holds its plants. */
    void setFoliageAddress(SectionGeom geom, long address) {
        geom.foliageAddress = address;
        int index = geom.foliageInstanceIndex;
        if (index >= 0 && index < foliageInstances.size()) {
            RtAccel.Instance current = foliageInstances.get(index);
            foliageInstances.set(index, new RtAccel.Instance(current.transform3x4(), address,
                    current.customIndex(), current.mask(), current.sbtRecordOffset()));
        }
    }

    /** GPU residency for one section: shader attributes + compacted BLAS + world section origin. */
    static final class SectionGeom {
        final long key;
        final RtBuffer uvs;
        final RtBuffer material;
        final RtAccel blas;
        final int[] triBase;
        final int sx;
        final int sy;
        final int sz;
        /** Packed section-local RIS light records (possibly empty); flattened at publish. */
        final float[] lights;
        /** The section's cutout geometry, in its own acceleration structure; null when it has none. */
        final RtSectionBuilder.FoliageBlas foliage;
        int slot = -1;
        int instanceIndex = -1;
        int foliageInstanceIndex = -1;
        /** The acceleration structure the foliage instance currently references. */
        long foliageAddress;
        /**
         * Ring slot holding this frame's cutout vertices; 0 is the geometry as meshed, so 0 means the
         * section's plants are not bent this frame.
         */
        int swaySlot;
        /**
         * Ring slot holding the cutout vertices the previous frame traced; 0 means it was static then.
         * A hit interpolates this slot to learn how far its corner moved.
         */
        int swayPrevSlot;
        /** True while this section's foliage is rebuilt every frame for the wind. */
        boolean swayActive;
        /**
         * Frames this section has stood outside the sway radius with slot structures still allocated.
         * Drives their release with hysteresis, so lingering at the radius edge does not reallocate.
         */
        int swayIdleFrames;

        SectionGeom(long key, RtBuffer uvs, RtBuffer material,
                    RtAccel blas, int[] triBase, int sx, int sy, int sz, float[] lights) {
            this(key, uvs, material, blas, null, triBase, sx, sy, sz, lights);
        }

        SectionGeom(long key, RtBuffer uvs, RtBuffer material, RtAccel blas,
                    RtSectionBuilder.FoliageBlas foliage, int[] triBase, int sx, int sy, int sz,
                    float[] lights) {
            this.key = key;
            this.uvs = uvs;
            this.material = material;
            this.blas = blas;
            this.foliage = foliage;
            this.foliageAddress = foliage != null ? foliage.blas().accel.deviceAddress : 0L;
            this.triBase = triBase;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.lights = lights;
        }

        void destroy() {
            blas.destroy();
            material.destroy();
            uvs.destroy();
            if (foliage != null) {
                foliage.destroy();
            }
        }
    }
}
