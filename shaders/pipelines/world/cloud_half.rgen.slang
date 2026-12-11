// The marched cloud deck at half resolution, for the camera ray.
//
// The deck's march pays a light march at every step, and the camera ray's miss pays the whole thing at
// every sky pixel. This pass walks the deck once per 2x2 block instead and writes the pair the miss
// needs to composite it: rgb is the deck's own radiance in absolute scene units, alpha its transmittance
// over whatever sits behind it. sky.rmiss reads that pair back on the camera segment and keeps marching
// for every other ray, whose direction is not this pixel's.
//
// The image is written for every texel whether or not the full-resolution pixel lands on sky. That is
// what lets the miss read it bilinearly without a depth weight: a texel under terrain still holds the
// cloud its own direction would have shown, so nothing bleeds across a silhouette.
import world_common;
import world_core;
import bindings;
import itrp_volume;
import sky;

[shader("raygeneration")]
void main() {
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    uint2 dispatchIndex = DispatchRaysIndex().xy;
    uint2 dimensions = DispatchRaysDimensions().xy;
    // The dispatch is half the render size per axis, so a texel centre already sits in the middle of the
    // 2x2 block it stands for. The camera's sub-pixel jitter is in render pixels, hence the doubled size;
    // the rounding that made this dispatch ceil(render / 2) leaves at most one pixel of slack in the
    // last texel, which is far below the jitter's own amplitude.
    float2 uv = (float2(dispatchIndex) + 0.5) / float2(dimensions);
    float2 jndc = (uv + worldPush.jitter / (float2(dimensions) * 2.0)) * 2.0 - 1.0;
    float4 nearH = mul(worldPush.invViewProj, float4(jndc.x, jndc.y, 1.0, 1.0));
    float4 farH = mul(worldPush.invViewProj, float4(jndc.x, jndc.y, 0.0, 1.0));
    float3 nearP = nearH.xyz / nearH.w;
    float3 farP = farH.xyz / farH.w;
    float3 dir = normalize(farP - nearP);

    SkyState state = skyState(worldPush);
    CelestialLight cloudLight = dominantCelestialLight(state, transmittanceLut);
    // The pinhole eye, not the lens sample the primary pass may trace with: the deck sits thousands of
    // blocks out, where the aperture's angular displacement is far below this image's own texel.
    float3 camera = itrpAirSpace(worldPush, nearP + worldPush.camOffset);
    VolumeParams vp = itrpVolumeParams(worldPush);
    float rain = saturate(worldPush.cloudWorld.w * worldPush.cloudParams.y);
    float3 sunDir = state.sunDir;
    float scale = itrpCloudUnitScale(state, sunDir, rain);
    float3 ambientLow = skyIrradiance(skyIrradianceLut, float3(0.0, -1.0, 0.0)) * INV_PI / scale;
    float3 ambientHigh = skyIrradiance(skyIrradianceLut, float3(0.0, 1.0, 0.0)) * INV_PI / scale;
    float3 beam = itrpCloudBeam(cloudLight.dir, 1.0, sunDir.y < 0.0 ? 0.002 : 1.0);
    float3 radiance;
    float transmittance;
    float rawTransmittance;
    // A zero background leaves the deck's own radiance and transmittance in the two outputs, which is
    // exactly the pair the miss composites with: background * transmittance + radiance. A ray that
    // never meets the deck returns before either is touched, so it writes the transparent identity.
    itrpVolumeClouds(float3(0.0, 0.0, 0.0), dir, cloudLight.dir, beam, ambientLow, ambientHigh,
            camera, true, vp, scale, radiance, transmittance, rawTransmittance);
    cloudHalf[dispatchIndex] = float4(clamp(radiance, float3(0.0, 0.0, 0.0), float3(HALF_MAX)), transmittance);
}
