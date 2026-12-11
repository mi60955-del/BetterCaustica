// The two terms grouped with the volumetrics that are NOT the air: the water body's own in-scatter
// and the render edge's dissolve.
//
// The air fog, the cloud decks and their ground shadow live in itrp_volume.slang. They were moved
// there wholesale (see that module's header) and this file keeps only the parts that are separate
// systems: a body of water is a participating medium the path tracer already carries in its stack
// (medium.slang), and the render edge is not a medium at all — it is a blend of the finished
// segment toward the sky behind it. That is why the edge section, unlike the rest, is not behind
// CAUSTICA_VOLUME_PATH: it compiles into every raygen tier, the volume-free twins included, and
// must not read fog, cloud or water state.
import world_common;
import world_core;
import medium;
import math;
import trace;
import sky;
import water;
import bindings;
import itrp_volume;

// ---- The sky along the view ray ---------------------------------------------------------------
//
// What the fog and the edge fade dissolve into: the SKY RADIANCE in this direction, not the
// hemisphere's average irradiance. Sampling the same radiance the miss shader would have returned
// is what makes a fully dissolved segment land on the sky it hides; a hemisphere average cannot do
// that — a sunset's energy sits in a few degrees above the horizon while the average is dominated
// by the cold upper dome. Below-horizon rays mirror to their horizon elevation, the same way
// world.rmiss mirrors an escaping ray: the view LUT's lower half is the space floor, and air seen
// downward is haze, not space.
public float3 fogSkyRadiance(float3 rd) {
    SkyState state = skyState(worldPush);
    return skyDiffuseRadiance(skyViewLut, float3(rd.x, abs(rd.y), rd.z), state);
}

// ---- The render edge's fade --------------------------------------------------------------------
//
// The loaded world stops at the render distance, so the far hills end in a hard stepped cliff
// against the sky. This dissolves that edge: a coverage that rises from zero at edgeFade.y to
// edgeFade.x at edgeFade.z, applied as an alpha-over toward the sky behind the ray.
//
// The traced Distant Horizons field has an end of its own, and a fade of its own to dissolve it
// (WorldPush.lodFade), which only a PAYLOAD_LOD hit reads. The two are separate features with
// separate switches and dials, and they own disjoint ranges: the render distance's fade covers the
// traced world out to the render edge and never touches LOD terrain, while the LOD fade begins at or
// beyond that edge and never reaches inside it.
//
// Not a medium: a medium scatters, so a haze built out of one both lights the view up and leaves
// the surface untouched, which reads as fog laid over everything instead of terrain going away. The
// coverage IS the blend weight, and there is no cost beyond the sky fetch on segments that reach it.
// This section is compiled into every raygen tier; keep it free of fog, cloud and water state.
//
// Distances are measured from the EYE rather than along the segment, so a mirror, a pane of glass
// or a refraction showing the far side carries the same fade the direct view does. A ray that
// escapes to the sky needs no special case: fading sky toward sky is a no-op by construction.
float edgeFadeBand(float4 band, float3 ro, float3 rd, float t) {
    float peak = band.x;
    if (peak <= 0.0) {
        return 0.0;
    }
    float begin = band.y;
    // One block of band, so a start fraction at its clamp cannot make the smoothstep's width zero.
    float edge = max(band.z, begin + 1.0);
    // The trace runs in rebased space, where the eye sits at camOffset rather than at the origin.
    float3 eyeRelative = ro + rd * t - worldPush.camOffset;
    return peak * smoothstep(begin, edge, length(eyeRelative));
}

public float edgeFadeCoverage(float3 ro, float3 rd, float t) {
    return edgeFadeBand(worldPush.edgeFade, ro, rd, t);
}

public float lodFadeCoverage(float3 ro, float3 rd, float t) {
    return edgeFadeBand(worldPush.lodFade, ro, rd, t);
}

public float3 edgeFadeSky(float3 rd) {
    return fogSkyRadiance(rd);
}

// ---- The rain's aerial perspective -------------------------------------------------------------
//
// A cell of rain is an aerosol that is there for as long as the sky is raining, whether or not the
// height fog is dialled up: the fog is a bank of mist the player places, rain fog is what a downpour
// itself does to the view. It makes the far end of the view dissolve into the overcast sky instead of
// ending on a hard, fully saturated edge, and it eats the block light that has to cross it.
//
// Closed form, no march and no probe: one blend of everything behind the segment toward the sky along
// the view ray, with the surviving share returned through the throughput so the surface behind it is
// attenuated by exactly the number the blend used:
//
//     L = T * L_behind + (1 - T) * sky(rd),  T = exp(-rain * gain * RAIN_FOG_DENSITY * d)
//
// which is the v53 source's `lerp(radiance, fogColour, 1 - exp(-rain * RAIN_FOG_DENSITY * d))`
// written as a medium so it composes with the fresnel branches and the deeper bounces. The colour is
// the sky along the ray rather than a constant, which is what makes fogged terrain melt into the
// horizon; the deck's own thickness flattens it toward grey, as overcast light does.
public static const float RAIN_FOG_DENSITY = 0.0045;    // 1/block at full rain: 50% at ~154 blocks
public static const float RAIN_FOG_MIN_LEVEL = 0.001;   // below this the weather is not raining
public static const float3 RAIN_FOG_TINT = float3(0.96, 0.99, 1.05); // rain-washed, very slightly cool

// How much of the segment rains out. `fogControl.y` is the rain gain dial, so zero switches the term
// off without a bit of its own.
public float rainFogCoverage(float distance) {
    float rain = worldPush.weather.x;
    float gain = max(worldPush.fogControl.y, 0.0);
    if (rain <= RAIN_FOG_MIN_LEVEL || gain <= 0.0 || distance <= 0.0) {
        return 0.0;
    }
    return 1.0 - exp(-rain * gain * RAIN_FOG_DENSITY * distance);
}

public float3 rainFogRadiance(float3 rd) {
    // The sky along the ray, one tint cooler. There is deliberately no separate overcast damping on
    // top: the sky bake already dims and desaturates the atmosphere for the weather, so a fully rained
    // out segment lands exactly on the sky the miss shader would have returned and the horizon has no
    // seam. A second hand-made grey here only made the far terrain darker than the sky it sits against.
    return fogSkyRadiance(rd) * RAIN_FOG_TINT;
}

public void itrpRainFog(float3 rd, float distance, inout float3 throughput, inout float3 radiance) {
    float coverage = rainFogCoverage(distance);
    if (coverage <= 0.0) {
        return;
    }
    radiance += throughput * coverage * rainFogRadiance(rd);
    throughput *= 1.0 - coverage;
}

// ---- The water body's in-scatter ---------------------------------------------------------------
//
// The body's own glow — the reason a submerged view has depth instead of reading as a dark window —
// lit by the sky above the surface exactly once per segment. It attenuates nothing: the throughput
// keeps its per-channel Beer-Lambert attenuation through the caller.
//
// The constant medium makes the single-scatter integral exact rather than marched, in the per-channel
// extinction (so the tint of a deep body survives instead of being averaged into a grey milk):
//
//     L = (sigmaS/sigmaT) * (1 - T) * (ambient + phase * E_sun)
//
// with T = exp(-sigmaT * t). sigmaS/sigmaT is the pushed single-scatter fraction by construction
// (medium.waterScattering), so no coefficient is derived twice, and the (1 - T) share bounds the whole
// term by the light that reaches the water: the body can never return more than the sky it is lit by.
// An earlier form integrated sigmaS * path * E_sun instead, which is a multiple of the sun's irradiance
// rather than a share of a radiance — it saturated to a flat, colourless sheet over every lit body.
//
// Hue. Water scatters the short end hardest and absorbs the long end, so an in-scatter grey in its
// own albedo reads as white gauze over the whole body no matter how the amplitude is dialled down.
// The source's per-body scattering albedo is carried per channel here, normalised to unit mean so it
// tints the term without changing the energy the density dial sets.
public static const float3 WATER_SCATTER_ALBEDO = float3(0.55, 0.72, 0.90);
public static const float WATER_SURFACE_TRANSMIT = 0.92; // how much of the sky reaches the body
public static const float WATER_AMBIENT_DOWN = 0.45;     // ambient anisotropy looking down
public static const float WATER_AMBIENT_UP = 1.0;        // ... and looking up
public static const float WATER_PHASE_ENERGY = 0.7;

// The ambient field DECAYS WITH DEPTH: sky light reaches a sample only after crossing the water above
// it, so the body is read as depth rather than as a single sheet of haze. The surface is the pushed
// sea-level plane (water1.w) — exact for oceans; for elevated water the depth clamps at zero.
public float3 waterSegmentInScatter(float3 ro, float3 rd, float t, float2 pix, Medium medium) {
    float3 sigmaT = medium.extinction;
    float3 sigmaS = medium.scattering;
    if (any(sigmaT <= 0.0) || any(sigmaS <= 0.0) || t <= RAY_TMIN) {
        return float3(0.0, 0.0, 0.0);
    }
    // Scattering albedo of the body, normalised to unit mean: the hue the term is missing.
    float3 tint = WATER_SCATTER_ALBEDO
            * (3.0 / (WATER_SCATTER_ALBEDO.r + WATER_SCATTER_ALBEDO.g + WATER_SCATTER_ALBEDO.b));
    // Both sources sit on ONE radiance scale — the sky above the surface — because that is what the
    // in-scatter is a share of: the ambient is the sky's irradiance over the hemisphere, the shaft is
    // the same irradiance along the sun weighted by the phase function. Falling back to the sun's
    // illuminance as a radiance here is what made one lit body brighter than the sky it sits under.
    float3 skyRadiance = skyIrradiance(skyIrradianceLut, float3(0.0, 1.0, 0.0)) * INV_PI;
    // Downward sky light is dimmer at the bottom of the view than at the top, because the water it
    // came through scatters it sideways on the way: the source's directional ambient weight.
    float upF = smoothstep(-0.2, 0.6, rd.y);
    float3 light = worldPush.water1.z * WATER_SURFACE_TRANSMIT
            * lerp(WATER_AMBIENT_DOWN, WATER_AMBIENT_UP, upF) * skyRadiance;
    bool shadow = (worldPush.flags & WORLD_FLAG_VOLUME_SHADOW) != 0u
            && celestialLight.halfAngle > 0.0;
    if (shadow) {
        float3 p = ro + rd * (t * 0.5);
        VisibilityResult probe = visibility(p, celestialLight.dir, 10000.0);
        float vis = luminance(probe.transmittance);
        if (vis > 0.0) {
            float3 legT = float3(1.0);
            if (probe.waterHitT > 0.0) {
                legT = exp(-sigmaT * probe.waterHitT);
            }
            // The sun leg's own absorption and the cloud deck's shadow above the surface, so overcast
            // water loses its shaft with everything else. One shadow ray serves the whole segment.
            float phase = hg(dot(rd, celestialLight.dir), medium.phaseG) * WATER_PHASE_ENERGY;
            light += phase * skyRadiance
                    * (legT * itrpCloudShadow(worldPush, p, celestialLight.dir)) * vis;
        }
    }
    float3 depthT = exp(-sigmaT * max(worldPush.water1.w - ro.y, 0.0));
    float3 ratio = sigmaS / sigmaT;
    return tint * ratio * (1.0 - exp(-sigmaT * t)) * depthT * light;
}
