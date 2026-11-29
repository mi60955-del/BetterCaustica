// Distant Horizons any-hit: column-coverage rejection for every ray, and shadow transmission for the
// two see-through LOD materials.
//
// Coverage rejection lives here as well as in the intersection shader because radiance traversal after
// the first bounce is traced with RAY_FLAG_FORCE_OPAQUE and never runs an any-hit stage: a LOD face
// standing inside a published section would otherwise occlude GI and sky light through real canopies.
import world_common;
import math;
import bindings;
import dh_geometry;

[shader("anyhit")]
void main(inout Payload payload, in float2 attributes) {
    EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[InstanceID() & IDX_MASK];
    Prim pr = dhPrimitive(ConstPtr<DhPackedQuad>(g.primAddr)[PrimitiveIndex()]);

    float3 hit = WorldRayOrigin() + WorldRayDirection() * RayTCurrent();
    uint64_t coverage = uint64_t(asuint(g.rigidDisp.x)) | (uint64_t(asuint(g.rigidDisp.y)) << 32);
    if (dhCovered(coverage, hit, pr.normal.xyz)) {
        IgnoreHit();
        return;
    }

    bool shadow = (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u;
    if (!shadow) {
        return; // radiance rays accept the surface and continue to the closest-hit
    }
    // A LOD leaf face is a solid rectangle standing for cutout foliage: treating it as opaque leaves the
    // inside of every distant crown pitch black.
    if ((pr.flags & (1u << 20)) != 0u) {
        packAlbedo(payload, unpackAlbedo(payload) * lerp(float3(1.0), pr.tint.rgb, 0.3) * 0.55);
        IgnoreHit();
        return;
    }
    bool water = (pr.flags & 4096u) != 0u;
    bool glass = (pr.flags & 8192u) != 0u;
    if (water || glass) {
        float3 tint = bt709ToAcesCg(srgbToLinear(pr.tint.rgb));
        packAlbedo(payload, unpackAlbedo(payload) * lerp(float3(1.0), tint, water ? 0.5 : 0.2));
        if (water) {
            // The nearest water crossing feeds the same caustic term the traced water surface uses.
            payload.hitT = payload.hitT < 0.0 ? RayTCurrent() : min(payload.hitT, RayTCurrent());
        }
        IgnoreHit();
    }
}
