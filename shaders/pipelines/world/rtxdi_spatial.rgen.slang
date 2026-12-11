// RTXDI direct lighting, second half: spatial resampling and shading. This is a separate dispatch
// because spatial resampling reads its neighbours' temporal reservoirs, which the preceding dispatch
// produces; sharing a dispatch would let it read undefined neighbours.
//
// The shaded estimate is added to the indirect output at full strength — no 1/spp factor. A reservoir
// is not a path sample: its history length plays the role the sample count plays for the path tracer,
// and dividing by spp as well would darken it by spp.
//
// Under WORLD_FLAG_RTXDI_DEBUG (composite.debug-view 14) every pixel is instead REPLACED by the RTXDI
// estimate: zero where the guides describe no surface or the reservoir shades to nothing, the shaded
// radiance everywhere else. The view answers exactly where RTXDI contributes direct light, so a frame
// whose refractions are lit only in part of the image can be read directly instead of A/B'd.
import rtxdi_bridge;
import bindings;
import world_common;
import world_core;

[shader("raygeneration")]
void main()
{
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    if ((worldPush.flags & WORLD_FLAG_RTXDI_DI) == 0u || pc.rtxdiReservoirAddr == 0ull)
    {
        return;
    }

    uint2 dispatchIndex = DispatchRaysIndex().xy;
    uint2 dimensions = DispatchRaysDimensions().xy;
    if (any(dispatchIndex >= dimensions))
    {
        return;
    }
    int2 pix = int2(dispatchIndex);
    bool debugView = (worldPush.flags & WORLD_FLAG_RTXDI_DEBUG) != 0u;

    float3 hitPos;
    float3 n;
    float3 v;
    float3 rd;
    float3 diffAlb;
    float3 F0;
    float rough;
    if (!rtxdiPrimarySurface(pix, hitPos, n, v, rd, diffAlb, F0, rough))
    {
        if (debugView)
        {
            outImage[pix] = float4(0.0, 0.0, 0.0, 1.0);
        }
        return;
    }

    float3 radiance = rtxdiSpatialShade(pix, hitPos, n, v, rd, diffAlb, F0, rough);
    if (debugView)
    {
        outImage[pix] = float4(clamp(radiance * worldPush.preExposure,
                float3(0.0, 0.0, 0.0), float3(HALF_MAX, HALF_MAX, HALF_MAX)), 1.0);
    }
    else
    {
        outImage[pix] += float4(radiance * worldPush.preExposure, 0.0);
    }
}
