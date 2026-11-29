package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The wind is the only thing in the renderer that moves a terrain vertex, and the visible failure it can
 * produce is a plant coming apart: vanilla plants are cross models, two upright planes that share a block,
 * so a displacement that depended on a corner's own position would lean the two planes differently and read
 * as one quad plus its mirrored twin moving the other way.
 *
 * <p>These tests pin the displacement to the per-vertex lanes — bend weight and plant phase — so the same
 * plant can only ever move as one piece.
 */
final class RtFoliageSwayTest {
    /** One block's cross model: two diagonal planes, four corners each, all at the same phase. */
    private static final float PHASE = 0.42f;
    /** Section origin; the plant sits at block (2, 5) of it. */
    private static final float SX = 32f;
    private static final float SZ = 80f;

    private static float[] crossBase() {
        float[][] top = {{2.2f, 5.2f}, {2.8f, 5.8f}, {2.2f, 5.8f}, {2.8f, 5.2f}};
        float[] verts = new float[top.length * 2 * 3];
        for (int plane = 0; plane < 2; plane++) {
            float[] a = top[plane * 2];
            float[] b = top[plane * 2 + 1];
            int o = plane * 12;
            // Bottom edge, then top edge, one block of stem between them.
            verts[o] = a[0];
            verts[o + 1] = 5f;
            verts[o + 2] = a[1];
            verts[o + 3] = b[0];
            verts[o + 4] = 5f;
            verts[o + 5] = b[1];
            verts[o + 6] = a[0];
            verts[o + 7] = 6f;
            verts[o + 8] = a[1];
            verts[o + 9] = b[0];
            verts[o + 10] = 6f;
            verts[o + 11] = b[1];
        }
        return verts;
    }

    /** Weight 0 at the block floor, 1 at its top, one phase for the whole block. */
    private static float[] crossLanes() {
        float[] lanes = new float[16];
        for (int v = 0; v < 8; v++) {
            lanes[v * 2] = (v % 4) < 2 ? 0f : 1f;
            lanes[v * 2 + 1] = PHASE;
        }
        return lanes;
    }

    private static float[] displaced(float t, float throwBlocks) {
        float[] base = crossBase();
        float[] out = new float[base.length];
        RtFoliageSway.displace(base, crossLanes(), 8, SX, SZ, t, throwBlocks, out);
        return out;
    }

    @Test
    void bothPlanesOfOnePlantMoveByTheSameVector() {
        for (float t = 0f; t < 6.3f; t += 0.37f) {
            float[] out = displaced(t, 0.075f);
            float dx = out[6] - crossBase()[6];
            float dz = out[8] - crossBase()[8];
            assertTrue(Math.abs(dx) + Math.abs(dz) > 0f, "a swaying plant has to move at all");
            for (int v : new int[]{3, 6, 7}) {
                assertEquals(dx, out[v * 3] - crossBase()[v * 3], 1e-5f, "top corners share one displacement");
                assertEquals(dz, out[v * 3 + 2] - crossBase()[v * 3 + 2], 1e-5f, "top corners share one displacement");
            }
        }
    }

    @Test
    void theBaseOfTheStemStaysWhereTheMesherPutIt() {
        float[] base = crossBase();
        float[] out = displaced(1.234f, 0.075f);
        for (int v : new int[]{0, 1, 4, 5}) {
            assertEquals(base[v * 3], out[v * 3], 0f);
            assertEquals(base[v * 3 + 1], out[v * 3 + 1], 0f);
            assertEquals(base[v * 3 + 2], out[v * 3 + 2], 0f);
        }
    }

    @Test
    void everyDisplacedCornerLeansAlongTheSameWindVector() {
        boolean moved = false;
        for (float t = 0f; t < 6.3f; t += 0.25f) {
            float[] base = crossBase();
            float[] out = new float[base.length];
            RtFoliageSway.displace(base, crossLanes(), 8, SX, SZ, t, 0.075f, out);
            for (int v : new int[]{2, 3, 6, 7}) {
                float dx = out[v * 3] - base[v * 3];
                float dz = out[v * 3 + 2] - base[v * 3 + 2];
                // One bearing for every corner of every plant: the horizontal part is a multiple of the
                // wind vector, so nothing can lean sideways against a neighbour.
                assertEquals(0f, dx * -0.57f - dz * 0.82f, 1e-5f, "wind bearing must not vary per corner");
                assertTrue(out[v * 3 + 1] <= base[v * 3 + 1], "a leaning stem is never taller than it was");
                moved |= Math.abs(dx) + Math.abs(dz) > 1e-4f;
            }
        }
        assertTrue(moved, "the wind has to actually move the tips");
    }

    @Test
    void aCanopyStaysWatertightAcrossTheSeamBetweenBlocks() {
        // Two leaf blocks side by side share the edge at x = 4 between their top faces. Each block is meshed
        // on its own, so both carry a vertex at that position, and the wind has to move them by the same
        // vector or the canopy tears open along the block boundary.
        float[] base = {
                3f, 4f, 3f, 4f, 4f, 3f, 4f, 4f, 4f, 3f, 4f, 4f, // block at x = 3
                4f, 4f, 3f, 5f, 4f, 3f, 5f, 4f, 4f, 4f, 4f, 4f, // block at x = 4
        };
        float[] lanes = new float[16];
        for (int v = 0; v < 8; v++) {
            lanes[v * 2] = 1f;                                   // leaves take the full weight
            lanes[v * 2 + 1] = base[v * 3] * 0.37f + base[v * 3 + 2] * 0.29f;
        }
        for (float t = 0f; t < 6.3f; t += 0.31f) {
            float[] out = new float[base.length];
            RtFoliageSway.displace(base, lanes, 8, SX, SZ, t, 0.075f, out);
            for (int[] pair : new int[][]{{1, 4}, {2, 7}}) {
                for (int axis = 0; axis < 3; axis++) {
                    assertEquals(out[pair[0] * 3 + axis], out[pair[1] * 3 + axis], 1e-6f,
                            "a shared edge has to keep both of its copies at the same place");
                }
            }
        }
    }

    @Test
    void aPhaseDrivenOnlyByThePlantKeepsNeighboursOutOfLockstep() {
        float[] a = crossLanes();
        float[] b = crossLanes();
        for (int v = 0; v < 8; v++) {
            b[v * 2 + 1] = PHASE + 1.1f;
        }
        float[] base = crossBase();
        float[] outA = new float[base.length];
        float[] outB = new float[base.length];
        RtFoliageSway.displace(base, a, 8, SX, SZ, 0.8f, 0.075f, outA);
        RtFoliageSway.displace(base, b, 8, SX, SZ, 0.8f, 0.075f, outB);
        float dax = outA[6] - base[6];
        float dbx = outB[6] - base[6];
        assertTrue(Math.abs(dax - dbx) > 1e-4f, "plants with different phases must not move together");
    }
}
