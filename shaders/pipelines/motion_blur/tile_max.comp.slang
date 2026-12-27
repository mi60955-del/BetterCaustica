// Tile-max velocity: stores the largest-magnitude weighted velocity in each coarse tile of the
// velocity image. The gather pass marches along this vector so a fast object also bleeds its blur onto
// nearby background pixels it passes over, which a gather along only the pixel's own velocity misses.
//
// Each tile is read in full (at most 16x16 texels for the host's 16-pixel tile size), so the whole pass
// reads each velocity texel once with no neighbourhood overlap and no workgroup shared memory.

import tile_max_bindings;

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    int2 tile = int2(dispatchId.xy);
    uint tilesW, tilesH;
    tileVelocityOut.GetDimensions(tilesW, tilesH);
    if (tile.x >= int(tilesW) || tile.y >= int(tilesH)) {
        return;
    }

    int2 fullSize;
    velocityIn.GetDimensions(fullSize.x, fullSize.y);
    int2 lo = int2((tile.x * fullSize.x) / int(tilesW), (tile.y * fullSize.y) / int(tilesH));
    int2 hi = int2(((tile.x + 1) * fullSize.x) / int(tilesW), ((tile.y + 1) * fullSize.y) / int(tilesH));

    float2 best = float2(0.0);
    float bestSq = 0.0;
    for (int y = lo.y; y < hi.y; ++y) {
        for (int x = lo.x; x < hi.x; ++x) {
            float2 v = velocityIn[int2(x, y)];
            float lenSq = dot(v, v);
            if (lenSq > bestSq) {
                bestSq = lenSq;
                best = v;
            }
        }
    }
    tileVelocityOut[tile] = best;
}
