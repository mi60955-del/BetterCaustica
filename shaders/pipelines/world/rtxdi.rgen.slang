// RTXDI direct lighting, first half: initial and temporal resampling for the primary-visible surface.
// See rtxdi_bridge.slang for the four-stage split.
//
// This pass runs once per pixel after the indirect dispatch has accumulated its samples, so it reads
// the guides the primary pass left and rebuilds the shading surface from them. It writes the temporal
// reservoir for rtxdi_spatial.rgen.slang to combine; the shaded radiance and its visibility are the
// spatial pass's business, because only it knows which sample the pixel finally keeps.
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

    float3 hitPos;
    float3 n;
    float3 v;
    float3 rd;
    float3 diffAlb;
    float3 F0;
    float rough;
    if (!rtxdiPrimarySurface(pix, hitPos, n, v, rd, diffAlb, F0, rough))
    {
        return;
    }

    rtxdiTemporalPass(pix, hitPos, n, v, rd, diffAlb, F0, rough);
}
