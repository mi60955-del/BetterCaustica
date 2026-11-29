package dev.comfyfluffy.caustica.rt.entity;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Which columns this frame's fine terrain publishes.
 *
 * <p>A captured LOD face that stands inside a column the ray tracer already built is a duplicate: it
 * z-fights the real surface and puts a second, untextured water plane at the render-distance edge. The
 * coverage grid is the exact answer — it is filled from the sections that are resident this frame, not
 * from a camera-radius guess, so an unloaded region never leaves a hole in the LOD field and a loaded
 * one never shows two surfaces.
 *
 * <p>Layout (byte-identical to {@code dhCovered} in dh_geometry.slang): eight ints of header — origin
 * x/y/z in rebased blocks, cell counts x/y/z, ints per column, reserved — followed by one bit array
 * per column. Coverage is a column property, so a covered column's word is all ones and the vertical
 * extent is one 32-cell word; a world taller than 512 blocks would need a second word per column.
 */
public final class DhTerrainCoverage {
    private int originChunkX;
    private int originChunkZ;
    private int minY;
    private int sx;
    private int sy;
    private int sz;
    private int[] bits = new int[0];

    public void reset(int chunkX, int minY, int chunkZ, int width, int height, int depth) {
        this.originChunkX = chunkX;
        this.originChunkZ = chunkZ;
        this.minY = minY;
        this.sx = width;
        this.sy = Math.min(32, height);
        this.sz = depth;
        int words = Math.multiplyExact(width, depth);
        if (bits.length != words) {
            bits = new int[words];
        } else {
            Arrays.fill(bits, 0);
        }
    }

    /** Mark the column containing this chunk as published. The vertical position selects no bit. */
    public void add(int chunkX, int chunkY, int chunkZ) {
        int x = chunkX - originChunkX;
        int z = chunkZ - originChunkZ;
        if (x < 0 || z < 0 || x >= sx || z >= sz) {
            return;
        }
        bits[x + z * sx] = -1; // one word covers the whole column: every vertical cell is published
    }

    /** True when every chunk the section's rectangle touches is published. */
    public boolean covers(int blockX, int blockZ, int width) {
        int x0 = Math.floorDiv(blockX, 16);
        int z0 = Math.floorDiv(blockZ, 16);
        int x1 = Math.floorDiv(blockX + width - 1, 16);
        int z1 = Math.floorDiv(blockZ + width - 1, 16);
        if (x0 < originChunkX || z0 < originChunkZ
                || x1 >= originChunkX + sx || z1 >= originChunkZ + sz) {
            return false;
        }
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                if (bits[(x - originChunkX) + (z - originChunkZ) * sx] == 0) {
                    return false;
                }
            }
        }
        return true;
    }

    public int bytes() {
        return 32 + bits.length * 4;
    }

    public void write(ByteBuffer destination, int rbx, int rby, int rbz) {
        destination.order(ByteOrder.nativeOrder());
        destination.putInt(originChunkX * 16 - rbx)
                .putInt(minY - rby)
                .putInt(originChunkZ * 16 - rbz)
                .putInt(sx).putInt(sy).putInt(sz).putInt(1).putInt(0);
        for (int word : bits) {
            destination.putInt(word);
        }
    }
}
