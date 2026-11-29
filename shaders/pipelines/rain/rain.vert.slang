// Precipitation, vertex stage: one camera-facing quad per drop, generated from SV_VertexID alone.
//
// Rain hangs a streak on each drop — its length runs along the fall direction, its width along the
// camera's horizontal right axis — so the quad reads as a falling line rather than as a billboard that
// turns to face the eye. Snow hangs a flake on the same drop: a billboard in the plane facing the eye,
// because a flake is round from every side. The colour is resolved here, once per vertex, rather than
// per fragment: it is the same sky radiance for every drop in the frame, and the fragment stage is left
// with the depth test and the drop's own shape.
import rain;
import world_common;
import sky;
import bindings;

[[vk::push_constant]] RainPush pc;

// Two triangles over (left,top), (right,top), (left,bottom), (right,bottom). Corner x is -1..1 across
// the quad, y is 0 at its top and 1 at its bottom.
static const float2 QUAD_CORNERS[6] = {
    float2(-1.0, 0.0), float2(1.0, 0.0), float2(-1.0, 1.0),
    float2(-1.0, 1.0), float2(1.0, 0.0), float2(1.0, 1.0),
};

// The sky radiance a drop is lit by is a fraction of the dome's, not the whole of it: a falling drop is
// a thin scattering shell that only intercepts a sliver of the light crossing its column, and the sky
// the pixels behind it already carry is not removed by the blend. A flake is a solid scatterer instead
// of a shell, and it has to read against that same sky: at parity with the dome a white speck over a
// blue one is a slightly different blue, so the flake is lit well above the sky it falls through.
static const float RAIN_RADIANCE_GAIN = 0.55;
static const float SNOW_RADIANCE_GAIN = 2.2;
// How far a flake's light is pulled off the sky's own hue toward its luminance. Snow scatters every
// wavelength about equally, so the blue of a clear sky must not tint it: 1 is grey-white.
static const float SNOW_DESATURATION = 0.75;

// Near-field fade, in blocks from the eye: a streak that lands closer than this would fill a screen
// corner with a band wider than a block. A flake is small at every distance, but one inside a couple of
// blocks is a soft disc the size of a coin on the lens, so it fades out from further away too.
static const float RAIN_NEAR_FADE_START = 0.5;
static const float RAIN_NEAR_FADE_END = 1.6;
static const float SNOW_NEAR_FADE_START = 0.8;
static const float SNOW_NEAR_FADE_END = 3.0;

struct VertexOutput {
    float4 position : SV_Position;
    [[vk::location(0)]] float2 uv;         // 0..1 across the quad both ways
    [[vk::location(1)]] float opacity;     // this drop's own fade: disc edge, near field, slab ends
    [[vk::location(2)]] float3 radiance;   // ACEScg, already pre-exposed: colour per unit coverage
};

[shader("vertex")]
VertexOutput main(uint vertexIndex : SV_VertexID) {
    VertexOutput output;
    ConstPtr<WorldPush> push = ConstPtr<WorldPush>(pc.worldPushAddr);

    uint drop = vertexIndex / 6u;
    float2 corner = QUAD_CORNERS[vertexIndex - drop * 6u];
    bool snow = pc.snow != 0u;

    // Camera-relative placement. The disc follows the eye horizontally; its base is snapped to whole
    // blocks so stepping off a ledge does not drag the whole field down with the camera, which would
    // read as the weather being glued to the player's helmet.
    float slabHeight = snow ? SNOW_SLAB_HEIGHT : RAIN_SLAB_HEIGHT;
    float slabBottom = snow ? SNOW_SLAB_BOTTOM : RAIN_SLAB_BOTTOM;
    float phase = dropPhase(drop, pc.time, pc.speed, slabHeight);
    float2 wind = pc.wind.xy;
    // How long this drop has been falling since it entered the slab's top edge. The wind carries it
    // sideways over exactly that time, so its drift and a streak's lean are one motion rather than two
    // that could disagree; a flake's swirl rides the same clock for the same reason.
    float fallTime = phase * slabHeight / max(pc.speed, 1.0e-3);
    float2 drift = snow
            ? wind * (SNOW_WIND_SCALE * fallTime) + snowSwirl(drop, fallTime, pc.snowSwirl)
            : wind * fallTime;
    float3 centre;
    centre.xz = rainDropOffset(drop) + drift;
    centre.y = floor(push[0].camOffset.y) - push[0].camOffset.y
            + slabBottom + slabHeight * (1.0 - phase);

    float3 position;
    if (snow) {
        // A flake is a billboard: two world axes perpendicular to the line of sight, so the quad faces
        // the eye from every angle. Straight overhead the horizontal cross with world up degenerates,
        // and the fallback axis keeps the quad a quad instead of collapsing it to a line. A drop that
        // lands on the eye itself has no line of sight to build from; it is faded out below anyway, and
        // the fallback direction is only there so the vertex is finite rather than a NaN.
        float3 toEye = -centre;
        float distanceToEye = length(toEye);
        float3 viewDir = distanceToEye > 1.0e-3 ? toEye / distanceToEye : float3(0.0, 0.0, 1.0);
        float3 up = abs(viewDir.y) > 0.99 ? float3(0.0, 0.0, 1.0) : float3(0.0, 1.0, 0.0);
        float3 rightAxis = normalize(cross(up, viewDir));
        float3 upAxis = cross(viewDir, rightAxis);
        float size = pc.snowSize;
        position = centre
                + rightAxis * (size * 0.5 * corner.x)
                + upAxis * (size * 0.5 * (corner.y * 2.0 - 1.0));
    } else {
        // The streak runs along the drop's velocity — down the fall axis, leaning with the wind — and is
        // centred on the drop, so the fades below are symmetric about it.
        float3 fall = normalize(float3(wind.x, -pc.speed, wind.y));
        position = centre
                - fall * (pc.length * (corner.y - 0.5))
                + pc.camRight.xyz * (pc.width * 0.5 * corner.x);
    }

    output.position = mul(push[0].curViewProj, float4(position, 1.0));
    output.uv = float2(corner.x * 0.5 + 0.5, corner.y);

    // The drop's brightness falls off in the last couple of blocks at either end of the slab, where a
    // drop is either about to leave the field or has just been placed in it. Without it the two ends of
    // the fall would be visible as drops appearing and vanishing on two flat planes.
    float slabFade = saturate(phase * 8.0) * saturate((1.0 - phase) * 8.0);

    // The eye's own neighbourhood is nearly empty: a streak is a distant object in every practical
    // view, and the one that happens to land on the camera would be a screen-wide bar. The disc's rim
    // fades for the mirror reason — it is where the field stops, and a hard edge there would turn every
    // wide look into a circle of weather drawn on the fog.
    float nearFade = smoothstep(snow ? SNOW_NEAR_FADE_START : RAIN_NEAR_FADE_START,
            snow ? SNOW_NEAR_FADE_END : RAIN_NEAR_FADE_END, length(centre));
    float discFade = 1.0 - smoothstep(RAIN_DISC_RADIUS * 0.6, RAIN_DISC_RADIUS, length(centre.xz));
    output.opacity = slabFade * nearFade * discFade;

    // Lit by the sky directly overhead: the zenith is the part of the dome a falling column actually
    // sees from underneath, and going through skyState/skyDiffuseRadiance here means the drops take the
    // same weather dimming and the same time of day as every other surface the sky lights.
    SkyState state = skyState(push[0]);
    float3 skyRadiance = max(skyDiffuseRadiance(skyViewLut, float3(0.0, 1.0, 0.0), state), float3(0.0));
    if (snow) {
        float luminance = dot(skyRadiance, float3(0.2126, 0.7152, 0.0722));
        skyRadiance = lerp(skyRadiance, float3(luminance), SNOW_DESATURATION);
    }
    output.radiance = bt709ToAcesCg(skyRadiance)
            * (push[0].preExposure * (snow ? SNOW_RADIANCE_GAIN : RAIN_RADIANCE_GAIN));
    return output;
}
