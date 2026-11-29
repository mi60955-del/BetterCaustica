package dev.comfyfluffy.caustica.rt.entity;

import dev.comfyfluffy.caustica.client.DhLodCapture.SectionSnapshot;
import java.util.Comparator;
import java.util.List;

/**
 * Keeps the section sequence from the last sort, keyed by a signature of the set, its versions and the
 * player's chunk. The order decides build priority and which sections survive the residency cap, so it
 * must be the same order every frame while nothing changes — re-sorting an unchanged set costs an
 * O(n log n) pass on frames that rebuild nothing.
 */
final class DhLodOrderCache {
    private long signature;
    private List<SectionSnapshot> ordered = List.of();
    private boolean valid;

    void apply(List<SectionSnapshot> snapshots, long nextSignature, double x, double z) {
        if (!valid || signature != nextSignature || ordered.size() != snapshots.size()) {
            snapshots.sort(Comparator.<SectionSnapshot>comparingDouble(s -> DhLodSelection.distance(s, x, z))
                    .thenComparingLong(SectionSnapshot::pos));
            ordered = List.copyOf(snapshots);
            signature = nextSignature;
            valid = true;
        } else {
            snapshots.clear();
            snapshots.addAll(ordered);
        }
    }

    void clear() {
        valid = false;
        ordered = List.of();
    }
}
