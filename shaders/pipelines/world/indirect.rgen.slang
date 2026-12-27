// Indirect pass of the wavefront renderer.
//
// Resumes the continuations the primary pass queued and runs the bounce loop: NEE toward the sun, RIS
// emitter lighting, thin-surface SSS, BSDF continuation and Russian roulette. It captures no guides and
// owns no motion vectors — guides and primary are deliberately absent from the include list
// below, so guide state cannot leak into this pass by accident.
//
// Lighting is iterative here rather than recursive from closest-hit, so maxRayRecursionDepth stays 1.
// At each surface vertex:
//   * NEE toward the sun — a single analytic directional light, gated by one hit-object visibility
//     query (TerminateOnFirstHit | SkipClosestHit). Lambertian BRDF = albedo/PI.
//   * a cosine-weighted Lambertian continuation ray (throughput *= albedo; the PI and cos cancel).
// Sky / ambient light needs no separate AO pass: continuation rays that escape land in world.rmiss,
// which returns sky radiance — so soft sky fill and contact AO both fall out of the path integral.
//
// Each frame emits a single SPP-averaged (still noisy) estimate; temporal convergence is the denoiser's
// job. With spp > 1 every sample re-traces its own full path, but the first segment's seed-free
// radiance — volume probes, first-vertex interface emission, a terminating first-ray miss — is
// evaluated once, on the first sample, and returned through the prefix out-params: its inputs carry no
// per-sample state, so recomputing it per sample is pure duplication. The prefix is added once at full
// weight after the /spp average — the same accounting seam as PATH_PREFIX_IN_IMAGE; folding it into the
// averaged sum instead would darken it by spp. A first-ray miss additionally ends the resampling: every
// sample's first ray is the same ray, so the samples after the first would only re-derive the identical
// radiance.
// With RR disabled the output is the raw noisy path trace — a reference view, not a converged
// image. Output is scene-linear ACEScg HDR (R16G16B16A16_SFLOAT); display mapping happens afterward.
//
// The build emits an ordinary TraceRay fallback and an optional EXT SER variant from this source.
import world_common;
import world_core;
import math;
import medium;
import segment;
import water;
import trace;
#ifdef CAUSTICA_ENABLE_EXT_SER
import trace_ser;
#endif
import lighting;
import nee_at;
import sky;
import volume;
import itrp_volume;
import bindings;

// Perf switch: true by default, false when built with -DCAUSTICA_NO_VOLUME_PATH. That build compiles the
// volumetric scatter out of this raygen entirely; it is traced instead of this one on frames where every
// volumetric switch is off, because code that never executes still costs registers — 5 ms of the frame.
#ifndef CAUSTICA_VOLUME_PATH
#ifndef CAUSTICA_NO_VOLUME_PATH
#define CAUSTICA_VOLUME_PATH true
#else
#define CAUSTICA_VOLUME_PATH false
#endif
#endif

// Sample Clamp, copied from Cycles (film_clamp_light in kernel/film/light_passes.h). A contribution is
// limited by the SUM of its channels, not per channel, so clamping can only scale a sample down and can
// never shift its hue; the limit is three times the dial for the same reason. Bounce 0 is the path's
// first shaded vertex — what Cycles calls the direct contribution — and every deeper vertex is indirect,
// including the sky and the emission a deeper ray lands on. The dial is in pre-exposed image units (the
// key level the display chain maps), so a zero dial or a zero pre-exposure disables the clamp outright.
public float3 clampSample(float3 contribution, int bounce) {
    float limit = bounce == 0 ? worldPush.sampling.x : worldPush.sampling.y;
    if (limit <= 0.0) {
        return contribution;
    }
    float cap = 3.0 * limit / max(worldPush.preExposure, 1.0e-6);
    float sum = abs(contribution.r) + abs(contribution.g) + abs(contribution.b);
    return sum > cap ? contribution * (cap / sum) : contribution;
}

// Filter Glossy, copied from Cycles (surface_shader_prepare_closures and bsdf_microfacet_blur). A path
// whose rarest sampling decision so far had probability `minPdf` arrived here through a lobe that only
// that fraction of paths takes, and the paths that did are exactly the ones whose continuation can hit a
// tiny bright emitter and survive a long mean as a firefly. Widening every glossy lobe such a path meets
// spreads that sample over the lobe's own support instead of one texel. `minPdf / dial` is Cycles'
// blur_pdf and the alpha is its formula; the result is zero when the dial is off or the path has been
// likely enough to keep the authored sharpness.
public float filterGlossyAlpha(float minPdf) {
    float dial = worldPush.sampling.z;
    if (dial <= 0.0) {
        return 0.0;
    }
    float blurPdf = minPdf / dial;
    return blurPdf < 1.0 ? sqrt(1.0 - blurPdf) * 0.5 : 0.0;
}

// A mirror bounce is only taken from surfaces whose specular lobe is tight enough to act as a mirror:
// stored roughness is GGX alpha, and 0.16 admits polished metal/stone (0.0817 at the default gloss) and
// wet or pooled ground while rejecting the default rough terrain profile. The alignment tolerance keeps
// the reflected ray on the sampled sun/moon direction within half precision's normal error.
static const float MIRROR_BOUNCE_ROUGHNESS_MAX = 0.16;
static const float MIRROR_BOUNCE_ALIGNMENT = 0.999;

// Atmospheric transmittance LUT (RtSkyLut), also bound to world.rmiss at the same binding: raygen reads it
// to colour the NEE sun/moonlight, the miss shader reads it to tint the visible discs and stars.
// `firstSample` routes the first segment's seed-free radiance: the volume probes, the first vertex's
// interface emission and a terminating first-ray miss carry no per-sample state, so they are evaluated
// once — on the first sample — into `prefixL` and skipped by the later samples; main adds `prefixL`
// once at full weight after the /spp average. A first-ray miss also sets `prefixDone`, which stops the
// resampling: every sample's first ray is the same ray, so the later samples would only re-derive the
// identical terminating radiance. Deeper segments diverge per sample and keep the ordinary in-line
// accumulation. With spp == 1 the single sample is the first one, so the same terms flow through the
// prefix and the sum is unchanged (up to floating-point association order).
public float3 tracePath(PathSegment seg, uint2 pix, uint sampleIndex, bool firstSample,
                        out float3 prefixL, out bool prefixDone, out uint shadowRays) {
    prefixL = float3(0.0, 0.0, 0.0);
    prefixDone = false;
    shadowRays = 0u;
    float3 L = float3(0.0, 0.0, 0.0);
    float3 ro = seg.ro;
    float3 rd = seg.rd;
    float3 throughput = seg.throughput;
    // Pass A is fixed at one sample per pixel. Decorrelate each Pass B resample here so configured SPP
    // produces independent lighting/BSDF paths from the shared terminal continuation.
    uint seed = seg.seed ^ sampleIndex * 2246822519u;
    seed = pcg(seed);
    float rayConeWidth = seg.rayConeWidth;
    float rayConeSpread = max(seg.rayConeSpread, RAY_CONE_MIN_SPREAD);
    int maxBounces = int(worldPush.maxBounces);
    int rrStart = maxBounces <= 3 ? 1 : 2;
    // Russian roulette's hot switch: the flag is a kill switch, so the default frame keeps the
    // estimator and a diagnostic frame traces every path to the bounce cap.
    bool rrOn = (worldPush.flags & WORLD_FLAG_RR_DISABLED) == 0u;
    // The rarest sampling decision the path has taken so far: Filter Glossy widens a glossy lobe when it
    // is low. Delta lobes are measure-zero sampling events and leave it at infinity, which is what keeps
    // an authored mirror a mirror on the far side of its reflection. Every update below is gated on the
    // dial, so a frame with the filter off pays one compare per bounce and no lobe maths.
    float minRayPdf = 3.402823e38;
    bool filterGlossyOn = worldPush.sampling.z > 0.0;
    // RIS emitter NEE: direct lighting from block emitters is active when lights are published and the
    // candidate count is non-zero. Otherwise emitters contribute only when a path hits them.
    bool risOn = worldPush.risCandidates > 0u && worldPush.lightCount > 0u && pc.lightBufAddr != 0;
    // Independent light-proposal RNG. Screen-space coherent selection is intentionally deferred until
    // there is a real presampled RIS tile buffer; direct sharing made tile-shaped lighting noise visible.
    // Measured: making a 16x16 tile share this seed recovers at most 1.3ms, so a future pool should share
    // the POOL rather than the seed — the win is in removing dependent loads, not in coherence.
    uint proposalSeed = pix.x * 1973u + pix.y * 9277u + 26699u
            ^ worldPush.frameIndex * 2654435761u ^ sampleIndex * 2246822519u;
    proposalSeed = pcg(proposalSeed);
    // The medium the segment starts in. For the camera segment that is water when the eye is submerged
    // (so the first ray already carries the right relative index and absorption); for a segment split off
    // a dielectric it is whatever the parent was travelling through.
    MediumStack medium = seg.medium;
    bool waterWaves = (worldPush.flags & 16u) != 0u; // animated wave-normal perturbation
    bool fogOn = (worldPush.flags & WORLD_FLAG_FOG) != 0u; // air fog on this segment
    bool waterFogOn = (worldPush.flags & WORLD_FLAG_WATER_FOG) != 0u; // the body's own in-scatter
    bool edgeFadeOn = (worldPush.flags & WORLD_FLAG_EDGE_FADE) != 0u; // the render edge's dissolve
    bool lodFadeOn = worldPush.lodFade.x > 0.0; // the traced LOD field's own far end
    // Sky-disc gate (see world.rmiss): the sun/moon disc is shown to the primary ray and to rays spawned
    // by a specular/dielectric bounce (mirror reflections + refractions of the sun/moon), but hidden from
    // diffuse-sampled continuation rays — those are already covered by the sun NEE, so the tiny disc
    // would be a double-counted firefly. Reset true on every specular/water bounce, false on a diffuse one.
    bool showCelestial = seg.showCelestial;
    // Pass B treats every hit it sees as one indirect-depth step, regardless of material or selected
    // continuation lobe. Deliberately start at zero instead of seg.bounce: the first hit of either
    // queued split branch is still the primary-terminal shading point. Hits 0 and 1 retain SSS; RIS
    // remains active with its full configured candidate count at every hit. Pass A's primary/interface
    // prefix is outside this SSS quality budget.
    int indirectDepth = 0;
    // Opaque surfaces crossed, not raw hits: a path seen through glass spends its first hits on the
    // interface, and counting those would cut the first real surface behind it.
    int opaqueDepth = 0;
#ifndef CAUSTICA_NO_RIS_PATH
    // Tiered emitter sampling: budgets the candidate batch by `risShadedDepth` and stops resampling past
    // RIS_MAX_SHADED_DEPTH. That counter counts the surfaces which reach the emitter-sampling block, so
    // dielectric interfaces and particles (which `continue` earlier) never spend one of its levels.
    bool risTiered = (worldPush.flags & WORLD_FLAG_RIS_TIERED) != 0u;
    uint risShadedDepth = 0u;
    // Simple temporal reuse replaces the spatial + two-layer merge with a merge against this pixel's own
    // history only; see risTemporalSimple.
    bool risSimpleTemporal = (worldPush.flags & WORLD_FLAG_RIS_SIMPLE_TEMPORAL) != 0u;
#endif
    // The analytic diffuse sky term. A shading point's sky irradiance is known in closed form from this
    // frame's SH bake (sky_lut/irradiance.comp), so a diffuse continuation ray that reaches sky adds that
    // instead of the single radiance sample it used to carry — the ray still decides whether sky is visible
    // at all, which is what keeps the term from leaking through geometry. Snapshotted at the lobe split and
    // consumed by the next iteration's miss.
    bool skyIsDiffuse = false;
    float3 skyWeight = float3(0.0, 0.0, 0.0);
    float3 skyNormal = float3(0.0, 1.0, 0.0);
    // The bake is skipped in a dimension with no sky light, so its coefficients would be stale there.
    // Diagnostic A/B: forced false, so every diffuse continuation carries the traced sky sample instead.
    bool skyAnalyticOn = false;
    // The vertex that traced the ray now arriving, carried across iterations so an emitter hit can be
    // apportioned against the light sampling it competes with (see emitterHitMisWeight). `sampled` is the
    // one field that is not a surface property: it records whether that vertex actually ran the emitter
    // sampler, since a vertex that skipped it (tiered cap, no light buffer, RTXDI owning the primary) has
    // nothing to apportion against and its successor must gather emission in full.
    float3 prevVertexPos = float3(0.0);
    float3 prevVertexN = float3(0.0);
    float3 prevVertexV = float3(0.0);
    float3 prevVertexDiffAlb = float3(0.0);
    float3 prevVertexF0 = float3(0.0);
    float prevVertexRough = 0.0;
    float prevVertexPs = 0.0;
    uint prevVertexCandidates = 0u;
    float prevVertexLocalShare = 0.0;
    bool prevVertexSampled = false;
    for (int bounce = seg.bounce; bounce <= maxBounces; bounce++) {
        // Radiance SBT records run any-hit only for true alpha cutout. Translucent/water go straight to
        // closest-hit for dielectric handling. Geometry is double-sided; the chit flips the normal.
        // Primary (bounce 0) is the camera ray (CULL_PRIMARY): sees particles but not the first-person
        // player. Bounce rays are secondary (CULL_SECONDARY): exclude particles, include the player —
        // except those leaving a specular or dielectric interface, which also take CULL_SPECULAR so
        // smoke and dust appear in reflections without starting to occlude light everywhere.
        // showCelestial is that predicate: it is set true at every specular/water/glossy continuation
        // and false at every diffuse one, for the same physical reason it gates the sun disc.
        uint cullMask = bounce == 0 ? CULL_PRIMARY
                : (showCelestial ? CULL_SECONDARY | CULL_SPECULAR : CULL_SECONDARY);
        bool firstSegment = bounce == seg.bounce;
        // The camera segment is the eye's own stretch (bounce 0 of the primary record): it is the only
        // segment that integrates participating media and composites the visible cloud layer. Segments
        // behind a dielectric crossing or after a surface bounce carry surface radiance and Beer-Lambert
        // absorption only, which keeps their rays free of fog marches, water probes and cloud marches.
        bool cameraSegment = firstSegment && seg.bounce == 0;
        // The camera segment of a half-resolution-deck frame takes its cloud layer from cloud_half.rgen's
        // image. Every sample of that segment traces the same ray, so they all read the same texel.
        bool cloudExternal = cameraSegment
                && (worldPush.flags & WORLD_FLAG_CLOUD_HALF) != 0u;
#ifdef CAUSTICA_ENABLE_EXT_SER
        // SER lifetime phase: keep paths that are not roulette-eligible, paths that may terminate via
        // roulette, and paths guaranteed to end at the bounce cap in separate coherence groups. With
        // the roulette switched off no path is ever roulette-terminated, so group 1 stays empty.
        uint pathPhaseHint = bounce >= maxBounces ? 2u : (rrOn && bounce >= rrStart ? 1u : 0u);
        traceRadianceReordered(cullMask, ro, 0.0, rd, 10000.0,
                               showCelestial, rayConeWidth, rayConeSpread, pathPhaseHint, cloudExternal,
                               cameraSegment);
#else
        traceRadiance(cullMask, ro, 0.0, rd, 10000.0,
                      showCelestial, rayConeWidth, rayConeSpread, false, cloudExternal, cameraSegment);
#endif

        if (payload.hitT < 0.0) {
            // Only the FIRST segment's terminating miss is shared: every sample's first ray is the
            // same ray, so sample 0 evaluates the whole seed-free miss into prefixL and main stops
            // resampling the segment (prefixDone). Deeper misses are per-sample rays — each sample
            // that reaches one arrives by its own continuation — and keep the ordinary accumulation.
            bool sharedMiss = firstSegment && firstSample;
            // A ray still in water should leave through a water interface. A miss instead means the
            // streamed/open volume has no known exit; do not reinterpret that unknown region as air
            // and reveal sky. The column the view crossed is still water, though, so the shaft layer
            // integrates it before the path stops — otherwise the water past the streamed edge reads as
            // a black hole in the middle of the body.
            if (medium.current.water) {
                if (sharedMiss) prefixDone = true;
                break;
            }

            // Fog stands in front of the sky on the camera segment: integrate the patchy band over the
            // stretch the eye reaches, then attenuate the sky with the same transmittance, so a low band
            // occludes the horizon. The uniform fog contributes nothing here — a ray that reaches the
            // sky has no surface behind it to fog, and the atmosphere the miss shader returns already
            // carries the aerial perspective.
            if (CAUSTICA_VOLUME_PATH && cameraSegment && fogOn) {
                float3 fogT = throughput;
                float3 fogL = float3(0.0);
                itrpFogLayer(ro, rd, max(worldPush.edgeFade.z * 1.4, 64.0), fogT, fogL, seed);
                prefixL += clampSample(fogL, bounce);
                throughput = fogT;
            }

            // world.rmiss writes sky radiance (gradient + sun/moon disc + stars) into the payload's
            // surface words as a full float3, so this is absolute scene units with nothing to undo. The
            // packed show-celestial flag decides whether this path segment may see the bright disc.
            if (skyIsDiffuse) {
                float3 skyL = skyWeight * skyIrradiance(skyIrradianceLut, skyNormal);
                if (sharedMiss) prefixL += clampSample(skyL, bounce); else L += clampSample(skyL, bounce);
            } else {
                float3 skyL = throughput * payloadSky(); // escaped to sky
                if (sharedMiss) prefixL += clampSample(skyL, bounce); else L += clampSample(skyL, bounce);
            }
            if (sharedMiss) prefixDone = true;
            break;
        }
        // Only a diffuse lobe may claim the analytic sky term. Every other continuation keeps the traced
        // radiance, which is what carries the sun/moon disc into reflections and refractions.
        skyIsDiffuse = false;

        // Beer–Lambert: attenuate along the segment just travelled by the medium it lay inside. Applies
        // to every hit reached while inside a volume dielectric (its own exit face, or whatever content
        // lies within it), shifting the transmitted radiance with distance. Air's extinction is zero, so
        // the ordinary case costs one comparison.
        if (any(medium.current.extinction > 0.0)) {
            throughput *= exp(-medium.current.extinction * payload.hitT);
        }

        // The water column's own in-scatter over the segment just travelled: camera segment only (when
        // the camera is submerged), evaluated by the first sample into the shared prefix. Segments
        // behind a crossing or after a bounce ride Beer-Lambert attenuation alone.
        if (CAUSTICA_VOLUME_PATH && medium.current.water && cameraSegment && firstSample && waterFogOn) {
            prefixL += clampSample(
                    throughput * waterSegmentInScatter(ro, rd, payload.hitT, pix, medium.current), bounce);
        }

        // The air volume in front of this hit, camera segment only and only while the stack medium is
        // air — inside water or a dielectric the stack's own medium owns the volume, so mixing the air
        // field in would double-count it.
        bool segmentIsAir = !any(medium.current.extinction > 0.0);
        if (CAUSTICA_VOLUME_PATH && cameraSegment && fogOn && segmentIsAir) {
            if (firstSample) {
                // The in-scatter accumulates along the segment, so it is added at the throughput the segment
                // STARTED with; the attenuation below then applies to whatever lies behind it.
                float3 fogT = throughput;
                float3 fogL = float3(0.0);
                itrpTransportMedium(ro, rd, payload.hitT, fogT, fogL, seed);
                itrpFogLayer(ro, rd, payload.hitT, fogT, fogL, seed);
                prefixL += clampSample(fogL, bounce);
                throughput = fogT;
            } else {
                // A resample of the shared bounce-0 segment. Its in-scatter is already in the prefix,
                // but this sample's own continuation still looks through the same air, so it pays the
                // fog's transmittance. The patchy band's transmittance only exists where its march
                // runs, which is the first-sample branch above; the uniform fog's closed form is what a
                // resample can afford.
                throughput *= itrpFogTransmittance(ro, rd, payload.hitT);
            }
        }

        // Rain's aerial perspective over the same stretch, from its own medium: it exists whether or
        // not the fog dial is up, so it is a second blend rather than a gain on the first, and it follows
        // the same camera-segment sharing rule — evaluated once into the prefix, with a resample paying
        // only the closed-form transmittance.
        if (CAUSTICA_VOLUME_PATH && cameraSegment && segmentIsAir
                && (worldPush.flags & WORLD_FLAG_RAIN_FOG) != 0u) {
            if (firstSample) {
                float3 rainT = throughput;
                float3 rainL = float3(0.0);
                itrpRainFog(rd, payload.hitT, rainT, rainL);
                prefixL += clampSample(rainL, bounce);
                throughput = rainT;
            } else {
                throughput *= 1.0 - rainFogCoverage(payload.hitT);
            }
        }

        // The render edge's fade. Not a medium: this segment's coverage is the fraction of it that has
        // dissolved into the sky behind it, so everything the segment and its subtree return is scaled by
        // what survives while the sky fills the rest. It runs on every segment rather than the first one
        // only, because a mirror or a refraction of the far world has to lose the same edge the direct view
        // does. A segment that escaped to the sky needs no check of its own: fading sky toward sky is a
        // no-op by construction. It reads no fog or cloud state, so it stays out of the volume switch and
        // compiles into every raygen tier, the volume-free twins included.
        if ((edgeFadeOn || lodFadeOn) && segmentIsAir) {
            // Two separate fades, and a hit reads exactly one of them: LOD terrain only the LOD fade, the
            // traced world only the render distance's. Each band is inert on a frame that does not push it
            // (see PAYLOAD_LOD).
            float coverage = (payload.flags & PAYLOAD_LOD) != 0u
                    ? lodFadeCoverage(ro, rd, payload.hitT)
                    : (edgeFadeOn ? edgeFadeCoverage(ro, rd, payload.hitT) : 0.0);
            if (coverage > 0.0) {
                // The bounce-0 segment is one ray shared by every sample, so its fill is evaluated once and
                // carries no per-sample state; deeper segments each own their ray and add their own.
                if (!firstSegment || firstSample) {
                    float3 fill = throughput * coverage * edgeFadeSky(rd);
                    if (firstSegment) prefixL += clampSample(fill, bounce);
                    else L += clampSample(fill, bounce);
                }
                throughput *= 1.0 - coverage;
            }
        }

        float3 n = payloadNormal(); // oriented toward the incoming ray by the closest-hit
        float3 hitPos = ro + rd * payload.hitT;
        rayConeWidth = max(rayConeWidth + rayConeSpread * max(payload.hitT, 0.0), RAY_CONE_MIN_WIDTH);
        // Vanilla composites the enchantment glint additively over the geometry it decorates
        // (BlendFunction.GLINT) and it is not a scattering surface: the closest-hit resolves the overlay
        // against this face's own UV (see world.rchit), and the path adds it here, once, on the same
        // throughput as the surface. Seed-free at the first vertex, so the first sample routes it into
        // the prefix and the later samples skip it.
        if (payloadGlintOverlay()) {
            float3 overlay = throughput * payloadOverlay();
            if (firstSegment) {
                if (firstSample) prefixL += clampSample(overlay, bounce);
            } else {
                L += clampSample(overlay, bounce);
            }
        }
        uint material = payloadMaterial();
        int hitDepth = indirectDepth++;
        bool opaqueVertex = material == MATERIAL_OPAQUE;
        if (opaqueVertex) opaqueDepth++;

        // ---- Dielectric interface: water, stained glass, ice. ONE handler and one behaviour — every
        // dielectric is a volume. Fresnel from the relative index across the face, then reflect or
        // refract; no diffuse response and no sun NEE, because the surface is specular. Transmission
        // pushes or pops a participating medium, and the segment travelled inside it is attenuated by
        // that medium's extinction rather than by a tint multiply at the interface. A translucent block
        // that emits in its own right is the one local term this interface does carry.
        //
        // Water is the only material that adds anything: the animated wave normal, and a medium marked
        // for the caustic term. Which side of the face we are on comes from the geometry
        // (payloadDielectricEntering), so a stray or missing face cannot desync the medium for the rest
        // of the path.
        if (material == MATERIAL_WATER || material == MATERIAL_DIELECTRIC) {
            bool isWater = material == MATERIAL_WATER;
            bool entering = payloadDielectricEntering();
            float3 tint = payloadAlbedo();
            float transmission = clamp(payloadTransmission(), 0.0, 1.0);

            // The pane's own radiance, added before the Fresnel choice because it leaves along the
            // interface either way the path then goes. Its colour rides the f0 lane (see world.rchit) —
            // the albedo lane holds the transmission filter, which is mixed toward white and would glow
            // paler than the light this same quad casts. Same RIS gate as the diffuse term below: an
            // emitter the previous vertex already sampled must not be gathered twice.
            float emission = payloadEmission();
            bool gateEmitter = risOn && payloadEmitterInList();
            float emitterWeight = 1.0;
            if (gateEmitter) {
                emitterWeight = prevVertexSampled
                        ? emitterHitMisWeight(pix, hitPos, prevVertexPos, prevVertexN, prevVertexV,
                                              prevVertexDiffAlb, prevVertexF0, prevVertexRough,
                                              prevVertexPs, prevVertexCandidates, prevVertexLocalShare)
                        : (showCelestial ? 1.0 : 0.0);
            }
            if (emission > 0.0 && emitterWeight > 0.0) {
                // Seed-free at the first vertex (payload + segment state only), so the first sample
                // routes it into the prefix and the later samples skip it. Deeper dielectric vertices
                // diverge per sample — showCelestial changes after the first lobe choice — and keep
                // the ordinary accumulation.
                if (firstSegment) {
                    if (firstSample) {
                        prefixL += clampSample(throughput * float3(payload.f0) * emission * emitterWeight,
                                bounce);
                    }
                } else {
                    L += clampSample(throughput * float3(payload.f0) * emission * emitterWeight, bounce);
                }
            }
            // This interface continues the path below, but its Fresnel lobe is a delta and its own RIS
            // block is never reached; the next iteration's emitter hit must not inherit the surface that
            // traced into this pane.
            prevVertexSampled = false;

            // At the path cap the continuation cannot be traced, so the Fresnel choice, medium update and
            // roulette step below would all be discarded.
            if (bounce >= maxBounces) {
                break;
            }

            // Ripple the (near-flat) surface normal before any Fresnel/guide use → glints, broken
            // reflections, wobbling refraction. The field is world-locked: the pushed per-band phases turn
            // the rebased hit position back into it, so neither a terrain rebase nor a world wrap moves a
            // crest.
            float3 geometricNormal = n; // unrippled; ray origins offset along this
            if (isWater && waterWaves) {
                float waterFootprint = waterProjectedFootprint(rayConeWidth, rd, geometricNormal);
                n = applyWaterWaves(geometricNormal, hitPos, rd, waterFootprint);
            }

            // The medium this face opens into, and the one it returns to on the way out — which is what
            // the stack remembers.
            Medium entered = makeDielectricMedium(isWater, max(payloadIor(), 1.0), tint, transmission,
                    worldPush.waterOpacity);
            // A face that bounds no volume (see PAYLOAD_DIELECTRIC_THIN) sits inside one medium: it filters
            // the ray and opens nothing, so it must not be given an eta pair that could total-internally
            // reflect. Kept identical to primary.rgen's interface and the guide traversal.
            bool thin = !isWater && (payload.flags & PAYLOAD_DIELECTRIC_THIN) != 0u;
            // Same rule as the primary interface: an exit needs an entry, otherwise there is no crossing.
            if (!thin && !entering && !mediumInsideDenser(medium)) {
                thin = !isWater;
            }
            float etaI = medium.current.ior;
            float etaT = thin || entering ? entered.ior : medium.outer.ior;

            float cosI = clamp(dot(-rd, n), 0.0, 1.0);
            float F = waterReflectance(fresnelDielectric(cosI, etaI, etaT), isWater);
            float3 transmittedDir = refract(rd, n, etaI / etaT);
            // The translucent terrain layer is recessed by TRANSLUCENT_INSET (RtTerrainMesher), so a
            // glass/ice face touching a slab or stair sits a hair behind that neighbour's surface. A full
            // SURF_BIAS would restart the transmitted ray past the neighbour and see through it. Water
            // comes from the fluid mesher, which applies no inset, so it takes the ordinary bias.
            float transmitBias = isWater ? SURF_BIAS : INSET_TRANSMIT_BIAS;

            bool chooseReflection = rndf(seed) < F;
            // The Fresnel choice is this segment's sampling decision too: a reflection off a face that
            // only mirrors a few percent of the light is exactly the rare branch that ends up as a
            // firefly when its continuation hits something bright, so it counts toward Filter Glossy.
            if (filterGlossyOn) {
                minRayPdf = min(minRayPdf, chooseReflection ? F : 1.0 - F);
            }
            if (chooseReflection) {
                rd = isWater && waterWaves
                        ? waterReflectedDir(rd, n, geometricNormal) : reflect(rd, n);
                ro = offsetSurfaceOrigin(hitPos, geometricNormal, rd, SURF_BIAS);
            } else {
                if (dot(transmittedDir, transmittedDir) <= 0.0) break; // TIR with F < 1 cannot happen
                rd = normalize(transmittedDir);
                ro = offsetSurfaceOrigin(hitPos, geometricNormal, rd, transmitBias);
                // Crossing into or out of the volume. Absorption is the medium's job from here, so the
                // tint is NOT also multiplied into the throughput — that would double-count it. A thin
                // face opens no medium, so nothing else would absorb it: the filter is applied directly.
                if (thin) {
                    throughput *= tint;
                } else if (entering) {
                    mediumPush(medium, entered);
                } else {
                    mediumPop(medium);
                }
            }
            showCelestial = true; // specular interface: the continuation ray may see the sun/moon disc
            if (rrOn && bounce >= rrStart) {
                float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), 0.02, 1.0);
                if (rndf(seed) > q) {
                    break;
                }
                throughput /= q;
            }
            continue;
        }

        // Particles (material == 2): camera-facing receiver billboard. The instance mask keeps particles
        // off secondary rays, so this only fires at bounce 0; they receive direct light and one diffuse
        // path continuation into the scene, but never appear in shadows/reflections/GI. A particle vanilla
        // draws self-luminous carries its own radiance instead and is not lit at all (see
        // RtEntities.SELF_LUMINOUS_PARTICLES): emitting and receiving the same torch light would double it.
        if (material == MATERIAL_PARTICLE) {
            float3 albedo = payloadAlbedo();
            float particleEmission = payloadEmission();
            bool selfLit = particleEmission > 0.0;
            if (selfLit) {
                L += clampSample(throughput * albedo * particleEmission, bounce);
            }

            float3 lightDir = celestialLight.dir;
            float lightHalfAngle = celestialLight.halfAngle;
            if (!selfLit && lightHalfAngle > 0.0) {
                lightDir = sampleSquare(lightDir, lightHalfAngle, seed);
            }
            // Billboards are effectively two-sided receivers. Bias from the side facing the light; shadow
            // rays exclude particles anyway, but this keeps the origin sane when the light is behind the
            // camera side.
            float signedNdl = dot(n, lightDir);
            float ndl = abs(signedNdl);
            if (!selfLit && ndl > 0.0 && lightHalfAngle > 0.0) {
                float3 shadowOrigin = hitPos + (signedNdl >= 0.0 ? n : -n) * SURF_BIAS;
                shadowRays++;
                float3 vis = visibility(shadowOrigin, lightDir, 10000.0).transmittance;
                // The same cloud shadow the terrain NEE reads: a clouded sun must not light the
                // billboards it no longer reaches. A fully occluded geometry shadow stays zero.
                if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                    if ((worldPush.flags & WORLD_FLAG_CLOUD_SHADOW) != 0u) {
                        vis *= itrpCloudShadow(worldPush, shadowOrigin, lightDir);
                    }
                }
                if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                    L += clampSample(throughput * albedo * INV_PI * celestialLight.illuminance * ndl * vis,
                            bounce);
                }
            }

            // RIS direct lighting from block emitters (lava, glowstone, torches, ...) — same reservoir
            // sampler as terrain/entities, but two-sided: a billboard has no back face, so light
            // striking either side of the quad should still land (matches the sun/moon NEE above).
#ifndef CAUSTICA_NO_RIS_PATH
            if (!selfLit && risOn) {
                float3 v = -rd;
                // Particles only ever appear at bounce 0, so their shading-point index is always 0.
                uint particleCandidates = 0u;
                float particleShare = 0.0;
                ReservoirPair r = risInitial(pix, hitPos, n, v, rd, albedo,
                                             float3(0.0, 0.0, 0.0), 1.0,
                                             true, 0.0, 0u, risTiered, seed, proposalSeed,
                                             particleCandidates, particleShare);
                ShadedReservoir shaded = shadeReservoirPair(r, pix, hitPos, n, v, rd, albedo,
                        float3(0.0, 0.0, 0.0), 1.0, true, 0.0, 0, particleCandidates, particleShare, 0.0);
                shadowRays += shaded.shadowRays;
                L += clampSample(throughput * shaded.radiance, bounce);
            }
#endif

            if (bounce >= maxBounces) {
                break;
            }
            throughput *= albedo;
            ro = hitPos + n * SURF_BIAS;
            rd = cosineDir(n, seed);
            if (filterGlossyOn) {
                minRayPdf = min(minRayPdf, max(0.0, dot(n, rd)) * INV_PI);
            }
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            showCelestial = false; // diffuse receiver: direct sun/moon was handled by NEE above
            // The billboard hands the next ray to a cosine lobe it sampled itself; emitters arriving that
            // way are not candidates of a light sampler at this vertex, so they gather in full.
            prevVertexSampled = false;
            continue;
        }

        float3 albedo = payloadAlbedo();
        float sss = payloadSss(); // LabPBR SSS strength (0 when absent)
        float3 p = hitPos + n * SURF_BIAS;
        float3 v = -rd; // view direction (toward the camera / incoming ray)

        // Material split. Metals tint F0 by albedo and have no diffuse lobe; dielectrics use a fixed
        // 0.04 F0, sourced from the chit (LabPBR custom/metal F0, or the dielectric default it applies).
        float rough = clamp(payloadRoughness(), 0.0, 1.0);
        float metal = clamp(payloadMetalness(), 0.0, 1.0);
        // Unresolvably tight lobes become exact delta mirrors; everything else keeps its authored value.
        // Snapping to 0 also propagates into the guide buffers, which is what tells RR to hold the
        // reflection sharp instead of accumulating it as a glossy lobe.
        bool exactSpecular = isDeltaAlpha(rough);
        rough = exactSpecular ? 0.0 : rough;
        // Filter Glossy widens this vertex's glossy lobe when the path arrived by an unlikely decision.
        // It runs before every consumer of `rough` below — the sun NEE, the emitter RIS and the
        // continuation lobe — so one widened alpha drives all three, and a delta surface keeps its
        // authored sharpness because a mirror is not what a widened lobe is meant to approximate.
        if (filterGlossyOn && !exactSpecular) {
            rough = max(rough, filterGlossyAlpha(minRayPdf));
        }
        float3 diffAlb = albedo * (1.0 - metal);
        float3 F0 = payload.f0;
        // Probability this vertex's continuation takes the specular lobe. Both the emitter MIS weights and
        // the lobe split below read it, so it is computed once: the balance heuristic has to mix the two
        // lobe densities with exactly the weights the sampling used.
        float ps = exactSpecular && luminance(diffAlb) <= 1.0e-6
                ? 1.0
                : clamp(luminance(F0) / (luminance(F0) + luminance(diffAlb) + 1.0e-4), 0.1, 0.9);

        // Emissive surfaces (lava, glowstone, torches, ...) add radiance directly, colored by albedo.
        // RIS emitter NEE: the direct-hit emission term is gated only for emitters RIS actually samples
        // (payload emitter-in-list bit) — and then only off diffuse continuation rays (showCelestial
        // false), which the previous vertex's RIS already accounted for; the primary ray and
        // specular/dielectric bounces (showCelestial true) still add it, since no emitter NEE happened
        // along those. Emitters NOT in the light buffer (sparse/sub-threshold footprints, entities) are
        // never NEE-sampled, so they always gather — bit-identical to the no-NEE path, no energy lost.
        // Emission is already the full HDR luminance (look-package baseline or absolute cd/m² override
        // multiplier baked in Java at material-compile time — see MaterialHeader.features packing).
        float emission = payloadEmission();
        // One gate drives both the RIS call below and the direct-hit emission here. Emitters RIS does not
        // sample (sparse or sub-threshold footprints, entities) are never candidates, so they always
        // gather; a sampled one is split with light sampling by the balance weight, which is why the
        // lobe the ray arrived on no longer decides on its own.
        bool gateEmitter = risOn && payloadEmitterInList();
        float emitterWeight = 1.0;
        if (gateEmitter) {
            emitterWeight = prevVertexSampled
                    ? emitterHitMisWeight(pix, hitPos, prevVertexPos, prevVertexN, prevVertexV,
                                          prevVertexDiffAlb, prevVertexF0, prevVertexRough, prevVertexPs,
                                          prevVertexCandidates, prevVertexLocalShare)
                    : (showCelestial ? 1.0 : 0.0);
        }
        if (emission > 0.0 && emitterWeight > 0.0) {
            L += clampSample(throughput * albedo * emission * emitterWeight, bounce);
        }

        // NEE: direct light from the dominant celestial body (sun by day, moon by night) — Lambert
        // diffuse + GGX specular, one shadow ray. Jitter the light direction within its square angular
        // extent (celestialLight.halfAngle) so the shadow ray samples the light's quad — soft penumbrae
        // over accumulation. The same sampled direction drives ndl, the shadow ray, and the specular
        // half-vector.
        float3 lightDir = celestialLight.dir;
        float lightHalfAngle = celestialLight.halfAngle;
        // A zero half-angle means the dimension has no celestial body at all (see
        // sky.dominantCelestialLight), so the NEE and SSS terms below would only ever accumulate zero --
        // after paying for a shadow ray. Skip them rather than trace a light that does not exist.
        // An unlit surface takes the same skip: its emission is already its final colour, so adding the
        // celestial term on top would light something vanilla never lit.
        bool hasCelestial = lightHalfAngle > 0.0 && !payloadUnlit();
        if (hasCelestial) {
            lightDir = sampleSquare(lightDir, lightHalfAngle, seed);
        }
        float ndl = max(0.0, dot(n, lightDir));
        if (ndl > 0.0 && hasCelestial) {
            shadowRays++;
            VisibilityResult shadow = visibility(p, lightDir, 10000.0);
            float3 vis = shadow.transmittance;
            // Cloud shadow: the deck's own coverage projected along the (jittered) sun leg. The NEE
            // and the fog's sun legs read the same field. A geometry shadow that is already fully
            // opaque stays zero, so it does not pay for a cloud sample.
            if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                // Height-field self-shadow rides flags as a transmittance factor on this celestial
                // leg's NEE term, so block lights, sky bounces and RR's albedo guide stay untouched.
                // The walk used the same unjittered body direction as celestialLight.dir.
                vis *= payloadReliefShadow();
                if ((worldPush.flags & WORLD_FLAG_CLOUD_SHADOW) != 0u) {
                    vis *= itrpCloudShadow(worldPush, p, lightDir);
                }
            }
            // Underwater receiver whose shadow ray crossed a water surface: scale the direct light by
            // the wave-refraction caustic at the exit point. Focusing scales the incident irradiance,
            // so it applies to the whole NEE term (diffuse + specular).
            if (medium.current.water && waterWaves && shadow.waterHitT > 0.0) {
                vis *= waterCaustic(p + lightDir * shadow.waterHitT, lightDir, shadow.waterHitT);
            }
            if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                float3 brdf = diffAlb * INV_PI; // Lambertian diffuse (f = albedo/PI)
                float3 h = normalize(lightDir + v);
                float ndh = max(0.0, dot(n, h));
                float ndv = max(1.0e-4, dot(n, v));
                float vdh = max(0.0, dot(v, h));
                float D = ggxD(ndh, rough);
                float G = ggxG1(ndv, rough) * ggxG1(ndl, rough); // separable Smith masking
                float3 F = fresnelSchlick(vdh, F0);
                brdf += (D * G) * F / (4.0 * ndv * ndl); // Cook–Torrance specular
                L += clampSample(throughput * brdf * celestialLight.illuminance * ndl * vis, bounce);
            }
            // Mirror bounce: sunlight/moonlight that reaches a receiver after one specular reflection
            // off an axis-aligned mirror plane. Direct NEE above only sees the straight sun/moon ray, so
            // a mirror blocking or accompanying it contributes nothing there. Probe the three world-axis
            // mirror orientations from the first receiver only: the reflected direction for each axis is
            // fixed, and the hit itself confirms the mirror's real normal and near-specular material.
            if (hitDepth == 0 && pc.mirrorBounceStrength > 0.0) {
                float ndvReceiver = max(1.0e-4, dot(n, v));
                uint probeCone = packHalf2(float2(rayConeWidth, rayConeSpread));
                for (uint axis = 0u; axis < 3u; ++axis) {
                    float3 axisNormal = axis == 0u ? float3(1.0, 0.0, 0.0)
                            : axis == 1u ? float3(0.0, 1.0, 0.0)
                            : float3(0.0, 0.0, 1.0);
                    // Incidence cosine on an axis-aligned mirror is |dot(lightDir, axis)|: near zero means
                    // the mirror is edge-on to the light and cannot reflect it toward the receiver.
                    if (abs(dot(lightDir, axisNormal)) <= 1.0e-3) {
                        continue;
                    }
                    float3 wi = reflect(lightDir, axisNormal);
                    float ndlMirror = dot(n, wi);
                    if (ndlMirror <= 0.0) {
                        continue;
                    }
                    shadowRays++;
                    Payload mirrorProbe = traceClosestProbe(CULL_SECONDARY, p, RAY_TMIN, wi, 10000.0,
                            probeCone);
                    if (mirrorProbe.hitT <= 0.0 || (mirrorProbe.flags & PAYLOAD_UNLIT) != 0u) {
                        continue;
                    }
                    float3 mirrorN = unpackNormal(mirrorProbe);
                    float cosI = dot(-wi, mirrorN);
                    if (cosI <= 0.0 || dot(reflect(wi, mirrorN), lightDir) < MIRROR_BOUNCE_ALIGNMENT) {
                        continue;
                    }
                    float mirrorRough = clamp(unpackHalf2(mirrorProbe.roughMetal).x, 0.0, 1.0);
                    if (mirrorRough > MIRROR_BOUNCE_ROUGHNESS_MAX) {
                        continue;
                    }
                    uint mirrorMaterial = mirrorProbe.flags & PAYLOAD_MATERIAL_MASK;
                    float3 mirrorF = float3(0.0, 0.0, 0.0);
                    if (mirrorMaterial == MATERIAL_OPAQUE) {
                        mirrorF = fresnelSchlick(cosI, float3(mirrorProbe.f0));
                    } else if (mirrorMaterial == MATERIAL_WATER
                            || mirrorMaterial == MATERIAL_DIELECTRIC) {
                        float ior = max(unpackHalf2(mirrorProbe.iorTransmission).x, 1.0);
                        mirrorF = float3(waterReflectance(fresnelDielectric(cosI, 1.0, ior),
                                mirrorMaterial == MATERIAL_WATER));
                    }
                    if (max(mirrorF.r, max(mirrorF.g, mirrorF.b)) <= 0.0) {
                        continue;
                    }
                    float3 mirrorPos = p + wi * mirrorProbe.hitT;
                    shadowRays++;
                    VisibilityResult mirrorShadow = visibility(mirrorPos + mirrorN * SURF_BIAS,
                            lightDir, 10000.0);
                    float3 mirrorVis = mirrorShadow.transmittance;
                    if (max(mirrorVis.r, max(mirrorVis.g, mirrorVis.b)) > 0.0) {
                        if ((mirrorProbe.flags & PAYLOAD_RELIEF_SHADOW) != 0u) {
                            mirrorVis *= float((mirrorProbe.flags >> PAYLOAD_RELIEF_SHADOW_SHIFT) & 255u)
                                    * (1.0 / 255.0);
                        }
                        if ((worldPush.flags & WORLD_FLAG_CLOUD_SHADOW) != 0u) {
                            mirrorVis *= itrpCloudShadow(worldPush, mirrorPos, lightDir);
                        }
                    }
                    if (max(mirrorVis.r, max(mirrorVis.g, mirrorVis.b)) <= 0.0) {
                        continue;
                    }
                    float3 mirrorBrdf = diffAlb * INV_PI;
                    float3 hm = normalize(wi + v);
                    float ndhm = max(0.0, dot(n, hm));
                    float vdhm = max(0.0, dot(v, hm));
                    float dm = ggxD(ndhm, rough);
                    float gm = ggxG1(ndvReceiver, rough) * ggxG1(ndlMirror, rough);
                    float3 fm = fresnelSchlick(vdhm, F0);
                    mirrorBrdf += (dm * gm) * fm / (4.0 * ndvReceiver * ndlMirror);
                    float3 mirrorLight = mirrorF * celestialLight.illuminance
                            * (cosI * ndlMirror * pc.mirrorBounceStrength);
                    L += clampSample(throughput * mirrorBrdf * mirrorLight * mirrorVis, bounce);
                }
            }
        }

        // RIS direct lighting from block emitters. Front lobe + SSS backlighting are resampled together
        // and share ONE shadow ray — a light can only be in front of n or behind it, never both, so
        // combining them into one target function is exact, not an approximation. The SSS term is gated
        // off past MAX_SSS_INDIRECT_DEPTH by passing sss=0 there (falls back to plain front-only RIS).
        // The bounce-0 vertex of the primary-terminal path additionally merges last frame's reservoir;
        // see risTemporal. hitDepth restarts at zero for every tracePath call, so it alone is NOT a
        // per-pixel-unique gate: a pixel whose primary hit splits (water, glass, ice) runs a second
        // segment, and spp > 1 runs several. Merging twice would fold the same history into the weight sum
        // twice and let the later write overwrite the reservoir the earlier shade used, so the merge is
        // pinned to sampleIndex 0 — the first vertex of the first sample of the primary-terminal segment.
        //
        // The three fields below leave this block for the emitter MIS weights of the next vertex's hit:
        // the candidate budget and the local/global mixture share describe the light sampling those
        // weights balance against, and `emitterSampled` says whether that sampling happened at all.
        bool emitterSampled = false;
        uint emitterCandidates = 0u;
        float emitterLocalShare = 0.0;
#ifndef CAUSTICA_NO_RIS_PATH
        // Tiered mode also drops the block entirely past RIS_MAX_SHADED_DEPTH: the deeper vertex keeps
        // gathering emitters only when a continuation ray lands on one, which is the same trade the sun
        // NEE's depth gate makes. While RTXDI owns the visible surface's direct light, the bounce-0 vertex
        // skips this block: both estimators would otherwise add the same emitters, and only the deeper
        // vertices, which RTXDI does not see, keep sampling them here. The skip follows
        // seg.primarySurface, not hitDepth alone: a Fresnel reflection branch also starts at hitDepth 0,
        // but its surface is one the guides never describe (the guides resolve the transmitted
        // destination), so RTXDI adds nothing for it and suppressing its emitter RIS would leave the
        // reflected image without the block light the RTXDI-off frame gives it.
        bool risActive = risOn && (!risTiered || risShadedDepth <= RIS_MAX_SHADED_DEPTH)
                && !(hitDepth == 0 && seg.primarySurface
                        && (worldPush.flags & WORLD_FLAG_RTXDI_DI) != 0u);
        if (risActive) {
            float activeSss = hitDepth <= MAX_SSS_INDIRECT_DEPTH ? sss : 0.0;
            ReservoirPair r = risInitial(pix, hitPos, n, v, rd, diffAlb, F0, rough, false, activeSss,
                                         risShadedDepth, risTiered, seed, proposalSeed,
                                         emitterCandidates, emitterLocalShare);
            emitterSampled = true;
            // Only the pinned vertex owns this pixel's history: it is the one whose merge wrote it, and it
            // is the only call allowed to drop a layer afterwards.
            bool ownsWriteBack = hitDepth == 0 && sampleIndex == 0u;
            if (ownsWriteBack) {
                if (risSimpleTemporal) {
                    // Simple mode touches nothing but this pixel's own reprojected footprint: no spatial
                    // borrow from neighbours and no second history layer.
                    r = risTemporalSimple(r, pix, gDepth[pix], hitPos, n, v, rd, diffAlb, F0, rough,
                                          activeSss);
                } else {
                    // Spatial first, temporal second: risTemporal owns the write-back, and the reservoir it
                    // hands to next frame has to contain both reuse stages.
                    r = risSpatial(r, pix, hitPos, n, v, rd, diffAlb, F0, rough, activeSss, seed);
                    r = risTemporal(r, pix, gDepth[pix], hitPos, n, v, rd, diffAlb, F0, rough, activeSss,
                                    seed);
                }
            }
            ShadedReservoir shaded = shadeReservoirPair(r, pix, hitPos, n, v, rd, diffAlb, F0, rough, false,
                                                        activeSss, hitDepth, emitterCandidates,
                                                        emitterLocalShare, ps);
            shadowRays += shaded.shadowRays;
            // NEE-AT feedback: what the distributions should be biased toward is measured, not guessed, so
            // the pixel's own bounce-0 vertex records which emitter it just shaded and how much that emitter
            // contributed. Only the vertex that owns this pixel's history may write it — the same rule the
            // reservoir write-back follows, and for the same reason: any other vertex describes a different
            // surface, and its winner says nothing about this pixel's light. An occluded survivor carries
            // zero radiance and so contributes zero weight, leaving its entry untouched.
            if (ownsWriteBack && (worldPush.flags & WORLD_FLAG_NEE_AT) != 0u) {
                neeAtAccumulateFeedback(neeAtLoadState(worldPush.neeAtStateAddress), pix,
                        r.primary.lightIndex, luminance(throughput * shaded.radiance), true);
            }
            if (ownsWriteBack) {
                // An occluded survivor must not keep its accumulated confidence: without this the sample
                // returns through the temporal merge on every later frame and the pixel keeps paying for
                // the second ray to rediscover that it is hidden.
                if ((shaded.occluded & 1u) != 0u) {
                    clearStoredReservoir(0, pix, gDepth[pix]);
                }
                if ((shaded.occluded & 2u) != 0u) {
                    clearStoredReservoir(1, pix, gDepth[pix]);
                }
                if (pc.traceStatsAddr != 0ull) {
                    if (shaded.primaryTested) {
                        traceStatAdd(TRACE_STAT_PRIMARY_TESTED, 1u);
                    }
                    if (shaded.primaryFailed) {
                        traceStatAdd(TRACE_STAT_PRIMARY_FAILED, 1u);
                    }
                    if (shaded.backupRescued) {
                        traceStatAdd(TRACE_STAT_BACKUP_RESCUED, 1u);
                    }
                }
                // Adaptive SPP: the pixel's reservoir verdict is the only free quality signal available
                // after the shadow rays are already paid for, so a pixel whose primary was fully occluded
                // climbs one sample per frame and a recovering pixel drops one. The base spp is the floor
                // and adaptiveSppMax the ceiling; the map is read next frame, so the cost of a bad pixel
                // is paid once before it buys more samples.
                if (worldPush.sppMapAddr != 0ull) {
                    uint2 mapSize;
                    gDepth.GetDimensions(mapSize.x, mapSize.y);
                    uint2 mapPix = uint2(pix);
                    DevicePtr<uint> sppMap = DevicePtr<uint>(worldPush.sppMapAddr);
                    uint mapIndex = mapPix.y * mapSize.x + mapPix.x;
                    uint base = max(worldPush.spp, 1u);
                    uint cap = max(worldPush.adaptiveSppMax, base);
                    uint target = sppMap[mapIndex];
                    if (shaded.primaryFailed) {
                        target = min(target + 1u, cap);
                    } else if (target > base) {
                        target -= 1u;
                    }
                    sppMap[mapIndex] = target;
                }
            }
            L += clampSample(throughput * shaded.radiance, bounce);
        }
        risShadedDepth++;
#endif

        // Stash this vertex for the next iteration: it is the one that traces the next ray, so its BRDF
        // parameters and its candidate budget are what the emitter MIS weight at that ray's hit balances
        // against. The assignment sits outside the RIS guard and before every `continue` so a vertex that
        // skipped light sampling clears the flag instead of inheriting a stale one.
        prevVertexSampled = emitterSampled;
        prevVertexPos = hitPos;
        prevVertexN = n;
        prevVertexV = v;
        prevVertexDiffAlb = diffAlb;
        prevVertexF0 = F0;
        prevVertexRough = rough;
        prevVertexPs = ps;
        prevVertexCandidates = emitterCandidates;
        prevVertexLocalShare = emitterLocalShare;

        // Thin-surface SSS transmission. Light entering from the back face scatters through toward the
        // viewer via a forward-biased HG phase (leaves/grass backlit by the sun glow when you look
        // through them toward the light source). Shadow ray fires from the back face to avoid
        // self-occlusion. cosT = dot(lightDir, rd): rd tracks the ray toward the sun when the sun is
        // behind the slab, giving cosT ≈ 1 → forward-scatter peak.
        if (sss > 0.0 && hasCelestial && hitDepth <= MAX_SSS_INDIRECT_DEPTH) {
            float backNdl = max(0.0, dot(-n, lightDir));
            if (backNdl > 0.0) {
                shadowRays++;
                VisibilityResult shadowBack = visibility(hitPos - n * SURF_BIAS, lightDir, 10000.0);
                float3 visB = shadowBack.transmittance;
                // Same caustic as the front-face NEE — underwater kelp/seagrass transmission should
                // flicker with the same light bands as the floor around it.
                if (medium.current.water && waterWaves && shadowBack.waterHitT > 0.0) {
                    visB *= waterCaustic(hitPos + lightDir * shadowBack.waterHitT,
                                         lightDir, shadowBack.waterHitT);
                }
                if (max(visB.r, max(visB.g, visB.b)) > 0.0) {
                    float cosT = dot(lightDir, rd);
                    L += clampSample(throughput * diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * backNdl
                            * celestialLight.illuminance * visB, bounce);
                }
            }
        }

        // The radiance arriving from beyond the second opaque vertex is what the probe grid stores:
        // albedo times the cached irradiance is that surface's remaining bounce budget, so the path
        // ends here instead of paying for the deeper continuation and its shadow rays. Opaque hits are
        // counted rather than all hits, so a path seen through glass keeps its first real surface.
        // The probe estimate is only used where the grid has data: an interior the camera and the
        // probe rays cannot reach falls back to tracing instead of turning black.
#ifndef CAUSTICA_NO_PROBE_PATH
        if (worldPush.probeEnabled != 0u && opaqueDepth == 2) {
            float probeConfidence;
            float3 probeRadiance = sampleProbeRadiance(p, n, probeConfidence);
            if (probeConfidence > 0.02) {
                L += clampSample(throughput * diffAlb * probeRadiance, bounce);
                break;
            }
        }
#endif

        // Preserve all local lighting at the terminal hit, but do not sample a continuation that the
        // bounce loop cannot trace.
        if (bounce >= maxBounces) {
            break;
        }

        // Indirect continuation: importance-sample the diffuse OR the GGX specular lobe, chosen by their
        // relative reflectance. The split probability is computed further up, with the surface's BRDF
        // parameters, because the emitter MIS weights need the same number.
        if (rndf(seed) < ps) {
            float3 l;
            if (exactSpecular) {
                // Authored zero is a delta distribution, not a narrow finite GGX lobe. This avoids the
                // degenerate VNDF at alpha=0 and preserves a genuinely sharp reflection without a floor.
                l = reflect(rd, n);
                throughput *= fresnelSchlick(clamp(dot(n, v), 0.0, 1.0), F0) / ps;
            } else {
                float3 h = sampleGGXVNDF(n, v, rough, seed);
                l = reflect(rd, h); // rd = -v: reflect the incoming ray about the microfacet normal
                float ndl2 = dot(n, l);
                if (ndl2 <= 0.0) {
                    break; // microfacet reflects below the surface: terminate this path
                }
                // VNDF + separable Smith ⇒ weight = F · G2/G1(v) = F · G1(l); divide by the lobe pdf ps.
                float3 F = fresnelSchlick(max(0.0, dot(v, h)), F0);
                throughput *= F * ggxG1(ndl2, rough) / ps;
                // The density of the direction just sampled: the VNDF pdf times the lobe's own selection
                // probability, which is the probability Filter Glossy gates the next vertex on.
                if (filterGlossyOn) {
                    float ndv2 = max(1.0e-4, dot(n, v));
                    minRayPdf = min(minRayPdf, ps * ggxD(max(0.0, dot(n, h)), rough)
                            * ggxG1(ndv2, rough) / (4.0 * ndv2));
                }
                rayConeSpread = max(rayConeSpread, rough * RAY_CONE_GLOSSY_SPREAD_SCALE);
            }
            ro = p;
            rd = l;
            showCelestial = true; // specular lobe: this ray is a (glossy) mirror — show the disc
        } else {
            throughput *= diffAlb / (1.0 - ps);
            ro = p;
            rd = cosineDir(n, seed);
            if (filterGlossyOn) {
                minRayPdf = min(minRayPdf, (1.0 - ps) * max(0.0, dot(n, rd)) * INV_PI);
            }
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            showCelestial = false; // diffuse lobe: disc covered by NEE, hide it (anti-firefly)
            // Snapshot T*diffAlb/pi — the whole coefficient of this vertex's exact diffuse-lobe sky
            // integral. throughput already carries the 1/(1-ps) importance weight and the lobe is chosen
            // with probability (1-ps), so the two cancel here; taking the snapshot before the Russian
            // roulette below is what keeps it from being rescaled by the survival factor.
            skyWeight = throughput * (1.0 - ps) * INV_PI;
            skyNormal = n;
            skyIsDiffuse = skyAnalyticOn;
        }

        // Russian roulette on deeper bounces: survive with prob = max channel, rescale survivors.
        if (rrOn && bounce >= rrStart) {
            float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), 0.02, 1.0);
            if (rndf(seed) > q) {
                break;
            }
            throughput /= q;
        }
    }
    return L;
}

void traceIndirectPixel() {
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    // Derive this dispatch's directional light once. The same transmittance LUT drives terrain lighting
    // and the visible sun/moon, keeping atmospheric tint consistent across both consumers.
    celestialLight = dominantCelestialLight(skyState(worldPush), transmittanceLut);
    // The path integral is ACEScg end to end; sky.slang works in linear BT.709, so this is the one seam.
    celestialLight.illuminance = bt709ToAcesCg(celestialLight.illuminance);
    uint2 dispatchIndex = DispatchRaysIndex().xy;
    uint2 dimensions = DispatchRaysDimensions().xy;
    // Every pixel feeds one probe when the grid is on; this runs before the subsample early-out so a
    // subsampled frame still refreshes the whole grid from the pixels that are traced.
#ifndef CAUSTICA_NO_PROBE_PATH
    updateProbeCache(dispatchIndex, dimensions);
    fillProbeRay(dispatchIndex, dimensions);
#endif
    // Subsample factor 2 keeps one pixel per 2x2 block, 3 keeps two of every three per axis. The dropped
    // pixels return immediately and the upsample raygen rebuilds them, so this dispatch keeps
    // full-resolution pixel indexing for the queue, the guides and the reservoir.
    uint subsample = worldPush.indirectSubsample;
    if (subsample >= 2u && ((dispatchIndex.x % subsample) == subsample - 1u
            || (dispatchIndex.y % subsample) == subsample - 1u)) {
        return;
    }
    bool indirectSubsampled = subsample >= 2u;
    int2 pix = int2(dispatchIndex);
    uint spp = max(worldPush.spp, 1u);
    if (worldPush.sppMapAddr != 0ull) {
        // The map was written by this pixel's own write-back vertex last frame; zero means it has no
        // target yet, which leaves the base count. adaptiveSppMax is the same cap the write-back uses.
        DevicePtr<uint> sppMap = DevicePtr<uint>(worldPush.sppMapAddr);
        uint mapped = sppMap[dispatchIndex.y * dimensions.x + dispatchIndex.x];
        spp = clamp(mapped, spp, max(worldPush.adaptiveSppMax, spp));
    }
    uint pixelShadowRays = 0u;
    uint pixelIndex = dispatchIndex.y * dimensions.x + dispatchIndex.x;
    ConstPtr<PackedPathSegment> queue = ConstPtr<PackedPathSegment>(pc.pathQueueAddr);
    float3 frameRadiance = float3(0.0, 0.0, 0.0);
    // Seed-free first-segment radiance summed over the segment chain, added at full weight after the
    // /spp division below. Inside the average it would be darkened by spp — the per-sample estimates
    // each used to carry one prefix copy, and (spp * prefix) / spp = prefix is what the division undid.
    float3 sharedRadiance = float3(0.0, 0.0, 0.0);
    uint recordIndex = pixelIndex;
    // The primary pass pre-wrote the pre-interface fog radiance for dielectric-continuation pixels
    // (see PATH_PREFIX_IN_IMAGE); those pixels accumulate on top of the stored value instead of
    // replacing it.
    bool prefixInImage = false;
    for (uint leaf = 0u; leaf < MAX_PATH_SEGMENTS; ++leaf) {
        PackedPathSegment packed = queue[recordIndex];
        if (leaf == 0u) {
            prefixInImage = (packed.pathFlags & PATH_PREFIX_IN_IMAGE) != 0u;
        }
        PathSegment segment = unpackPathSegment(packed);
        for (uint s = 0u; s < spp; ++s) {
            float3 prefixL;
            bool prefixDone;
            uint sampleShadowRays;
            frameRadiance += tracePath(segment, uint2(pix), s + leaf * spp, s == 0u,
                                       prefixL, prefixDone, sampleShadowRays);
            pixelShadowRays += sampleShadowRays;
            sharedRadiance += prefixL;
            if (prefixDone) {
                // The segment's first ray missed: the remaining samples would re-trace the same ray
                // only to re-derive the identical terminating radiance, which the prefix already
                // carries once.
                break;
            }
        }
        if (packed.nextRecord == PATH_NO_NEXT) {
            break;
        }
        recordIndex = packed.nextRecord;
    }
    traceStatAdd(TRACE_STAT_SHADOW_RAYS, pixelShadowRays);
    traceStatAdd(TRACE_STAT_PIXELS, 1u);
    // Pre-exposure is applied here and nowhere else: the entire path-traced result above is in absolute
    // scene units, and only the fp16 store is normalized.
    //
    // outImage is rgba16f, so anything over 65504 would round to +inf and propagate as NaN
    // through the denoiser. Pre-exposed, it only bites when a pixel would render >65504x mid-grey — the
    // sun mid-transition, a firefly off a tiny emitter — and ACES 2.0 renders anything a few EV over
    // white as white, so it costs nothing visible.
    float3 stored = frameRadiance * (worldPush.preExposure / float(spp));
    stored += sharedRadiance * worldPush.preExposure;
    if (prefixInImage) {
        stored += outImage[pix].rgb;
    }
    if (indirectSubsampled) {
        // Subsampled frames hand the radiance to the upsample pass instead of writing outImage: this
        // dispatch only owns the traced pixels of each block, and the dropped pixels never ran.
        uint2 compactPix = (uint2(pix) / subsample) * (subsample - 1u) + uint2(pix) % subsample;
        indirectHalf[compactPix] = float4(clamp(stored, float3(0.0), float3(HALF_MAX)), 1.0);
        indirectHalfDepth[compactPix] = gDepth[pix];
        return;
    }
    outImage[pix] = float4(clamp(stored, float3(0.0), float3(HALF_MAX)), 1.0);
}

// The fused build (monolithic.rgen.slang) includes this file and supplies one raygen that runs pass A
// and then this path loop, so this dispatch's entry point exists only in the two-pass build.
#ifndef CAUSTICA_MONOLITHIC_TRACE
[shader("raygeneration")]
void main() {
    traceIndirectPixel();
}
#endif
