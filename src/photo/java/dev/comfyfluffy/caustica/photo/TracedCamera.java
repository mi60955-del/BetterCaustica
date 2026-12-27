package dev.comfyfluffy.caustica.photo;

import dev.comfyfluffy.caustica.rt.RtPhotoApi;

/**
 * The traced photograph: the fitted lens becomes the ray tracer's own lens and the sensor reads the light
 * that arrives, instead of a lens gather over a finished frame.
 *
 * <p>Two things change when a photograph is traced rather than gathered. The aperture is a real pupil that
 * rays pass through, so a wall behind the focal plane blurs because light from it misses the pixel — the
 * frame already holds the defocus a lens would have formed, and the sensor must not form it again. And the
 * light is scene luminance rather than a tonemapped code value, so a highlight keeps the radiance it has
 * instead of clipping in the display transform.
 *
 * <p>One block of the world is one metre of scene. That single convention is what lets a lens prescription
 * in millimetres reach the tracer: a 24 mm f/2.8 pupil is 8.6 mm across, i.e. 0.0086 blocks of radius, and
 * the tracer's aperture dial is a radius in blocks. Focus distance converts the same way.
 */
final class TracedCamera {
    /** World scale the photographic model assumes: one block is one metre. */
    static final double MILLIMETRES_PER_BLOCK = 1000;
    private static boolean active;

    private TracedCamera() {
    }

    /** Whether the camera currently owns the renderer's depth-of-field lens. */
    static boolean active() {
        return active;
    }

    /** Whether the renderer can trace a photograph at all. */
    static boolean available() {
        return RtPhotoApi.available();
    }

    /** Whether live traced display frames carry bettercaustica's motion blur. */
    static boolean motionBlurActive() {
        return available() && RtPhotoApi.motionBlurEnabled();
    }

    /** Whether bettercaustica's DLSS Ray Reconstruction is enabled and actually reconstructing. */
    static boolean dlssActive() {
        return available() && RtPhotoApi.dlssActive();
    }

    /** Requests a live display frame whose bettercaustica motion blur integrates for the given shutter. */
    static boolean requestLiveFrame(double seconds, RtPhotoApi.Frame sink) {
        return available() && RtPhotoApi.requestLiveFrame((float)seconds, sink);
    }

    static void cancelLiveFrame() {
        RtPhotoApi.cancelLiveFrame();
    }

    static boolean busy() {
        return RtPhotoApi.busy();
    }

    static int width() {
        return RtPhotoApi.width();
    }

    static int height() {
        return RtPhotoApi.height();
    }

    static int samples() {
        return RtPhotoApi.samples();
    }

    static int target() {
        return RtPhotoApi.target();
    }

    /** Luminance, in cd/m², that the sensor model's unit 1.0 stands for. */
    static float whiteNits() {
        return RtPhotoApi.whiteNits();
    }

    /**
     * The largest photo size the traced frame can actually carry. A trace is only as detailed as the display
     * it rendered into, so asking for a larger sensor than the frame would only interpolate the difference;
     * the size is lowered to the biggest gate that fits, and to the smallest one when none does.
     */
    static Z8PhotoSize fitSize(Z8PhotoSize requested, int frameWidth, int frameHeight) {
        Z8PhotoSize fitted = null;
        for (var candidate : Z8PhotoSize.forSensor(requested.sensor())) {
            if (candidate.width <= frameWidth && candidate.height <= frameHeight) {
                fitted = candidate;
            }
        }
        return fitted != null ? fitted : Z8PhotoSize.forSensor(requested.sensor())[0];
    }

    /**
     * Hands the fitted lens to the tracer: pupil radius and focal distance in blocks, the blade count that
     * shapes the bokeh, and the barrel clipping the prescription asks for. The traced lens is the only mode
     * that can image a pane of glass the way the lens in front of it does, so it is what a photograph uses.
     *
     * <p>The renderer's aperture is a scene radius tuned for its one-block-one-metre world, not a physical
     * pupil: its own dial sits at 0.10 blocks while a real 24 mm f/5.6 pupil is 0.002 blocks, so pushing the
     * true radius into it left every frame sharp and looked as if the player's depth of field had been
     * switched off. The lens's relative opening is mapped onto the player's own dial instead — the widest
     * stop at the current focal length carries full strength, each stop closed scales the radius the way the
     * f-number does — so wide open shows the DoF the renderer is tuned for and stopping down thins it like
     * a real iris. Focus stays the lens's focus distance in blocks, so the focal plane is sharp and the
     * background blurs by aperture over distance; an infinity focus is sent as the dial's far stop, because
     * the setting treats a non-finite value as "unset" and would drop the plane back to its 2.3-block
     * default, blurring the whole horizon.
     */
    static void fit(Z24120Optics.Exposure optics) {
        double opening = optics.lens.wideOpen(optics.indicatedFocal())/optics.fNumber();
        float aperture = (float)(RtPhotoApi.lensStrengthBlocks()*Math.clamp(opening,0.0,1.0));
        double metres = optics.focusMeters();
        float focus = (float)Math.clamp(Double.isFinite(metres) ? metres : Double.MAX_VALUE,0.5,512.0);
        float catEye = (float)Math.clamp(optics.lens.pupilClipping(optics.projectionFocal(),optics.fNumber()),0,1);
        RtPhotoApi.lens(aperture,focus,optics.lens.apertureBlades(),catEye,0.7f,true);
        active = true;
    }

    /** Starts an exposure of {@code samples} traced frames; the sink receives the scene-linear mean. */
    static boolean request(int samples, RtPhotoApi.Frame sink) {
        return RtPhotoApi.request(samples,sink);
    }

    static boolean requestWithMotionBlur(int samples, double seconds, RtPhotoApi.Frame sink) {
        return RtPhotoApi.requestWithMotionBlur(samples,(float)seconds,sink);
    }

    /** Ends an exposure without delivering it. */
    static void cancel() {
        RtPhotoApi.cancel();
    }

    /** Returns the renderer's own depth of field to the player once the camera lets go of the lens. */
    static void release() {
        RtPhotoApi.clearLens();
        active = false;
    }
}
