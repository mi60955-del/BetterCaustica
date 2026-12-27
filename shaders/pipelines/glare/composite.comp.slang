// Full-resolution Glare composite on the scene-linear pre-exposure image, before the display mapper.
//
// Chain order (on exposed ACEScg, written back in scene-linear by dividing by exposure so the display
// pass's own exposure multiply restores the exact exposed values):
//   1. Physical bloom       mix toward the unthresholded geometric-weighted pyramid average (energy
//                           conserving PSF convolution instead of thresholded additive glow).
//   2. Spherical glow       mix toward the narrow band (spherical-aberration soft-focus highlight glow).
//   3. Bloomy fog           mix toward the wide band weighted by scene distance from linearised depth.
//   4. Veiling glare        mix toward the widest band (lens/barrel scatter lifting blacks), plus the
//                           sun's local wide-PSF veil below.
//   5. Point spread         redistributes each highlight's above-white energy into its mip tail and a
//                           soft core, subtracting only what the centre's own excess can give so total
//                           light is conserved and non-highlight pixels are never darkened.
//   6. Halation             red-orange glow from the mid band above a soft-knee threshold.
//   7. Screen bright flare  quarter-resolution starbursts, coating ghosts and blue streaks from
//                           screen_flare.comp.slang (already scaled by master strength).
//   8. Sun analytic flare   full-resolution Fraunhofer sinc^2 starburst, two-bounce paraxial ghosts
//                           from our own ray-traced prescription, wide PSF veil and horizontal blue
//                           streak, gated by sky-depth visibility around the drawn sun disc and by
//                           a bounded response to the sun's own exposed radiance.

import display_common;
import glare_common;
import ghost_model;
import bindings;

[[vk::push_constant]] GlareCompositePush pc;

float sampleDepthAtUv(float2 uv, int2 depthDims) {
    int2 p = clamp(int2(uv * float2(depthDims)), int2(0), depthDims - int2(1));
    return depthImage[p];
}

// Fraction of a 5-tap cross at the sun's position that sees sky in the reversed-Z depth guide. Keeps
// sun ghosts and starbursts from shining through mountains, roofs and trees that cover the sun.
float sunSkyVisibility(float2 sunUv, float sunRadiusPx, int2 displayDims, int2 depthDims) {
    float2 radiusUv = float2(sunRadiusPx * 0.7 / float(displayDims.x),
                             sunRadiusPx * 0.7 / float(displayDims.y));
    float2 offsets[5] = { float2(0.0), float2(radiusUv.x, 0.0), float2(-radiusUv.x, 0.0),
                          float2(0.0, radiusUv.y), float2(0.0, -radiusUv.y) };
    float vis = 0.0;
    for (int i = 0; i < 5; i++) {
        float d = sampleDepthAtUv(sunUv + offsets[i], depthDims);
        vis += (d <= GLARE_SKY_DEPTH) ? 1.0 : 0.0;
    }
    return vis * 0.2;
}

// Peak exposed luma of the sun itself, read from the input scene-linear image inside the drawn disc.
float sunExposedPeakLuma(float2 sunUv, float sunRadiusPx, int2 displayDims, float exposure) {
    float2 stepUv = float2(sunRadiusPx * 0.65 / float(displayDims.x),
                           sunRadiusPx * 0.65 / float(displayDims.y));
    float peak = 0.0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            float2 uvS = sunUv + float2(float(x), float(y)) * stepUv;
            if (uvS.x < 0.0 || uvS.x > 1.0 || uvS.y < 0.0 || uvS.y > 1.0) {
                continue;
            }
            int2 p = clamp(int2(uvS * float2(displayDims)), int2(0), displayDims - int2(1));
            float3 e = max(sceneImage[p].rgb * exposure, float3(0.0));
            peak = max(peak, glareLuminance(e));
        }
    }
    return peak;
}

// Analytic Fraunhofer diffraction starburst around the sun. Angular profile is sinc^2 (sharp core
// with faint diffraction side fringes), radial envelope is a wavelength-scaled power law so red rays
// reach further than blue without any extra texture fetches or pre-baked textures.
float3 sunStarburst(float2 dCenter, float sunSourceHalfTan, bool sunSquare, float pxTan, float tanHalfFovY) {
    if (pc.starburst <= 0.0 || pc.blades < 3) {
        return float3(0.0);
    }
    float r = length(dCenter);
    float fovScale = tanHalfFovY / REF_TAN_HALF_FOV;
    float lengthScale = max(pc.starLength, 0.05) * fovScale;
    float rMax = STAR_MAX_RADIUS * lengthScale;
    if (r >= rMax * 1.2) {
        return float3(0.0);
    }

    float rOutside = r;
    if (sunSquare) {
        float2 qOut = max(abs(dCenter) - float2(sunSourceHalfTan), float2(0.0));
        rOutside = length(qOut);
    } else {
        rOutside = max(r - sunSourceHalfTan, 0.0);
    }
    float rimMask = smoothstep(0.0, max(sunSourceHalfTan * 0.2, pxTan * 3.0), rOutside);

    int spikes = (pc.blades % 2 == 0) ? max(pc.blades, 4) : max(pc.blades * 2, 6);
    float period = GLARE_TAU / float(spikes);
    float phi0 = pc.bladeRotation + GLARE_PI / float(pc.blades);
    float phi = atan2(dCenter.y, dCenter.x) - phi0;
    float wrapped = phi - period * floor(phi / period);
    float deltaAngle = min(wrapped, period - wrapped);

    float widthBase = max(STAR_ANGULAR_WIDTH * fovScale * sqrt(lengthScale), pxTan * 2.2);
    float rAiryBase = STAR_AIRY_TAN * lengthScale;
    float window = 1.0 - smoothstep(rMax * 0.6, rMax * 1.15, rOutside);
    float radialScale = rAiryBase / max(rAiryBase + rOutside, 1.0e-5);

    float3 lamScale = float3(1.12, 1.0, 0.88);
    float3 star = float3(0.0);
    for (int c = 0; c < 3; c++) {
        float lam = lamScale[c];
        float wCone = widthBase * lam * (1.0 + STAR_RAY_SPREAD * rOutside);
        float angular = sinc2Pi(deltaAngle / max(wCone, 1.0e-6));
        float radial = pow(max(radialScale, 0.0), STAR_RADIAL_POWER / lam);
        star[c] = angular * radial;
    }
    float stopGain = clamp(sqrt(pc.fNumber / REF_F_NUMBER), 0.5, 2.5);
    return star * (SUN_STAR_GAIN * pc.starburst * pc.strength * rimMask * window * stopGain);
}

float3 sunGhosts(float2 yTan, float2 lightTan, float pxTan, float fNumber, float tanHalfFovY, float sunSourceHalfTan) {
    if (pc.ghosts <= 0.0) {
        return float3(0.0);
    }
    float lightOff = length(lightTan);
    float catEye = smoothstep(0.12, 0.85, lightOff) * GHOST_CATEYE_SHIFT;
    float2 lightDir = lightTan / max(lightOff, 1.0e-5);
    float3 sum = float3(0.0);
    for (int g = 0; g < GLARE_GHOST_COUNT; g++) {
        float4 gp = GLARE_GHOST_PARAMS[g]; // (sCenter, rSpotOpenTan, glassIndexN, bareR)
        float rGhost = max(gp.y * (GLARE_MODEL_F_OPEN / max(fNumber, 0.5)), 1.0e-4);
        float2 rel = yTan - gp.x * lightTan;
        // Off-axis barrel vignetting shifts the aperture image relative to the front-lens circle,
        // producing lemon/crescent shapes whose bite grows with off-axis angle while staying bounded.
        float2 st = rel + lightDir * (rGhost * catEye);
        if (length(rel) > rGhost * 1.6) {
            continue;
        }
        float rimN = length(rel) / (rGhost * 1.15);
        float stAngle = atan2(st.y, st.x);
        float boundR = polygonApertureRadius(stAngle, pc.blades, pc.bladeRotation);
        float stopN = length(st) / max(rGhost * boundR, 1.0e-5);

        float pxNorm = pxTan / max(rGhost, 1.0e-4);
        float edgeRim = clamp(pxNorm * 1.4 + 0.025, 0.03, 0.35);
        float edgeStop = clamp(pxNorm * 1.4 + 0.025, 0.03, 0.35);
        float covRim = smoothstep(0.0, 1.0, saturate((1.0 - rimN) / edgeRim + 0.5));
        float covStop = smoothstep(0.0, 1.0, saturate((1.0 - stopN) / edgeStop + 0.5));
        float inside = covRim * covStop;
        if (inside <= 0.0) {
            continue;
        }
        float rimBand = smoothstep(0.62, 0.95, stopN) * (1.0 - smoothstep(0.95, 1.08, stopN));
        float body = 0.30 + 0.25 * max(1.0 - stopN * stopN, 0.0);
        float profile = inside * (body + GHOST_RIM_GAIN * rimBand);

        float areaGain = min(GHOST_REF_AREA_TAN2 / max(rGhost * rGhost, 1.0e-6), GHOST_MAX_AREA_GAIN);
        float reflScale = clamp(gp.w / GHOST_BARE_REF, 0.6, 1.5);
        float3 coat = coatingGhostTint(gp.z, GLARE_GHOST_COSI[g], pc.coating, GHOST_SUN_SATURATION);
        sum += coat * (profile * areaGain * reflScale);
    }
    return sum * (GHOST_SUN_BASE * pc.ghosts * pc.strength * coatingRelativeGain(pc.coating));
}

float3 sunVeilAndStreak(float2 dCenter, float tanHalfFovY) {
    float fovScale = tanHalfFovY / REF_TAN_HALF_FOV;
    float3 acc = float3(0.0);
    if (pc.veilingGlare > 0.0) {
        float sigma = SUN_VEIL_SIGMA * fovScale;
        float psf = wideLorentzPsf(length(dCenter), sigma);
        float peakNorm = psf * (2.0 * GLARE_PI * sigma * sigma);  // peak-normalised Lorentzian skirt
        acc += float3(SUN_VEIL_GAIN * pc.veilingGlare * pc.strength * peakNorm);
    }
    if (pc.streak > 0.0) {
        float lenT = SUN_STREAK_LEN * fovScale;
        float wT = SUN_STREAK_WIDTH * fovScale;
        float sx = dCenter.x / max(lenT, 1.0e-5);
        float sy = dCenter.y / max(wT, 1.0e-5);
        float streak = exp(-abs(sx) * 2.2) * exp(-sy * sy);
        float3 tint = STREAK_TINT / max(glareLuminance(STREAK_TINT), 1.0e-5);
        acc += tint * (streak * SUN_STREAK_GAIN * pc.streak * pc.strength);
    }
    return acc;
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    int2 pix = int2(dispatchId.xy);
    uint w, h;
    outImage.GetDimensions(w, h);
    int2 displayDims = int2(int(w), int(h));
    if (pix.x >= displayDims.x || pix.y >= displayDims.y) {
        return;
    }

    float4 src = sceneImage[pix];
    float exposure = max(exposureImage[int2(0, 0)], 1.0e-6);
    float3 exposedBase = max(src.rgb, float3(0.0)) * exposure;
    if (pc.strength <= 0.0) {
        outImage[pix] = src;
        return;
    }

    float3 hdr = exposedBase;
    float2 uv = (float2(pix) + 0.5) / float2(displayDims);
    float tanHalfFovY = max(pc.tanHalfFovY, 1.0e-4);
    float fNumber = clamp(pc.fNumber, 0.7, 32.0);

    float4 b0 = band0Image.SampleLevel(uv, 0.0);
    float4 b1 = band1Image.SampleLevel(uv, 0.0);
    float4 b2 = band2Image.SampleLevel(uv, 0.0);
    float4 b3 = band3Image.SampleLevel(uv, 0.0);
    float4 b4 = band4Image.SampleLevel(uv, 0.0);
    float4 b5 = band5Image.SampleLevel(uv, 0.0);
    float4 b6 = band6Image.SampleLevel(uv, 0.0);

    if (pc.bloom > 0.0) {
        float s = clamp(pc.bloomSpread, 0.3, 0.99);
        float w0 = 1.0;
        float w1 = s * w0;
        float w2 = s * w1;
        float w3 = s * w2;
        float w4 = s * w3;
        float w5 = s * w4;
        float w6 = s * w5;
        float3 sum = b0.rgb * w0 + b1.rgb * w1 + b2.rgb * w2 + b3.rgb * w3
                   + b4.rgb * w4 + b5.rgb * w5 + b6.rgb * w6;
        float3 bloomAvg = sum / (w0 + w1 + w2 + w3 + w4 + w5 + w6);
        hdr = lerp(hdr, bloomAvg, saturate(BLOOM_BASE_MIX * pc.bloom * pc.strength));
    }

    if (pc.softFocus > 0.0) {
        float3 narrow = (b0.rgb + b1.rgb + b2.rgb) * (1.0 / 3.0);
        hdr = lerp(hdr, narrow, saturate(SOFT_FOCUS_BASE * pc.softFocus * pc.strength));
    }

    if (pc.bloomFog > 0.0) {
        uint dw, dh;
        depthImage.GetDimensions(dw, dh);
        float z = sampleDepthAtUv(uv, int2(int(dw), int(dh)));
        float denom = abs(z + pc.projDepth.x);
        float distBlocks = (z <= GLARE_SKY_DEPTH || denom < 1.0e-7)
                ? 10000.0 : clamp(abs(pc.projDepth.y) / denom, 0.0, 10000.0);
        float fogFactor = 1.0 - exp(-distBlocks / BLOOM_FOG_DISTANCE);
        float3 wide = (b3.rgb + b4.rgb + b5.rgb + b6.rgb) * 0.25;
        hdr = lerp(hdr, wide, saturate(FOG_BASE_MIX * pc.bloomFog * pc.strength * fogFactor));
    }

    if (pc.veilingGlare > 0.0) {
        float3 widest = (b5.rgb + b6.rgb) * 0.5;
        hdr = lerp(hdr, widest, saturate(VEIL_HAZE_BASE * pc.veilingGlare * pc.strength));
    }

    if (pc.pointSpread > 0.0) {
        float tailLuma = 0.25 * (b1.a + b2.a + b3.a + b4.a);
        float2 coreStep = float2(POINT_CORE_RADIUS_PX / float(displayDims.x),
                                 POINT_CORE_RADIUS_PX / float(displayDims.y));
        float coreNeighbors = band0Image.SampleLevel(uv + float2(coreStep.x, 0.0), 0.0).a
                            + band0Image.SampleLevel(uv - float2(coreStep.x, 0.0), 0.0).a
                            + band0Image.SampleLevel(uv + float2(0.0, coreStep.y), 0.0).a
                            + band0Image.SampleLevel(uv - float2(0.0, coreStep.y), 0.0).a;
        float coreLuma = (b0.a * 4.0 + coreNeighbors) * 0.125;

        float ownExcess = max(glareLuminance(exposedBase) - GLARE_POINT_SPREAD_WHITE, 0.0);
        float baseWhiteLum = min(glareLuminance(exposedBase), 1.0);
        float headroom = max(glareLuminance(hdr) - baseWhiteLum, 0.0);
        float spreadShare = min(POINT_SPREAD_BASE * pc.pointSpread * pc.strength
                                + POINT_SPREAD_PER_VEIL * pc.veilingGlare, 1.0);
        float coreShare = min(POINT_SPREAD_CORE_SHARE * pc.pointSpread * pc.strength, 1.0 - spreadShare);
        float givenLum = min((spreadShare + coreShare) * ownExcess, headroom);
        float lumaHdr = max(glareLuminance(hdr), 1.0e-5);
        hdr *= max(lumaHdr - givenLum, 0.0) / lumaHdr;

        float3 tint = lerp(float3(1.0), exposedBase / max(glareLuminance(exposedBase), 1.0e-4), 0.5);
        tint /= max(glareLuminance(tint), 1.0e-4);
        hdr += tint * (spreadShare * tailLuma + coreShare * coreLuma);
    }

    if (pc.halation > 0.0) {
        float3 mid = (b1.rgb + b2.rgb + b3.rgb) * (1.0 / 3.0);
        float3 halHl = softKneeHighlight(mid, HALATION_THRESHOLD, HALATION_THRESHOLD * HALATION_KNEE_FRAC);
        float halLum = glareLuminance(halHl);
        halLum = halLum / (1.0 + halLum / HALATION_SOFT_CAP);
        float3 halTint = HALATION_TINT / max(glareLuminance(HALATION_TINT), 1.0e-5);
        hdr += halTint * (halLum * HALATION_BASE * pc.halation * pc.strength);
    }

    float3 screenFlare = max(screenImage.SampleLevel(uv, 0.0).rgb, float3(0.0));
    hdr += screenFlare;

    if (pc.sunStrength > 0.0) {
        uint dwSun, dhSun;
        depthImage.GetDimensions(dwSun, dhSun);
        float aspect = float(displayDims.x) / float(max(displayDims.y, 1));
        float2 tanSpan = float2(2.0 * tanHalfFovY * aspect, 2.0 * tanHalfFovY);
        float2 yTan = (uv - float2(0.5)) * tanSpan;
        float2 lightTan = (pc.sunUv - float2(0.5)) * tanSpan;
        float2 dCenter = yTan - lightTan;
        float pxTan = tanSpan.y / float(max(displayDims.y, 1));
        float sunRadiusPx = max(pc.sunHalfTan / (2.0 * tanHalfFovY) * float(displayDims.y), 2.0);

        float skyVisible = sunSkyVisibility(pc.sunUv, sunRadiusPx, displayDims, int2(int(dwSun), int(dhSun)));
        float vis = pc.sunStrength * skyVisible;
        if (vis > 1.0e-4) {
            float peakLuma = sunExposedPeakLuma(pc.sunUv, sunRadiusPx, displayDims, exposure);
            float sunLight = peakLuma / (peakLuma + SUN_FLARE_SOFT_KNEE);
            float sunFactor = vis * sunLight;
            float3 sunAdd = sunStarburst(dCenter, pc.sunHalfTan, pc.sunSquare != 0, pxTan, tanHalfFovY)
                          * (sunFactor * 3.0);
            sunAdd += sunGhosts(yTan, lightTan, pxTan, fNumber, tanHalfFovY, pc.sunHalfTan)
                    * (sunFactor * 3.0);
            sunAdd += sunVeilAndStreak(dCenter, tanHalfFovY) * (sunFactor * 4.0);
            hdr += max(sunAdd, float3(0.0));
        }
    }

    float3 outSceneLinear = max(hdr, float3(0.0)) / exposure;
    outImage[pix] = float4(outSceneLinear, src.a);
}
