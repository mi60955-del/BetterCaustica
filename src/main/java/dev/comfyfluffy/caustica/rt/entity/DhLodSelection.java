package dev.comfyfluffy.caustica.rt.entity;

import dev.comfyfluffy.caustica.client.DhLodCapture.SectionSnapshot;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CPU-only LOD admission and parent/child handoff policy.
 *
 * <p>DH owns its own quadtree: which rectangles exist, at what detail and when they are replaced is
 * DH's decision, and the ray tracer's job is to keep every requested rectangle covered. A parent is
 * therefore retired only once every child that replaces it is resident; until then the parent keeps
 * standing in for them, which is why a frame never shows a hole at a section boundary that is being
 * refined.
 */
public final class DhLodSelection {
    /** Squared horizontal distance from the camera to the section's rectangle, in blocks². */
    public static double distance(SectionSnapshot s, double x, double z) {
        double width = Math.scalb(1.0, s.detailLevel());
        double dx = Math.max(0, Math.max(s.minBlockX() - x, x - (s.minBlockX() + width)));
        double dz = Math.max(0, Math.max(s.minBlockZ() - z, z - (s.minBlockZ() + width)));
        return dx * dx + dz * dz;
    }

    public static boolean contains(SectionSnapshot a, SectionSnapshot b) {
        long aw = 1L << a.detailLevel();
        long bw = 1L << b.detailLevel();
        return a.minBlockX() <= b.minBlockX() && a.minBlockZ() <= b.minBlockZ()
                && (long) a.minBlockX() + aw >= (long) b.minBlockX() + bw
                && (long) a.minBlockZ() + aw >= (long) b.minBlockZ() + bw;
    }

    private static boolean overlaps(SectionSnapshot a, SectionSnapshot b) {
        long aw = 1L << a.detailLevel();
        long bw = 1L << b.detailLevel();
        return a.minBlockX() < (long) b.minBlockX() + bw && b.minBlockX() < (long) a.minBlockX() + aw
                && a.minBlockZ() < (long) b.minBlockZ() + bw && b.minBlockZ() < (long) a.minBlockZ() + aw;
    }

    /** What to publish this frame: requested sections plus the parents still standing in for them. */
    public static List<SectionSnapshot> handoff(List<SectionSnapshot> wanted,
                                                Map<Long, SectionSnapshot> resident) {
        return handoff(wanted, resident, (x, z, width) -> false);
    }

    @FunctionalInterface
    public interface FineCoverage {
        boolean covers(int x, int z, int width);
    }

    public static List<SectionSnapshot> handoff(List<SectionSnapshot> wanted,
                                                Map<Long, SectionSnapshot> resident,
                                                FineCoverage fine) {
        Set<Long> ids = new HashSet<>();
        List<SectionSnapshot> ready = new ArrayList<>();
        for (var s : wanted) {
            ids.add(s.pos());
            var r = resident.get(s.pos());
            if (r != null) {
                ready.add(r);
            }
        }
        List<SectionSnapshot> fallback = new ArrayList<>();
        for (var old : resident.values()) {
            if (ids.contains(old.pos())) {
                continue;
            }
            boolean requested = false;
            for (var s : wanted) {
                if (overlaps(old, s)) {
                    requested = true;
                    break;
                }
            }
            if (requested && !fullyCovered(old.minBlockX(), old.minBlockZ(), 1 << old.detailLevel(),
                    ready, fine)) {
                fallback.add(old);
            }
        }
        // Quadtree footprints are nested or disjoint, so only the outermost fallback may be published.
        fallback.sort(Comparator.comparingInt(SectionSnapshot::detailLevel).reversed());
        List<SectionSnapshot> result = new ArrayList<>();
        for (var s : fallback) {
            if (!covered(result, s)) {
                result.add(s);
            }
        }
        List<SectionSnapshot> parents = List.copyOf(result);
        for (var s : wanted) {
            var r = resident.get(s.pos());
            if (r != null && !covered(parents, r)) {
                result.add(r);
            }
        }
        return result;
    }

    private static boolean fullyCovered(int x, int z, int width, List<SectionSnapshot> ready,
                                        FineCoverage fine) {
        if (fine.covers(x, z, width)) {
            return true;
        }
        boolean intersects = false;
        for (var r : ready) {
            long size = 1L << r.detailLevel();
            if (r.minBlockX() <= x && r.minBlockZ() <= z
                    && (long) r.minBlockX() + size >= (long) x + width
                    && (long) r.minBlockZ() + size >= (long) z + width) {
                return true;
            }
            if (r.minBlockX() < (long) x + width && x < (long) r.minBlockX() + size
                    && r.minBlockZ() < (long) z + width && z < (long) r.minBlockZ() + size) {
                intersects = true;
            }
        }
        if (!intersects || width <= 16) {
            return false;
        }
        int half = width / 2;
        return fullyCovered(x, z, half, ready, fine)
                && fullyCovered(x + half, z, half, ready, fine)
                && fullyCovered(x, z + half, half, ready, fine)
                && fullyCovered(x + half, z + half, half, ready, fine);
    }

    private static boolean covered(List<SectionSnapshot> sections, SectionSnapshot s) {
        for (var p : sections) {
            if (contains(p, s)) {
                return true;
            }
        }
        return false;
    }

    private DhLodSelection() {
    }
}
