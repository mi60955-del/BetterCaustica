// Shared definitions for all ray-tracing stages. The generateShaderRecords task generates typed Java
// records and serializers from Slang reflection.
module world_common;

// Read-only device pointer with explicit std430 layout. The layout parameter is LOAD-BEARING: a bare
// Ptr<T> gets Slang's "natural" layout (no vec4 16-byte alignment → e.g. WorldPush.sunDir lands at 200
// instead of the Java writer's 208, silently reading garbage) and additionally requires the
// scalarBlockLayout device feature. Keep std430 unless RtDeviceBringup explicitly enables that feature;
// this alias is the single layout switch and generated Java serialization stays in lock-step.
public typealias ConstPtr<T> = Ptr<T, Access.Read, AddressSpace.Device, Std430DataLayout>;
public typealias DevicePtr<T> = Ptr<T, Access.ReadWrite, AddressSpace.Device, Std430DataLayout>;

// Push constant block. The hot inline lanes avoid dereferencing WorldPush for values that are read in
// hit shaders or used for raygen control flow — every 64-bit device address lives here for exactly that
// reason, rather than behind the worldPushAddr indirection. tableAddr/entityTableAddr/materialTableAddr
// are read in world.rahit/world.rchit, which load WorldPush only for the breaking overlay and the
// height-field self-shadow; the light-buffer addresses are only read in world.rgen, which loads WorldPush
// anyway, but keeping every Addr in one place means there is exactly one struct to check when adding a new
// device buffer, instead of two.
public struct WorldPushConstants {
    public uint64_t worldPushAddr;
    public uint64_t tableAddr;
    public uint64_t entityTableAddr;
    public uint64_t materialTableAddr;
    public uint64_t lightBufAddr;        // RIS emitter-NEE global light buffer (0 = none published)
    public uint64_t lightAliasAddr;      // power-weighted O(1) alias table (0 = uniform fallback)
    public uint64_t lightLocalAliasAddr; // power aliases relative to each section's range
    public uint64_t lightGridCellAddr;   // dense light grid cell headers (0 = global proposals only)
    public uint64_t lightGridSpanAddr;   // packed weighted section spans referenced by cell headers
    // previous-frame light index -> current-frame light index, or -1 when that emitter is gone. Rebuilt
    // with each published generation and uploaded in the same arena, so it always describes the
    // generation the previous frame actually traced with.
    public uint64_t lightTranslationAddr;
    public uint64_t pathQueueAddr;       // packed primary -> indirect continuation records
    public uint frameIndex;
    // Global surface wetness 0..1, applied to every material's authored porosity. It rides the push
    // constant rather than WorldPush because the closest-hit shader evaluates materials and never
    // dereferences WorldPush at all, so a WorldPush field would cost that hot path an extra address
    // load per hit to fetch one frame-constant scalar.
    public float wetness;
    // How far a parallax-displaced texel may sit below its flat position, in sprite-local UV (one
    // sprite spans one block face, so 0.25 is LabPBR's 25% of a block). Scales the whole parallax
    // response; 0 disables the march entirely, which is also the only way to tell a parallax artifact
    // apart from everything else on a surface that has a height field.
    public float parallaxDepth;
    // Layer budget ceiling for that march, in steps. The walk derives its live count from how far the ray
    // has to travel and caps it here, so this is the quality a frame actually pays for; the compile-time
    // loop bound only has to be at least this large.
    public int parallaxLayers;
    // Material feature switches (bits below), read from the push constant for the same reason wetness is:
    // the closest-hit shader evaluates materials without dereferencing WorldPush for them. Every bit is set
    // by default, so a default frame is identical to one rendered before the switches existed.
    public uint materialToggles;
    // Parallax style, PARALLAX_STYLE_*. A style is a choice rather than a switch, so it rides its own lane
    // instead of a materialToggles bit: the switches answer "is this feature on" and this answers "which
    // one", and a frame of either style draws the same set of features.
    public int parallaxStyle;
    // xy the terrain origin reduced mod 4096 — the same anchor the water waves use, and periodic in the
    // puddle field's own 4096-block lattice, so a rebase never shifts a puddle. z the Puddle Coverage dial
    // (0 = no standing water); w reserved. The anchor rides here rather than through WorldPush because the
    // closest-hit material path must not pay an extra device load per hit for a frame constant.
    public float4 puddleParams;
    // Host-armed indirect-trace counters (RtTraceStats): a uint block the raygen updates with atomics and
    // the host copies back a frame later. Zero disables every write. It rides the push block because the
    // reservoir shading path in lighting.slang counts shadow rays and layer outcomes, and that path must
    // not pay an extra WorldPush dereference per shadow ray just to find the counter base.
    public uint64_t traceStatsAddr;
    // RTXDI's DI reservoir buffer: three screen-tiled arrays of packed reservoirs, addressed directly
    // because the library indexes it as an array of typed records and a descriptor would buy nothing
    // for a buffer only the raygen touches. Zero disables the RTXDI pass.
    public uint64_t rtxdiReservoirAddr;
    // Spatial resampling's neighbour table: 2D offsets in the unit disc, indexed by
    // RTXDI_CalculateSpatialNeighborOffsetIndex. Zero disables the spatial pass.
    public uint64_t rtxdiNeighborOffsetAddr;
    // Count of entries in that table minus one; the library masks its neighbour sequence with it.
    public uint rtxdiNeighborOffsetMask;
    // Emitter candidates per pixel for the RTXDI initial reservoir: drawn from the same section light
    // grid and global alias table the renderer's emitter RIS uses, so it tracks that sampler's quality.
    public uint rtxdiSamples;
    // Specular reflection controls, read during closest-hit material evaluation so the sun/moon NEE,
    // emitter RIS, traced reflection and RR specular guides all receive one scaled material. The first
    // multiplies F0 (clamped at 1), the second divides GGX roughness alpha; both are 1 at the authored
    // material and higher values brighten or sharpen its mirror response.
    public float specularReflection;
    public float specularGloss;
    // Strength of the single-bounce mirror light path: celestial light reflected once off a near-mirror
    // surface onto a receiver. 0 disables the probe rays entirely; 1 is the physically scaled response.
    public float mirrorBounceStrength;
};

// materialToggles bits. Each one gates a material feature the renderer would otherwise apply whenever the
// asset authors it, so a player can isolate one channel against the rest.
public static const uint MATERIAL_TOGGLE_TEXTURE_EMISSION = 1u;  // a pack's own _s emissiveness
public static const uint MATERIAL_TOGGLE_BLOCK_EMISSION = 2u;    // block-state and block-light emission
public static const uint MATERIAL_TOGGLE_SUBSURFACE = 4u;        // labPBR subsurface scattering
public static const uint MATERIAL_TOGGLE_POROSITY = 8u;          // labPBR porosity, which gates wetness absorption
public static const uint MATERIAL_TOGGLE_ENTITY_PARALLAX = 16u;
// Height-field self-shadow: the relief a height-mapped surface exposes also blocks the sun across it.
public static const uint MATERIAL_TOGGLE_PARALLAX_SHADOW = 32u;

// parallaxStyle values (pc.parallaxStyle). Sharp snaps a displaced texel onto the shading grid and
// orients the band it uncovers as a wall, so authored hard edges read as cut geometry. Smooth leaves the
// offset continuous and reads the field a mip coarser, so the same relief reads as a rounded bevel.
public static const int PARALLAX_STYLE_SMOOTH = 0;
public static const int PARALLAX_STYLE_SHARP = 1;

// worldPush.flags volumetric bits (Java mirrors them in RtComposite). Every bit is clear by default, so a
// frame rendered before the volumetrics existed is bit-identical to one after: the flags gate every
// itrp_volume.slang read, the WorldPush volume block rides along inert.
// The world border's haze joins the height fog's medium instead of bringing its own bit: Java sets this
// one when either is on, and every consumer that asks "is there air fog on this segment" gets both.
public static const uint WORLD_FLAG_FOG = 1u << 7u;           // air fog: height fog + the patchy band
public static const uint WORLD_FLAG_CLOUD = 1u << 8u;         // visible cloud layer (marched or flat)
public static const uint WORLD_FLAG_WATER_FOG = 1u << 9u;     // the water body's own in-scatter
// The rain's own aerial perspective (volume.slang's rain section). Independent of WORLD_FLAG_FOG: it
// is not the height fog dialled up, it is the aerosol a downpour carries, and it is up for exactly as
// long as the weather is raining. The host keeps such a frame off the volume-free raygen records:
// the term lives in the volume path.
public static const uint WORLD_FLAG_RAIN_FOG = 1u << 11u;
public static const uint WORLD_FLAG_VOLUME_DEBUG = 1u << 12u;  // write the volume debug image
// The visible cloud deck is marched once per 2x2 block by cloud_half.rgen instead of once per camera
// miss. Only meaningful while the marched deck is the layer (the flat sheet has no march to move), so
// the host raises it together with WORLD_CLOUD_MODE_MARCHED and never on its own.
public static const uint WORLD_FLAG_CLOUD_HALF = 1u << 13u;
// The render edge's fade (volume.slang's edge section). Deliberately independent of WORLD_FLAG_FOG: the
// fade is a blend of the finished segment toward the sky, not a medium, so it works with every volumetric
// switch off and compiles into every raygen tier, the volume-free twins included. The host's lean test
// therefore ignores this flag.
public static const uint WORLD_FLAG_EDGE_FADE = 1u << 16u;
// The lens's reflection-inclusive focus: while up, the depth image the autofocus meter reads carries the
// distance to the reflected image on every pixel whose mirror lobe is what that pixel shows, instead of
// the distance to the mirror surface that image sits behind. Raised only while the lens is metering (see
// RtComposite), because the same image is the per-pixel blur ceiling's history and a manual focus has no
// meter to serve.
public static const uint WORLD_FLAG_DOF_REFLECTION = 1u << 17u;
// Path-continuation Russian roulette kill switch. Up means the two roulette sites in indirect.rgen
// let every path run to the bounce cap: unbiased for A/B comparisons of deeper-bounce changes, at
// the cost of the frames the roulette was saving. Clear (the default) keeps the estimator as tuned.
public static const uint WORLD_FLAG_RR_DISABLED = 1u << 19u;
// The cloud layer's shadow field, shared by NEE and the fog's sun legs. It is independent of
// WORLD_FLAG_CLOUD: looking away from the sky can keep ground shadows while the visible layer is off.
public static const uint WORLD_FLAG_CLOUD_SHADOW = 1u << 20u;
// Tiered emitter sampling (lighting.slang): the first shaded surface draws the full candidate count,
// later surfaces draw a quarter, a vertex deeper than the RIS depth cap draws none, and an in-grid cell
// with no light spans skips the candidate walk and its shadow ray entirely. Raised by
// lights.ris-tiered; clear (the default) keeps a uniform candidate count at every shaded surface.
public static const uint WORLD_FLAG_RIS_TIERED = 1u << 18u;
// Single-layer emitter reservoir: the backup layer exists only to re-sample a fully occluded primary
// with a second shadow ray, so raising this flag drops that layer and its ray. Raised by
// lights.ris-backup-layer being clear; the flag stays clear in the default frame so the pair is unchanged.
public static const uint WORLD_FLAG_RIS_SINGLE_LAYER = 1u << 23u;
// Simple temporal reuse: merge only this pixel's own previous reservoir and keep this frame's survivor,
// instead of borrowing from neighbours and drawing between two history layers. Raised by
// lights.simple-temporal-reuse; it selects a different merge inside the same raygen record.
public static const uint WORLD_FLAG_RIS_SIMPLE_TEMPORAL = 1u << 24u;
// Cloud mode, two bits: 0 = off, 1 = the marched cumulus deck, 2 = the flat vanilla-style sheet.
// itrp_volume.slang reads it out of the flags, so the mode travels with every other per-frame switch
// and the raygen records stay the only A/B seam.
public static const uint WORLD_CLOUD_MODE_SHIFT = 21u;
public static const uint WORLD_CLOUD_MODE_MASK = 3u;
public static const uint WORLD_CLOUD_MODE_OFF = 0u;
public static const uint WORLD_CLOUD_MODE_MARCHED = 1u;
// The solid sheet: one plane, one lattice sample, no medium. Its geometry is vanilla's cloud layer,
// which is why the mode is the cheap one — there is nothing to march.
public static const uint WORLD_CLOUD_MODE_FLAT = 2u;
// Direct lighting comes from the RTXDI raygen instead of this pass's own emitter RIS: the primary
// surface's direct term is added by rtxdi.rgen.slang and the path tracer must not add it a second time.
// Raised by rtxdi.enabled; clear (the default) leaves every existing record untouched.
public static const uint WORLD_FLAG_RTXDI_DI = 1u << 25u;
// The emitter sampler takes its candidates from NEE-AT's baked distributions instead of the static alias
// tables and section grid. Raised by lights.nee-at; the frame's own cost is the bake, and the tracer's
// estimate is unchanged because every candidate is still weighted by the probability it was drawn with.
// Mutually exclusive with WORLD_FLAG_RTXDI_DI: both own the bounce-0 direct term.
public static const uint WORLD_FLAG_NEE_AT = 1u << 26u;
// Diagnostic view 14: the RTXDI spatial pass replaces the frame with its own direct-light estimate
// instead of adding it, so the picture shows exactly where RTXDI contributes radiance and where it
// contributes none. Raised by composite.debug-view == 14; clear (the default) keeps the ordinary
// additive composition.
public static const uint WORLD_FLAG_RTXDI_DEBUG = 1u << 27u;

// Minimal push block for the compute passes that only need to dereference the frame's WorldPush: the sky
// LUT bakes read sun/moon/look state from the same BDA slot the trace does, so there is exactly one
// per-frame source of sky state and no way for the LUT and the frame it shades to disagree.
public struct PushAddr {
    public uint64_t worldPushAddr;
};

// Block-breaking overlay entry: xyz = breaking block position (rebased, same space as gl_WorldRay*),
// w = bindless entityAlbedoTex slot of the destroy-stage texture.
public struct BreakEntry {
    public int4 posSlot;
};

// Per-frame world data, read through a 64-bit device address. WorldPushData.java is generated from this
// reflected type, including its serializer, byte size, vector/matrix types, and fixed-array capacities.
public struct WorldPush {
    public float4x4 invViewProj;
    public float3   camOffset;
    public uint     frameIndex;
    public float4x4 prevViewProj;
    // Inverse of prevViewProj, so the reuse gate can take a previous-frame texel and the depth stored
    // with it back to the point that wrote them. Testing that point against the current pixel's tangent
    // plane is what the depth-only comparison cannot do, and it is the only way to tell a neighbour
    // lying on the same surface from one whose depth merely happens to match.
    public float4x4 prevInvViewProj;
    // Current camera position minus the previous one, in blocks. prevViewProj is previous-camera-relative,
    // so a current-camera-relative point p reaches that space as p + camDelta.
    public float3   camDelta;
    public uint     spp;
    public float2   jitter;
    public uint     flags;            // bit0 submerged, bit4 waves, bit5 vanilla sun sprite, bit6 vanilla moon sprite;
    // bit7..bit12 volumetric switches (volume.slang), all clear by default so a default frame
    public uint     maxBounces;
    // ---- Sky state. Only what the CPU alone can know: Minecraft's four eased celestial angles (the
    // 26.2 timeline drives them through a cubic-bezier ease and a datapack may replace the track, so
    // they are read from the attribute probe rather than re-derived from the tick), its star brightness,
    // the moon phase, and the look package's immutable constants. Every direction, colour, level and
    // transmittance is derived in sky.slang from these — no atmosphere maths runs on the CPU any more.
    public float4   celestial;        // x sun angle (rad), y moon angle, z star angle, w MC star brightness 0..1
    // x sun illuminance (lux, top of atmosphere), y full-moon illuminance (lux), z night airglow
    // (cd/m²), w star luminance anchor (cd/m²).
    public float4   skyLook0;
    // x noon south tilt (rad), y sun NEE half-angle (rad), z moon NEE half-angle (rad),
    // w moon-phase fixed light fraction.
    public float4   skyLook1;
    // x drawn sun half-angle (rad), y drawn moon half-angle (rad), z viewer altitude (km),
    // w moon phase index (0 full .. 4 new).
    public float4   skyLook2;
    // x ground albedo, y horizon fade (rad), z end flash NEE half-angle (rad), w end sky gradient gain.
    public float4   skyLook3;
    // Dimension sky state, read from Minecraft's environment attributes so a datapack's custom dimension
    // needs no registry here. x is the sky-light factor: 1 where the sky lights the world, 0 in a dimension
    // such as the Nether or the End that has no sky light at all. yzw is the dimension's own sky colour in
    // linear BT.709, used as the dome where that factor is 0.
    public float4   skyEnvironment;
    // Which sky a sky-light-free dimension renders, as DimensionType.Skybox's ordinal (0 none, 1
    // overworld, 2 end). skyLightFactor alone cannot tell the Nether from the End, and the two need
    // opposite skies. y is the end flash's eased intensity (0..1, 0 when the dimension has no flashes or
    // the option hides them), z/w its x/y angle (rad) exactly as EndFlashState reports them.
    public float4   skyboxState;
    // xyz = the dimension's SKY_LIGHT_COLOR (linear BT.709) — the tint vanilla's lightmap gives the end
    // flash and the end's ambient; w = DimensionType.ambientLight (End 0.25, Nether 0.1, overworld 0).
    public float4   dimensionLight;
    // xyz = the dimension's AMBIENT_LIGHT_COLOR (linear BT.709), the second tint of that ambient floor;
    // w reserved.
    public float4   dimensionAmbient;
    // xyz = the dimension's FOG_COLOR (linear BT.709), the horizon end of the sky dome where the
    // dimension supplies no atmosphere; w reserved.
    public float4   dimensionFog;
    // x end flash NEE illuminance (lux at full intensity), y end flash quad peak luminance (cd/m²),
    // z end ambient illuminance (lux at ambientLight 1.0), w end sky box gain.
    public float4   skyLook4;
    // x drawn full-moon surface luminance (cd/m², look.json lighting.moonDiscLuminanceCdM2). The moon is
    // the one drawn body whose level is authored rather than derived from its illuminance: at the exposure
    // a night frame lands on, illuminance/solid-angle puts the disc within 2% of display white, which
    // renders the whole surface as one value. sky.rmiss's discRadiance comment owns the reasoning.
    // y the aurora's peak green luminance (cd/m², look.json lighting.auroraLuminanceCdM2).
    public float4   skyLook5;
    // x = 1 while the camera's biome precipitates as SNOW and the Sky page's Aurora switch is on; 0
    // otherwise. The host eases it across a biome boundary, and it stays 1 through clear weather (the
    // biome's precipitation type is a property of temperature, not of the current storm), because a
    // clear snowy night is exactly when the curtains show. The shader derives night, weather dimming
    // and the curtains themselves from the sky state; yzw are reserved.
    public float4   aurora;
    // x the clear-weather rainbow's strength 0..1: the host raises it once a shower has stopped and
    // lets it fall as the ground dries, so the bow is a memory of the rain rather than the rain itself.
    // yzw are reserved.
    public float4   rainbow;
    public float4   sunUv;            // vanilla sun sprite atlas rect (u0,v0,u1,v1)
    public float4   moonUv;           // vanilla current-moon-phase sprite atlas rect
    public float4   endFlashUv;       // vanilla end_flash sprite atlas rect (u0,v0,u1,v1)
    public float4   waterParams;      // xyz linear ACEScg camera-biome water tint, w shared clock (s)
    // The wave field belongs to the world, not to the rebase origin: these per-band terms let a rebased
    // shading position rebuild the world-locked phase, so crossing a rebase boundary moves nothing.
    // One entry per wavelength band, in WAVE_BAND_LAMBDA order; the host builds all three together.
    public float4   wavePhase[7];     // xyz heading anchor phase (rad), w current clock phase (rad)
    public float4   wavePrevious[7];  // x previous clock phase (rad), yz fractional lattice shift
    public int4     waveCellOffset[7];// xy integer shift of the warp's noise lattice (cells)
    // Wave-shape controls from the Video Settings water page: x height scale, y wavelength scale,
    // z wave-clock rate. All 1 reproduces the authored spectrum; w reserved.
    public float4   waterWave;
    public float4x4 curViewProj;      // forward camera-relative view-projection
    public uint     breakCount;
    public BreakEntry breaking[8];    // Java capacity and breakCount serialization are generated from this
    public float4   lightRebase;      // xyz hierarchy-to-current rebase, w inverse total light power
    public float4   lightGridOrigin;     // xyz minimum cell origin in rebased blocks, w cell size
    public int4     lightGridDims;       // xyz dense grid dimensions, w reserved
    public uint     lightCount;       // packed Light records in pc.lightBufAddr
    // Entries in pc.lightTranslationAddr, i.e. the previous generation's light count.
    public uint     lightTranslationCount;
    // Non-zero only on a frame whose light generation differs from the last traced frame's. A history
    // index is already in the current generation on every other frame, so translating then would remap
    // it onto an unrelated emitter; identity is the correct lookup whenever this is zero.
    public uint     lightTranslationValid;
    public uint     risCandidates;    // RIS candidate count M per diffuse vertex (0 = emitter NEE off)
    // Bypasses the bounce-0 temporal merge while still storing this frame's reservoir, so switching it
    // back on starts from a full screen of current data instead of a screen of stale texels. Exists so
    // reuse can be A/B-ed in one frame at one position rather than across two scene visits.
    public uint     risTemporalReuse;
    // Effective-sample ceiling the temporal merge may accumulate to. Equal to risCandidates it degenerates
    // to single-frame shading; 0 is treated the same way rather than as an unbounded history.
    public uint     risTemporalHistory;
    // Emitter shadow rays stop being traced at vertices whose indirect depth is at least this value,
    // trading occlusion accuracy in the dimmer indirect light for frame time. 0 keeps every ray.
    public uint     shadowSkipDepth;
    // Indirect subsampling factor. 0 traces every pixel; 2 traces every second pixel per axis and 3 traces
    // two of every three, leaving the remaining pixels to the upsample raygen. The traced pixels keep their
    // full-resolution index for the path queue, the guides and the reservoir.
    public uint     indirectSubsample;
    // Pre-exposure scalar applied to radiance at the outImage write
    // ONLY, so all light transport above stays in absolute scene units. Keeps stored fp16 values
    // near mid-grey at any scene brightness; the display pass divides it back out, so the two cancel
    // exactly and this cannot change the image. 1.0 disables it.
    public float    preExposure;
    // Multiplier on water's Beer-Lambert extinction (1 = authored look, 0 = fully clear, clamped to
    // [0, 4] on the CPU). Applies wherever waterExtinction builds a medium, so the camera-submerged
    // start medium and every interface crossing scale identically.
    public float    waterOpacity;
    // Minecraft's own day-cycle fraction, ((gameTime % 24000) + partialTick) / 24000 — exactly what the
    // vanilla `GameTime` global uniform holds, because the end portal's layer scroll is authored against
    // it and advances one full cycle per in-game day. Not a wall-clock seconds value: feeding it seconds
    // runs the scroll ~1200x too fast.
    public float    endPortalTime;
    // x rain level 0..1, y thunder level 0..1, z the Rain Sky Darkening dial 0..1 (how much the weather
    // dims the sky; 0 leaves the atmosphere clear above a storm), w the previous frame's rain level
    // (temporal-stability work interpolates toward it rather than jumping on a weather change).
    public float4   weather;
    // ---- Cloud layer (itrp_volume.slang). Every lane is inert while the cloud mode is 0.
    // xyz the camera in the field's own space: rebased XZ (the noise lattice stays small far from
    // the origin) and ABSOLUTE Y (the deck altitude is a world height); w the rain level.
    public float4   cloudWorld;
    // x wind speed (scales the clock the deck's drift runs on), y rain response (how strongly weather
    // closes and thickens the deck), z the cloud-shadow look switch (0 = shadows on), w unused.
    public float4   cloudParams;
    // Accumulated wind displacement of the two cloud layers, in blocks, in the direction the wind field
    // is sampled (the visible pattern travels the opposite way). The host integrates each layer's speed
    // per frame, so moving a speed slider changes the rate and never teleports the field, and turning
    // the rain wind direction rotates the rate rather than rephasing what has already drifted.
    // xy the marched deck, zw the flat box layer.
    public float4   cloudMotion;
    // Fractional texture-space shifts that anchor the procedural fields to the world across a rebase:
    // the trace runs in rebased XZ, so without these the whole sky pattern would jump by the distance
    // the player walked since the last rebase. xy the shape volume, zw the detail volume; each is the
    // world origin times that field's texels-per-block, reduced to its fraction (only the fraction
    // matters, because the volumes wrap).
    public float4   cloudAnchor;
    // xy the coverage map's world anchor (its own coarse frequency), zw the flat layer's grid phase in
    // blocks within one 12-block cell, the flat layer's equivalent of the anchors above: it slides the
    // cell boundaries with the wind while keeping the grid itself pinned to the world.
    public float4   cloudField;
    // xy the deck's tower shear (tops drifting ahead of their bases), rotated by the same wind azimuth
    // that turns cloudMotion so the lean keeps pointing downwind.
    public float2   cloudLean;
    // Scroll through the shape and detail volumes' height axis, in texture tiles. Drift can only move
    // a static noise field, so this is what makes the cloud SHAPES change: the same horizontal slice
    // is cut from a different part of the volume over time. The host integrates it against the Cloud
    // Evolution speed, so the slider changes the rate, not the phase.
    public float    cloudEvolve;
    // The deck's own option set.
    public float4   cloudVolume0; // base altitude (abs Y), thickness, coverage clear, coverage rain
    public float4   cloudVolume1; // density, scale, sunlight clear, sunlight rain
    public float4   cloudVolume2; // skylight, base noise scale, detail noise scale, detail strength
    public float4   cloudVolume3; // coverage noise offset, quality, rain density (0 = clear), rain scale
    // Frame-cost dials of the two volume passes, as opposed to their look. Every lane is a budget the
    // march spends, not a value it shades with: x the deck's march distance cap in blocks (the ray stops
    // there even where the shell reaches further), y the empty-space step multiplier (air is crossed in
    // this many small steps at a time), z the sky samples behind the uniform fog's horizon average, w the
    // patchy band's march steps. Zero would collapse a march, so each has a positive floor in the config.
    public float4   volumeCost;
    // Patchy fog band ("sea of clouds"): 0 strength = off.
    public float4   fogLayer0;    // bottom abs Y, centre abs Y (densest), falloff above centre, strength
    public float4   fogLayer1;    // patch coverage, ambient gain, sunlight gain, sunlight absorption
    // x height falloff of the uniform fog (blocks), y rain gain, z far haze, w sun in-scatter gain.
    public float4   fogControl;
    // x the camera's own sky access 0..1 (gates both air layers, so a cave stays clear), y the
    // uniform fog's base density multiplier, z the fog band's even veil, w the fog's sea level Y.
    public float4   fogGate;
    // ---- The render edge's fade. x peak coverage 0..1 (0 = the feature is off, the same zero-when-inert
    // invariant the rest of the block keeps), y the distance from the EYE at which the fade begins, z the
    // render edge itself — the distance at which the coverage reaches x, and past which there is no loaded
    // geometry left to dissolve. yz are read only through x, so a zero x makes them inert however the CPU
    // fills them.
    // Not a medium: no density and no in-scatter ride here, because the coverage IS the blend weight toward
    // the sky behind the ray (see volume.slang's edge-fade section). Its distances are measured from the
    // camera, which is what makes a reflection of the far world carry the same fade the direct view does.
    public float4   edgeFade;
    // ---- The traced LOD field's own far fade, a separate feature with the same band shape: x peak
    // coverage 0..1 (0 = off), y the distance from the EYE at which the band begins, z the distance at
    // which it reaches x. Only a PAYLOAD_LOD hit reads it, and the band above never does: the render
    // distance's fade owns the traced world inside that radius, this one owns LOD terrain beyond it, and
    // the CPU holds y at or beyond the render distance so the two never overlap. z is the cap that admits
    // LOD sections at all, so an uncapped field — whose end DH alone decides — pushes a zero x.
    public float4   lodFade;
    // ---- Water-volume block (the water body's own medium). x the body's single-scatter fraction
    // sigmaS/sigmaT in 0..1 (0 = the body's in-scatter is off, the same zero-when-inert invariant the
    // rest of the block keeps); y the Henyey–Greenstein g of the body's phase; z the sky term's weight,
    // a multiple of the irradiance the surface lets through; w the surface plane the ambient term
    // attenuates against, in REBASED blocks (the sea level minus the terrain origin, the same anchoring
    // the fog's sea level uses). yz are read only through x, so a zero x leaves them inert.
    public float4   water1;
    // ---- Enchantment overlay (the "glint" on enchanted equipment). Vanilla does not animate the glint
    // texture: it scrolls a fixed pattern over the geometry with a texture matrix, so the frame's
    // translation of that matrix is the whole animation and it is pushed here instead of being
    // re-derived from a clock (xy). z is the Glint Strength option the fade scales by, and w converts
    // that display-referred colour into absolute radiance (the same emitter baseline ENTITY_PRIM_UNLIT
    // anchors on), because the path tracer accumulates radiance while vanilla adds to the framebuffer.
    public float4   glintParams;
    // ---- Depth of field (the primary pass's thin lens). x is the lens radius in blocks, and 0 is the
    // pinhole camera — the whole gate, since a zero radius leaves the aperture offset zero and the lens
    // ray identical to the pinhole ray it is built from. y is the focus distance measured along the
    // optical axis (blocks) from the lens plane, which is the near plane: what a lens focuses is a plane
    // parallel to the sensor, so a pixel's focal point sits at y / dot(dir, axis) down its own pinhole
    // ray. The host probes for that distance from the eye, a near plane's thickness away, which is far
    // below the dial's step.
    // z is the blur ceiling as a share of the frame's tangent span, in pixels of the finished frame times
    // the span one of those pixels covers. A surface at axial depth s offsets itself by
    // radius * |1/s - 1/focus| in that span, so the ceiling bounds the radius twice over: the host has
    // already held the far field inside it when it wrote x (s >> focus leaves radius / focus), and the
    // raygen holds each pixel's own surface inside it against the depth that pixel showed last frame.
    // That second half is the switchable one, so z is 0 when `dof.per-pixel-cap` is off and the dial in x
    // is the whole lens. The depth it reads is published either way, because the autofocus meter uses it.
    // w is `dof.pinhole-guides`: nonzero re-walks this pixel's first segment on the pinhole ray so the
    // reconstruction guides describe the surface this pixel is standing in front of rather than whichever
    // point the aperture happened to sample this frame.
    public float4   dof;
    // The cat-eye's strength, 0..1: how much the barrel eclipses the opening for bundles arriving
    // toward the frame's edges. Off-axis the lens samples inside the overlap of the aperture and the
    // barrel's opening displaced toward the frame's centre, so the bokeh the traced lens draws keeps
    // the aperture's own round arc on the centre-facing side and bites into the outer side, deepening
    // to the crescent a wide-open lens puts on corner highlights. Zero keeps the full disc -- the
    // plain thin lens.
    public float    dofCatEye;
    // The field swirl's strength, 0..1: off-axis astigmatism compresses each aperture sample's radial
    // component, so the bokeh a run of pupil points averages into stretches tangentially around the
    // frame's centre. It grows with the square of the field angle, is round on the axis, and never
    // moves a sample outside the aperture. Zero keeps the plain thin lens's circular disc.
    public float    dofSwirl;
    // Indirect radiance probes. probeGridAddr is the BDA base of the pair of L1 SH probe arrays: the frame
    // writes the half opposite probeParity and every query reads the half probeParity names, so a path can
    // read a complete previous frame while the current one is being refreshed. probeOrigin.xyz is the
    // (0,0,0) probe's lower corner in rebased blocks and .w the probe spacing; a zero probeEnabled leaves
    // the walk tracing its full depth.
    public uint64_t probeGridAddr;
    public float4   probeOrigin;
    public uint     probeParity;
    public uint     probeEnabled;
    // Adaptive per-pixel sample count: one uint per render pixel, maintained across frames by the vertex
    // that owns the pixel's reservoir write-back. Zero means the pixel has no target yet and reads as the
    // base spp. sppMapAddr is 0 when the feature is off; adaptiveSppMax caps a pixel's target.
    public uint64_t sppMapAddr;
    public uint     adaptiveSppMax;
    // ---- Sampling controls, the two noise dials Cycles exposes and this renderer copies: every lane is
    // inert at zero, so a frame with all three at their default renders exactly what it rendered before
    // they existed. They ride here rather than in the push constants because the path loop reads them at
    // every vertex and the closest-hit shader never does.
    // x/y: Sample Clamp, direct (the contribution at the path's first shaded vertex) and indirect (every
    // deeper vertex, and whatever a deeper ray finds at the sky). The dial is in pre-exposed image units —
    // the key level the still accumulator sums — so one number means the same thing in a cave and at
    // noon; a contribution whose channel sum exceeds three times it is scaled down to that sum, which
    // keeps its hue and only ever lowers the estimate.
    // z: Filter Glossy. A glossy lobe met by a path whose rarest sampling decision so far had probability
    // p is widened to the GGX alpha (1 - p / z)^(1/2) / 2, so a path that only exists because of an
    // unlikely bounce spreads its contribution over the lobe instead of landing on one texel as a dot.
    public float4   sampling;
    // NEE-AT state for this frame (nee_at.slang), or 0 when the feature is off and the emitter sampler must
    // keep using the alias tables and the section grid. It rides here rather than in the push constants
    // because only the raygen reads it, and the push block is already at the size every hit shader pays for.
    public uint64_t neeAtStateAddress;
};

// Direction toward a celestial body sitting `angleRad` along its arc, tilted by the dimension's noon tilt.
// Every consumer derives the sun and the moon from the same two WorldPush lanes through this one formula:
// the LUT bakes, the miss shader that draws them, and a hit shader casting a height-field shadow along
// one of them. Here rather than in sky.slang because the closest-hit shader evaluates materials without
// importing the atmosphere.
public float3 celestialDirection(float angleRad, float noonTiltRad) {
    float peak = cos(angleRad);
    return float3(-sin(angleRad), cos(noonTiltRad) * peak, sin(noonTiltRad) * peak);
}

// 32-byte hot area-light record. Linear ACEScg radiance uses packed R11G11B10; the
// grid-relative owner section uses three unsigned 10-bit coordinates; the geometric normal is
// reconstructed from the half axes.
//
// 32 divides the 64-byte cache line, so a record never straddles one. RIS fetches random records M times
// per shading vertex, making this alignment important. float3 forces 16-byte struct alignment and 32 is
// a multiple of it, so this lands with no tail padding.
//
// The rectangle spans 2U x 2V, so its area is derived as 4*|U x V|. lightGeometricNormal already
// needs that cross product, allowing the compiler to share the length with normalization.
public struct Light {
    public float3 pos;      // rebased world centre, f32 (the RIS target divides by distance to it)
    public uint   le;       // bitcast R11G11B10 radiance
    public uint   halfUxy;  // half2(U.x, U.y)
    public uint   halfUzVx; // half2(U.z, V.x)
    public uint   halfVyz;  // half2(V.y, V.z)
    public uint   section;  // 10:10:10 grid-relative section coord + bit 30 normal-flip
};

// R11G11B10 decode: 6-bit mantissa for red and green, 5-bit for blue, 5-bit exponent biased by 15.
public float unpackUnsignedFloat(uint bits, uint mantissaBits) {
    uint mantissaMask = (1u << mantissaBits) - 1u;
    uint mantissa = bits & mantissaMask;
    uint exponent = (bits >> mantissaBits) & 31u;
    if (exponent == 0u) {
        return float(mantissa) * exp2(float(1 - 15 - int(mantissaBits)));
    }
    return (1.0 + float(mantissa) / float(1u << mantissaBits))
            * exp2(float(int(exponent) - 15));
}

public float3 lightRadiance(Light light) {
    uint packed = light.le;
    return float3(unpackUnsignedFloat(packed & 0x7ffu, 6u),
            unpackUnsignedFloat((packed >> 11u) & 0x7ffu, 6u),
            unpackUnsignedFloat((packed >> 22u) & 0x3ffu, 5u));
}

public int3 lightSectionCoord(Light light) {
    uint packed = light.section;
    return int3(int(packed & 0x3ffu), int((packed >> 10u) & 0x3ffu),
            int((packed >> 20u) & 0x3ffu));
}

// The half axes share three lanes two-at-a-time; see the Light record above.
public float3 lightHalfU(Light light) {
    return float3(unpackHalf2(light.halfUxy), unpackHalf2(light.halfUzVx).x);
}

public float3 lightHalfV(Light light) {
    return float3(unpackHalf2(light.halfUzVx).y, unpackHalf2(light.halfVyz));
}

// U x V drives both the emitter normal and the rectangle area, so it is computed once and shared.
public float3 lightCrossUV(Light light) {
    return cross(lightHalfU(light), lightHalfV(light));
}

// The rect spans 2U x 2V, so its area is 4|U x V|.
public float lightArea(Light light) {
    return 4.0 * length(lightCrossUV(light));
}

public float3 lightGeometricNormal(Light light) {
    float3 normal = normalize(lightCrossUV(light));
    return (light.section & 0x40000000u) != 0u ? -normal : normal;
}

// Eight-byte Vose alias-table column. PDFs are reconstructed from the selected Light.
public struct LightAlias {
    public uint  aliasIndex;
    public float accept;
};

// Dense light grid cell entry. Empty coordinates have spanCount=0; populated section cells point into
// an immutable list of weighted section light ranges built and published alongside this grid.
public struct LightGridCell {
    public uint spanOffset;
    public uint spanCount;
    public float invWeightSum;
};

// One 16-byte Vose alias column for a cell's section distribution. The two light counts are uint16s.
public struct LightGridSpan {
    public uint firstLight;
    public uint aliasFirstLight;
    public uint packedLightCounts; // low16 self, high16 alias
    public float accept;
};

// TerrainPrim.flags bit 0: this emissive quad is in the light buffer (RtLightCollector membership).
public static const uint TERRAIN_PRIM_IN_LIGHT_BUFFER = 1u;
// TerrainPrim.flags bit 1: this dielectric quad belongs to a translucent block too thin to hold a medium
// (a pane, a decorative layer), so the face never bounds a volume — see PAYLOAD_DIELECTRIC_THIN. Set by
// RtTerrainMesher, which is the only place that knows the block's shape.
public static const uint TERRAIN_PRIM_THIN_DIELECTRIC = 2u;
// Largest finite half. Producers of fp16 HDR storage clamp to this instead of letting the conversion
// round up to +inf and propagate as NaN — world.rgen's rgba16f outImage store most of all, which is the
// one place the whole path integral's absolute radiance meets a half.
public static const float HALF_MAX = 65504.0;

// Radiance-ray payload (location 0). Member order and types are a cross-stage ABI.
//
// Three-component quantities are packed into half pairs rather than declared as float3: they cost 6 bytes
// instead of 12, and payload storage is reserved per trace call site, so every byte here is paid twice per
// radiance trace (once for TraceRay, once for Invoke) and is preserved across the SER reorder. hitT stays
// f32 — it reaches 10000 blocks and the hit position is reconstructed from it, where half's ~4-block
// spacing at that magnitude would be visible.
public struct Payload {
    // surface0..2 are a hand-packed UNION of the two things a radiance ray can come back with. Reach them
    // only through unpackAlbedo/packAlbedo, unpackNormal/packNormal, unpackSky/packSky — the raw words
    // have no meaning without knowing which case you are in.
    //
    //   hit  — half3 albedo + half3 normal
    //   miss — float3 sky radiance, full fp32
    //
    // The miss case is the entire reason these are hand-packed. Sky is in absolute photometric units and
    // the sun disc alone is ~3.6e5 cd/m², well past half's 65504 ceiling — a
    // half3 could not carry it without first normalising by the frame's exposure, which made a storage
    // format's limitation into a dependency on the exposure controller. A hit has no sky and a miss has
    // neither albedo nor normal, so reinterpreting the same twelve bytes buys the range for free and keeps
    // the payload exactly the size it was.
    //
    // The albedo lane doubles as the shadow ray's accumulated transmittance (see makeShadowPayload).
    public uint   surface0;    // hit: half2(albedo.r, albedo.g) | miss: asuint(sky.r)
    public uint   surface1;    // hit: half2(albedo.b, normal.x) | miss: asuint(sky.g)
    public uint   surface2;    // hit: half2(normal.y, normal.z) | miss: asuint(sky.b)
    public float  hitT;        // >= 0 on hit, < 0 on miss.
    public half3  motionPrev;  // per-vertex world displacement since last frame.
    public half3  f0;          // specular F0.
    public uint   flags;       // bits 0..1 material, bit 2 celestial, bit 3 water-entering, bits 4..6 emission source.
    public uint   roughMetal;  // packHalf2x16(roughness, metalness)
    public uint   emissionSss; // packHalf2x16(emission, sss)
    public uint   iorTransmission; // packHalf2x16(IOR, transmission factor)
    public uint   rayCone;     // packHalf2x16(width, spread)
    public half3  overlay;     // additive enchantment-glint radiance this surface carries, else zero
};

public static const uint PAYLOAD_SHOW_CELESTIAL = 4u;
// Set by world.rchit on a terrain hit whose prim carries TERRAIN_PRIM_IN_LIGHT_BUFFER: this emitter is
// RIS-sampled, so raygen gates its direct-hit emission on diffuse continuation rays (no double count).
public static const uint PAYLOAD_EMITTER_IN_LIST = 128u;
// Set on a hit whose prim carries ENTITY_PRIM_UNLIT: the surface contributes its own emission and no
// diffuse, subsurface or specular response, because what it was authored with is already a final colour.
public static const uint PAYLOAD_UNLIT = 256u;
// Set by world.rchit on any dielectric hit (water or glass/ice): true when the incoming ray travels
// against the prim's outward face normal (entering the volume), false when it exits. Derived from face
// orientation rather than toggled, so a stray or missing face cannot corrupt the medium for the rest of
// the path — each crossing re-derives which side it is on. Bit 2 (PAYLOAD_SHOW_CELESTIAL) is only
// meaningful on a miss and this bit only on a hit, so they never need to be read together, but they get
// distinct bits anyway to keep the two concerns unambiguous.
public static const uint PAYLOAD_DIELECTRIC_ENTERING = 8u;
// Set on a dielectric hit whose face does not bound a volume: a glass pane, a decorative translucent layer,
// or a translucent model sheet. Both sides of such a face are the same medium, so there is no crossing to
// derive an eta pair from. Deriving one anyway (as if the face were an exit) compares the incoming direction
// against the critical angle of a crossing the geometry never has, and wherever that direction is more than
// asin(1/ior) from the face normal the invented interface total-internal-reflects: the background is painted
// onto the face inside a hard-edged disc whose angular radius is exactly that critical angle. A thin face is
// a filter instead — Fresnel from the medium the ray is already in, straight through, stack untouched, tint
// absorbed at the crossing (see primary.rgen's dielectric interface).
public static const uint PAYLOAD_DIELECTRIC_THIN = 1024u;
// Set on the camera segment of a frame whose deck was marched at half resolution: the miss must read
// cloud_half.rgen's image for this pixel instead of walking the deck itself. Only meaningful on a ray
// that also carries PAYLOAD_SKY_CLOUDS.
public static const uint PAYLOAD_CLOUD_EXTERNAL = 8192u;
// Set only on the camera segment's radiance trace (bounce 0 of the primary continuation). The sky miss
// synthesizes the visible cloud layer only for this flag, so reflections, refractions and diffuse
// continuations that escape to the sky return the bare atmosphere without marching the cloud deck.
// Bit 24 sits above PAYLOAD_RELIEF_SHADOW's bits 16..23 and clear of every hit-time flag.
public static const uint PAYLOAD_SKY_CLOUDS = 1u << 24u;
// Set on a hit whose height field occludes the directional celestial light. Bits 16..23 carry unorm8
// visibility for the raygen's celestial NEE transmittance; riding flags leaves the albedo lane and the
// payload size untouched. Write after payloadSetPacked, which resets flags.
public static const uint PAYLOAD_RELIEF_SHADOW = 16384u;
public static const uint PAYLOAD_RELIEF_SHADOW_SHIFT = 16u;
// Set on a trace whose ONLY consumer is the guide buffers (Pass A's primary trace and every guide
// probe). Alpha coverage then has to resolve deterministically: the diffuse-albedo guide is what
// DLSS-RR demodulates against, and a coverage that flips per pixel per frame is a demodulation signal
// no accumulation can hold, so the sheet's noise survives as a smear instead of averaging to its mean.
// The radiance pass leaves this clear and keeps the dither, which integrates the same composite.
public static const uint PAYLOAD_GUIDE_STABLE = 512u;
// Set by world.rchit on a hit whose prim carries ENTITY_PRIM_GLINT. Vanilla composites the enchantment
// glint as an additive pass over exactly this surface, so the overlay's radiance rides the payload's
// overlay lane and the raygen adds it once alongside this hit's shading.
public static const uint PAYLOAD_GLINT_OVERLAY = 2048u;
// Set by dh.rchit on a Distant Horizons rectangle hit. Those rectangles are the replacement far field
// beyond the traced world, so the render edge's fade must not dissolve them (the fade's whole job is to
// hide the traced world's END, and LOD terrain is what now stands there). The LOD field has an end of its
// own, and reads WorldPush.lodFade instead. Fog still applies to both: it is a real medium between the eye
// and the hit. Set together with PAYLOAD_DIELECTRIC_THIN for LOD water.
public static const uint PAYLOAD_LOD = 4096u;
public static const uint PAYLOAD_EMISSION_SOURCE_SHIFT = 4u;
public static const uint PAYLOAD_EMISSION_SOURCE_MASK = 7u;
public static const uint EMISSION_SOURCE_NONE = 0u;
public static const uint EMISSION_SOURCE_UNIFORM = 1u;
public static const uint EMISSION_SOURCE_HEURISTIC = 2u;
public static const uint EMISSION_SOURCE_LAB_PBR = 3u;

public static const uint PAYLOAD_MATERIAL_MASK = 3u;
public static const uint MATERIAL_OPAQUE = 0u;
// Both dielectrics are volumes: they refract and push a participating medium. They stay distinct ids
// because water owns behaviour nothing else has — an animated wave surface, the caustic term, biome-tint
// absorption calibrated per block of depth, and a chit path fed by the fluid mesher rather than the
// (inset) translucent terrain layer. MATERIAL_DIELECTRIC is everything else transparent: glass, ice, and
// any solid transparent block a pack defines.
public static const uint MATERIAL_WATER = 1u;
public static const uint MATERIAL_PARTICLE = 2u;
public static const uint MATERIAL_DIELECTRIC = 3u;

// Entity per-triangle record (48 B). The final lane mirrors TerrainPrim's integer material metadata.
public struct Prim {
    // w is the per-primitive emission strength, except on an ENTITY_PRIM_GLINT prim where the submission
    // emitted no geometry of its own and the lane carries the overlay's uniform UV scale instead.
    public float4 normal;
    public float4 tint;
    public uint materialId;
    public uint flags;
    public uint aux0; // asfloat() = the submission's vertex alpha; vanilla puts some transparency there
    public uint aux1; // end-portal layer slot/count, or the glint overlay's texture slot
};

// The submission came from a vanilla pipeline with no lighting term, so its colour is already final and
// the path tracer must not light it as well as emit it. Assigned by RtEntityCollector from
// RtUnlitPipelines, which matches on the pipeline's fragment shader.
public static const uint ENTITY_PRIM_UNLIT = 1u;

// The submission is vanilla's end portal / end gateway composite: its colour is a base texture plus a
// stack of transformed samples of a second texture, so the hit shader must reproduce that sum instead of
// shading one image. The prim's aux1 lane carries the layer texture's bindless slot in its low 16 bits
// and the layer count in the high 16.
public static const uint ENTITY_PRIM_END_PORTAL = 2u;

// Vanilla draws the enchantment "glint" by submitting the same model a SECOND time, with the glint
// texture bound and a TextureTransform scrolling that image over the geometry, and blends it additively
// (BlendFunction.GLINT: src*src + dst). Captured as geometry that second submission is an opaque sheet
// competing with the armour for the same depth, which reads as black patches where the pattern is dark.
// The capture therefore drops the duplicate submission and flags the prims it repeated instead: the prim
// carries the overlay texture's bindless slot in aux1 and the transform's uniform UV scale in normal.w,
// and the hit shader resolves the additive term against the surface vanilla drew it over.
public static const uint ENTITY_PRIM_GLINT = 128u;

// The submission carries vanilla's hurt / spawn-flash overlay (the OverlayTexture texel vanilla passes
// every entity submission as UV1): bits 2..5 are the texel column and bit 6 selects the hurt row.
// RtEntityCollector packs them from that overlayCoords argument — see RtEntityOverlay for the texture's
// layout and for why the overlay rides the primitive instead of the entity record.
public static const uint ENTITY_PRIM_OVERLAY_U_SHIFT = 2u;
public static const uint ENTITY_PRIM_OVERLAY_U_MASK = 0xFu;
public static const uint ENTITY_PRIM_OVERLAY_HURT = 0x40u;

// Terrain per-triangle record (48 B). The final 16-byte lane contains integer geometry-local metadata;
// shared surface parameters live once in MaterialHeader instead of being copied into every triangle.
public struct TerrainPrim {
    public float4 normal;
    public float4 tint;
    public uint materialId;
    public uint flags;
    public uint aux0;
    public uint aux1;
};

// Compiled material record (80 B). Source-format data has already been decoded into canonical pages;
// texturePage indexes the dedicated canonical page arrays. materialUv maps sprite-local UV into the packed
// page, while albedoUv maps the vanilla atlas rectangle back to sprite-local UV.
public struct MaterialHeader {
    public uint model;
    public uint features;        // low feature bits; bits 24..31 = maximum valid material-page LOD
    public uint texturePage;
    public uint extensionOffset; // zero when no optional extension record is present
    public float4 materialUv; // packed-page uvMin.xy + uvExtent.xy
    public float4 albedoUv;   // vanilla atlas uvMin.xy + inverse uvExtent.xy
    public float4 params;  // roughness, metalness, IOR, transmission
    public float4 average; // whole-sprite linear-input average RGBA for translucent shadow filtering
};

public static const uint MATERIAL_FEATURE_SPEC = 1u;
public static const uint MATERIAL_FEATURE_NORMAL = 2u;
public static const uint MATERIAL_FEATURE_HEURISTIC_EMISSION = 4u;
// The _n alpha carries a real height field — at least one texel strictly between flush and maximum
// depth. Cleared for both degenerate fills, so a pack that never authored the channel, or one whose
// alpha was left at 0, costs the parallax march nothing.
public static const uint MATERIAL_FEATURE_HEIGHT = 8u;
public static const uint MATERIAL_FEATURE_STOCHASTIC_ALPHA = 16u;
// Final HDR emitting-surface luminance (look-package baseline or absolute JSON cd/m² override), baked in Java
// at material-compile time (RtMaterialRegistry) and packed here as a 16-bit fraction of the max — every
// emissive material carries a value (0 for non-emissive), not just resource-pack-overridden ones, so the
// full features word's spare 16 bits (8..23) hold the encoded value.
public static const uint MATERIAL_EMISSION_STRENGTH_SHIFT = 8u;
public static const uint MATERIAL_EMISSION_STRENGTH_MASK = 65535u;
// Mirrors RtMaterialRegistry.MAX_EMISSION_STRENGTH — HALF_MAX, the ceiling emission can survive through
// Payload.emissionSss (half2) and Light.le (R11G11B10). Emission is measured in cd/m².
public static const float MATERIAL_MAX_EMISSION_STRENGTH = 65504.0;
public static const uint MATERIAL_MAX_LOD_SHIFT = 24u;
public static const uint MATERIAL_MAX_LOD_MASK = 255u;

// Per-section geometry record: packed buffer addresses + per-bucket triangle offsets
// (gl_PrimitiveID restarts at 0 per geometry, so hit shaders re-add triBase[geometryIndex]).
//
// The wind lanes describe the ring the section's cutout vertices are rewritten into every frame: the slot
// this frame's acceleration structure was built over and the slot the previous frame used. A cutout hit
// reads the same triangle out of the previous slot to learn how far its corner moved, which is the only
// terrain motion vector that is not zero. A section with no plant ring leaves the address at 0, and one
// that is not swaying this frame (or last) leaves both slots at 0.
public struct Section {
    public uint64_t primAddr;
    public uint64_t uvAddr;
    public uint triBase[4]; // fixed bucket order: solid/cutout/translucent/water
    public uint64_t foliageVerts; // ring base of the cutout vertex positions; 0 = no split foliage BLAS
    public uint64_t foliageIdx;
    public uint foliageStride;   // bytes per ring slot
    public uint foliageSlot;     // slot this frame's cutout geometry lives in; 0 = the meshed geometry
    public uint foliagePrevSlot; // slot the previous frame's cutout geometry lived in; 0 = also meshed
    public uint reserved;
};

// Entity geometry record: packed buffer addresses, motion, and per-geometry triangle bases. Entity BLAS
// geometry order is opaque/any-hit; PrimitiveIndex restarts at zero for each geometry.
public struct EntityGeom {
    public uint64_t primAddr;
    public uint64_t idxAddr;
    public uint64_t uvAddr;
    public uint64_t dispAddr;
    public float4 rigidDisp;
    public uint triBase[2];
    public uint2 reserved;
};

// TLAS instance-custom-index encoding + terrain geometry buckets (shared by rahit/rchit).
public static const uint ENTITY_BIT = 0x800000u;
public static const uint PARTICLE_BIT = 0x400000u; // particles share the entity cutout path
public static const uint IDX_MASK = 0x3FFFFFu;     // low 22 bits = geom-table index
public static const uint BUCKET_CUTOUT = 1u;
public static const uint BUCKET_TRANSLUCENT = 2u;
public static const uint BUCKET_WATER = 3u;

// packHalf2x16 equivalent (Slang core module has no GLSL pack builtin; f32tof16 returns the half
// bit-pattern in the low 16 bits).
public uint packHalf2(float2 v) {
    return (f32tof16(v.y) << 16) | (f32tof16(v.x) & 0xFFFFu);
}

public float2 unpackHalf2(uint p) {
    return float2(f16tof32(p & 0xFFFFu), f16tof32(p >> 16));
}

// ---- Payload.surface0..2 accessors. Two views of the same twelve bytes; see the struct for why.
//
// The hit view straddles surface1 (albedo.b in its low half, normal.x in its high half), so the two
// setters are read-modify-write on that word. That is a couple of ALU ops on a value already in
// registers, and it buys a payload that did not have to grow. Each setter touches only its own halves,
// so writing one before the other is initialised is safe — nothing here does arithmetic on the half it
// is preserving.
public float3 unpackAlbedo(Payload p) {
    return float3(unpackHalf2(p.surface0), unpackHalf2(p.surface1).x);
}

public void packAlbedo(inout Payload p, float3 albedo) {
    p.surface0 = packHalf2(albedo.xy);
    p.surface1 = (p.surface1 & 0xFFFF0000u) | (f32tof16(albedo.z) & 0xFFFFu);
}

public void packReliefShadow(inout Payload p, float visibility) {
    if (visibility >= 1.0) {
        return;
    }
    uint q = uint(clamp(visibility * 255.0 + 0.5, 0.0, 255.0));
    p.flags |= PAYLOAD_RELIEF_SHADOW | (q << PAYLOAD_RELIEF_SHADOW_SHIFT);
}

public float3 unpackNormal(Payload p) {
    return float3(unpackHalf2(p.surface1).y, unpackHalf2(p.surface2));
}

public void packNormal(inout Payload p, float3 normal) {
    p.surface1 = (p.surface1 & 0x0000FFFFu) | (f32tof16(normal.x) << 16);
    p.surface2 = packHalf2(normal.yz);
}

// Miss view: full fp32, so absolute photometric sky needs no pre-exposure round trip through the payload
// and no clamp to keep it finite. The fp16 ceiling still applies at the outImage store in world.rgen,
// where the finite-half clamp guards every radiance source.
public float3 unpackSky(Payload p) {
    return float3(asfloat(p.surface0), asfloat(p.surface1), asfloat(p.surface2));
}

public void packSky(inout Payload p, float3 sky) {
    p.surface0 = asuint(sky.x);
    p.surface1 = asuint(sky.y);
    p.surface2 = asuint(sky.z);
}

// The ray tracer's transport contract is scene-linear ACEScg (AP1/D60). Minecraft assets and
// captured vertex colours are authored as sRGB/BT.709 (D65), so colour inputs cross this OCIO-derived
// chromatic-adaptation + primary-conversion seam exactly once before they enter any BRDF, throughput,
// medium, light, guide, or radiance calculation.
public static const float3 ACESCG_LUMA = float3(0.27222872, 0.67408177, 0.05368952);
public static const float3 BT709_TO_ACESCG_R = float3(0.61309743, 0.33952314, 0.04737945);
public static const float3 BT709_TO_ACESCG_G = float3(0.07019372, 0.91635388, 0.01345240);
public static const float3 BT709_TO_ACESCG_B = float3(0.02061559, 0.10956977, 0.86981463);

public float3 bt709ToAcesCg(float3 color) {
    return float3(
            dot(color, BT709_TO_ACESCG_R),
            dot(color, BT709_TO_ACESCG_G),
            dot(color, BT709_TO_ACESCG_B));
}

public float3 srgbToLinear(float3 color) {
    float3 lo = color / 12.92;
    float3 hi = pow((color + 0.055) / 1.055, float3(2.4));
    return lerp(lo, hi, step(float3(0.04045), color));
}

public float3 linearToSrgb(float3 color) {
    // The max() matters: pow() of a negative base is NaN, and lerp()'s step already zeroed weight still
    // multiplies it — 0 * NaN is NaN.
    float3 c = max(color, float3(0.0));
    float3 lo = c * 12.92;
    float3 hi = 1.055 * pow(c, float3(1.0 / 2.4)) - 0.055;
    return lerp(lo, hi, step(float3(0.0031308), c));
}

// The OverlayTexture texel a prim's flag bits select. Both regions are constant along the axis that
// matters: the hurt row is red at alpha 178/255, and the white row's alpha ramps 1 -> 0.25 with the column
// (OverlayTexture fills (1 - u/15 * 0.75) * 255, i.e. 0.05 per column). Column 0 is a no-op, so both
// "never had an overlay" and "the spawn flash has not started" leave the colour untouched.
public float4 entityOverlayRgba(uint flags) {
    if ((flags & ENTITY_PRIM_OVERLAY_HURT) != 0u) {
        return float4(1.0, 0.0, 0.0, 178.0 / 255.0);
    }
    uint u = (flags >> ENTITY_PRIM_OVERLAY_U_SHIFT) & ENTITY_PRIM_OVERLAY_U_MASK;
    return float4(1.0, 1.0, 1.0, 1.0 - 0.05 * float(u));
}

// Apply that overlay where vanilla's entity.fsh does — over the vertex-tinted colour, before the material's
// own alpha model. Vanilla mixes in display-encoded space, so the colour is encoded back, mixed and
// decoded; mixing linearly instead leaves a hurt entity visibly lighter than the game draws it.
public float3 applyEntityOverlay(float3 color709, float4 overlay) {
    return overlay.a >= 1.0 ? color709 : srgbToLinear(lerp(overlay.rgb, linearToSrgb(color709), overlay.a));
}

// PCG hash RNG. It lives here, with the data layout rather than with math.slang's shading math, because the
// compute stages need a stream too and math.slang pulls in world_core, whose `pc` binding only the raygen
// stages have.
public uint pcg(inout uint s) {
    s = s * 747796405u + 2891336453u;
    uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u;
    return (w >> 22u) ^ w;
}

public float rndf(inout uint s) {
    // Convert the high 24 bits, which are exactly representable as float. Converting all 32 bits first
    // lets the top 128 uint values round to 2^32, incorrectly returning 1.0 and breaking `< probability`
    // tests (most seriously the F == 1 total-internal-reflection branch).
    return float(pcg(s) >> 8u) * (1.0 / 16777216.0);
}
