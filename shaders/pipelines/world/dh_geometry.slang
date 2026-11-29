// Distant Horizons LOD quads as exact rectangles.
//
// DH's own section mesh is captured on its build thread (DhLodCapture) and packed one 32-byte record
// per quad (DhPackedQuads): VkAabbPositionsKHR followed by the unlit ARGB colour and a bit field. The
// record is both the BLAS input and the hit-shader data, so no duplicate triangle or UV arrays exist.
//
// The box bounds exactly one face, not a solid volume: dh.rint intersects the plane the record names
// and rejects everything outside the rectangle. Treating the box as solid would occlude the interior of
// every LOD section (caves, overhangs, the space under a tree canopy).
module dh_geometry;
import world_common;

// Six scalar floats are deliberate: float3 would pad maxX to offset 16 under std430.
public struct DhPackedQuad {
    public float minX;
    public float minY;
    public float minZ;
    public float maxX;
    public float maxY;
    public float maxZ;
    public uint color; // DH's own unlit ARGB for the face
    public uint meta;  // bit 0..15 tile, 16..18 face, 19 water, 20 transparent, 21..22 material class,
                       // 23..26 block light, 27 vegetation
};

// Prim record for a DH quad. DH quads carry no material-table index: their shading comes from the
// bits above plus the per-tile physical material table (DhLodMaterials) addressed through the
// instance's uvAddr lane.
public Prim dhPrimitive(DhPackedQuad q) {
    Prim p = (Prim)0;
    uint d = (q.meta >> 16) & 7u;
    p.normal = float4(d == 4u ? -1.0 : d == 5u ? 1.0 : 0.0,
                      d == 0u ? -1.0 : d == 1u ? 1.0 : 0.0,
                      d == 2u ? -1.0 : d == 3u ? 1.0 : 0.0,
                      0.0);
    p.tint = float4(float3((q.color >> 16) & 255u, (q.color >> 8) & 255u, q.color & 255u) / 255.0, 0.0);
    uint materialClass = (q.meta >> 21) & 3u;
    p.flags = 2048u
            | ((q.meta & (1u << 19)) != 0u ? 4096u : 0u)   // water
            | ((q.meta & (1u << 20)) != 0u ? 8192u : 0u)   // transparent non-water (glass)
            | (materialClass == 1u ? 16384u : 0u)          // light source
            | (materialClass == 2u ? 32768u : 0u)          // metal
            | (((q.meta >> 23) & 15u) << 16)               // per-face block light
            | ((q.meta & (1u << 27)) != 0u ? (1u << 20) : 0u); // leaves/grass
    p.materialId = 0u;
    p.aux0 = d;
    p.aux1 = q.meta & 65535u;
    return p;
}

// True when a DH hit lies inside a column the fine RT terrain already publishes: the real blocks own
// that space, and drawing the LOD face there duplicates it (z-fighting on the surface, a second water
// plane at the render-distance edge). coverage = the frame's packed column grid, 0 = none.
public bool dhCovered(uint64_t coverage, float3 worldHit, float3 normal) {
    if (coverage == 0) {
        return false;
    }
    ConstPtr<int> header = ConstPtr<int>(coverage);
    float3 inside = worldHit - normal * 0.002;
    int3 cell = int3(floor((inside - float3(header[0], header[1], header[2])) / 16.0));
    if (any(cell < 0) || cell.x >= header[3] || cell.y >= header[4] || cell.z >= header[5]) {
        return false;
    }
    uint word = uint((cell.x + cell.z * header[3]) * header[6] + (cell.y >> 5));
    return (ConstPtr<uint>(coverage + 32)[word] & (1u << uint(cell.y & 31))) != 0u;
}
