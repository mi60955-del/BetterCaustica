package dev.comfyfluffy.caustica.client;

import dev.comfyfluffy.caustica.CausticaMod;

/**
 * Elides DH's per-section vertex-buffer uploads while its raster draw is cancelled.
 *
 * <p>DH's sections pack their quads twice: once into the CPU builder (which the capture copies) and
 * once into a GPU vertex buffer for its own rasterizer. With that rasterizer cancelled the second copy
 * is only VRAM. The bookkeeping (counts, uploaded flag) is kept identical so DH's own logic still sees a
 * finished section.
 *
 * <p>If DH's raster ever has to draw again — the bridge failed, or the player turned ray tracing off —
 * the first draw is held back for a few frames while DH's render-data cache is cleared, so every
 * section uploads a real buffer before it is drawn from. {@code -Dcaustica.dh.skipUnusedUploads=false}
 * restores DH's own uploads.
 */
public final class DhUploadSkip {
    private static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("caustica.dh.skipUnusedUploads", "true"));
    private static final int REBUILD_GRACE_FRAMES = 120;
    private static volatile boolean skipped;
    private static int graceFrames;

    private DhUploadSkip() {
    }

    public static boolean active() {
        return ENABLED && DistantHorizonsCompat.hardwareOnly();
    }

    public static void markSkipped() {
        skipped = true;
    }

    /** Called before DH's raster draw when capture is off; true means this draw must not run yet. */
    public static boolean blockRasterDraw() {
        if (skipped) {
            skipped = false;
            graceFrames = REBUILD_GRACE_FRAMES;
            try {
                Object proxy = Class.forName("com.seibel.distanthorizons.api.DhApi$Delayed")
                        .getField("renderProxy").get(null);
                proxy.getClass().getMethod("clearRenderDataCache").invoke(proxy);
                CausticaMod.LOGGER.info("DH raster resumed after hardware capture; rebuilding elided vertex buffers");
            } catch (Throwable t) {
                CausticaMod.LOGGER.warn("Could not clear DH render data after elided uploads", t);
            }
        }
        if (graceFrames > 0) {
            graceFrames--;
            return true;
        }
        return false;
    }
}
