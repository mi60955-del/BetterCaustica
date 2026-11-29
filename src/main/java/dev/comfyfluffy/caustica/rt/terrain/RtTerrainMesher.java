package dev.comfyfluffy.caustica.rt.terrain;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtDeviceBringup;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.material.RtMaterialAbi;
import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.fabricmc.fabric.api.client.renderer.v1.Renderer;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.SpriteFinder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;

final class RtTerrainMesher {
    private static final float[] EMPTY_POSITIONS = new float[0];
    private static final int[] EMPTY_INDICES = new int[0];
    private static final float[] EMPTY_SWAY = new float[0];

    /** world_common.slang {@code TERRAIN_PRIM_THIN_DIELECTRIC}: this translucent face bounds no volume. */
    private static final int TERRAIN_PRIM_THIN_DIELECTRIC = 2;

    /**
     * Reusable per-worker-thread meshing state. The mesh + captures are reset between tasks so their
     * backing arrays amortize across sections instead of re-growing per task. Everything the result carries out —
     * {@link PackedSection}, OMM data — is copied out of this state before the job returns, so reuse on
     * the next task cannot corrupt a queued result. The Fabric block emitter is also thread-confined and
     * reused; the fluid renderer stays per-task because it captures the dispatch context's model set.
     */
    static final class WorkerTessState {
        final QuadCapture capture = new QuadCapture();
        final QuadEmitter blockEmitter = Renderer.get().quadEmitter(capture::putFabric);
        final RandomSource blockRandom = RandomSource.createThreadLocalInstance(0L);
        final FluidCapture fluidCapture = new FluidCapture();
        final SectionMesh mesh = new SectionMesh();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        void reset(BlockColors blockColors, SpriteFinder blockSpriteFinder) {
            capture.blockColors = blockColors;
            capture.spriteFinder = blockSpriteFinder;
            capture.discardBlock(); // defensive: a prior job's throw could leave buffered quads
            fluidCapture.reset();
            mesh.reset();
        }
    }

    static final ThreadLocal<WorkerTessState> WORKER_TESS = ThreadLocal.withInitial(WorkerTessState::new);

    /**
     * Tessellate one section to a section-local CPU mesh and precompute pure-CPU sidecar data such as
     * the terrain opacity micromap. <b>Pure CPU + snapshot reads only</b> — no Vulkan, no shared mutable
     * state — so this is the unit a worker thread runs. The task captures one immutable material snapshot
     * and writes its IDs directly; publication performs no resource lookup or primitive-buffer patch.
     * Returns the mesh (possibly empty — caller checks {@code idx}).
     */
    static CpuSection buildCpuSection(BlockAndTintGetter region, BlockStateModelSet modelSet,
                                              QuadEmitter blockEmitter, RandomSource blockRandom,
                                              QuadCapture capture,
                                              FluidRenderer fluidRenderer, FluidCapture fluidCapture,
                                              SectionMesh mesh, BlockPos.MutableBlockPos m,
                                              RtMaterialRegistry.Snapshot materials,
                                              int scx, int scy, int scz) {
        capture.materials = materials;
        fluidCapture.materials = materials;
        tessellate(region, modelSet, blockEmitter, blockRandom, capture,
                fluidRenderer, fluidCapture, mesh, m, scx, scy, scz);
        if (mesh.isEmpty()) {
            return new CpuSection(null, null);
        }
        // RIS emitter-NEE light collection — BEFORE packing: it also stamps NEE membership into the prim
        // records, which packSection then copies out. Opaque, cutout and translucent can all emit — a
        // translucent quad carries its own block light (the nether portal burns at level 11) — while water
        // never does (lava lives in the opaque bucket).
        //
        // Unconditional: the records are part of the section's geometry, not of a frame's settings. The
        // per-quad loop is a material-id read that early-outs for non-emissive materials, and the grid
        // scan runs only on quads that emit, so a section with nothing to sample pays almost nothing.
        // Whether these records are published and sampled is decided per frame (RtTerrain's hierarchy
        // gate and lights.ris-candidates), which is what lets the switch take effect on resident
        // sections instead of waiting for a block edit to re-mesh them.
        FloatArrayList collected = new FloatArrayList();
        float minFill = CausticaConfig.Rt.Lights.MIN_FILL_RATIO.value();
        collectLights(collected, mesh.opaque, materials, minFill);
        collectLights(collected, mesh.cutout, materials, minFill);
        collectLights(collected, mesh.translucent, materials, minFill);
        float[] lights = collected.isEmpty() ? EMPTY_LIGHTS : collected.toFloatArray();
        Geom cutout = mesh.cutoutOrEmpty();
        RtAccel.OpacityMicromapInput ommInput =
                RtTerrainOmm.buildInput(cutout.triCount(), cutout.cornerUv.elements(),
                        cutout.ommSprites.elements(), cutout.ommSprites.size());
        return new CpuSection(packSection(mesh, lights), ommInput);
    }

    private static final float[] EMPTY_LIGHTS = new float[0];

    private static void collectLights(FloatArrayList out, Geom geom,
                                      RtMaterialRegistry.Snapshot materials, float minFillRatio) {
        if (geom != null && !geom.idx.isEmpty()) {
            RtLightCollector.collectBucket(out, geom.verts, geom.prim, geom.cornerUv,
                    geom.ommSprites.elements(), materials, minFillRatio);
        }
    }

    private static PackedSection packSection(SectionMesh mesh, float[] lights) {
        Geom[] buckets = mesh.buckets(); // { solid, cutout, translucent, water }, indexed by RtAccel.BUCKET_*
        Geom cutoutGeom = buckets[RtAccel.BUCKET_CUTOUT];
        int cutoutTris = cutoutGeom.triCount();
        int cutoutVerts = cutoutGeom.verts.size() / 3;
        int totalTris = 0;
        for (Geom bucket : buckets) {
            totalTris += bucket.triCount();
        }
        // A section can hold nothing but plants (its floor lies in the section below). Splitting then
        // would leave the static index buffer empty, and a zero-triangle acceleration structure has no
        // valid size to allocate. Those sections keep the unsplit layout and simply do not sway.
        boolean splitCutout = cutoutTris > 0 && totalTris > cutoutTris;
        int vertFloats = 0, idxCount = 0, uvFloats = 0, primFloats = 0, triCount = 0;
        int[] bucketTris = new int[buckets.length];
        int[] asTris = new int[buckets.length];
        for (int b = 0; b < buckets.length; b++) {
            vertFloats += buckets[b].verts.size();
            uvFloats += buckets[b].cornerUv.size();
            primFloats += buckets[b].prim.size();
            bucketTris[b] = buckets[b].triCount();
            triCount += bucketTris[b];
            // The cutout bucket is traced from its own acceleration structure, so this one stops at the
            // other three; its own ranges are expressed against its own buffers below.
            if (b != RtAccel.BUCKET_CUTOUT || !splitCutout) {
                idxCount += buckets[b].idx.size();
                asTris[b] = bucketTris[b];
            }
        }
        RtMaterialAbi.requireTriangleParity(primFloats, idxCount + (splitCutout ? cutoutTris * 3 : 0));

        float[] positions = new float[vertFloats];
        int[] indices = new int[idxCount];
        float[] uvs = new float[uvFloats];
        float[] material = new float[primFloats];
        int[] triBase = new int[buckets.length];
        int posOff = 0, idxOff = 0, uvOff = 0, matOff = 0, vertBase = 0, triAcc = 0;
        int cutoutVertOffset = 0;
        for (int b = 0; b < buckets.length; b++) {
            Geom geom = buckets[b];
            triBase[b] = triAcc;
            int vertSize = geom.verts.size();
            if (b == RtAccel.BUCKET_CUTOUT) {
                cutoutVertOffset = posOff;
            }
            System.arraycopy(geom.verts.elements(), 0, positions, posOff, vertSize);
            if (b != RtAccel.BUCKET_CUTOUT || !splitCutout) {
                int idxSize = geom.idx.size();
                int[] gi = geom.idx.elements();
                if (vertBase == 0) {
                    System.arraycopy(gi, 0, indices, idxOff, idxSize);
                } else {
                    for (int i = 0; i < idxSize; i++) {
                        indices[idxOff + i] = gi[i] + vertBase;
                    }
                }
                idxOff += idxSize;
            }
            int uvSize = geom.cornerUv.size();
            System.arraycopy(geom.cornerUv.elements(), 0, uvs, uvOff, uvSize);
            int matSize = geom.prim.size();
            System.arraycopy(geom.prim.elements(), 0, material, matOff, matSize);
            posOff += vertSize;
            uvOff += uvSize;
            matOff += matSize;
            vertBase += vertSize / 3;
            triAcc += bucketTris[b];
        }

        // The cutout bucket's own vertex/index space: its indices are already 0-based against its own
        // vertices, so a straight copy of both is all the separate geometry needs.
        if (!splitCutout) {
            return new PackedSection(positions, indices, uvs, material, asTris, triBase, lights,
                    EMPTY_POSITIONS, EMPTY_INDICES, EMPTY_SWAY);
        }
        float[] foliagePositions = new float[cutoutVerts * 3];
        System.arraycopy(positions, cutoutVertOffset, foliagePositions, 0, foliagePositions.length);
        int[] foliageIndices = new int[cutoutTris * 3];
        System.arraycopy(buckets[RtAccel.BUCKET_CUTOUT].idx.elements(), 0, foliageIndices, 0,
                foliageIndices.length);
        float[] foliageSway = new float[cutoutVerts * 2];
        FloatArrayList weights = cutoutGeom.sway;
        for (int i = 0, n = Math.min(foliageSway.length, weights.size()); i < n; i++) {
            foliageSway[i] = weights.getFloat(i);
        }
        return new PackedSection(positions, indices, uvs, material, asTris, triBase, lights,
                foliagePositions, foliageIndices, foliageSway);
    }

    private static void tessellate(BlockAndTintGetter region, BlockStateModelSet modelSet,
                                   QuadEmitter blockEmitter, RandomSource blockRandom, QuadCapture capture,
                                   FluidRenderer fluidRenderer, FluidCapture fluidCapture,
                                   SectionMesh mesh, BlockPos.MutableBlockPos m, int scx, int scy, int scz) {
        int sox = scx << 4, soy = scy << 4, soz = scz << 4;
        capture.cur = mesh;
        capture.view = region;
        fluidCapture.cur = mesh;
        for (int lx = 0; lx < 16; lx++) {
            for (int ly = 0; ly < 16; ly++) {
                for (int lz = 0; lz < 16; lz++) {
                    int wx = sox + lx, wy = soy + ly, wz = soz + lz;
                    m.set(wx, wy, wz);
                    BlockState state = region.getBlockState(m);
                    if (state.isAir()) {
                        continue;
                    }
                    // Fluids (water/lava, incl. waterlogged blocks): separate mesher, INVISIBLE render
                    // shape, so handled independently of the block model below. Emits section-local
                    // coords + atlas sprite UVs straight into the capturing consumer. Lava's block light
                    // (15) rides the emission channel (water emits 0).
                    FluidState fluid = state.getFluidState();
                    if (!fluid.isEmpty()) {
                        fluidCapture.emission = state.getLightEmission() / 15f;
                        // Water is the dielectric fluid; lava stays an opaque emitter. Tagged per-prim
                        // so the path tracer can branch (see emitQuad).
                        fluidCapture.water = fluid.is(FluidTags.WATER);
                        RtFluidMesher.tesselate(region, m, fluidCapture, fluidRenderer.fluidModels, state, fluid);
                    }
                    if (state.getRenderShape() != RenderShape.MODEL) {
                        continue;
                    }
                    BlockStateModel model = modelSet.get(state);
                    if (model == null) {
                        continue;
                    }
                    capture.state = state;
                    capture.pos = m;
                    Vec3 offset = state.getOffset(m);
                    capture.originX = lx + (float) offset.x;
                    capture.originY = ly + (float) offset.y;
                    capture.originZ = lz + (float) offset.z;
                    blockRandom.setSeed(state.getSeed(m));
                    model.emitQuads(blockEmitter, region, m, state, blockRandom, capture.cullTest);
                    capture.flushBlock(); // resolve coplanar ties (grass overlay / cross faces), then emit
                }
            }
        }
    }


    /** Pure-CPU worker result: tessellated mesh plus optional opacity micromap input for its cutout bucket. */
    record CpuSection(PackedSection packed, RtAccel.OpacityMicromapInput opacityMicromap) {
    }

    /**
     * Worker-packed terrain payload; native preparation allocates buffers and bulk-copies these arrays.
     * {@code lights} = packed section-local RIS light records (possibly empty), CPU-side only.
     *
     * <p>{@code indices} carries the solid, translucent and water buckets only: the cutout bucket's
     * triangles live in {@code foliageIndices}/{@code foliagePositions} instead, because they are the one
     * part of a section that moves with the wind and so needs its own acceleration structure. {@code asTris}
     * are the build ranges that match ({@code asTris[CUTOUT] == 0}), while {@code triBase} keeps the full
     * four-bucket primitive numbering the hit shader reads. {@code foliageSway} carries two lanes per
     * foliage vertex: the bend weight (0 at the plant's base, 1 at the tip of a fully grown one, 0 for
     * cutout geometry that is not a plant) and the plant's wind phase, constant over one plant.
     */
    record PackedSection(float[] positions, int[] indices, float[] uvs, float[] material,
                         int[] asTris, int[] triBase, float[] lights,
                         float[] foliagePositions, int[] foliageIndices, float[] foliageSway) {
        int foliageTris() {
            return foliageIndices.length / 3;
        }
    }


    /**
     * Transient CPU accumulator for one section's quads while tessellating. Split into per-material geometry
     * buckets so the BLAS can flag solid blocks {@code VK_GEOMETRY_OPAQUE_BIT}, keep true alpha cutout in
     * an any-hit bucket, and route translucent/water through closest-hit-only records for radiance but
     * any-hit records for shadow tint/pass-through. The buckets are concatenated in {@code BUCKET_*} order
     * into the packed section buffers during preparation, so each geometry's triangles occupy a contiguous range.
     */
    private static final class SectionMesh {
        // Conservative worker-side starting capacities. These trade a little transient RAM for avoiding the
        // repeated grow/copy ladder on normal terrain sections.
        private static final int OPAQUE_TRI_CAP = 768;
        private static final int CUTOUT_TRI_CAP = 256;
        private static final int TRANSLUCENT_TRI_CAP = 64;
        private static final int WATER_TRI_CAP = 128;
        // One bucket per fixed RtAccel terrain geometry: solid, cutout, translucent, water.
        private static final Geom EMPTY_GEOM = new Geom(0);
        Geom opaque;
        Geom cutout;
        Geom translucent;
        Geom water;
        private final Geom[] buckets = new Geom[RtAccel.TERRAIN_BUCKETS];

        Geom[] buckets() {
            buckets[RtAccel.BUCKET_SOLID] = geomOrEmpty(opaque);
            buckets[RtAccel.BUCKET_CUTOUT] = geomOrEmpty(cutout);
            buckets[RtAccel.BUCKET_TRANSLUCENT] = geomOrEmpty(translucent);
            buckets[RtAccel.BUCKET_WATER] = geomOrEmpty(water);
            return buckets;
        }

        Geom cutoutOrEmpty() {
            return geomOrEmpty(cutout);
        }

        Geom opaque() {
            return opaque != null ? opaque : (opaque = new Geom(OPAQUE_TRI_CAP));
        }

        Geom cutout() {
            return cutout != null ? cutout : (cutout = new Geom(CUTOUT_TRI_CAP));
        }

        Geom translucent() {
            return translucent != null ? translucent : (translucent = new Geom(TRANSLUCENT_TRI_CAP));
        }

        Geom water() {
            return water != null ? water : (water = new Geom(WATER_TRI_CAP));
        }

        private static Geom geomOrEmpty(Geom geom) {
            return geom != null ? geom : EMPTY_GEOM;
        }

        boolean isEmpty() {
            return (opaque == null || opaque.idx.isEmpty())
                    && (cutout == null || cutout.idx.isEmpty())
                    && (translucent == null || translucent.idx.isEmpty())
                    && (water == null || water.idx.isEmpty());
        }

        /** Empty the buckets keeping their backing arrays — the mesh is reused across jobs per worker thread. */
        void reset() {
            resetGeom(opaque);
            resetGeom(cutout);
            resetGeom(translucent);
            resetGeom(water);
        }

        private static void resetGeom(Geom geom) {
            if (geom != null) {
                geom.reset();
            }
        }
    }

    /** One geometry bucket's packed, section-local mesh data. */
    private static final class Geom {
        final FloatArrayList verts;
        final IntArrayList idx;
        // Lever B: per-triangle corner UVs in primitive order — 6 floats/triangle (3 corners x u,v),
        // aligned with `idx`'s triangle order so the hit shader reads cornerUv[3*pid + k] directly with no
        // index->vertex-UV gather. The index buffer is still emitted (above) for the BLAS build.
        final FloatArrayList cornerUv;
        // 12 lanes/triangle: normal float4, tint float4, then TerrainPrim's uint material metadata.
        final FloatArrayList prim;
        // One sprite per triangle for opacity micromap classification.
        final SpriteList ommSprites;
        // Two lanes per vertex, parallel to {@link #verts}: the bend weight, then the plant's wind phase.
        // Only the cutout bucket fills this; the others leave it empty because nothing else in a section
        // moves. Both are constant across a quad's neighbours of the same plant, which is what keeps a
        // cross model's two upright planes swinging as one object instead of shearing apart.
        final FloatArrayList sway;

        Geom(int triCapacity) {
            int cap = Math.max(2, triCapacity);
            int quadCapacity = (cap + 1) >>> 1;
            verts = new FloatArrayList(quadCapacity * 12); // 4 xyz vertices per quad
            idx = new IntArrayList(cap * 3);
            cornerUv = new FloatArrayList(cap * 6);
            prim = new FloatArrayList(cap * 12);
            ommSprites = new SpriteList(cap);
            sway = new FloatArrayList(quadCapacity * 8);
        }

        int triCount() {
            return idx.size() / 3;
        }

        void reset() {
            verts.clear();       // fastutil clear() keeps the backing array
            idx.clear();
            cornerUv.clear();
            prim.clear();
            ommSprites.clear();
            sway.clear();
        }
    }

    /** Minimal growable sprite array for the worker path; avoids ArrayList object churn and per-copy gets. */
    private static final class SpriteList {
        private TextureAtlasSprite[] elements;
        private int size;

        SpriteList(int capacity) {
            elements = new TextureAtlasSprite[Math.max(2, capacity)];
        }

        void add(TextureAtlasSprite sprite) {
            if (size == elements.length) {
                TextureAtlasSprite[] grown = new TextureAtlasSprite[elements.length + (elements.length >>> 1)];
                System.arraycopy(elements, 0, grown, 0, elements.length);
                elements = grown;
            }
            elements[size++] = sprite;
        }

        TextureAtlasSprite[] elements() {
            return elements;
        }

        int size() {
            return size;
        }

        void copyInto(TextureAtlasSprite[] dst, int offset) {
            System.arraycopy(elements, 0, dst, offset, size);
        }

        void clear() {
            java.util.Arrays.fill(elements, 0, size, null); // don't retain sprites across atlas reloads
            size = 0;
        }
    }

    /** Captures final Fabric model quads into the current section's mesh. */
    private static final class QuadCapture {
        SectionMesh cur; // set before each block model emission
        RtMaterialRegistry.Snapshot materials;
        SpriteFinder spriteFinder;

        // Per-block context for biome tint, set before each model emission. We resolve it straight from
        // BlockColors and combine it with the Fabric quad's authored color before raster lighting, so the
        // path tracer receives unlit albedo rather than vanilla AO + directional shading.
        BlockColors blockColors;
        BlockAndTintGetter view;
        BlockState state;
        BlockPos pos;
        float originX, originY, originZ;
        private final BlockPos.MutableBlockPos cullPos = new BlockPos.MutableBlockPos();
        private final java.util.function.Predicate<Direction> cullTest = this::isCulled;
        private final BlockPos.MutableBlockPos swayProbe = new BlockPos.MutableBlockPos();
        // Per-block wind answer, resolved once per flushBlock: whether this block's geometry may sway,
        // whether it is whitelisted foliage (leaves) rather than a cross-model plant, and how many blocks of
        // the same plant column sit below it (for the bend weight).
        private boolean swaysBlock;
        private boolean swaysLeaves;
        private int plantBelow;
        private int plantTotal = 1;

        // Coplanar-resolution: vanilla emits coincident quads that tie on depth in the BVH and flicker —
        // a block face's opaque base + its tinted cutout overlay (grass/snowy sides), and a cross model's
        // two-sided faces. put() buffers a block's quads here; flushBlock() drops the duplicate back face of
        // a sheet (one quad already renders both sides here) and nudges the remaining members of each
        // coincident group outward along their own normals so each lands on its own plane (base stays,
        // overlay moves in front so its cutout reveals the base). Pooled — reset each block, never
        // reallocated steady-state.
        private static final float OFFSET = 2.0e-4f;         // outward nudge (blocks) to break coplanar depth ties
        private static final float TRANSLUCENT_INSET = 2.0e-4f; // inward recess (blocks) for glass/ice vs coplanar neighbours
        private static final float COINCIDENT_EPS = 1.0e-4f; // verts this close are "the same" point
        private static final int RESOLVE_CAP = 128;          // skip the O(n^2) resolve for pathological blocks
        /** A quad whose normal is this close to horizontal is one of a cross model's upright planes. */
        private static final float VERTICAL_QUAD_EPS = 0.3f;
        /** Upper bound on the column scan a plant's bend weight is measured against, in blocks. */
        private static final int MAX_PLANT_SPAN = 3;
        // A translucent block whose shape is thinner than this in any axis is a sheet, not a volume: vanilla
        // culls a pane's inner and neighbour-facing quads, so the only face the camera sees can be the one
        // that would be the far side of a box it never entered (see TERRAIN_PRIM_THIN_DIELECTRIC).
        private static final double SHEET_THICKNESS = 0.25;
        private final List<PendingQuad> pending = new ArrayList<>(8);
        private int pendingCount;
        private int[] gidScratch = new int[0];

        /** Capture a final Fabric Renderer API quad before raster AO/directional lighting is applied. */
        private void putFabric(MutableQuadView quad) {
            PendingQuad q = acquire();
            for (int i = 0; i < 4; i++) {
                q.x[i] = quad.x(i) + originX;
                q.y[i] = quad.y(i) + originY;
                q.z[i] = quad.z(i) + originZ;
                q.uv[i] = UVPair.pack(quad.u(i), quad.v(i));
            }

            float ex1 = q.x[1] - q.x[0], ey1 = q.y[1] - q.y[0], ez1 = q.z[1] - q.z[0];
            float ex2 = q.x[2] - q.x[0], ey2 = q.y[2] - q.y[0], ez2 = q.z[2] - q.z[0];
            float nx = ey1 * ez2 - ez1 * ey2, ny = ez1 * ex2 - ex1 * ez2, nz = ex1 * ey2 - ey1 * ex2;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 1.0e-6f) { nx /= len; ny /= len; nz /= len; }
            q.nx = nx; q.ny = ny; q.nz = nz;

            // Vanilla derives the chunk layer from the sprite's Transparency alone, so a cutout sprite that
            // happens to carry semi-transparent texels too (a pack's frogspawn: 0 / 170 / 255) lands in
            // TRANSLUCENT. Geometrically it is still a cutout: its holes must let the ray through, which the
            // dielectric volume model cannot express — it would resolve the whole quad as one clear slab.
            // Only a sprite with no fully transparent texel is a volume (stained glass, ice, slime), and only
            // those become dielectrics. A null sprite keeps the layer's own answer: nothing contradicts it.
            TextureAtlasSprite sprite = spriteFinder.find(quad);
            ChunkSectionLayer layer = quad.chunkLayer();
            q.cutout = layer != ChunkSectionLayer.SOLID;
            q.translucent = layer == ChunkSectionLayer.TRANSLUCENT
                    && (sprite == null || !sprite.transparency().hasTransparent());
            q.sheet = q.translucent && isSheet();

            // Fabric colors are authored albedo. Continuity uses them for already-resolved overlay tint;
            // ordinary biome-tinted quads retain tintIndex and are multiplied by the world tint below.
            int sr = 0, sg = 0, sb = 0;
            for (int i = 0; i < 4; i++) {
                int color = quad.color(i);
                sr += (color >> 16) & 0xFF;
                sg += (color >> 8) & 0xFF;
                sb += color & 0xFF;
            }
            float tr = sr / 1020f;
            float tg = sg / 1020f;
            float tb = sb / 1020f;
            int tintIndex = quad.tintIndex();
            q.tinted = tintIndex >= 0;
            if (tintIndex >= 0 && blockColors != null && state != null) {
                BlockTintSource src = blockColors.getTintSource(state, tintIndex);
                if (src != null) {
                    int rgb = src.colorInWorld(state, view, pos);
                    tr *= ((rgb >> 16) & 0xFF) * (1f / 255f);
                    tg *= ((rgb >> 8) & 0xFF) * (1f / 255f);
                    tb *= (rgb & 0xFF) * (1f / 255f);
                }
            }
            q.tr = tr; q.tg = tg; q.tb = tb;

            q.emission = quad.emissive() ? 1f : (state != null ? state.getLightEmission() / 15f : 0f);
            q.sprite = sprite;
            q.materialId = materials.resolve(sprite, state, q.translucent);
        }

        /** Fabric's cull predicate returns true when the nominal face should be discarded. */
        private boolean isCulled(Direction direction) {
            if (direction == null) {
                return false;
            }
            BlockState neighbor = view.getBlockState(cullPos.setWithOffset(pos, direction));
            return !Block.shouldRenderFace(state, neighbor, direction);
        }

        /**
         * True when the block's own shape is too thin to hold a medium: a pane, or any decorative layer
         * under a quarter block. Vanilla culls such a block's inner and neighbour-facing quads, so the only
         * face a camera sees can be the far side of a box the ray never entered. The closest hit re-derives
         * "entering" from face orientation, so that face reads as an exit and total-internal-reflects
         * whenever the ray is past the critical angle — the background then lands on the face as a hard
         * disc. Mesher-side, because the shape is the one thing the hit shader cannot see.
         */
        private boolean isSheet() {
            if (state == null) {
                return false; // nothing contradicts the layer's own answer
            }
            VoxelShape shape = state.getCollisionShape(view, pos);
            if (shape.isEmpty()) {
                return true;
            }
            double thinnest = Double.MAX_VALUE;
            for (Direction.Axis axis : Direction.Axis.values()) {
                thinnest = Math.min(thinnest, shape.max(axis) - shape.min(axis));
            }
            return thinnest < SHEET_THICKNESS;
        }

        /** Acquire a pooled PendingQuad for the current block (grown on demand, count reset by flushBlock). */
        private PendingQuad acquire() {
            if (pendingCount == pending.size()) {
                pending.add(new PendingQuad());
            }
            PendingQuad q = pending.get(pendingCount++);
            q.discard = false; // pooled across blocks; resolveCoplanar sets it per group
            return q;
        }

        /** Drop the current block's buffered quads without emitting (a meshing throw left them partial). */
        void discardBlock() {
            pendingCount = 0;
        }

        /** Resolve coplanar ties among the current block's quads, then emit them into the section buckets. */
        void flushBlock() {
            int n = pendingCount;
            if (n == 0) {
                return;
            }
            if (n >= 2 && n <= RESOLVE_CAP) {
                resolveCoplanar(n);
            }
            classifySway(n);
            for (int i = 0; i < n; i++) {
                PendingQuad q = pending.get(i);
                if (!q.discard) {
                    emit(q);
                }
            }
            pendingCount = 0;
        }

        /**
         * Decide whether this block's geometry moves with the wind, and how tall the plant it belongs to
         * is. A swayable plant is one whose whole model is upright planes — a cross model — and which
         * carries no collision box: ferns, flowers, crops, sugar cane, vines, cobwebs. Both tests are
         * needed and neither is a block list: a torch and a rail pass the collision test but have a
         * horizontal face, so they stay put, and a flower pot is a box, so it does too.
         *
         * <p>Two whitelists answer "moves anyway" for the families the shape tests cannot see:
         * {@link BlockTags#LEAVES}, and {@link #WHITELISTED_PLANTS} — short and tall grass, whose models
         * are picked per position and are free to contain a plane tilted far enough to fail the upright
         * test. A leaf block is a cube with a collision box, so its vertices carry a weight of 1 and a
         * phase keyed to their own world position: a canopy then deforms as one continuous field and the
         * edges neighbouring blocks share cannot come apart. A whitelisted plant still bends like any
         * other plant — weight up the column, one phase for the block — because it throws its planes
         * against each other if they lean by different amounts.
         *
         * <p>The column scan answers "where does this plant start". A two-block tall grass is meshed as
         * two independent blocks; weighting each by its own local height would put weight 1 at the bottom
         * block's tip and 0 at the top block's base, tearing the plant in half. Measuring against the whole
         * column instead keeps the bend continuous across the seam and makes the upper block lean further
         * than the lower one.
         */
        private void classifySway(int n) {
            swaysBlock = false;
            swaysLeaves = false;
            plantBelow = 0;
            plantTotal = 1;
            if (state == null || view == null || pos == null) {
                return;
            }
            if (state.is(BlockTags.LEAVES)) {
                for (int i = 0; i < n; i++) {
                    PendingQuad q = pending.get(i);
                    if (!q.discard && q.cutout && !q.translucent) {
                        swaysBlock = true;
                        swaysLeaves = true;
                        return;
                    }
                }
                return;
            }
            boolean whitelisted = isWhitelistedPlant(state);
            // Cheapest test first: a block with any horizontal face is a box, which is every block but
            // the cross models, so the shape query below only runs for those.
            boolean cutout = false;
            for (int i = 0; i < n; i++) {
                PendingQuad q = pending.get(i);
                if (q.discard) {
                    continue;
                }
                if (whitelisted) {
                    cutout |= q.cutout && !q.translucent;
                    continue;
                }
                if (Math.abs(q.ny) > VERTICAL_QUAD_EPS) {
                    return;
                }
                cutout |= q.cutout;
            }
            if (!cutout) {
                return;
            }
            if (!whitelisted && !state.getCollisionShape(view, pos).isEmpty()) {
                return; // a solid plant-shaped block: a cactus, a mushroom block, a stem
            }
            int below = 0;
            while (below < MAX_PLANT_SPAN && continuesColumn(swayProbe.setWithOffset(pos, 0, -below - 1, 0))) {
                below++;
            }
            int above = 0;
            while (above < MAX_PLANT_SPAN && continuesColumn(swayProbe.setWithOffset(pos, 0, above + 1, 0))) {
                above++;
            }
            plantBelow = below;
            plantTotal = below + above + 1;
            swaysBlock = true;
        }

        /**
         * Blocks that sway as plants although their models do not pass {@link #classifySway}'s shape test.
         * Short and tall grass are here because their models are chosen per position: a variant is free to
         * contain a plane tilted far enough (or a horizontal cap) to read as a box, and then the whole
         * block would stand still. Both halves of tall grass are the same block, so the column scan below
         * still spans them and the bend stays continuous across the seam.
         */
        private static boolean isWhitelistedPlant(BlockState state) {
            return state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS);
        }

        /** True when the block at {@code p} is the kind of geometry a plant column continues through. */
        private boolean continuesColumn(BlockPos p) {
            BlockState s = view.getBlockState(p);
            if (s.isAir() || !s.getFluidState().isEmpty()) {
                return false;
            }
            if (s.getRenderShape() != RenderShape.MODEL) {
                return false;
            }
            return s.getCollisionShape(view, p).isEmpty();
        }

        /** Bend weight of one corner: its height up the whole plant, 0 at the base and 1 at the tip. */
        private float swayWeight(PendingQuad q, int corner) {
            if (!swaysBlock) {
                return 0f;
            }
            float local = q.y[corner] - originY;
            float w = (plantBelow + local) / plantTotal;
            return Math.max(0f, Math.min(1f, w));
        }

        /**
         * Wind phase of this block's plant, in radians, shared by every corner of it. Neighbouring plants
         * need different phases or a field moves as one sheet, but a phase that varied <em>within</em> a
         * plant would shear it: a vanilla cross model is two upright planes, so the two halves would lean by
         * different amounts and read as two quads moving against each other. Keying the phase off the block
         * the plant stands on keeps each plant rigid in yaw while still rippling across the field. The
         * section origin is added where the displacement is computed, not here.
         */
        private float plantPhase() {
            return (originX + 0.5f) * 0.37f + (originZ + 0.5f) * 0.29f;
        }

        /**
         * Union coincident quads (same 4 corners, any winding) into groups, drop the duplicate back face of a
         * sheet, then within each surviving group keep the first member (the opaque/untinted base if
         * present) in place and push the rest outward along their own normals by {@link #OFFSET} × rank.
         * Same-normal layers (grass base/overlay) fan out along one direction.
         *
         * <p>A cross model carries a front face and a back face for each of its planes because vanilla
         * rasterization culls one of them. This renderer traces both sides of a sheet from a single quad —
         * the closest hit flips the geometric normal toward the viewer — so keeping the second copy only
         * doubles the geometry and lets a ray leave through a transparent texel of the near face and land on
         * the far face, whose sprite is the mirror image of the one it just passed: the plant draws as
         * itself plus a mirrored twin in exactly the same place.
         */
        private void resolveCoplanar(int n) {
            int[] gid = gidScratch.length >= n ? gidScratch : (gidScratch = new int[n]);
            for (int i = 0; i < n; i++) {
                gid[i] = -1;
            }
            for (int i = 0; i < n; i++) {
                if (gid[i] != -1) {
                    continue;
                }
                gid[i] = i;
                for (int j = i + 1; j < n; j++) {
                    if (gid[j] == -1 && coincident(pending.get(i), pending.get(j))) {
                        gid[j] = i;
                    }
                }
            }
            for (int r = 0; r < n; r++) {
                if (gid[r] != r) {
                    continue; // not a group representative
                }
                PendingQuad first = pending.get(r);
                for (int k = r + 1; k < n; k++) {
                    if (gid[k] != r) {
                        continue;
                    }
                    PendingQuad q = pending.get(k);
                    if (q.sprite == first.sprite && q.materialId == first.materialId
                            && q.nx * first.nx + q.ny * first.ny + q.nz * first.nz < -0.5f) {
                        q.discard = true; // the other side of the same sheet
                    }
                }
                int rank = 0;
                // Pass 1: bases (opaque + untinted) — the first stays put (rank 0), so the overlay lands in
                // front of it. Pass 2: overlays (cutout or tinted) — always pushed outward.
                for (int k = 0; k < n; k++) {
                    PendingQuad q = pending.get(k);
                    if (gid[k] == r && !q.discard && !(q.cutout || q.tinted)) {
                        if (rank > 0) {
                            offset(q, OFFSET * rank);
                        }
                        rank++;
                    }
                }
                for (int k = 0; k < n; k++) {
                    PendingQuad q = pending.get(k);
                    if (gid[k] == r && !q.discard && (q.cutout || q.tinted)) {
                        if (rank > 0) {
                            offset(q, OFFSET * rank);
                        }
                        rank++;
                    }
                }
            }
        }

        /** True if every corner of {@code a} coincides with a corner of {@code b} (same quad, any winding). */
        private static boolean coincident(PendingQuad a, PendingQuad b) {
            for (int k = 0; k < 4; k++) {
                boolean found = false;
                for (int m = 0; m < 4; m++) {
                    if (Math.abs(a.x[k] - b.x[m]) < COINCIDENT_EPS
                            && Math.abs(a.y[k] - b.y[m]) < COINCIDENT_EPS
                            && Math.abs(a.z[k] - b.z[m]) < COINCIDENT_EPS) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    return false;
                }
            }
            return true;
        }

        /** Shift all four of a quad's corners by {@code d} along its (outward) normal. */
        private static void offset(PendingQuad q, float d) {
            for (int v = 0; v < 4; v++) {
                q.x[v] += q.nx * d;
                q.y[v] += q.ny * d;
                q.z[v] += q.nz * d;
            }
        }

        /** Emit one resolved quad into its section bucket (2 triangles, corner UVs, per-prim records). */
        private void emit(PendingQuad q) {
            // Recess translucent (glass / ice) faces slightly into their own block. Vanilla culls a glass
            // face that touches a full solid block, but KEEPS the one touching a non-occluding neighbour
            // (slabs / stairs) — which lands exactly coplanar with that neighbour's face and z-fights. A tiny
            // inward inset makes the glass resolve consistently behind the neighbour's surface.
            if (q.translucent) {
                offset(q, -TRANSLUCENT_INSET);
            }
            Geom g = q.translucent ? cur.translucent() : (q.cutout ? cur.cutout() : cur.opaque());
            boolean swayTarget = q.cutout && !q.translucent;
            float swayPhase = swayTarget && !swaysLeaves ? plantPhase() : 0f;
            int base = g.verts.size() / 3;
            for (int k = 0; k < 4; k++) {
                g.verts.add(q.x[k]);
                g.verts.add(q.y[k]);
                g.verts.add(q.z[k]);
                if (swayTarget) {
                    // A leaf cube moves as a whole — every vertex at full weight — while a cross-model plant
                    // ramps its weight up its stem. Leaves key their phase to the vertex's own position so a
                    // canopy is one continuous field; a plant keys it to its block so its two planes cannot
                    // shear apart.
                    g.sway.add(swaysLeaves ? 1f : swayWeight(q, k));
                    g.sway.add(swaysLeaves ? q.x[k] * 0.37f + q.z[k] * 0.29f : swayPhase);
                }
            }
            IntArrayList idx = g.idx;
            idx.add(base);
            idx.add(base + 1);
            idx.add(base + 2);
            idx.add(base);
            idx.add(base + 2);
            idx.add(base + 3);
            // Per-triangle corner UVs (primitive order matching the two triangles: 0,1,2 then 0,2,3).
            addTriUv(g, q.uv[0], q.uv[1], q.uv[2]);
            addTriUv(g, q.uv[0], q.uv[2], q.uv[3]);
            FloatArrayList prim = g.prim;
            for (int t = 0; t < 2; t++) {
                prim.add(q.nx);
                prim.add(q.ny);
                prim.add(q.nz);
                // normal.w = block-light emission (0..1) + a +2 flag for non-SOLID layers, so the closest
                // hit can opt SOLID terrain out of SSS (leaves/foliage keep it). See world.rchit.
                prim.add(q.cutout ? q.emission + 2f : q.emission);
                prim.add(q.tr);
                prim.add(q.tg);
                prim.add(q.tb);
                prim.add(0f);
                prim.add(Float.intBitsToFloat(q.materialId)); // TerrainPrim.materialId uint bits
                prim.add(Float.intBitsToFloat(q.sheet ? TERRAIN_PRIM_THIN_DIELECTRIC : 0)); // flags
                prim.add(0f); // aux0
                prim.add(0f); // aux1
                g.ommSprites.add(q.sprite);
            }
        }
    }

    /** One block's buffered quad, awaiting coplanar resolution before it is emitted into a section bucket. */
    private static final class PendingQuad {
        final float[] x = new float[4], y = new float[4], z = new float[4];
        final long[] uv = new long[4];
        float nx, ny, nz;
        boolean cutout; // non-SOLID render layer (alpha-tested) — also an overlay candidate
        boolean translucent; // TRANSLUCENT layer (stained glass / ice): colored-transmission dielectric
        boolean sheet; // translucent block thinner than a quarter block: a filter, not a volume boundary
        boolean tinted; // tintIndex >= 0 — the tinted member of a base+overlay pair
        boolean discard; // the duplicate back face of a sheet resolveCoplanar already kept
        float tr, tg, tb, emission;
        int materialId;
        TextureAtlasSprite sprite;
    }

    /** Append one triangle's 3 corner UVs (6 floats) from packed UVPairs. UVPair packs u in the high 32
     *  bits, v in the low 32 (atlas-space, no sprite remap needed). */
    private static void addTriUv(Geom g, long pa, long pb, long pc) {
        FloatArrayList c = g.cornerUv;
        c.add(Float.intBitsToFloat((int) (pa >>> 32)));
        c.add(Float.intBitsToFloat((int) pa));
        c.add(Float.intBitsToFloat((int) (pb >>> 32)));
        c.add(Float.intBitsToFloat((int) pb));
        c.add(Float.intBitsToFloat((int) (pc >>> 32)));
        c.add(Float.intBitsToFloat((int) pc));
    }

    /** Append one triangle's 3 corner UVs (6 floats) from float u,v pairs (fluid path). */
    private static void addTriUv(Geom g, float ua, float va, float ub, float vb, float uc, float vc) {
        FloatArrayList c = g.cornerUv;
        c.add(ua);
        c.add(va);
        c.add(ub);
        c.add(vb);
        c.add(uc);
        c.add(vc);
    }

    /**
     * Captures the quads {@link FluidRenderer} emits (water/lava) into the current section's mesh. It
     * is both the {@link FluidRenderer.Output} and the {@link VertexConsumer} it hands back. Vertices
     * arrive in groups of 4 (one quad) via the bulk {@code addVertex}; we keep position + atlas UV,
     * compute a geometric normal (sign is irrelevant — the closest-hit flips it toward the viewer), and
     * emit two triangles like {@link QuadCapture}. Coords are already section-local (FluidRenderer uses
     * {@code pos & 15}). The cardinal-lit vertex colour is dropped — albedo comes from the atlas in the
     * hit shader, same as blocks. Tint is left white (biome water tint is a deferred item).
     *
     * <p>Water faces are tagged in the per-prim {@code tint.w} slot ({@code 1.0} = water) so the path
     * tracer treats them as a smooth dielectric (Fresnel reflection + refraction + Beer–Lambert
     * absorption). Lava keeps {@code tint.w == 0.0} and stays an opaque emitter.
     */
    private static final class FluidCapture implements VertexConsumer, FluidRenderer.Output {
        SectionMesh cur;     // set before each section
        RtMaterialRegistry.Snapshot materials;
        float emission;      // set per fluid block (lava = 1, water = 0)
        boolean water;       // set per fluid block: true for water (dielectric), false for lava
        private int n;
        private final float[] qx = new float[4], qy = new float[4], qz = new float[4], qu = new float[4], qv = new float[4];
        private final int[] qc = new int[4]; // per-vertex packed ARGB (vanilla bakes the biome water tint here)

        /** Reset per-job assembly state (a mid-quad meshing throw could leave a partial quad buffered). */
        void reset() {
            n = 0;
        }

        @Override
        public VertexConsumer getBuilder(ChunkSectionLayer layer) {
            return this; // one capturing builder regardless of the fluid's render layer
        }

        @Override
        public void addVertex(float x, float y, float z, int color, float u, float v,
                              int overlay, int light, float nx, float ny, float nz) {
            qx[n] = x; qy[n] = y; qz[n] = z; qu[n] = u; qv[n] = v; qc[n] = color;
            if (++n == 4) {
                emitQuad();
                n = 0;
            }
        }

        private void emitQuad() {
            // Water gets its own geometry → water bucket: its any-hit only passes shadow rays through (the
            // closest-hit does the dielectric), classified by geometry index with no memory load. Lava is an
            // opaque emitter → opaque bucket (no any-hit at all).
            Geom g = water ? cur.water() : cur.opaque();
            FloatArrayList verts = g.verts;
            IntArrayList idx = g.idx;
            int base = verts.size() / 3;
            for (int i = 0; i < 4; i++) {
                verts.add(qx[i]);
                verts.add(qy[i]);
                verts.add(qz[i]);
            }
            idx.add(base);
            idx.add(base + 1);
            idx.add(base + 2);
            idx.add(base);
            idx.add(base + 2);
            idx.add(base + 3);
            // Per-triangle corner UVs (primitive order: 0,1,2 then 0,2,3), matching the two triangles above.
            addTriUv(g, qu[0], qv[0], qu[1], qv[1], qu[2], qv[2]);
            addTriUv(g, qu[0], qv[0], qu[2], qv[2], qu[3], qv[3]);

            float ex1 = qx[1] - qx[0], ey1 = qy[1] - qy[0], ez1 = qz[1] - qz[0];
            float ex2 = qx[2] - qx[0], ey2 = qy[2] - qy[0], ez2 = qz[2] - qz[0];
            float nx = ey1 * ez2 - ez1 * ey2;
            float ny = ez1 * ex2 - ex1 * ez2;
            float nz = ex1 * ey2 - ey1 * ex2;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 1.0e-6f) {
                nx /= len;
                ny /= len;
                nz /= len;
            }
            int materialId = water ? materials.waterId() : materials.lavaId();
            // Biome water tint: vanilla's FluidRenderer bakes BiomeColors.getAverageWaterColor into the
            // per-vertex colour, so the average of the quad's four colours is this water body's tint. The
            // path tracer turns it into a per-channel Beer–Lambert extinction (ocean blue vs swamp green).
            // Lava keeps a white tint (its colour rides the emission channel, not absorption).
            float tr = 1f, tg = 1f, tb = 1f;
            if (water) {
                int sr = 0, sg = 0, sb = 0;
                for (int i = 0; i < 4; i++) {
                    sr += (qc[i] >> 16) & 0xFF;
                    sg += (qc[i] >> 8) & 0xFF;
                    sb += qc[i] & 0xFF;
                }
                tr = sr / 1020f; // 4 vertices * 255
                tg = sg / 1020f;
                tb = sb / 1020f;
            }
            FloatArrayList prim = g.prim;
            for (int t = 0; t < 2; t++) { // one {normal+emission, tint, mat} record per triangle
                prim.add(nx);
                prim.add(ny);
                prim.add(nz);
                prim.add(emission);
                prim.add(tr);
                prim.add(tg);
                prim.add(tb);
                prim.add(0f);
                prim.add(Float.intBitsToFloat(materialId));
                prim.add(0f);
                prim.add(0f);
                prim.add(0f);
                g.ommSprites.add(null);
            }
        }

        // Unused VertexConsumer surface — FluidRenderer only calls the bulk addVertex above.
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setColor(int color) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }

}
