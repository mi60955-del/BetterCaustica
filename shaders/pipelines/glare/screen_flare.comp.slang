// Bright-pixel screen glare gather at display size / glare.resolution (quarter by default):
//   1. Starburst  diffraction rays from compact bright pixels (lamps, lava, sun glints on water and
//                 glass). Gathers from local-contrast excess of (band0, band1) over band3 with a soft
//                 ceiling on source luminance, normalised by ray count, with red's envelope decaying
//                 slower than blue's for chromatic ray lengths from a single gather.
//   2. Ghosts     internal reflections of compact bright pixels placed at uv / s around frame centre,
//                 tinted by the lens coating's spectral reflectance at traced incidence angles and
//                 faded at source borders.
//   3. Streak     horizontal coating-blue anamorphic streak gathered along rows from band0 contrast
//                 sources over band2 surround, keeping the line narrow and blue around warm lamps.
//
// Gains arrive from the host with master strength and the screen-flare multiplier already applied;
// composite adds this image before the tone curve and does not scale it again.

import display_common;
import glare_common;
import ghost_model;
import screen_bindings;

[[vk::push_constant]] GlareScreenPush pc;

uint screenHash(uint x) {
    x ^= x >> 16;
    x *= 0x7feb352du;
    x ^= x >> 15;
    x *= 0x846ca68bu;
    x ^= x >> 16;
    return x;
}

float pixelPhase(int2 pixel) {
    uint h = screenHash(uint(pixel.x) * 1973u + uint(pixel.y) * 9277u + 26699u);
    return float(h >> 8) * (1.0 / 16777216.0);
}

float3 starLocal(float2 uv) {
    return band0Image.SampleLevel(uv, 0.0).rgb * 0.7 + band1Image.SampleLevel(uv, 0.0).rgb * 0.3;
}

float3 starSurround(float2 uv) {
    return band3Image.SampleLevel(uv, 0.0).rgb;
}

float3 ghostLocal(float2 uv, float radiusGuess) {
    float s1 = smoothstep(0.0, 0.03, radiusGuess);
    float s2 = smoothstep(0.03, 0.09, radiusGuess);
    float w0 = 1.0 - s1;
    float w1 = s1 - s2;
    float w2 = s2;
    return band0Image.SampleLevel(uv, 0.0).rgb * w0
         + band1Image.SampleLevel(uv, 0.0).rgb * w1
         + band2Image.SampleLevel(uv, 0.0).rgb * w2;
}

float3 ghostSurround(float2 uv, float sizeMix) {
    return lerp(band4Image.SampleLevel(uv, 0.0).rgb, band5Image.SampleLevel(uv, 0.0).rgb, sizeMix);
}

// Fade sources near the sun's own disc when the analytic sun flare owns it (no doubled starbursts).
float sunSourceMask(float2 uv, float aspect) {
    if (pc.sunStrength <= 0.0) {
        return 1.0;
    }
    float2 d = (uv - pc.sunUv) * float2(aspect, 1.0);
    float rSun = max(pc.sunHalfTan / (2.0 * max(pc.tanHalfFovY, 1.0e-4)) * 1.25, 0.02);
    float dist = length(d);
    return smoothstep(rSun, rSun * 1.6, dist);
}

float3 screenStarburst(float2 uv, float aspect, float heightPx, float phase) {
    if (pc.starGain <= 0.0 || pc.blades <= 0) {
        return float3(0.0);
    }
    int lines = (pc.blades % 2 == 0) ? max(pc.blades / 2, 2) : max(pc.blades, 3);
    float lenY = SCREEN_STAR_LENGTH * max(pc.starLength, 0.05) * (pc.tanHalfFovY / REF_TAN_HALF_FOV);
    float lenPx = lenY * heightPx;
    int taps = clamp(int(ceil(lenPx / SCREEN_STAR_SPACING_PX)), SCREEN_STAR_TAPS_MIN, SCREEN_STAR_TAPS_MAX);

    float3 acc = float3(0.0);
    for (int k = 0; k < lines; k++) {
        float angle = pc.bladeRotation + float(k) * (GLARE_PI / float(lines));
        float2 dirUv = float2(cos(angle) / aspect, sin(angle)) * lenY;
        float3 lineSum = float3(0.0);
        for (int t = 0; t < taps; t++) {
            float f = clamp((float(t) + phase) / float(taps), 0.0, 1.0);
            float2 off = dirUv * f;
            float2 pPos = uv + off;
            float2 pNeg = uv - off;
            float3 env = float3(exp(-SCREEN_STAR_DECAY * f / 1.12),
                                exp(-SCREEN_STAR_DECAY * f),
                                exp(-SCREEN_STAR_DECAY * f / 0.88)) * (1.0 / float(taps));
            if (all(pPos >= float2(0.0)) && all(pPos <= float2(1.0))) {
                float3 src = contrastExcessSource(starLocal(pPos), starSurround(pPos),
                                                  STAR_CONTRAST_BASE, STAR_LUMA_GATE, STAR_KNEE_HALF, STAR_SOURCE_CEIL);
                lineSum += src * env * sunSourceMask(pPos, aspect);
            }
            if (all(pNeg >= float2(0.0)) && all(pNeg <= float2(1.0))) {
                float3 src = contrastExcessSource(starLocal(pNeg), starSurround(pNeg),
                                                  STAR_CONTRAST_BASE, STAR_LUMA_GATE, STAR_KNEE_HALF, STAR_SOURCE_CEIL);
                lineSum += src * env * sunSourceMask(pNeg, aspect);
            }
        }
        acc += lineSum / float(lines);
    }
    return acc * (SCREEN_STAR_GAIN * pc.starGain);
}

float3 screenGhosts(float2 uv, float aspect) {
    if (pc.ghostGain <= 0.0) {
        return float3(0.0);
    }
    float3 sum = float3(0.0);
    for (int g = 0; g < GLARE_GHOST_COUNT; g++) {
        float sBase = GLARE_GHOST_PARAMS[g].x;
        if (abs(sBase) < 1.0e-3) {
            continue;
        }
        float rSpotOpen = GLARE_GHOST_PARAMS[g].y;
        float radiusGuess = rSpotOpen * 0.4;
        float sizeMix = smoothstep(0.02, 0.09, rSpotOpen);
        float3 coat = coatingGhostTint(GLARE_GHOST_PARAMS[g].z, GLARE_GHOST_COSI[g], pc.coating, GHOST_SCREEN_SATURATION);

        float3 channelScale = float3(1.0 + GHOST_DISPERSION, 1.0, 1.0 - GHOST_DISPERSION);
        float3 outC = float3(0.0);
        for (int c = 0; c < 3; c++) {
            float sc = sBase * channelScale[c];
            if (abs(sc) < 0.05) {
                sc = sc < 0.0 ? -0.05 : 0.05;
            }
            float2 src = float2(0.5) + (uv - float2(0.5)) / sc;
            if (src.x <= 0.0 || src.x >= 1.0 || src.y <= 0.0 || src.y >= 1.0) {
                continue;
            }
            float fade = smoothstep(0.0, 0.07, edgeMinUv(src)) * sunSourceMask(src, aspect);
            float3 localC = ghostLocal(src, radiusGuess);
            float3 surround = ghostSurround(src, sizeMix);
            float3 srcGlow = contrastExcessSource(localC, surround, GHOST_CONTRAST_BASE,
                                                  GHOST_LUMA_GATE, GHOST_KNEE_HALF, GHOST_SOURCE_CEIL);
            float channelVal = c == 0 ? srcGlow.r : (c == 1 ? srcGlow.g : srcGlow.b);
            float energy = min(1.0 / (sc * sc), GHOST_GATHER_CAP);
            outC[c] = channelVal * (coat[c] * energy * fade);
        }
        sum += outC;
    }
    return sum * (GHOST_SCREEN_GAIN * pc.ghostGain);
}

float3 screenStreak(float2 uv, float aspect, float phase) {
    if (pc.streakGain <= 0.0) {
        return float3(0.0);
    }
    float reach = STREAK_HALF_LENGTH;
    float stepUv = (2.0 * reach) / float(2 * STREAK_TAPS_HALF);
    float3 sum = float3(0.0);
    for (int i = -STREAK_TAPS_HALF; i < STREAK_TAPS_HALF; i++) {
        float x = (float(i) + phase) * stepUv;
        float w = exp(-abs(x) / (reach * STREAK_DECAY_FRAC));
        float2 p = float2(uv.x + x, uv.y);
        if (p.x < 0.0 || p.x > 1.0) {
            continue;
        }
        float3 local = band0Image.SampleLevel(p, 0.0).rgb;
        float3 surround = band2Image.SampleLevel(p, 0.0).rgb;
        float3 src = contrastExcessSource(local, surround, STREAK_CONTRAST_BASE,
                                          STREAK_LUMA_GATE, STREAK_KNEE_HALF, STREAK_SOURCE_CEIL);
        sum += src * (w * sunSourceMask(p, aspect));
    }
    float3 avg = sum / float(2 * STREAK_TAPS_HALF);
    float3 tint = STREAK_TINT / max(glareLuminance(STREAK_TINT), 1.0e-5);
    return tint * (glareLuminance(avg) * (SCREEN_STREAK_GAIN * pc.streakGain));
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    uint width, height;
    outImage.GetDimensions(width, height);
    int2 pixel = int2(dispatchId.xy);
    if (uint(pixel.x) >= width || uint(pixel.y) >= height) {
        return;
    }
    float2 uv = (float2(pixel) + 0.5) / float2(float(width), float(height));
    uint b0w, b0h;
    band0Image.GetDimensions(b0w, b0h);
    float displayH = max(float(b0h) * 2.0, 2.0);
    float displayAspect = float(b0w) / max(float(b0h), 1.0);
    float phase = pixelPhase(pixel);

    float3 outRgb = screenStarburst(uv, displayAspect, displayH, phase)
                  + screenGhosts(uv, displayAspect)
                  + screenStreak(uv, displayAspect, phase);
    outImage[pixel] = float4(max(outRgb, float3(0.0)), 1.0);
}
