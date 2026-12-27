// Distant Horizons closest-hit: one exact LOD rectangle, shaded from the quad record and the
// per-tile material table. DH's raster output is never read; this hit IS the far surface.
//
// The record carries DH's unlit colour plus the block's DH material class, and the instance's own
// lanes point at the column coverage grid, the tile -> physical-material table and DH's block-ratio
// atlas. Nothing here allocates a material-table slot per LOD face: DH's quads have no block state,
// only a tile id, so the material is resolved through that table exactly the way DH's own renderer
// does it.
import world_common;
import math;
import bindings;
import dh_geometry;

void payloadSetPacked(inout Payload payload, uint material, float roughness, float metalness,
        float emission, float sss, float ior, float transmission, uint emissionSource) {
    payload.flags = material | (emissionSource << PAYLOAD_EMISSION_SOURCE_SHIFT);
    payload.roughMetal = packHalf2(float2(roughness, metalness));
    payload.emissionSss = packHalf2(float2(emission, sss));
    payload.iorTransmission = packHalf2(float2(ior, transmission));
}

void payloadSetDielectric(inout Payload payload, uint material, bool entering) {
    if (material != MATERIAL_WATER && material != MATERIAL_DIELECTRIC) return;
    if (entering) payload.flags |= PAYLOAD_DIELECTRIC_ENTERING;
}

// DH 3.3 BlockTextureRegistry encodes RGB ratios around 128 with the ratio coverage in alpha:
// multiplying the face colour by 2*ratio restores the block's own texture. The tile is 16x16 inside
// the atlas, so the sub-block hit position selects the texel and the ray cone selects the mip.
float3 dhFaceColor(DhPackedQuad q, Prim pr, EntityGeom g, bool water, float2 cone) {
    float3 color = pr.tint.rgb;
    if (water || pr.aux1 == 0u || g.reserved.x == 0u) {
        return color;
    }
    Sampler2D atlas = entityAlbedoTex[NonUniformResourceIndex(int(g.reserved.x))];
    float3 local = frac(ObjectRayOrigin() + ObjectRayDirection() * RayTCurrent());
    float2 faceUv = pr.aux0 == 0u ? float2(local.x, 1.0 - local.z)
            : pr.aux0 == 1u ? local.xz
            : pr.aux0 == 2u ? float2(1.0 - local.x, 1.0 - local.y)
            : pr.aux0 == 3u ? float2(local.x, 1.0 - local.y)
            : pr.aux0 == 4u ? float2(local.z, 1.0 - local.y)
            : float2(1.0 - local.z, 1.0 - local.y);
    float hitWidth = max(cone.x + cone.y * max(RayTCurrent(), 0.0), 1.0e-5);
    float lod = clamp(log2(max(hitWidth * 16.0, 1.0)), 0.0, 4.0);
    uint atlasW, atlasH;
    atlas.GetDimensions(atlasW, atlasH);
    // Stay inside the tile at the selected mip, or neighbouring blocks bleed in at grazing angles.
    float edge = 0.5 * exp2(lod);
    float2 tile = float2(pr.aux1 % 256u, pr.aux1 / 256u) * 16.0;
    float2 uv = (tile + clamp(faceUv * 16.0, float2(edge), float2(16.0 - edge)))
            / float2(atlasW, atlasH);
    float4 ratio = atlas.SampleLevel(uv, lod);
    return lerp(color, saturate(color * ratio.rgb * 2.0), ratio.a);
}

[shader("closesthit")]
void main(inout Payload payload, in float2 attributes) {
    EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[InstanceID() & IDX_MASK];
    DhPackedQuad q = ConstPtr<DhPackedQuad>(g.primAddr)[PrimitiveIndex()];
    Prim pr = dhPrimitive(q);

    float3 n = normalize(mul((float3x3)ObjectToWorld3x4(), pr.normal.xyz));
    bool entering = dot(WorldRayDirection(), n) < 0.0;
    if (!entering) n = -n;
    bool water = (pr.flags & 4096u) != 0u;
    bool glass = (pr.flags & 8192u) != 0u;

    float3 albedo = bt709ToAcesCg(
            srgbToLinear(dhFaceColor(q, pr, g, water, unpackHalf2(payload.rayCone))));
    // DH material class: lamps and lava glow like their near counterparts, and are gathered only by
    // rays that hit them, exactly as near block lights are.
    bool emissive = (pr.flags & 16384u) != 0u;
    bool metal = (pr.flags & 32768u) != 0u;
    // Resource-pack physical material of the block this face's tile came from: roughness, metalness and
    // light emission. Unknown tiles keep the DH material-class fallback.
    uint tileMaterial = (g.uvAddr != 0 && pr.aux1 != 0u && !water && !glass)
            ? ConstPtr<uint>(g.uvAddr)[pr.aux1 & 65535u] : 0u;
    bool known = (tileMaterial & 0x80000000u) != 0u;

    // A whole LOD face averages many texels: a roughness floor keeps its shading stable instead of
    // sparkling, and water keeps the traced water surface's own material.
    MaterialHeader waterHeader = MaterialHeader();
    uint waterId = g.reserved.y;
    float waterRoughness = 0.02;
    float waterIor = 1.33;
    float waterTransmission = 1.0;
    if (waterId != 0u) {
        waterHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[waterId];
        waterRoughness = max(waterHeader.params.x, 0.004);
        waterIor = max(waterHeader.params.z, 1.0);
        waterTransmission = clamp(waterHeader.params.w, 0.0, 1.0);
    }
    float roughness = water ? waterRoughness
            : glass ? 0.08
            : known ? max(float(tileMaterial & 255u) / 255.0, 0.25)
            : metal ? 0.45 : 0.9;
    float metalness = known ? float((tileMaterial >> 8) & 255u) / 255.0 : 0.0;
    float lightEmission = known ? float((tileMaterial >> 16) & 15u) / 15.0 : 0.0;
    // DH stores how strongly block light reaches each face; its own renderer lights LODs with it, which
    // is what keeps far streets and windows beside a lamp visible at night. A sky-less dimension fills
    // DH's islands with full block light, so the ambient term is dropped there (real lamps still glow
    // through lightEmission above).
    float faceLight = float((pr.flags >> 16) & 15u) / 15.0;
    bool skyLit = ConstPtr<WorldPush>(pc.worldPushAddr)[0].skyEnvironment.x != 0.0;
    float glow = (!water && !glass && skyLit) ? 0.15 * faceLight / (4.0 - 3.0 * faceLight) : 0.0;
    float emission = max(emissive ? (lightEmission > 0.0 ? lightEmission : 1.0) : 0.0, glow);

    // Rain darkens and smooths far tops the way it does up close, without the near puddle field.
    bool top = n.y > 0.5;
    float wet = (!water && !glass && top) ? saturate(pc.wetness) * smoothstep(0.1, 0.9, n.y) : 0.0;
    if (wet > 0.0) {
        roughness = max(0.02, roughness * (1.0 - 0.8 * wet));
        albedo *= 1.0 - wet * 0.25;
    }
    // Water's ((1.33-1)/(1.33+1))^2 Fresnel; glass and stone sit at the usual 4% dielectric. Opaque
    // LOD faces follow the same specular controls as near materials; the dielectric interfaces keep
    // their authored reflectance because their reflection is a Fresnel branch, not a GGX F0.
    float3 f0 = water ? float3(0.02, 0.02, 0.02) : float3(0.04, 0.04, 0.04);
    if (!water && !glass) {
        f0 = min(f0 * pc.specularReflection, float3(1.0));
        roughness = clamp(roughness / max(pc.specularGloss, 0.01), 0.0, 1.0);
    }

    payload.hitT = RayTCurrent();
    payload.motionPrev = half3(0.0h, 0.0h, 0.0h); // world-static geometry: camera-only motion
    packAlbedo(payload, albedo);
    packNormal(payload, n);
    uint material = water ? MATERIAL_WATER : glass ? MATERIAL_DIELECTRIC : MATERIAL_OPAQUE;
    payload.f0 = half3(f0);
    payloadSetPacked(payload, material, roughness, metalness, emission, 0.0,
            water ? waterIor : glass ? 1.5 : 1.0,
            water ? waterTransmission : glass ? 1.0 : 0.0,
            emission > 0.0 ? EMISSION_SOURCE_UNIFORM : EMISSION_SOURCE_NONE);
    payloadSetDielectric(payload, material, entering);
    if (water || glass) {
        // A LOD face is a sheet, never a closed volume: both sides are the same medium.
        payload.flags |= PAYLOAD_DIELECTRIC_THIN;
    }
    payload.flags |= PAYLOAD_LOD;
}
