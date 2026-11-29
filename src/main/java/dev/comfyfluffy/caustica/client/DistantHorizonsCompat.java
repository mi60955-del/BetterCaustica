package dev.comfyfluffy.caustica.client;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.DhProjectionMath;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssRr;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Drives Distant Horizons' own LOD pass inside Caustica's frame, with Caustica's camera, so DH keeps
 * loading, meshing and uploading its sections while its rasterizer draws nothing.
 *
 * <p>DH's LOD geometry only exists as a side effect of its render pass: the render tree walks the
 * quadtree, asks each section for its packed quads and uploads them. Turning DH's renderer off through
 * its config (the obvious way to keep its output off the screen) also stops the geometry from ever being
 * built, so the ray tracer would have nothing to capture. Instead the pass runs here once per frame under
 * a scoped projection/view/level override, and the mixins cancel the raster work it would submit —
 * terrain draws, offscreen targets, post-processing and its own cloud boxes.
 *
 * <p>Everything is reflective and version-checked: DH is not a compile dependency, and a DH whose
 * internals moved must cost the LOD field and nothing else. The caller gates on
 * {@link #capturing()} / {@link #rasterUnused()} from its mixins, and the ray tracer keeps running when
 * this bridge fails.
 */
public final class DistantHorizonsCompat {
    private static final boolean INSTALLED = FabricLoader.getInstance().isModLoaded("distanthorizons");
    private static boolean capturing;
    private static boolean failed;
    private static boolean logged;
    private static long attempts;
    private static String validation = "not called";
    private static Api api;
    private static Boolean previousActive;
    private static final Matrix4f projection = new Matrix4f();

    private DistantHorizonsCompat() {
    }

    public static String diagnostics() {
        return "attempts=" + attempts + " validation=" + validation + " failed=" + failed;
    }

    /** True while DH's pass is running under Caustica's matrices; its raster work is redundant then. */
    public static boolean capturing() {
        return capturing;
    }

    /**
     * True when DH's own raster output has no reader: its geometry is traced instead. With the LOD
     * switch off nothing captures it, so DH keeps drawing its own far terrain — the option must not
     * silently remove the horizon it is supposed to replace.
     */
    public static boolean rasterUnused() {
        if (!CausticaConfig.Rt.Dh.LOD_ENABLED.value()) {
            return false;
        }
        return capturing || (VanillaRenderController.rtRuntimeWorkRequested() && ownsFarField());
    }

    /** Geometry is captured from DH's build thread; no DH color/depth texture is ever consumed. */
    public static boolean hardwareOnly() {
        return capturing && api != null;
    }

    /**
     * Runs DH's LOD pass for this frame. {@code worldProjection} is the frame's camera-relative
     * projection before the LOD jitter is applied, and the jitter is folded in here so DH's own
     * culling agrees with the traced frame.
     */
    public static void prepare(RtContext ctx, Matrix4fc worldProjection, Matrix4fc view,
                               float jitterX, float jitterY, int renderWidth, int renderHeight) {
        prepareInputs(ctx, worldProjection, view, jitterX, jitterY, renderWidth, renderHeight);
        boolean nowActive = active();
        if (previousActive != null && previousActive != nowActive) {
            // The far field appeared or disappeared: the denoiser's history describes a different scene,
            // and keeping it smears the boundary for several frames.
            RtDlssRr.INSTANCE.requestHistoryReset();
        }
        previousActive = nowActive;
    }

    /** Whether this frame traces DH geometry: the bridge resolved and DH's pass is running under us. */
    private static boolean active() {
        return INSTALLED && !failed && api != null
                && CausticaConfig.Rt.Dh.LOD_ENABLED.value()
                && VanillaRenderController.INSTANCE.wasWorldSkippedThisFrame();
    }

    /** True when DH's own raster output has no reader and nothing else will draw the far field. */
    public static boolean ownsFarField() {
        return active();
    }

    private static void prepareInputs(RtContext ctx, Matrix4fc worldProjection, Matrix4fc view,
                                      float jitterX, float jitterY, int renderWidth, int renderHeight) {
        if (!INSTALLED || failed || !CausticaConfig.Rt.Dh.LOD_ENABLED.value()
                || !VanillaRenderController.INSTANCE.wasWorldSkippedThisFrame()
                || Minecraft.getInstance().level == null) {
            return;
        }
        try {
            if (api == null) {
                api = new Api();
            }
            attempts++;
            Object proxy = api.renderProxy.get(null);
            // DH "native" means its legacy OpenGL renderer, not Minecraft's Blaze3D backend:
            // BlazeDhRenderApiDefinition.isNativeRenderer() is false even on Vulkan.
            if (proxy == null || (boolean) api.nativeRenderer.invoke(proxy)) {
                return;
            }
            Object state = api.state.get(null);
            DhProjectionMath.jittered(worldProjection, jitterX, jitterY, renderWidth, renderHeight, projection);
            Object oldProjection = api.stateProjection.get(state);
            Object oldView = api.stateView.get(state);
            Object oldLevel = api.stateLevel.get(state);
            boolean oldFog = api.stateFog.getBoolean(state);
            // Only this scoped call suppresses DH's copy/fog/TAA; no user setting is modified.
            capturing = true;
            try {
                api.stateProjection.set(state, api.convert.invoke(null, projection));
                api.stateView.set(state, api.convert.invoke(null, view));
                api.stateLevel.set(state, api.levelWrapper.invoke(null, Minecraft.getInstance().level));
                api.stateFog.setBoolean(state, false);
                api.render.invoke(api.client);
                if ((boolean) api.deferTransparent.invoke(proxy)) {
                    api.renderDeferred.invoke(api.client);
                }
            } finally {
                capturing = false;
                api.stateProjection.set(state, oldProjection);
                api.stateView.set(state, oldView);
                api.stateLevel.set(state, oldLevel);
                api.stateFog.setBoolean(state, oldFog);
            }
            validation = String.valueOf(api.validation.get(api.client));
            if (attempts == 1 || attempts == 300) {
                CausticaMod.LOGGER.info("DH geometry bridge: {}", diagnostics());
            }
            // The atlas upload normally rides DH's cancelled draw; run it before Caustica records its
            // own commands so the tiles the hit shaders sample are this frame's.
            DhLodTextures.prepare(ctx);
            if (!logged) {
                logged = true;
                CausticaMod.LOGGER.info("DH LOD geometry is traced as exact rectangles; DH raster output is unused");
            }
        } catch (Throwable t) {
            capturing = false;
            failed = true;
            CausticaMod.LOGGER.error("DH geometry bridge disabled; Caustica RT remains active", t);
        }
    }

    /** Cached DH internals; resolved once. */
    private static final class Api {
        final Object client;
        final Field validation;
        final Field state;
        final Field params;
        final Field renderProxy;
        final Field stateProjection;
        final Field stateView;
        final Field stateLevel;
        final Field stateFog;
        final Method render;
        final Method renderDeferred;
        final Method deferTransparent;
        final Method convert;
        final Method levelWrapper;
        final Method nativeRenderer;

        Api() throws ReflectiveOperationException {
            String version = FabricLoader.getInstance().getModContainer("distanthorizons").orElseThrow()
                    .getMetadata().getVersion().getFriendlyString();
            if (!version.startsWith("3.2.0") && !version.startsWith("3.3.3")) {
                throw new IllegalStateException("Unsupported Distant Horizons ABI " + version);
            }
            Class<?> clientApi = Class.forName("com.seibel.distanthorizons.core.api.internal.ClientApi");
            validation = clientApi.getField("lastRenderParamValidationMessage");
            client = clientApi.getField("INSTANCE").get(null);
            state = clientApi.getField("RENDER_STATE");
            params = clientApi.getDeclaredField("RENDER_PARAMS");
            params.setAccessible(true);
            render = clientApi.getMethod("renderLods");
            renderDeferred = clientApi.getMethod("renderDeferredLodsForShaders");
            Class<?> renderState = state.getType();
            stateProjection = renderState.getField("mcProjectionMatrix");
            stateView = renderState.getField("mcModelViewMatrix");
            stateLevel = renderState.getField("clientLevelWrapper");
            stateFog = renderState.getField("vanillaFogEnabled");
            convert = Class.forName("com.seibel.distanthorizons.common.wrappers.McObjectConverter")
                    .getMethod("convert", Matrix4fc.class);
            levelWrapper = Class.forName("com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper")
                    .getMethod("getWrapper", net.minecraft.client.multiplayer.ClientLevel.class);
            renderProxy = Class.forName("com.seibel.distanthorizons.api.DhApi$Delayed").getField("renderProxy");
            Class<?> proxy = Class.forName("com.seibel.distanthorizons.api.interfaces.render.IDhApiRenderProxy");
            deferTransparent = proxy.getMethod("getDeferTransparentRendering");
            nativeRenderer = proxy.getMethod("isNativeRenderer");
        }
    }
}
