// Distant Horizons intersection: the exact face inside the quad's bounding box.
//
// The box is deliberately conservative (one face, thickened by a fraction of a block); the real
// intersection is the original DH rectangle plane, clipped to the box's two in-plane extents. This is
// what keeps a LOD section's interior visible instead of filling it with a solid volume.
import world_common;
import math;
import bindings;
import dh_geometry;

[shader("intersection")]
void main() {
    EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[InstanceID() & IDX_MASK];
    DhPackedQuad q = ConstPtr<DhPackedQuad>(g.primAddr)[PrimitiveIndex()];
    float3 lo = float3(q.minX, q.minY, q.minZ);
    float3 hi = float3(q.maxX, q.maxY, q.maxZ);
    uint d = (q.meta >> 16) & 7u;
    uint axis = d < 2u ? 1u : d < 4u ? 2u : 0u;
    float3 origin = ObjectRayOrigin();
    float3 direction = ObjectRayDirection();
    if (direction[axis] == 0.0) {
        return;
    }
    float plane = (lo[axis] + hi[axis]) * 0.5;
    float t = (plane - origin[axis]) / direction[axis];
    if (t < RayTMin() || t > RayTCurrent()) {
        return;
    }
    float3 hit = origin + direction * t;
    uint a = (axis + 1u) % 3u;
    uint b = (axis + 2u) % 3u;
    if (hit[a] < lo[a] || hit[a] > hi[a] || hit[b] < lo[b] || hit[b] > hi[b]) {
        return;
    }
    // Coverage rejection here, not only in the any-hit: continuation rays are traced FORCE_OPAQUE and
    // skip that stage entirely (see dh.rahit).
    uint64_t coverage = uint64_t(asuint(g.rigidDisp.x)) | (uint64_t(asuint(g.rigidDisp.y)) << 32);
    float3 worldHit = WorldRayOrigin() + WorldRayDirection() * t;
    if (dhCovered(coverage, worldHit, dhPrimitive(q).normal.xyz)) {
        return;
    }
    ReportHit(t, 0u, float2(0.0));
}
