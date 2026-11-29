package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.GraphicsUse;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.TrackedGraphicsUse;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionTable.SectionGeom;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Wind for the traced plants. A section's cutout geometry is traced from its own acceleration structure
 * (see {@link RtSectionBuilder.FoliageBlas}), so bending a plant means rewriting that section's foliage
 * vertices and updating the structure over them. The topology never changes — the mesher's triangles and
 * indices are fixed and only the wind moves their corners — so each ring slot owns one persistent
 * ALLOW_UPDATE structure that this class refits in place instead of allocating and building a new one
 * every frame. A structure the path tracer reads cannot be written while an earlier frame still traces
 * it, so every frame writes the next slot of the section's vertex ring, refits that slot's structure, and
 * points the section's foliage instance at it; the ring's slot wait covers both the vertices and the
 * refit. The update is periodic: after {@link RtSectionBuilder.FoliageSlot#REBUILD_AFTER_UPDATES} in-place
 * updates the structure is rebuilt from scratch to bound BVH-quality degradation. A section that leaves the
 * radius returns to its static structure and releases its slot structures once it has stood outside long
 * enough, so only the sections the wind is bending hold that memory.
 *
 * <p>Positions live in host-visible memory because the CPU computes the bend: a vertex's displacement
 * depends on its height up its own plant and on the wind phase of the plant it belongs to, both of which
 * the mesher already resolved into the per-vertex lanes the section carries. That is a few hundred
 * multiplies per plant-carrying section — cheaper than a compute dispatch and its barriers.
 *
 * <p>The ring is also where the motion vector comes from. Each frame records the slot it wrote and the
 * slot the frame before it wrote in the section's table entry, so a cutout hit can interpolate the same
 * triangle in both and subtract: the plant corner's own displacement. Without that the terrain guide
 * would report a swaying leaf as static camera motion, and the reconstruct would leave last frame's
 * leaves where they were.
 */
final class RtFoliageSway {
    /** Slot 0 of a section's vertex ring is the meshed geometry the static structure traces; sway uses the rest. */
    private static final int RING = RtAccel.FOLIAGE_VERTEX_RING;
    private static final int SWAY_SLOTS = RING - 1;

    /**
     * Frames a section may stand outside the sway radius before its slot structures are released. Slot
     * structures are allocated on first use, so without a release a walk across the world would leave one
     * structure per ring slot in every plant section it passed through, each resident until the section
     * unloads. The delay keeps a section that sits on the radius edge from allocating and freeing as the
     * player drifts across the boundary.
     */
    private static final int RELEASE_AFTER_FRAMES = 120;

    /**
     * World-space wind bearing, a steady diagonal. Plants lean across it rather than along it, and each
     * one's phase comes from where it stands, so a field ripples instead of moving as one sheet.
     */
    private static final float WIND_X = 0.82f;
    private static final float WIND_Z = -0.57f;

    /**
     * Timeline tokens for the vertex ring, one per slot: a slot is only rewritten once its last reader is
     * done, and a structure released after the wind moved away is destroyed on the same token.
     */
    private final TrackedGraphicsUse[] slotUse = new TrackedGraphicsUse[RING];

    private final List<RtAccel.PreparedBlas> builds = new ArrayList<>();
    /** Ops whose build scratch is transient — a slot's first build and its periodic rebuilds. */
    private final List<RtAccel.PreparedBlas> transientScratch = new ArrayList<>();
    private float[] scratch = new float[0];
    private int cursor;
    private int writtenSlot = -1;

    RtFoliageSway() {
        for (int i = 0; i < RING; i++) {
            slotUse[i] = new TrackedGraphicsUse();
        }
    }

    /**
     * Rewrite and refit every swaying section's foliage for this frame, and return the BLAS operations
     * to record. The caller records them in the same submission as the entity builds and the TLAS build,
     * so the trace of this frame sees the plants where they are now.
     */
    List<RtAccel.PreparedBlas> prepare(RtContext ctx, RtSectionTable table, float camX, float camY, float camZ,
                                       float timeSeconds, float throwBlocks, float period, int radiusBlocks) {
        builds.clear();
        transientScratch.clear();
        writtenSlot = -1;
        boolean enabled = throwBlocks > 0f && period > 0f && radiusBlocks > 0;
        if (!enabled) {
            restoreAll(ctx, table);
            return builds;
        }

        int slot = 1 + cursor;
        cursor = (cursor + 1) % SWAY_SLOTS;
        // This slot's vertices — and the structure this frame refits — are still being read by the frame
        // that wrote it; its token is one ring deep, which the frame pipeline has usually already passed.
        ctx.gpuExecutor().graphicsUseWaiter().await(slotUse[slot]);
        writtenSlot = slot;

        double radiusSquared = (double) radiusBlocks * radiusBlocks;
        float omega = (float) (2.0 * Math.PI / period);
        List<SectionGeom> slots = table.slots;
        for (int i = 0, n = slots.size(); i < n; i++) {
            SectionGeom geom = slots.get(i);
            if (geom == null || geom.foliage == null) {
                continue;
            }
            if (geom.foliage.base() == null) {
                continue; // cutout geometry, but no plants in this section
            }
            double dx = geom.sx + 8 - camX;
            double dy = geom.sy + 8 - camY;
            double dz = geom.sz + 8 - camZ;
            if (dx * dx + dy * dy + dz * dz > radiusSquared) {
                if (geom.swayActive) {
                    restore(table, geom);
                } else if (geom.swayPrevSlot != 0) {
                    settle(table, geom);
                }
                releaseIfIdle(ctx, geom);
                continue;
            }
            RtAccel.PreparedBlas op = build(ctx, table, geom, slot, timeSeconds, omega, throwBlocks);
            if (op != null) {
                builds.add(op);
            }
        }
        return builds;
    }

    /**
     * Displace one section's plants into {@code slot} and refit that slot's structure over them. The
     * slot's structure is allocated on its first use and refreshed with a full BUILD once in a while;
     * every other frame is an in-place UPDATE.
     */
    private RtAccel.PreparedBlas build(RtContext ctx, RtSectionTable table, SectionGeom geom, int slot,
                                       float timeSeconds, float omega, float throwBlocks) {
        RtSectionBuilder.FoliageBlas foliage = geom.foliage;
        float[] base = foliage.base();
        float[] sway = foliage.sway();
        int verts = foliage.verts();
        int needed = verts * 3;
        if (scratch.length < needed) {
            scratch = new float[needed];
        }
        float[] out = scratch;
        displace(base, sway, verts, geom.sx, geom.sz, timeSeconds * omega, throwBlocks, out);

        long offset = (long) slot * foliage.slotBytes();
        long vertexAddress = foliage.positions().deviceAddress + offset;
        MemoryUtil.memFloatBuffer(foliage.positions().mapped + offset, needed).put(out, 0, needed);
        foliage.positions().flush(offset, (long) needed * Float.BYTES);

        RtSectionBuilder.FoliageSlot target = foliage.slots()[slot];
        RtAccel.PreparedBlas op;
        if (target == null) {
            RtAccel.FoliageSlotBuild created = RtAccel.prepareFoliageSlot(ctx, vertexAddress, verts,
                    foliage.indices().deviceAddress, foliage.asTris(), foliage.blas().opacityMicromap(),
                    foliage.slotSizes(), "foliage sway");
            target = new RtSectionBuilder.FoliageSlot(created);
            foliage.slots()[slot] = target;
            transientScratch.add(created.op());
            op = created.op();
        } else if (target.updatesSinceBuild >= RtSectionBuilder.FoliageSlot.REBUILD_AFTER_UPDATES) {
            op = RtAccel.rebuildFoliageSlot(ctx, target.accel, vertexAddress, verts,
                    foliage.indices().deviceAddress, foliage.asTris(), foliage.blas().opacityMicromap(),
                    target.buildScratchSize, "foliage sway");
            transientScratch.add(op);
            target.updatesSinceBuild = 0;
        } else {
            op = RtAccel.refitFoliageSlot(target.accel, target.updateScratch, vertexAddress, verts,
                    foliage.indices().deviceAddress, foliage.asTris(), foliage.blas().opacityMicromap(),
                    "foliage sway");
            target.updatesSinceBuild++;
        }
        table.setFoliageAddress(geom, target.accel.deviceAddress);
        // The ring is what a hit shader reads the previous-frame motion vector from: this frame's slot, and
        // the one the frame before it wrote — 0 when the section was static then.
        geom.swayPrevSlot = geom.swaySlot;
        geom.swaySlot = slot;
        table.writeSway(geom);
        geom.swayActive = true;
        geom.swayIdleFrames = 0;
        return op;
    }

    /**
     * Write one section's displaced vertex positions into {@code out}. {@code base} is the meshed vertex
     * array, {@code sway} its interleaved lanes (bend weight, plant phase), and {@code originX}/originZ the
     * section origin that completes the world position each plant's phase was keyed off.
     *
     * <p>Everything that decides a vertex's displacement comes from those lanes, never from the vertex's own
     * position: two corners of the same plant at the same height move by exactly the same vector. That is
     * what keeps a vanilla cross model's two upright planes swinging as one object instead of shearing into
     * a pair of quads moving against each other.
     */
    static void displace(float[] base, float[] sway, int verts, float originX, float originZ,
                         float t, float throwBlocks, float[] out) {
        float originPhase = originX * 0.37f + originZ * 0.29f;
        for (int v = 0; v < verts; v++) {
            int o = v * 3;
            int s = v * 2;
            float px = base[o];
            float py = base[o + 1];
            float pz = base[o + 2];
            float weight = sway[s];
            if (weight > 0f) {
                // Phase from where the plant stands, so neighbours are not in lockstep, but one value for
                // the whole plant. The two terms are the slow gust and a faster ripple; squaring the weight
                // keeps the base of the stem still.
                float phase = sway[s + 1] + originPhase;
                float gust = (float) Math.sin(phase + t);
                float ripple = (float) Math.sin(phase * 0.7f + t * 2.3f);
                float swing = gust * 0.65f + ripple * 0.35f;
                float amplitude = throwBlocks * weight * weight;
                px += WIND_X * amplitude * swing;
                pz += WIND_Z * amplitude * swing;
                // A stem that leans is no longer its full height: the tip drops by roughly the lean's
                // square over twice the length, which at these angles is a small constant fraction.
                py -= amplitude * 0.25f * Math.abs(swing);
            }
            out[o] = px;
            out[o + 1] = py;
            out[o + 2] = pz;
        }
    }

    /** Point a section back at the structure it was meshed with — out of range, or sway switched off. */
    private void restore(RtSectionTable table, SectionGeom geom) {
        table.setFoliageAddress(geom, geom.foliage.blas().accel.deviceAddress);
        // The frame that straightens a section reports the reverse of the bend it undoes, so the
        // reconstruct carries last frame's leaning leaves onto the geometry that is now traced.
        geom.swayPrevSlot = geom.swaySlot;
        geom.swaySlot = 0;
        table.writeSway(geom);
        geom.swayActive = false;
    }

    /**
     * One frame after a {@link #restore}, forget the bend it undid: the geometry has not moved since, and
     * reporting that displacement again would smear a plant that is now standing still.
     */
    private void settle(RtSectionTable table, SectionGeom geom) {
        geom.swayPrevSlot = 0;
        table.writeSway(geom);
    }

    private void restoreAll(RtContext ctx, RtSectionTable table) {
        for (int i = 0, n = table.slots.size(); i < n; i++) {
            SectionGeom geom = table.slots.get(i);
            if (geom == null) {
                continue;
            }
            if (geom.swayActive) {
                restore(table, geom);
            } else if (geom.swayPrevSlot != 0) {
                settle(table, geom);
            }
            releaseIfIdle(ctx, geom);
        }
    }

    /**
     * Release a section's slot structures once it has stood outside the radius long enough. The table
     * already points such a section back at its static structure and cleared both ring slots, so the only
     * remaining reader is a frame still tracing the structure; the ring slot's own token retires it then.
     */
    private void releaseIfIdle(RtContext ctx, SectionGeom geom) {
        RtSectionBuilder.FoliageBlas foliage = geom.foliage;
        if (foliage == null || foliage.slots() == null) {
            return;
        }
        RtSectionBuilder.FoliageSlot[] slots = foliage.slots();
        boolean allocated = false;
        for (RtSectionBuilder.FoliageSlot slot : slots) {
            if (slot != null) {
                allocated = true;
                break;
            }
        }
        if (!allocated) {
            geom.swayIdleFrames = 0;
            return;
        }
        if (++geom.swayIdleFrames < RELEASE_AFTER_FRAMES) {
            return;
        }
        geom.swayIdleFrames = 0;
        for (int s = 0; s < slots.length; s++) {
            RtSectionBuilder.FoliageSlot slot = slots[s];
            if (slot == null) {
                continue;
            }
            slots[s] = null;
            ctx.gpuExecutor().retireAfterGraphics(slotUse[s], slot::destroy);
        }
    }

    /**
     * Attach this frame to the ring slot it wrote and release the transient scratch of its first builds
     * and periodic rebuilds. Called once the frame has been submitted, so the token means "the GPU has
     * finished with all of it" — including the refits, whose structures and update scratch persist.
     */
    void markGraphicsUse(RtContext ctx, GraphicsUse use) {
        if (writtenSlot >= 0) {
            slotUse[writtenSlot].mark(use);
        }
        for (int i = 0, n = transientScratch.size(); i < n; i++) {
            RtAccel.PreparedBlas op = transientScratch.get(i);
            ctx.gpuExecutor().retireAfterGraphics(use, () -> RtAccel.freeTransientScratch(op));
        }
        transientScratch.clear();
        builds.clear();
    }
}
