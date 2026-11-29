// Shared definitions for the precipitation overlay: the push block, the drop field's geometry and the
// hashes that place each drop.
//
// One field serves both kinds of weather. A drop is a camera-facing quad built entirely from
// SV_VertexID — six vertices per drop, no vertex buffer and no per-drop upload. The field is a disc of
// drops around the eye, which is the same camera-attached placement vanilla's own weather uses: what a
// frame draws is always the precipitation in front of the player rather than a fixed patch of world
// they walk out of.
//
// Rain hangs a streak on each drop: the motion blur one frame of falling water leaves. Snow has no such
// smear — a flake is a body a few centimetres across falling at a walking pace — so the same quad
// becomes a billboard around the drop and drifts on a slow swirl instead.
module rain;

// Horizontal radius of the drop disc, in blocks. Wide enough that the streaks still cross the view when
// looking along the horizon, and narrow enough that the disc's edge is past the depth of field.
public static const float RAIN_DISC_RADIUS = 22.0;
// Vertical span of the falling slab, in blocks, and where its bottom edge sits relative to the eye.
// The bottom is below eye level on purpose: a slab that started at the eye would leave a horizon-wide
// band of clear air in a look-down view, which reads as the weather being switched off below the player.
public static const float RAIN_SLAB_HEIGHT = 16.0;
public static const float RAIN_SLAB_BOTTOM = -6.0;

// Snow's own slab. Flakes read over a shorter column than streaks do, so the same drop count packed
// into less air is the denser field a snowfall needs.
public static const float SNOW_SLAB_HEIGHT = 12.0;
public static const float SNOW_SLAB_BOTTOM = -5.0;
// Share of the wind a flake is carried by. Snow is dragged far more than it is blown: at the speed that
// leans a streak noticeably, a flake drifting with the full wind would read as horizontal snowfall.
public static const float SNOW_WIND_SCALE = 0.35;

/** One frame of precipitation geometry, pushed into both stages. Exactly 96 bytes. */
public struct RainPush {
    // The frame's WorldPush: the camera-relative view-projection, the rebased camera offset and the
    // pre-exposure every scene write is scaled by, so the drops land in the same units as the trace.
    public uint64_t worldPushAddr;
    // Display-resolution target size, in texels. The fragment turns SV_Position.xy into the UV the
    // render-resolution depth guide is sampled with.
    public float2 displaySize;
    // xyz the camera's horizontal right axis (world space): the streak quad's width axis. Horizontal
    // rather than perpendicular to the view so a streak stays vertical on screen at any pitch.
    public float4 camRight;
    // How settled the weather is, 0..1: the drops scale with the rain level, and this ramps their
    // opacity in so a drizzle arrives as sparse faint drops instead of popping in.
    public float intensity;
    // Rain: streak length along the fall direction, in blocks.
    public float length;
    // Fall speed in blocks per second.
    public float speed;
    // Rain: streak width along camRight, in blocks. Snow reads its own diameter from snowSize.
    public float width;
    // The player's brightness dial 0..1, an opacity gain on top of intensity.
    public float brightness;
    // The wave clock in seconds. Shared with the water surface, so everything that animates on the
    // weather advances on one clock.
    public float time;
    // Drops this frame; the draw covers six vertices each.
    public uint dropCount;
    // 0 draws rain streaks, 1 draws snowflakes. One field and one draw cover both because the two
    // differ in the shape hung on each drop, not in the drops themselves.
    public uint snow;
    // Snow: the flake's diameter across the billboard, in blocks.
    public float snowSize;
    // Snow: how far a flake wanders from its line of fall, in blocks.
    public float snowSwirl;
    // xy the wind's horizontal velocity in blocks per second — the same wind the streaks lean along and
    // the drops drift with. zw reserved.
    public float4 wind;
};

/**
 * One round of an integer avalanche hash (PCG's output permutation followed by a multiply-xorshift).
 * Every per-drop constant below is a different salt of the drop index, so the drop's position, its
 * phase in the slab and its swirl are independent draws rather than one value reused three ways.
 */
public uint rainHash(uint value) {
    value = value * 747796405u + 2891336453u;
    uint word = ((value >> ((value >> 28u) + 4u)) ^ value) * 277803737u;
    return (word >> 22u) ^ word;
}

/** Hash to 0..1 with 24 bits of mantissa — fine enough that no two adjacent drops land on one point. */
public float rainHashUnit(uint value) {
    return float(rainHash(value) >> 8u) * (1.0 / 16777216.0);
}

/**
 * A drop's horizontal offset from the eye. sqrt of the radius sample is what makes the distribution
 * uniform over the disc's area instead of crowding the centre.
 */
public float2 rainDropOffset(uint drop) {
    float radius = sqrt(rainHashUnit(drop * 4u + 1u)) * RAIN_DISC_RADIUS;
    float angle = rainHashUnit(drop * 4u + 2u) * 6.283185307179586;
    return float2(cos(angle), sin(angle)) * radius;
}

/** The drop's position in a slab {@code height} blocks tall: 0 at the top edge, 1 at the bottom. */
public float dropPhase(uint drop, float time, float speed, float height) {
    float start = rainHashUnit(drop * 4u + 3u);
    return frac(start + time * speed / height);
}

/**
 * A flake's wander around its line of fall, in blocks, as a function of how long it has been falling.
 * Each flake swings on its own two-frequency orbit, and tying the swing to the fall time rather than to
 * the frame clock keeps it part of the drop's path instead of a shake applied wherever the drop happens
 * to be.
 */
public float2 snowSwirl(uint drop, float fallTime, float radius) {
    float phaseA = rainHashUnit(drop * 4u + 5u) * 6.283185307179586;
    float phaseB = rainHashUnit(drop * 4u + 6u) * 6.283185307179586;
    return float2(sin(fallTime * 1.7 + phaseA), cos(fallTime * 1.3 + phaseB)) * radius;
}
