package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssRr;

/**
 * The renderer's side of the photography module's contract.
 *
 * <p>A camera installed next to this mod photographs what the path tracer traced: it needs the lens to be
 * part of the trace rather than a gather over a finished frame, it needs the shutter to decide the sample
 * count, and it needs scene-linear light rather than a tonemapped picture. This class is all three, and it
 * is the only place the two mods meet — the camera jar compiles against these methods and calls nothing
 * else of the renderer's.
 *
 * <p>Units are the renderer's own: a scene value is luminance in cd/m² ({@link RtSceneUnits}), a distance
 * is a block, and an aperture dial is a lens radius in blocks. A camera converts its millimetres into
 * blocks before it calls {@link #lens}, which keeps the one conversion in the module that owns the sensor.
 *
 * <p>Every call returns quietly when the renderer is off: a camera still works through the vanilla
 * framebuffer, and a missing renderer must not be an error path for it.
 */
public final class RtPhotoApi {
    /** Receives one frame of scene-linear light: three floats per texel, rows top-down, in cd/m². */
    public interface Frame {
        void accept(float[] rgb, int width, int height, int samples);
    }

    private RtPhotoApi() {
    }

    /** Whether a photograph can be traced: the renderer runs, and it has not failed on this device. */
    public static boolean available() {
        return RtComposite.enabled() && !RtComposite.INSTANCE.hasFailed() && RtContext.currentOrNull() != null;
    }

    /** The width a traced photograph will have: the display the renderer is drawing into. */
    public static int width() {
        return RtComposite.INSTANCE.displayWidth();
    }

    public static int height() {
        return RtComposite.INSTANCE.displayHeight();
    }

    /** Whether a run owns the renderer right now, traced or otherwise. */
    public static boolean busy() {
        return RtStillRender.INSTANCE.active();
    }

    /** Samples the running exposure has counted. */
    public static int samples() {
        return RtStillRender.INSTANCE.sampleCount();
    }

    /** Samples the running exposure is aiming for, or zero when unbounded. */
    public static int target() {
        return RtStillRender.INSTANCE.sampleTarget();
    }

    /**
     * Starts an exposure of {@code samples} frames and delivers its mean to {@code frame}.
     *
     * <p>The lens must already be set ({@link #lens}); the trace reads it per frame, so a run that starts
     * after the call photographs the lens that was asked for. Returns false when the renderer is off, a run
     * is already in flight, or the request makes no sense.
     */
    public static boolean request(int samples, Frame frame) {
        return available() && RtStillRender.INSTANCE.startPhoto(samples, frame == null ? null
                : (rgb, width, height, taken) -> frame.accept(rgb, width, height, taken));
    }

    /** Ends the running exposure without delivering a frame. */
    public static void cancel() {
        if (RtStillRender.INSTANCE.active() || RtStillRender.INSTANCE.motionPhotoPending()) {
            RtStillRender.INSTANCE.cancel("cancelled by the camera");
        }
    }

    /**
     * Starts a multi-sample still exposure that also carries motion blur from the live pre-pause velocity
     * field. Frame accumulation and motion blur work together instead of disabling one another.
     */
    public static boolean requestWithMotionBlur(int samples, float shutterSeconds, Frame frame) {
        return available() && RtStillRender.INSTANCE.startPhotoMotion(samples, shutterSeconds,
                frame == null ? null : (rgb, width, height, taken) -> frame.accept(rgb, width, height, taken));
    }

    /**
     * The player's own depth-of-field settings, held while the camera's lens owns the renderer. A camera
     * borrows the renderer's lens for its live view and for a traced exposure; the player's settings are
     * put back unchanged when the camera lets go, so using a camera never rewrites the viewport's DoF.
     */
    private static boolean lensHeld;
    private static int heldMode, heldBlades;
    private static boolean heldAutoFocus, heldReflectionFocus;
    private static float heldAperture, heldFocus, heldCatEye, heldSwirl;

    private static void holdLens() {
        if (lensHeld) {
            return;
        }
        heldMode = CausticaConfig.Rt.DepthOfField.MODE.value();
        heldAutoFocus = CausticaConfig.Rt.DepthOfField.AUTO_FOCUS.value();
        heldReflectionFocus = CausticaConfig.Rt.DepthOfField.REFLECTION_FOCUS.value();
        heldAperture = CausticaConfig.Rt.DepthOfField.APERTURE.value();
        heldFocus = CausticaConfig.Rt.DepthOfField.FOCUS_BLOCKS.value();
        heldBlades = CausticaConfig.Rt.DepthOfField.BLADES.value();
        heldCatEye = CausticaConfig.Rt.DepthOfField.CAT_EYE.value();
        heldSwirl = CausticaConfig.Rt.DepthOfField.SWIRL.value();
        lensHeld = true;
    }

    /**
     * Puts the camera's lens into the trace, taking the renderer's depth of field over for the camera.
     *
     * <p>The first call saves the player's own DoF settings and every later call only moves the lens
     * (focusing, stopping down, zooming), so a camera's live view can drive the renderer's lens every tick
     * without losing what the viewport had configured. {@link #clearLens} gives those settings back.
     *
     * @param apertureRadiusBlocks the lens's radius in blocks; zero is a pinhole camera
     * @param focusBlocks the distance along the view axis the focal plane sits at
     * @param blades the aperture's blade count, 0 for a circle (the post-process gather reads this)
     * @param catEye how much the barrel eclipses off-axis bundles, 0..1
     * @param swirl how strongly off-axis astigmatism stretches the bokeh, 0..1
     * @param traced true for the aperture-sampled trace, false for the display-res gather
     */
    public static void lens(float apertureRadiusBlocks, float focusBlocks, int blades, float catEye,
                            float swirl, boolean traced) {
        holdLens();
        CausticaConfig.Rt.DepthOfField.AUTO_FOCUS.set(false);
        CausticaConfig.Rt.DepthOfField.REFLECTION_FOCUS.set(false);
        CausticaConfig.Rt.DepthOfField.APERTURE.set(apertureRadiusBlocks);
        CausticaConfig.Rt.DepthOfField.FOCUS_BLOCKS.set(focusBlocks);
        CausticaConfig.Rt.DepthOfField.BLADES.set(blades);
        CausticaConfig.Rt.DepthOfField.CAT_EYE.set(catEye);
        CausticaConfig.Rt.DepthOfField.SWIRL.set(swirl);
        CausticaConfig.Rt.DepthOfField.MODE.set(traced ? 1 : 2);
    }

    /**
     * Gives the renderer's depth of field back to the player: the settings the camera borrowed before its
     * first {@link #lens} call are restored, or it stays the pinhole camera when nothing was borrowed.
     * A close with no held lens is a no-op, so callers may release unconditionally.
     */
    public static void clearLens() {
        if (!lensHeld) {
            return;
        }
        CausticaConfig.Rt.DepthOfField.AUTO_FOCUS.set(heldAutoFocus);
        CausticaConfig.Rt.DepthOfField.REFLECTION_FOCUS.set(heldReflectionFocus);
        CausticaConfig.Rt.DepthOfField.APERTURE.set(heldAperture);
        CausticaConfig.Rt.DepthOfField.FOCUS_BLOCKS.set(heldFocus);
        CausticaConfig.Rt.DepthOfField.BLADES.set(heldBlades);
        CausticaConfig.Rt.DepthOfField.CAT_EYE.set(heldCatEye);
        CausticaConfig.Rt.DepthOfField.SWIRL.set(heldSwirl);
        CausticaConfig.Rt.DepthOfField.MODE.set(heldMode);
        lensHeld = false;
    }

    /**
     * The lens radius, in blocks, that the player's own depth of field is dialled to.
     *
     * <p>The renderer's aperture dial is a scene-scale radius chosen for the look of the one-block-one-metre
     * world, not a physical entrance pupil: its default 0.10 blocks is sixty-odd times a 24 mm f/5.6 pupil.
     * A camera that pushed its real pupil into the dial would leave every frame sharp and look as if the
     * player's DoF had been switched off, so it scales the lens's relative opening onto this strength
     * instead. Falls back to the renderer's default when the player's dial is zero.
     */
    public static float lensStrengthBlocks() {
        float aperture = lensHeld ? heldAperture : CausticaConfig.Rt.DepthOfField.APERTURE.value();
        return aperture > 0.0f ? aperture : 0.1f;
    }

    /** The traced lens's blur ceiling in pixels, which a camera must respect when it widens the aperture. */
    public static float maxBlurPixels() {
        return CausticaConfig.Rt.DepthOfField.MAX_BLUR_PIXELS.value();
    }

    /** Whether the renderer caps each pixel's blur, i.e. whether a wide aperture survives in the trace. */
    public static boolean blurCapped() {
        return CausticaConfig.Rt.DepthOfField.BLUR_CAP.value();
    }

    /**
     * Whether bettercaustica's DLSS Ray Reconstruction is enabled and has a live feature. The camera's
     * adaptive accumulation reads this: a DLSS-RR frame is already reconstructed, so the camera takes
     * single frames without OIDN, while a non-DLSS frame accumulates and may be denoised.
     */
    public static boolean dlssActive() {
        return RtDlssRr.enabled() && RtDlssRr.INSTANCE.isReady();
    }

    /**
     * Whether the renderer's screen-space shutter motion blur is configured to run on live frames.
     * Still runs bypass motion blur entirely, so a camera that wants that blur in the photograph must
     * read a live display frame rather than starting a still accumulation.
     */
    public static boolean motionBlurEnabled() {
        return CausticaConfig.Rt.MotionBlur.ENABLED.value()
                && (CausticaConfig.Rt.MotionBlur.CAMERA_STRENGTH.value() > 0.0f
                        || CausticaConfig.Rt.MotionBlur.OBJECT_STRENGTH.value() > 0.0f);
    }

    /**
     * Captures the next live traced display frame with motion blur integrated for {@code shutterSeconds}.
     * The world is not paused; the finished display image (exposure, DoF, motion blur, grading included)
     * is delivered on the render thread as linear-light rgb triples, rows top-down, with samples = 1.
     */
    public static boolean requestLiveFrame(float shutterSeconds, Frame frame) {
        return RtComposite.INSTANCE.requestLivePhoto(shutterSeconds, frame);
    }

    /** Cancels a pending {@link #requestLiveFrame} that has not been delivered yet. */
    public static void cancelLiveFrame() {
        RtComposite.INSTANCE.cancelLivePhoto();
    }

    /** The luminance, in cd/m², that the photographic EV scale calls correctly exposed white. */
    public static float whiteNits() {
        return 4096.0f;
    }
}
