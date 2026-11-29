package dev.comfyfluffy.caustica.rt.entity;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.client.DhLodCapture;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaBudget;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Immutable per-section rectangle BLAS cache for Distant Horizons LODs.
 *
 * <p>DH produces far more sections than fit in VRAM, and keeps producing them for minutes while the
 * player moves, so the cache is budgeted against the driver's real free heap rather than a fixed
 * ceiling: an 8 GB card that is already holding DLSS-G history cannot also hold a fixed 768 MiB of LOD
 * geometry without the driver paging. Sections are admitted nearest-first, and a section is retired
 * only when its rectangles stop being requested or the budget needs the room.
 *
 * <p>Admission orders against the same stability problem a plain LRU has: nearer sections must not
 * evict farther ones only to have the freed scratch let those return, which reads as LOD flicker. New
 * sections therefore have to fit under a lower bar than residents, and a section evicted for budget is
 * not retried until the player has come meaningfully closer.
 *
 * <p>Builds are allocated here but recorded by the caller's frame: the BLAS build joins the same
 * command-buffer batch as terrain and entities, so a section never costs its own submit/wait.
 */
public final class RtDhLods {
    public static final RtDhLods INSTANCE = new RtDhLods();
    public static final int MAX_SECTIONS = 1024;
    private static final long BUDGET = 768L * 1024 * 1024;
    private static final long MIN_BUDGET = 512L * 1024 * 1024;
    private static final long VRAM_RESERVE = 768L * 1024 * 1024;
    /** Frames a retired section's resources stay alive, covering the last submission that could use them. */
    private static final int KEEP = 6;

    public static final class Entry {
        public final DhLodCapture.SectionSnapshot snapshot;
        public final RtBuffer geometry;
        public final RtAccel.PersistentBuild build;
        public boolean pending = true;

        Entry(DhLodCapture.SectionSnapshot snapshot, RtBuffer geometry, RtAccel.PersistentBuild build) {
            this.snapshot = snapshot;
            this.geometry = geometry;
            this.build = build;
        }
    }

    private record Retired(long frame, Runnable release) {
    }

    private final Map<Long, Entry> cache = new HashMap<>();
    private final Map<Long, Long> retryAfter = new HashMap<>();
    private final List<Retired> retired = new ArrayList<>();
    private final List<Entry> selected = new ArrayList<>();
    private final DhTerrainCoverage coverage = new DhTerrainCoverage();
    private final DhLodOrderCache selectionOrder = new DhLodOrderCache();
    private Object world;
    private long budget = BUDGET;
    private long nextBudgetFrame;
    private long growHoldUntil;
    private long fgSince = -1;
    private long bytes;
    private long releasing;
    private double costRatio = 3.0;
    private long lastCoverageKey = Long.MIN_VALUE;
    private long builds;
    private long evictions;
    private long budgetRejects;
    private long replaced;
    private long evictUnwanted;
    private long budgetBelowBytes;
    private long lastStatsLog;

    public DhTerrainCoverage coverage() {
        return coverage;
    }

    private RtDhLods() {
    }

    /**
     * Refreshes residency for this frame's camera position and returns the sections to publish. The
     * caller writes their geometry-table entries and TLAS instances; a section whose BLAS was created
     * this frame is recorded through {@link #recordPending}.
     */
    public List<Entry> prepare(RtContext ctx, double x, double z) {
        long frame = RtComposite.frameCounter();
        for (var it = retired.iterator(); it.hasNext(); ) {
            var entry = it.next();
            if (frame >= entry.frame) {
                entry.release.run();
                it.remove();
            }
        }
        ClientLevel level = Minecraft.getInstance().level;
        if (world != level) {
            for (var entry : cache.values()) {
                retire(entry, frame);
            }
            cache.clear();
            retryAfter.clear();
            selectionOrder.clear();
            lastCoverageKey = Long.MIN_VALUE;
            world = level;
        }
        selected.clear();
        boolean enabled = CausticaConfig.Rt.Dh.LOD_ENABLED.value();
        if (!enabled) {
            // Turning the switch off gives the memory back now instead of at the next world change.
            for (var entry : cache.values()) {
                retire(entry, frame);
            }
            cache.clear();
            retryAfter.clear();
        }
        if (level == null || !enabled) {
            return selected;
        }
        refreshBudget(ctx, frame);
        // Over budget: give the farthest sections back first, a few per frame, never a stall.
        for (int evicted = 0; bytes > budget + (64L << 20) && !cache.isEmpty() && evicted < 8; evicted++) {
            var far = farthest(x, z);
            if (far == null) {
                break;
            }
            retire(far.getValue(), frame);
            cache.remove(far.getKey());
            retryAfter.put(far.getKey(), frame + 600);
        }
        if (bytes > budget) {
            budgetBelowBytes++;
        }

        var mc = Minecraft.getInstance();
        if (mc.player == null) {
            return selected;
        }
        var snapshots = DhLodCapture.activeSections(level);
        int radius = Math.max(1, mc.options.getEffectiveRenderDistance());
        RtTerrain nearTerrain = RtTerrain.currentOrNull();
        // Rebuilding the coverage walks every chunk of the window; do it only when the published set,
        // the window or the dimension changed.
        int coverChunkX = (mc.player.getBlockX() >> 4) - radius;
        int coverChunkZ = (mc.player.getBlockZ() >> 4) - radius;
        long coverageKey = ((((nearTerrain == null ? -1L : RtTerrain.tracedGeneration()) * 31L
                + System.identityHashCode(nearTerrain)) * 31L + coverChunkX) * 31L + coverChunkZ) * 31L
                + radius;
        if (coverageKey != lastCoverageKey) {
            int minY = level.getMinY();
            int height = (level.getHeight() + 15) / 16;
            coverage.reset(coverChunkX, minY, coverChunkZ, radius * 2 + 1, height, radius * 2 + 1);
            if (nearTerrain != null) {
                for (int cz = coverChunkZ; cz <= coverChunkZ + radius * 2; cz++) {
                    for (int cx = coverChunkX; cx <= coverChunkX + radius * 2; cx++) {
                        if (RtTerrain.hasTracedColumn((cx << 4) + 8, (cz << 4) + 8)) {
                            coverage.add(cx, minY >> 4, cz);
                        }
                    }
                }
            }
            lastCoverageKey = coverageKey;
        }
        // A section the fine terrain fully covers is a duplicate of geometry that is already traced.
        snapshots.removeIf(s -> coverage.covers(s.minBlockX(), s.minBlockZ(), 1 << s.detailLevel()));
        int maxDistance = CausticaConfig.Rt.Dh.MAX_DISTANCE.value();
        if (maxDistance > 0) {
            double maxSquared = (double) maxDistance * maxDistance;
            snapshots.removeIf(s -> DhLodSelection.distance(s, x, z) > maxSquared);
        }

        // Ordering only decides build priority and which sections survive the cap, so an unchanged set
        // keeps the previous order instead of paying an O(n log n) sort every frame.
        long signature = 0xcbf29ce484222325L;
        for (var s : snapshots) {
            signature = (signature ^ s.pos()) * 0x100000001b3L ^ (s.version() * 31L);
        }
        signature = signature * 31L + (mc.player.getBlockX() >> 4);
        signature = signature * 31L + (mc.player.getBlockZ() >> 4);
        selectionOrder.apply(snapshots, signature, x, z);
        if (snapshots.size() > MAX_SECTIONS) {
            snapshots.subList(MAX_SECTIONS, snapshots.size()).clear();
        }
        Set<Long> wanted = new HashSet<>();
        for (var s : snapshots) {
            wanted.add(s.pos());
        }
        retryAfter.keySet().retainAll(wanted);

        // Stable admission: walk nearest-first and keep the prefix that fits. Residents hold their place
        // up to the full budget; new sections must fit a lower bar (hysteresis), so a standing player's
        // set never changes.
        Set<Long> allowed = new HashSet<>();
        long cumulative = 0;
        boolean open = true;
        long soft = budget - (96L << 20);
        for (var s : snapshots) {
            if (s.quads().isEmpty()) {
                continue;
            }
            Entry resident = cache.get(s.pos());
            long estimate = (long) (DhPackedQuads.bytes(s.quads().size()) * costRatio);
            if (resident != null) {
                long cost = Math.max(resident.geometry.size + resident.build.backing().size,
                        resident.snapshot.version() == s.version() ? 0 : estimate);
                if (cumulative + cost <= budget) {
                    cumulative += cost;
                    allowed.add(s.pos());
                }
            } else if (open && cumulative + estimate <= soft) {
                cumulative += estimate;
                allowed.add(s.pos());
            } else {
                open = false;
            }
        }

        int attempts = 0;
        int quads = 0;
        for (var s : snapshots) {
            Entry entry = cache.get(s.pos());
            if (s.quads().isEmpty()) {
                continue;
            }
            boolean revised = entry == null || entry.snapshot.version() != s.version();
            if (revised && allowed.contains(s.pos()) && attempts < 4 && quads < 65536
                    && frame >= retryAfter.getOrDefault(s.pos(), 0L)) {
                attempts++;
                int count = s.quads().size();
                long required = DhPackedQuads.bytes(count);
                long buildBytes = RtAccel.dhBuildBytes(ctx, count);
                if (bytes + required + buildBytes > budget) {
                    evictOutside(allowed, s, required + buildBytes, x, z, frame);
                    budgetRejects++;
                    retryAfter.put(s.pos(), frame + KEEP + 1);
                    continue;
                }
                RtBuffer geometry = ctx.createBuffer(required,
                        VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
                        true, "DH section geometry");
                RtAccel.PersistentBuild build = null;
                try {
                    DhPackedQuads.write(MemoryUtil.memByteBuffer(geometry.mapped, Math.toIntExact(required)), s);
                    geometry.flush(0, required);
                    build = RtAccel.prepareDhBlasBuild(ctx, geometry.deviceAddress, count, "DH rectangle BLAS");
                    long actual = geometry.size + build.backing().size + build.scratch().size;
                    if (bytes + actual > budget) {
                        RtAccel.destroyEntityAccel(build.accel(), build.backing());
                        build.scratch().destroy();
                        geometry.destroy();
                        budgetRejects++;
                        retryAfter.put(s.pos(), frame + 120);
                        continue;
                    }
                    if (entry != null) {
                        retire(entry, frame);
                        replaced++;
                    }
                    costRatio = costRatio * 0.9 + 0.1 * ((double) (geometry.size + build.backing().size)
                            / Math.max(1L, required));
                    bytes += actual;
                    cache.put(s.pos(), new Entry(s, geometry, build));
                    builds++;
                    retryAfter.remove(s.pos());
                    quads += count;
                    RtBuffer scratch = build.scratch();
                    retired.add(new Retired(frame + KEEP, () -> {
                        scratch.destroy();
                        bytes -= scratch.size;
                    }));
                } catch (Throwable failure) {
                    if (build != null) {
                        RtAccel.destroyEntityAccel(build.accel(), build.backing());
                        build.scratch().destroy();
                    }
                    geometry.destroy();
                    throw failure;
                }
            }
        }

        Map<Long, DhLodCapture.SectionSnapshot> resident = new HashMap<>();
        cache.forEach((key, entry) -> resident.put(key, entry.snapshot));
        // Zero-quad results supersede old geometry without issuing an invalid zero-size build.
        for (var s : snapshots) {
            if (s.quads().isEmpty()) {
                resident.put(s.pos(), s);
            }
        }
        var publication = DhLodSelection.handoff(snapshots, resident, coverage::covers);
        Set<Long> keep = new HashSet<>(wanted);
        for (var s : publication) {
            Entry entry = cache.get(s.pos());
            if (!s.quads().isEmpty() && entry != null && selected.size() < MAX_SECTIONS) {
                selected.add(entry);
                keep.add(s.pos());
            }
        }
        for (var s : snapshots) {
            if (s.quads().isEmpty()) {
                keep.remove(s.pos());
            }
        }
        for (var it = cache.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            if (!keep.contains(entry.getKey())) {
                retire(entry.getValue(), frame);
                it.remove();
                evictUnwanted++;
            }
        }
        if (System.nanoTime() - lastStatsLog > 5_000_000_000L) {
            lastStatsLog = System.nanoTime();
            CausticaMod.LOGGER.info("[DH-RT] {}", stats());
        }
        return selected;
    }

    private Map.Entry<Long, Entry> farthest(double x, double z) {
        Map.Entry<Long, Entry> far = null;
        double farDistance = -1;
        for (var candidate : cache.entrySet()) {
            double distance = DhLodSelection.distance(candidate.getValue().snapshot, x, z);
            if (distance > farDistance) {
                farDistance = distance;
                far = candidate;
            }
        }
        return far;
    }

    /** Free room for an admitted section by evicting only residents outside the admitted set, farthest first. */
    private void evictOutside(Set<Long> allowed, DhLodCapture.SectionSnapshot section, long need,
                              double x, double z, long frame) {
        for (int evicted = 0; bytes - releasing + need > budget && evicted < 16; evicted++) {
            Map.Entry<Long, Entry> far = null;
            double farDistance = -1;
            for (var candidate : cache.entrySet()) {
                if (candidate.getKey() == section.pos() || allowed.contains(candidate.getKey())) {
                    continue;
                }
                double distance = DhLodSelection.distance(candidate.getValue().snapshot, x, z);
                if (distance > farDistance) {
                    farDistance = distance;
                    far = candidate;
                }
            }
            if (far == null) {
                return;
            }
            retire(far.getValue(), frame);
            cache.remove(far.getKey());
        }
    }

    /**
     * Hand the BLAS builds that were created this frame to the caller's batch. A section is published
     * only after its build is recorded, so the first frame it appears in is also the first frame it can
     * be hit.
     */
    public void recordPending(Consumer<RtAccel.PreparedBlas> sink) {
        for (var entry : cache.values()) {
            if (entry.pending) {
                sink.accept(entry.build.op());
                entry.pending = false;
            }
        }
    }

    private void retire(Entry entry, long frame) {
        evictions++;
        long size = entry.geometry.size + entry.build.backing().size;
        releasing += size;
        retired.add(new Retired(frame + KEEP, () -> {
            RtAccel.destroyEntityAccel(entry.build.accel(), entry.build.backing());
            entry.geometry.destroy();
            bytes -= size;
            releasing -= size;
        }));
    }

    private void refreshBudget(RtContext ctx, long frame) {
        if (frame < nextBudgetFrame) {
            return;
        }
        nextBudgetFrame = frame + 60;
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            var pointer = stack.mallocPointer(1);
            Vma.vmaGetMemoryProperties(ctx.vma(), pointer);
            var memory = VkPhysicalDeviceMemoryProperties.create(pointer.get(0));
            var heaps = VmaBudget.calloc(VK_MAX_MEMORY_HEAPS, stack);
            Vma.vmaGetHeapBudgets(ctx.vma(), heaps);
            long free = Long.MAX_VALUE;
            for (int i = 0; i < memory.memoryHeapCount(); i++) {
                if ((memory.memoryHeaps(i).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    free = Math.min(free, heaps.get(i).budget() - heaps.get(i).usage());
                }
            }
            if (free == Long.MAX_VALUE) {
                return;
            }
            // Frame generation allocates its own history after this budget is sized, so it is reserved
            // until it has run once; after that its memory is already inside the heap usage above.
            boolean fgPending = CausticaConfig.Rt.Fg.ENABLED.value() && (fgSince < 0 || frame - fgSince < 1200);
            if (CausticaConfig.Rt.Fg.ENABLED.value()) {
                if (fgSince < 0) {
                    fgSince = frame;
                }
            } else {
                fgSince = -1;
            }
            long reserve = VRAM_RESERVE + (fgPending ? (512L << 20) : 0L);
            long target = Math.max(MIN_BUDGET - (CausticaConfig.Rt.Fg.ENABLED.value() ? (256L << 20) : 0L),
                    Math.min(BUDGET, bytes + free - reserve));
            // Shrink at once under pressure and grow slowly: a budget that follows every transient
            // allocation would build sections only to evict them a second later.
            if (target < budget - (32L << 20)) {
                budget = target;
                growHoldUntil = frame + 1800;
            } else if (frame >= growHoldUntil && target > budget + (64L << 20)) {
                budget = Math.min(target - (32L << 20), budget + (32L << 20));
            }
        }
    }

    /** Caller has quiesced the context, matching the other entity caches' shutdown. */
    public void shutdown() {
        for (var entry : retired) {
            entry.release.run();
        }
        retired.clear();
        for (var entry : cache.values()) {
            RtAccel.destroyEntityAccel(entry.build.accel(), entry.build.backing());
            entry.geometry.destroy();
        }
        cache.clear();
        retryAfter.clear();
        selected.clear();
        selectionOrder.clear();
        DhLodMaterials.INSTANCE.shutdown();
        world = null;
        bytes = 0;
        releasing = 0;
        builds = 0;
        evictions = 0;
        budgetRejects = 0;
        replaced = 0;
        evictUnwanted = 0;
        budgetBelowBytes = 0;
        lastCoverageKey = Long.MIN_VALUE;
    }

    public String stats() {
        return "instances=" + selected.size() + " resident=" + cache.size()
                + " bytes=" + bytes + " builds=" + builds + " evictions=" + evictions
                + " budgetRejects=" + budgetRejects + " budget=" + budget
                + " evictUnwanted=" + evictUnwanted + " replaced=" + replaced
                + " framesOverBudget=" + budgetBelowBytes
                + " captured={" + DhLodCapture.stats() + "}";
    }
}
