// Push-constant structs shared between the display-chain compute passes and
// layout/layout_probe.slang's build-time reflection probe (see GenerateShaderRecords.groovy).
// Each struct is imported into exactly one production shader AND probed here so its Java writer is
// generated from the compiler's reflected offsets, preventing Java/shader ABI drift when fields move.
//
// Each struct here needs a distinct name because reflection JSON parameters are named by struct type across the whole
// probe module, and per-entry-point SPIR-V allows only one push-constant block reachable from any
// single entry point, so the probe needs one small dedicated entry point per struct.

public struct ExposureHistPush {
    public uint stride;
    public float centerWeightSigma;
    public float centerWeightFloor;
};

// The lens's own autofocus meter. It reads the centre window of the depth the frame just traced, so
// everything here is in that image's own texels and in blocks.
public struct DofFocusPush {
    public int   originX;      // top-left texel of the window
    public int   originY;
    public int   extentX;      // window size in texels
    public int   extentY;
    public float nearBlock;    // the closest distance a tap may answer: the projection's near plane
    public float farBlock;     // the far stop. Sky and everything past it answer this
};

public struct ExposureResolvePush {
    public float key;
    public float minEv;
    public float maxEv;
    // Adaptation time constants, in seconds, applied in EV space (see exposure_resolve's smoothing
    // step). Named for what the SCENE did, not for which way the exposure multiplier moved: a darkening
    // scene needs MORE exposure, so adaptDarken is the branch where target > prev.
    public float adaptDarken;
    public float adaptBrighten;
    public float frameTimeSeconds;
    public float evBias;
    public float lowPercentile;
    public float highPercentile;
    public float skyWeightCap;
    public float curveScene0;
    public float curveCompensation0;
    public float curveScene1;
    public float curveCompensation1;
    public float curveScene2;
    public float curveCompensation2;
    public float curveScene3;
    public float curveCompensation3;
    public float emissiveWeightCap;
    // evOffset takes log2(metered stored luminance) to EV100:
    // RtSceneUnits.EV100_OFFSET - log2(preExposure). preExposure is the scalar raygen already
    // multiplied into the stored radiance (1.0 when pre-exposure is disabled), so the metered
    // buffer holds L*preExposure and the resolve divides it back out to recover absolute scene EV --
    // and to keep minEv/maxEv bounding ABSOLUTE exposure rather than the residual.
    public float evOffset;
    public float preExposure;
    // resetSeq invalidates GPU exposure history without a host write or fence.
    public uint resetSeq;
};

// Persistent auto-exposure controller state. This shared definition is also reflected into
// ExposureStateData.java so host reads and initialization follow Slang's Std430 layout.
public struct ExposureState {
    public float previous;
    public uint initialized;
    public float evScene;
    public float evTarget;
    public float evApplied;
    public float clipLowFrac;
    public float clipHighFrac;
    public uint resetSeq;
    public float meteringSkyScale;
    public float meteringSkyFrac;
    public float curveCompensation;
    public float effectiveSlope;
    public float meteringEmissiveScale;
    public float meteringEmissiveFrac;
};

public struct DisplayPush {
    public int hdrEnabled;      // 0 = SDR only, 1 = also write the PQ HDR image
    public float lutSize;       // toneLut/hdrToneLut texels per axis; both LUTs share one size (asserted at load)
    public float gamma;         // post-display artistic gamma; below 1 brightens midtones
    public float hdrPeakNits;   // mastering peak baked into the currently bound HDR ACES LUT
    public int lookEnabled;     // 0 = identity, 1 = apply the scene-referred ACES look LUT
    public float lookLutSize;   // lookLut texels per axis (independent of the output-transform LUT size)
    // Scene-referred blurred highlight signal added before the LMT. The bloom pyramid's level 0 holds the
    // SUM of every band, so RtComposite folds the 1/levelCount normalisation into this value: the authored
    // look-package strength then means the same thing whichever level count the resolution supports.
    public float bloomStrength;
    // 0 = the default grading: the look package's scene-referred LMT followed by the baked ACES 2.0
    // output transform. 1 = the advanced grading: AgX on the exposed image, with no look package.
    public int advancedGrading;
    // AgX incident-exposure gain: the scale applied to scene-linear ACEScg before the log2 encoding step.
    // It has to replace the exposure offset the authored LMT supplies, so it is paired with the
    // auto-exposure key/EV-compensation curve rather than being a general brightness control.
    public float agxGain;
    // Chroma scale about BT.709 luminance, applied to AgX's linear output. AgX spends its range on the
    // highlight shoulder, so it lands well below the authored look's saturation on a photometric scene.
    public float agxSaturation;
    // Contrast blend on AgX's log-encoded value: 0 replaces the published contrast curve with the
    // identity (a flat, low-contrast render), 1 is AgX's own curve, and above 1 extrapolates the
    // deviation for a punchier render. Read per frame.
    public float agxContrast;
    // Width in stops of AgX's log2 encoding window around mid grey; the published transform uses 14.
    // A wider window spends more of the curve on the highlight shoulder, softening the rolloff and
    // lowering contrast; a narrower one compresses the same scene into fewer stops. Read per frame.
    public float agxRange;
    // 0 = leave the image alone; 1 = apply the Purkinje (dark-adaptation) brightness shift to the
    // exposed scene-linear image, before either display transform. Read per frame, so it is a live
    // toggle and rebuilds nothing.
    public int purkinjeEnabled;
    // Scale on the shift's per-pixel brightness deviation: 0 leaves every pixel untouched, 1 is the
    // CIE mesopic response itself, and above 1 deepens the shift. See purkinjeGain() in the display
    // pass.
    public float purkinjeStrength;
    // Master scale on the lens flare image. 0 skips the fetch entirely instead of multiplying it: the
    // flare image is only written by the lens pass, so with the effect off its contents are whatever was
    // last there (or uninitialised), and a multiply would not be enough to keep that out of the frame.
    public float lensStrength;
    // Rain on the camera: the drop field's density 0..1 (held while the lens dries, so no new drop
    // is born during the fade), the field's own clock (frozen while drying), and the fade that dries
    // the whole field out with the glass. 0 density or 0 fade skips the pass.
    public float dropletStrength;
    public float dropletTime;
    public float dropletFade;
    public float dropletDryTime;   // seconds since this glass began drying; the slide advances at 65%
    // Master scale on the screen-space god rays image (the pass writes it only while the sun is up and
    // on or near the frame). 0 skips the fetch: with the pass off the image holds whatever was last
    // written, or uninitialised memory, and a multiply would not be enough to keep that out.
    public float godRayStrength;
};

// One dispatch of the lens chain, reduced from the full-resolution exposed image to the field of light
// that overflows the lens. The threshold and the ceiling it applies are shader constants because they
// describe the lens, not the look; only the box's size has to come from the host, because it is the one
// part of the reduction expressed in display pixels.
public struct LensSourcePush {
    // 1 / display size in pixels. The box the pass averages is expressed in display pixels so its
    // footprint does not change with the texture resolution.
    public float2 displayTexel;
};

// One dispatch of the screen-space god rays pass (shaders/pipelines/god_rays/main.comp.slang). The
// gather walks each output texel toward the sun's projected position and accumulates the scene's
// over-bright sky light along the way; the shape constants live in the shader and in
// tools/godrays_preview.py, which test_godrays_preview.py keeps in step.
public struct GodRaysPush {
    // The gather target in display UV. May sit outside [0,1]: a sun just off-screen still casts beams
    // into the frame, and the host fades the strength out before the target leaves it entirely.
    public float2 sunUv;
    // The depth guide's size (render resolution), for mapping a display UV tap onto its texel.
    public float2 renderTexels;
    // The host's visibility gate in [0,1]: sun above the horizon and close enough to the frame.
    public float sunStrength;
    // Fraction of the way to the sun the march covers; below 1 the beams end short of the source.
    public float density;
    // Per-tap decay of the gather. It is what keeps the source's own glare from veiling the whole
    // frame: a pixel far from the sun receives the sun's texels only through many decayed taps.
    public float decay;
    // Taps per output texel, clamped in the shader.
    public int samples;
};

// The flare gather: diffraction spikes, the aperture ring, and the dust field, summed into one image.
// The three gains are the authored strengths; the shape constants live in the shader and in
// tools/lens_preview.py, which test_lens_preview.py keeps in step.
public struct LensFlarePush {
    public float starburst;     // gain on the spikes; 0 skips the gather
    public float halo;          // gain on the aperture ring; 0 skips the gather
    public float dirt;          // gain on the dust field; 0 skips the procedural field
    public int spikes;          // spike count, also the rotational symmetry of the star
    public int samples;         // taps per spike
    public int haloTaps;        // taps around the ring, per colour channel
    public float spikeLength;   // spike length as a fraction of the display height
    public float haloRadius;    // ring radius as a fraction of the display height
    public float dispersion;    // ring radius spread between channels, i.e. the chromatic fringe
    public float dirtScale;     // grain frequency scale: above 1 makes the dust finer
};

public struct BloomPush {
    public int mode;            // 0 prefilter+downsample, 1 downsample, 2 tent upsample (accumulate)
    public float threshold;     // exposed scene-linear ACEScg luminance
    public float softKnee;      // absolute exposed scene-linear knee width
    public float radius;        // upsample tent radius in SOURCE texels; resolution-independent
};

public struct DebugPresentPush {
    public uint debugView;     // 1..9; this pass is only dispatched for debugView != 0
    public float centerWeightSigma;
    public float centerWeightFloor;
};

public struct SharpenPush {
    public int hdrEnabled;     // 0 = sharpen the SDR image only, 1 = also the PQ HDR image
    // Detail gain on the 3x3 high pass: 0 reproduces the input, 1 adds the whole high-pass term back.
    // One gain serves both images because sRGB and PQ both encode into the same [0,1] code-value range.
    public float amount;
};

public struct StillPush {
    // 0 = add this frame into the accumulator, 1 = store it as the run's first frame, 2 = divide the
    // accumulator out into the display-res mean. One dispatch carries both halves so the accumulator's
    // layout has exactly one owner.
    public int mode;
    // 1 / the run's sample count. Only mode 2 reads it.
    public float weight;
    // How many samples the accumulator already holds when this dispatch runs: mode 0 uses it as the
    // divisor of the running mean its second-moment update is written against, and mode 2 uses it as the
    // count the standard error of the mean is derived from. Mode 1 never reads it.
    public int count;
    // Nonzero sums with the earlier estimator: each sample is capped at eight times the pixel's running
    // mean, and the alpha carries no second moment. Zero is the current one, which clamps nothing and
    // records the measured noise the display filter gates its taps with. A run picks one and keeps it.
    public int legacy;
};

public struct StillDenoisePush {
    // 0 = demodulate the mean by its albedo, 1 = one a-trous step over the residual, 2 = remodulate it.
    public int mode;
    // Tap spacing in texels for mode 1: the run walks 1, 2, 4 so three steps reach a 16-texel support
    // without a 33x33 kernel.
    public int step;
    // How many times the pixel's own measured noise a tap may differ by before it fades out. The spread
    // comes from the scene image's alpha, so one value serves the whole frame; this dial is what widens or
    // tightens the kernel on top of it.
    public float sigma;
    // Strength dial: 0 leaves the input untouched, 1 takes the whole kernel.
    public float amount;
    // Nonzero gates taps against a fixed fraction of the local level — sigma of 1/sqrt(N) — instead of the
    // spread the still pass measured. That is what the earlier estimator's filter did, and a run that sums
    // with the cap has no measured spread to hand it.
    public int measured;
};

// One dispatch of the post-process depth of field's gather: the near and far accumulation for both
// display channels, from the display mapper's compose pair. The lens here is a bookkeeping lens -- the
// frame was already traced with a pinhole camera, and this pass defocuses its result -- so the fields
// are the four numbers the circle-of-confusion math needs, not a camera state.
public struct DofPostGatherPush {
    public int hdrEnabled;      // 0 = fill the SDR pair only, 1 = also the PQ HDR pair
    // The lens radius in blocks and the focal plane's axial distance in blocks: a surface at range s
    // spreads over aperture * |1/s - 1/f| of the frame's tangent span, which is the same thin-lens
    // answer the traced lens walks its rays with.
    public float aperture;
    public float focus;
    // The tangent span one display pixel covers, 2 / (|m11| * displayHeight). Dividing the tangent-space
    // blur by it turns every radius into display pixels, the unit the kernel and the cap work in.
    public float tangentPerPixel;
    // The widest circle of confusion, in display pixels of radius. The gather kernel is bounded by it:
    // a post-process pass has no temporal accumulation to lean on, so a disc wider than the kernel can
    // fill comes back under-sampled instead of coming back as noise.
    public float maxCoc;
    // The aperture's blade count, 0 = a circle, and its rotation in radians. Blades reshape the bokeh
    // highlights; the coverage function renormalises the polygon to the circle's area, so the blades
    // change the shape of the defocus without changing its brightness.
    public int blades;
    public float bladeRotation;
    // The cat-eye's strength, 0..1: how much the barrel eclipses the aperture for bundles arriving
    // toward the frame's edges. Off-axis the entrance pupil is the aperture stop and the barrel's
    // opening drawn over each other, the opening displaced toward the frame's centre, and their
    // overlap is the bokeh highlight's shape -- the aperture's own round arc on the centre-facing
    // side, the outer side bitten into by the barrel, deepening to the crescent a wide-open lens
    // puts on corner highlights. The gather's weighted means renormalise whatever remains, so the
    // strength reshapes the defocus without changing its brightness. 0 keeps the opening the same
    // shape everywhere.
    public float catEye;
    // The field swirl's strength, 0..1: off-axis astigmatism stretches the bokeh tangentially around
    // the frame's centre, growing with the square of the field angle so the axis stays round and the
    // corners stretch hardest. The gather warps the disc back into the aperture's circular frame,
    // which only narrows its radial extent, and its weighted mean renormalises what remains. 0 keeps
    // every highlight circular.
    public float swirl;
    // focusDepth's texel count (render resolution) and the dispatch's own (half the display
    // resolution). The depth lookup walks from this pass's half-res coordinates to the render-res
    // depth image through both.
    public float2 renderTexels;
    public float2 halfTexels;
};

// The post-process depth of field's recombine: scales the gather's half-res images back up over the
// compose pair, in place. It needs no lens state -- the gather already folded each pixel's defocus
// into the alpha it stores -- only the sizes that walk between the two resolutions.
public struct DofPostRecombinePush {
    public int hdrEnabled;      // 0 = compose the SDR image only, 1 = also the PQ HDR image
    public float2 halfTexels;   // the gather's dispatch size, half the display resolution
};

// Motion blur (shaders/pipelines/motion_blur/). The velocity pass uses the matrices and strengths; the
// gather pass uses displayTexels, renderTexels and samples, since strength and cap are already baked
// into the velocity image it reads. One shared struct keeps one reflected Java writer for all stages.
public struct MotionBlurPush {
    public float4x4 invCurViewProj; // inverse of the current camera-relative view-projection
    public float4x4 prevViewProj;   // previous camera-relative view-projection (current on a reset)
    public float4 camDelta;         // xyz = current camera minus previous camera, in blocks
    public float2 displayTexels;    // velocity and gather output size in pixels
    public float2 renderTexels;     // guide (depth and motion) size in pixels
    public float cameraStrength;    // scale on camera motion: 1 = full previous frame interval
    public float objectStrength;    // scale on object-relative motion: 1 = full frame interval
    public float maxBlurPixels;     // length cap of the combined velocity in display pixels
    public int samples;             // gather taps per output texel (velocity/tile stages ignore it)
};

// Glare pyramid step (shaders/pipelines/glare/downsample.comp.slang): one unthresholded exposed
// scene-linear downsample into a per-octave level. `prefilter` != 0 multiplies source rgb by the
// auto-exposure scalar and writes above-white excess luminance into alpha for point spread.
public struct GlareDownsamplePush {
    public int prefilter;
    public float maxValue;      // fp16 overflow guard on stored values
    public float pad0;
    public float pad1;
};

// Bright-pixel screen glare gather (shaders/pipelines/glare/screen_flare.comp.slang). Gains already
// fold in the chain's master strength and screen-flare scale so composite adds the image directly.
public struct GlareScreenPush {
    public float2 sunUv;
    public float sunStrength;
    public float starGain;      // bright-pixel starburst gain (0 skips the gather)
    public float ghostGain;     // bright-pixel ghost gain (0 skips the ghost loop)
    public float streakGain;    // bright-pixel horizontal streak gain (0 skips the gather)
    public float starLength;    // starburst length multiplier
    public int blades;          // aperture blade count
    public int coating;         // 0 multi, 1 single, 2 uncoated
    public int sunSquare;       // 1 when the sun is drawn as the vanilla square sprite
    public float sunHalfTan;    // drawn sun half-extent in tan units (radius for round, half-width for square)
    public float bladeRotation; // aperture rotation in radians
    public float tanHalfFovY;   // tan of half the vertical field of view
};

// Full-resolution glare composite into scene-linear pre-exposure output (before the display mapper).
public struct GlareCompositePush {
    public float2 sunUv;        // projected sun position in display UV
    public float2 projDepth;    // projection m22 and m32 for reversed-Z depth linearisation
    public float sunStrength;   // host sun gate: above horizon, sky dimension, near frame
    public float sunHalfTan;    // drawn sun half-extent in tan units
    public int sunSquare;       // 1 for vanilla square sprite, 0 for round disc
    public int blades;          // aperture blade count
    public float strength;      // master glare strength (0 bypasses untouched)
    public float bloom;         // energy-conserving physical bloom mix multiplier
    public float bloomSpread;   // per-octave weight decay of the physical bloom PSF
    public float softFocus;     // spherical-aberration narrow-band glow
    public float bloomFog;      // distance-weighted wide-band atmospheric haze
    public float veilingGlare;  // widest-band veil haze and sun wide-PSF veil
    public float pointSpread;   // energy-conserving highlight point-spread redistribution
    public float halation;      // red-orange film halation from the mid band
    public float starburst;     // sun diffraction starburst gain
    public float ghosts;        // sun paraxial ghost gain
    public float streak;        // sun horizontal anamorphic streak gain
    public int coating;         // 0 multi, 1 single, 2 uncoated
    public float starLength;    // sun starburst length multiplier
    public float tanHalfFovY;   // tan of half the vertical field of view
    public float bladeRotation; // aperture rotation in radians
    public float sunOmega;      // solid angle (sr) of the drawn sun disc
    public float fNumber;       // effective aperture f-number
};
