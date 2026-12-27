package dev.comfyfluffy.caustica.photo;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;
import static dev.comfyfluffy.caustica.photo.CameraKeys.Action.*;

public final class CameraClient implements ClientModInitializer {
    private static CameraClient instance;
    private static final Logger LOGGER = LoggerFactory.getLogger("bettercaustica_photo");
    private static final DateTimeFormatter PHOTO_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss.SSS");
    private static final DateTimeFormatter BURST_GROUP_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss");
    private static final long NO_FRAME_TIMEOUT = 5_000_000_000L;
    private static boolean drawingDeferredHands;
    private record Shot(Capture capture, ClientLevel level, int cmosIso, LocalDateTime time) {}
    private record RenderedShot(ClientLevel level, Z24120Optics.Exposure optics, SensorFormat sensor,
                                double nativeHalfTan, boolean irisPhoto, double seconds, int iso, Z8PhotoSize size,
                                int samples, int workers, boolean openMount, PhotoFormat format, LocalDateTime time,
                                CameraExif exif) {
        boolean rawOnly() { return optics == null && !openMount; }
        RenderedShot at(LocalDateTime time) {
            return new RenderedShot(level,optics,sensor,nativeHalfTan,irisPhoto,seconds,iso,size,samples,workers,openMount,format,time,
                    exif != null ? exif.at(time) : null);
        }
        RenderedShot usingViewport() {
            return new RenderedShot(level,optics,sensor,0,false,seconds,iso,size,samples,workers,openMount,format,time,exif);
        }
    }
    private record ColourFrame(int width, int height, int[] pixels) {}
    private record TimedFrame(long time, CompletableFuture<ColourFrame> colour, SceneRadiometry scene) {}
    private static final class ExposureWindow {
        final long opened = System.nanoTime();
        final long duration;
        final List<TimedFrame> frames = new ArrayList<>();
        CompletableFuture<Z8Depth> depth;
        final IrisCaptureProfile profile;
        final IrisCaptureProfile.Selection historySelection;
        final int historyFrames;
        int historyRemaining;
        long lastRender = opened;
        double halfTan;
        int width, height;
        ExposureWindow(RenderedShot request, IrisCaptureProfile.Selection selection) {
            duration = Math.round(request.seconds()*1_000_000_000);
            profile = request.irisPhoto() ? IrisCompatibility.captureProfile() : IrisCaptureProfile.SINGLE;
            historySelection = selection;
            historyFrames = request.irisPhoto() ? selection.frames(profile) : 0;
            historyRemaining = historyFrames;
        }

        boolean readyToSample(long now, int w, int h) {
            if (frames.isEmpty()) return true;
            int limit = (int)Math.clamp(64_000_000L/((long)w*h),1,8);
            return w == width && h == height && now-opened < duration && frames.size() < limit
                    && now-frames.getLast().time() >= Math.max(33_333_333L,duration/limit);
        }

        double[] weights() {
            double[] weights = new double[frames.size()];
            long lower = 0;
            for (int i = 0; i < weights.length; i++) {
                long upper = i+1 == weights.length ? duration : Math.min(duration,
                        (frames.get(i).time()-opened+frames.get(i+1).time()-opened)/2);
                weights[i] = (upper-lower)/(double)duration;
                lower = upper;
            }
            return weights;
        }
    }
    private Shot shot;
    private RenderedShot waitingFrame;
    private RenderedShot tracedShot;
    /** Armed motion-blurred still request waiting for its unpaused velocity reference frame. */
    private RenderedShot motionPhotoPendingShot;
    private long motionPhotoPendingSince;
    private ExposureWindow shutterWindow;
    private AtomicInteger renderedRows;
    private int photoRows;
    private boolean exporting;
    private static final long BURST_INTERVAL_NANOS = 100_000_000L;
    private static final int MAX_BURST_FRAMES = 30;
    private final AtomicInteger burstSaved = new AtomicInteger();
    private final AtomicInteger burstFailed = new AtomicInteger();
    private int burstTotal;
    private boolean burstRendering;
    private RenderedShot liveShot;
    private long liveShotStartedNanos;
    private BurstSession burst;
    private ExecutorService burstExecutor;

    private static final class BurstFrame {
        final RenderedShot template;
        final double halfTan;
        final LocalDateTime stamp;
        final CompletableFuture<Z8Depth> depth;
        TimedFrame frame;
        BurstFrame(RenderedShot template, double halfTan, LocalDateTime stamp, TimedFrame frame,
                   CompletableFuture<Z8Depth> depth) {
            this.template = template;
            this.halfTan = halfTan;
            this.stamp = stamp;
            this.frame = frame;
            this.depth = depth;
        }
        void release() { frame = null; }
    }

    private static final class BurstSession {
        final RenderedShot request;
        final List<BurstFrame> frames = new ArrayList<>();
        CompletableFuture<Z8Depth> depth;
        long nextSampleTime;
        boolean active = true;
        BurstSession(RenderedShot request) { this.request = request; }
    }
    private final Z8Settings z8 = new Z8Settings();
    private final List<Path> photos = new ArrayList<>();
    private boolean pendingZ8;
    private boolean pendingSettings;
    private int lastHeld = -1;
    private CameraKeys keys;
    private CameraPreferences preferences;
    private LensMotion look;

    @Override
    public void onInitializeClient() {
        instance = this;
        AssemblyScreen.register();
        keys = new CameraKeys();
        preferences = new CameraPreferences(net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir()
                .resolve("physical-camera.properties"));
        look = new LensMotion(preferences);
        z8.setIsoExtension(preferences.extendedIso);
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) ->
                dispatcher.register(literal("photo")
                        .then(literal("z8").executes(context -> {
                            int focal = heldCamera(context.getSource().getClient());
                            if (focal < 0) {
                                context.getSource().sendError(Component.translatable("screen.bettercaustica_photo.capture.hold"));
                                return 0;
                            }
                            pendingZ8 = true;
                            return 1;
                        }))
                        .then(literal("raw").executes(context -> queueRaw(context.getSource())))
                        .then(literal("settings").executes(context -> {
                            pendingSettings = true;
                            return 1;
                        }))
                        .then(literal("assembly").executes(context ->
                                openAssembly(context.getSource().getClient()) ? 1 : 0))
                        .then(preset("standard", Optics.Lens.singlet(44, 0)))
                        .then(preset("wide", Optics.Lens.singlet(28, 0)))
                        .then(preset("scatter", Optics.Lens.singlet(44, 0.0025)))));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (!(level instanceof ClientLevel) || player != Minecraft.getInstance().player) {
                return InteractionResult.PASS;
            }
            return useZ8(player.getItemInHand(hand));
        });
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(level instanceof ClientLevel) || player != Minecraft.getInstance().player) {
                return InteractionResult.PASS;
            }
            return useZ8(player.getItemInHand(hand));
        });
    }

    private InteractionResult useZ8(ItemStack item) {
        int focal = focalOf(item);
        if (focal < 0) {
            return InteractionResult.PASS;
        }
        pendingZ8 = true;
        return InteractionResult.FAIL;
    }

    public static int focalOf(ItemStack item) {
        if (CameraEquipment.isBody(item)) {
            var lens = CameraEquipment.lensType(CameraEquipment.fittedLens(item));
            return lens == null ? 0 : lens.wide;
        }
        return CameraEquipment.legacyFocal(item);
    }

    static int heldCamera(Minecraft client) {
        return focalOf(heldCameraStack(client));
    }

    private static ItemStack heldCameraStack(Minecraft client) {
        if (client.player == null) return ItemStack.EMPTY;
        var main = client.player.getMainHandItem();
        return focalOf(main) >= 0 ? main : client.player.getOffhandItem();
    }

    /** Optical-axis roll for the viewfinder's handheld lens tilt, in degrees. */
    public static float cameraRollDegrees() {
        return instance == null || instance.look == null ? 0.0f : instance.look.rollDegrees(Minecraft.getInstance());
    }

    public static boolean showZ8Monitor() {
        return Minecraft.getInstance().gui.screen() instanceof Z8Screen view && view.monitor();
    }

    public static SensorFormat viewfinderSensor() {
        return instance == null ? SensorFormat.Z8_FX : instance.z8.photoSize.sensor();
    }

    public static boolean hasZ8View() {
        return Minecraft.getInstance().gui.screen() instanceof Z8Screen;
    }

    public static boolean drawingDeferredHands() { return drawingDeferredHands; }

    public static boolean deferIrisCameraHands() {
        var client = Minecraft.getInstance();
        return client.player != null && client.options.getCameraType().isFirstPerson()
                && (isCameraEquipment(client.player.getMainHandItem()) || isCameraEquipment(client.player.getOffhandItem()))
                && IrisCompatibility.packState() == IrisCompatibility.PackState.ACTIVE;
    }

    public static boolean isCameraEquipment(ItemStack stack) {
        return !stack.isEmpty() && (focalOf(stack) >= 0
                || BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace().equals("bettercaustica_photo"));
    }

    public static void drawDeferredHands(Runnable draw) {
        drawingDeferredHands = true;
        try {
            draw.run();
        } finally {
            drawingDeferredHands = false;
        }
    }

    public static double pendingFullPhotoHalfTan() {
        return instance == null ? 0 : instance.fullPhotoHalfTan();
    }

    public static Z8PhotoSize pendingNativePhotoSize() {
        if (instance == null || instance.waitingFrame == null) return Z8PhotoSize.FULL;
        var shot = instance.waitingFrame;
        return shot.size().renderSize(shot.irisPhoto());
    }

    public static boolean pendingIrisPhoto() {
        return instance != null && instance.waitingFrame != null && instance.waitingFrame.irisPhoto();
    }

    public static boolean accumulatingIrisHistory() {
        return pendingIrisPhoto() && instance.shutterWindow.historyFrames > 0;
    }

    public static double liveProjectionHalfTan(double aspect) {
        // The rear LCD reads the main scene at its original FOV. Alternating camera
        // projections in that renderer contaminates shader packs' temporal history.
        if (showZ8Monitor()) return 0;
        if (instance != null && instance.tracedShot != null && instance.tracedShot.optics() != null) {
            // A traced photograph is the frame itself: the projection is the gate, with no viewport to widen
            // it, because the sensor reads the frame's own edges rather than a crop of a live view.
            var shot = instance.tracedShot;
            return shot.size().halfTan(shot.optics().projectionFocal());
        }
        if (instance != null && instance.waitingFrame != null && !instance.waitingFrame.rawOnly()) {
            var shot = instance.waitingFrame;
            return shot.openMount() ? 0 : shot.size().viewportHalfTan(shot.optics().projectionFocal(),aspect);
        }
        if (instance != null && instance.busy()) return 0;
        return Minecraft.getInstance().gui.screen() instanceof Z8Screen view ? view.projectionHalfTan(aspect) : 0;
    }

    private static final ThreadLocal<Boolean> CLEAN_WORLD_PASS = new ThreadLocal<>();

    public static boolean needsCleanWorldFrame() {
        return hasZ8View() || instance != null && (instance.waitingFrame != null || instance.tracedShot != null);
    }

    public static boolean capturingWorldFrame() { return Boolean.TRUE.equals(CLEAN_WORLD_PASS.get()); }

    public static void renderCleanWorldFrame(Runnable render) {
        if (capturingWorldFrame()) {
            render.run();
            return;
        }
        enterCleanWorldFrame();
        try {
            render.run();
        } finally {
            exitCleanWorldFrame();
        }
    }

    /** Marks the frame being rendered as the photograph's own, so overlays authored for the screen stay out. */
    public static void enterCleanWorldFrame() {
        CLEAN_WORLD_PASS.set(Boolean.TRUE);
    }

    public static void exitCleanWorldFrame() {
        CLEAN_WORLD_PASS.remove();
    }

    public static void fallbackToViewport(Throwable error) {
        if (instance != null) {
            instance.useViewport(Minecraft.getInstance(),error);
        }
    }

    public static void onRenderedFrame(RenderTarget target, float farMetres, double worldHalfTan, boolean nativePhoto) {
        var client = Minecraft.getInstance();
        if (client.level == null || !client.gameRenderer.mainCamera().isInitialized()) return;
        float fov = client.gameRenderer.mainCamera().getFov();
        double halfTan = worldHalfTan > 0 ? worldHalfTan : Math.tan(Math.toRadians(Math.clamp(fov,10,170)/2));
        if (client.gui.screen() instanceof Z8Screen view) {
            view.worldRendered(target,halfTan,farMetres,nativePhoto);
        } else if (instance != null && instance.waitingFrame != null) {
            instance.recordFrame(client,target,halfTan,farMetres,nativePhoto);
        }
    }

    public static float z8Lift() {
        return Minecraft.getInstance().gui.screen() instanceof Z8Screen view ? view.lift() : 0;
    }

    public static double zoomFraction(int defaultFocal) {
        if (Minecraft.getInstance().gui.screen() instanceof Z8Screen view) {
            return view.zoomFraction();
        }
        if (instance != null && instance.lastHeld == defaultFocal) {
            return instance.z8.lens.fraction(instance.z8.focal);
        }
        return ZoomLens.fromMountedFocal(defaultFocal).fraction(defaultFocal);
    }

    List<Path> photos() { return photos; }
    static CameraClient instance() { return instance; }
    boolean busy() { return shot != null || exporting || waitingFrame != null || tracedShot != null || motionPhotoPendingShot != null || renderedRows != null || burstRendering || liveShot != null; }
    /** Whether an exposure is still collecting frames: the world is held still for exactly this window. */
    boolean capturing() { return waitingFrame != null || tracedShot != null; }
    /**
     * Whether the camera pose (look direction and lens-shake roll) must stay fixed for the shot. This
     * starts with the motion-blur reference frame so that frame and the accumulated mean share one pose,
     * while {@link #capturing()} waits until the actual exposure so the reference frame stays animated.
     */
    boolean holdingPose() { return capturing() || motionPhotoPendingShot != null; }
    String progress() {
        if (motionPhotoPendingShot != null) {
            return I18n.get("screen.bettercaustica_photo.capture.motion_ref");
        }
        if (liveShot != null) {
            return I18n.get("screen.bettercaustica_photo.capture.live_frame");
        }
        if (burstRendering) {
            return I18n.get("screen.bettercaustica_photo.capture.burst_rendering",
                    burstSaved.get()+burstFailed.get(), burstTotal);
        }
        if (tracedShot != null) {
            return I18n.get("screen.bettercaustica_photo.capture.tracing",
                    TracedCamera.samples(), Math.max(1,TracedCamera.target()));
        }
        if (waitingFrame != null) {
            if (accumulatingIrisHistory()) {
                int total = shutterWindow.historyFrames;
                return I18n.get("screen.bettercaustica_photo.capture.accumulating", total-shutterWindow.historyRemaining, total);
            }
            double remaining = Math.max(0,shutterWindow.duration-(System.nanoTime()-shutterWindow.opened))*1e-9;
            return I18n.get("screen.bettercaustica_photo.capture.remaining", String.format(java.util.Locale.ROOT,"%.2f",remaining));
        }
        if (renderedRows != null && renderedRows.get() < photoRows) {
            return I18n.get("screen.bettercaustica_photo.capture.rendering", (100*renderedRows.get()/photoRows)+"%");
        }
        return I18n.get("screen.bettercaustica_photo.capture.saving");
    }
    CameraKeys keys() { return keys; }
    CameraPreferences preferences() { return preferences; }
    /** RAW suffix chosen in settings; the container written by RawDng stays DNG either way. */
    String rawExtension() { return preferences.rawNefExtension ? "NEF" : "dng"; }
    LensMotion look() { return look; }
    void setIsoExtension(boolean enabled) throws IOException {
        preferences.extendedIso = enabled;
        z8.setIsoExtension(enabled);
        preferences.save();
    }

    static Z8Settings assemblySettings() { return instance.z8; }

    boolean openAssembly(Minecraft client) {
        if (client.player == null) return false;
        if (!CameraEquipment.canAssemble(client.player.getMainHandItem())
                && !CameraEquipment.canAssemble(client.player.getOffhandItem())) {
            client.player.sendSystemMessage(Component.translatable("screen.bettercaustica_photo.assembly.hold"));
            return false;
        }
        if (!ClientPlayNetworking.canSend(CameraEquipment.OpenAssembly.TYPE)) {
            client.player.sendSystemMessage(Component.translatable("screen.bettercaustica_photo.assembly.server"));
            return false;
        }
        ClientPlayNetworking.send(CameraEquipment.OpenAssembly.INSTANCE);
        return true;
    }

    boolean shootZ8(Minecraft client, Z8Settings settings, Z8Settings.Exposure exposure) {
        if (burst != null || busy() || client.level == null || !client.gameRenderer.mainCamera().isInitialized()) {
            return false;
        }
        boolean openMount = heldCamera(client) == 0;
        var optics = openMount ? null : settings.lensExposure(exposure.aperture());
        if (optics != null && TracedCamera.available()) {
            LOGGER.info("Camera capture settings: accumulation={} (stored {}), oidnDenoise={} (stored {}), "
                            + "adaptive={}, dlss={}, motionBlur={}",
                    preferences.effectiveAccumulation(),preferences.accumulation,
                    preferences.effectiveOidnDenoise(),preferences.oidnDenoise,
                    preferences.adaptiveAccumulation,TracedCamera.dlssActive(),TracedCamera.motionBlurActive());
        }
        // A fitted lens on a running renderer is traced: the lens belongs in the trace, and the frame that
        // comes back already holds its defocus. Everything else — an open mount, a renderer that is off,
        // a long exposure the game cannot hold still for — falls through to the framebuffer paths.
        // Accumulation and motion blur coexist. With accumulation on (default), take the traced
        // multi-sample still run even when renderer motion blur is on: the camera pose is held still,
        // the renderer captures a live reference frame's object velocity field, and the clean N-sample
        // mean is blurred only along object motion (camera travel must not smear a held exposure). With
        // "Disable accumulation" on, an explicit single live motion-blurred frame is used instead.
        if (optics != null && TracedCamera.available()) {
            if (preferences.effectiveAccumulation()) {
                if (TracedCamera.motionBlurActive()) {
                    boolean started = shootTraced(client,settings,exposure,optics,true);
                    if (started) playShutter();
                    return started;
                }
                if (exposure.seconds() <= 1.0/30) {
                    boolean started = shootTraced(client,settings,exposure,optics,false);
                    if (started) playShutter();
                    return started;
                }
            } else {
                if (TracedCamera.motionBlurActive()) {
                    var size = settings.photoSize;
                    TracedCamera.fit(optics);
                    var now = LocalDateTime.now();
                    var request = new RenderedShot(client.level,optics,size.sensor(),0,false,
                            exposure.seconds(),exposure.iso(),size,1,preferences.workers(),
                            false,settings.photoFormat,now,CameraExif.capture(settings,optics,size,exposure.seconds(),exposure.iso(),now));
                    if (TracedCamera.requestLiveFrame(exposure.seconds(),
                            (rgb,w,h,samples) -> liveFrameArrived(client,request,rgb,w,h))) {
                        liveShot = request;
                        liveShotStartedNanos = System.nanoTime();
                        playShutter();
                        return true;
                    }
                } else if (exposure.seconds() <= 1.0/30) {
                    boolean started = shootTraced(client,settings,exposure,optics,false);
                    if (started) playShutter();
                    return started;
                }
            }
        }
        var mode = openMount ? CameraPreferences.RenderMode.VIEWPORT
                : captureMode(client,exposure.seconds(),settings.photoSize);
        double nativeHalfTan = mode == CameraPreferences.RenderMode.VIEWPORT ? 0
                : settings.photoSize.halfTan(optics.projectionFocal());
        boolean irisPhoto = mode == CameraPreferences.RenderMode.IRIS;
        if (mode == CameraPreferences.RenderMode.NATIVE && settings.photoSize == Z8PhotoSize.MF_FULL) {
            message(client,Component.translatable("screen.bettercaustica_photo.capture.render_size", Z8PhotoSize.MF_UHD.label, settings.photoSize.label));
        }
        var now = LocalDateTime.now();
        waitingFrame = new RenderedShot(client.level,optics,settings.photoSize.sensor(),nativeHalfTan,irisPhoto,exposure.seconds(),exposure.iso(),
                settings.photoSize,preferences.samples(),preferences.workers(),openMount,settings.photoFormat,now,
                CameraExif.capture(settings,optics,settings.photoSize,exposure.seconds(),exposure.iso(),now));
        shutterWindow = new ExposureWindow(waitingFrame,preferences.irisHistory);
        playShutter();
        return true;
    }

    /** The mechanical shutter the camera body makes when the exposure begins. */
    private static void playShutter() {
        if (CameraEquipment.SHUTTER == null) {
            return;
        }
        // forUI(event, pitch) fixes volume at 0.25; the shutter needs the explicit pitch and volume.
        Minecraft.getInstance().getSoundManager()
                .play(SimpleSoundInstance.forUI(CameraEquipment.SHUTTER,1.0f,1.0f));
    }

    /**
     * Starts a traced exposure. The frame the renderer hands back is the display's own size, so the photo is
     * as large as the render is: a trace at a photographic gate would need the window resized to it, which is
     * a change to how the player's desktop is driven and not something a shutter press may do.
     */
    private boolean shootTraced(Minecraft client, Z8Settings settings, Z8Settings.Exposure exposure,
                                Z24120Optics.Exposure optics) {
        return shootTraced(client,settings,exposure,optics,false);
    }

    private boolean shootTraced(Minecraft client, Z8Settings settings, Z8Settings.Exposure exposure,
                                Z24120Optics.Exposure optics, boolean withMotionBlur) {
        int width = TracedCamera.width(), height = TracedCamera.height();
        if (width <= 0 || height <= 0) {
            return false;
        }
        var size = settings.photoSize;
        TracedCamera.fit(optics);
        int samples = preferences.effectiveAccumulation() ? preferences.samples() : 1;
        var now = LocalDateTime.now();
        var request = new RenderedShot(client.level,optics,size.sensor(),0,false,
                exposure.seconds(),exposure.iso(),size,samples,preferences.workers(),
                false,settings.photoFormat,now,CameraExif.capture(settings,optics,size,exposure.seconds(),exposure.iso(),now));
        if (withMotionBlur) {
            // Arm the renderer's reference-frame capture; do not set tracedShot (and do not pause the
            // world) until that live velocity frame has been rendered and the still run has started.
            if (!TracedCamera.requestWithMotionBlur(samples,exposure.seconds(),
                    (rgb,w,h,taken) -> tracedFrame(client,request,rgb,w,h,taken))) {
                TracedCamera.release();
                message(client,Component.translatable("screen.bettercaustica_photo.capture.traced_busy"));
                return false;
            }
            motionPhotoPendingShot = request;
            motionPhotoPendingSince = System.nanoTime();
            return true;
        }
        if (!TracedCamera.request(samples,(rgb,w,h,taken) -> tracedFrame(client,request,rgb,w,h,taken))) {
            TracedCamera.release();
            message(client,Component.translatable("screen.bettercaustica_photo.capture.traced_busy"));
            return false;
        }
        tracedShot = request;
        message(client,Component.translatable("screen.bettercaustica_photo.capture.tracing_started",
                width,height,request.samples()));
        return true;
    }

    /** The renderer's frame arrived on the render thread: hand its light to the sensor and keep the lens. */
    private void tracedFrame(Minecraft client, RenderedShot request, float[] rgb, int width, int height, int samples) {
        if (tracedShot != request) {
            return;
        }
        tracedShot = null;
        // The renderer hands over the finished display frame sRGB-decoded to linear light, the same
        // scene the viewfinder preview and the gathered camera paths sample. Meter its ambient scale
        // the way the preview does, so the sensor's shutter and ISO read the same exposure the screen
        // showed; no whiteNits/matrix conversion is involved.
        var camera = client.gameRenderer.mainCamera();
        double halfTan = Math.tan(Math.toRadians(Math.clamp(camera.getFov(),10,170)/2));
        var scene = SceneRadiometry.measurePreview(client.level,camera,halfTan,width/(double)height);
        var frame = new Z8Frame(width,height,null,0,null,false,scene,rgb);
        writeTraced(client,request,frame);
    }

    private CameraPreferences.RenderMode captureMode(Minecraft client, double seconds, Z8PhotoSize size) {
        var mode = preferences.renderMode;
        if (mode == CameraPreferences.RenderMode.VIEWPORT) return mode;
        if (seconds > 1.0/30) {
            if (mode == CameraPreferences.RenderMode.IRIS) message(client,Component.translatable("screen.bettercaustica_photo.capture.long_exposure"));
            return CameraPreferences.RenderMode.VIEWPORT;
        }
        var iris = IrisCompatibility.packState();
        if (iris == IrisCompatibility.PackState.INACTIVE) return CameraPreferences.RenderMode.NATIVE;
        if (mode != CameraPreferences.RenderMode.IRIS) return CameraPreferences.RenderMode.VIEWPORT;
        if (iris == IrisCompatibility.PackState.UNKNOWN) {
            message(client,Component.translatable("screen.bettercaustica_photo.capture.iris_fallback"));
            return CameraPreferences.RenderMode.VIEWPORT;
        }
        if (size != size.renderSize(true)) {
            message(client,Component.translatable("screen.bettercaustica_photo.capture.render_size", size.renderSize(true).label, size.label));
        }
        return mode;
    }

    private void cancelLiveShot() {
        liveShot = null;
        TracedCamera.cancelLiveFrame();
    }

    /** The renderer hands over its finished displayImage (motion blur included) once the GPU copy lands. */
    private void liveFrameArrived(Minecraft client, RenderedShot request, float[] rgb, int width, int height) {
        if (liveShot != request) {
            return;
        }
        liveShot = null;
        var camera = client.gameRenderer.mainCamera();
        double halfTan = Math.tan(Math.toRadians(Math.clamp(camera.getFov(),10,170)/2));
        var scene = SceneRadiometry.measurePreview(client.level,camera,halfTan,width/(double)height);
        var frame = new Z8Frame(width,height,null,0,null,false,scene,rgb);
        writeTraced(client,request,frame);
    }
    void cancelPendingFrame() {
        if (motionPhotoPendingShot != null) {
            motionPhotoPendingShot = null;
            TracedCamera.cancel();
            TracedCamera.release();
        }
        cancelLiveShot();
        if (waitingFrame != null && !waitingFrame.rawOnly()) {
            clearShutter();
        }
        if (tracedShot != null) {
            tracedShot = null;
            TracedCamera.cancel();
            TracedCamera.release();
        }
    }

    private void clearShutter() {
        waitingFrame = null;
        shutterWindow = null;
    }

    private int queueRaw(FabricClientCommandSource source) {
        var client = source.getClient();
        var view = client.gameRenderer.mainCamera();
        if (busy() || client.level == null || !view.isInitialized()) {
            source.sendError(Component.translatable("screen.bettercaustica_photo.capture.raw_not_ready"));
            return 0;
        }
        var size = Z8PhotoSize.FULL;
        var target = client.gameRenderer.mainRenderTarget();
        double aspect = target.width/(double)target.height;
        double halfTan = Math.tan(Math.toRadians(Math.clamp(view.getFov(),10,170)/2))
                * Math.min(1,aspect/size.aspect());
        var mode = captureMode(client,1.0/60,size);
        var now = LocalDateTime.now();
        waitingFrame = new RenderedShot(client.level,null,SensorFormat.FULL_FRAME_45MP,
                mode == CameraPreferences.RenderMode.VIEWPORT ? 0 : halfTan,
                mode == CameraPreferences.RenderMode.IRIS,1.0/60,
                RecordingMedia.BASE_ISO,size,preferences.samples(),preferences.workers(),false,PhotoFormat.RAW,now,
                CameraExif.capture(z8,null,size,1.0/60,RecordingMedia.BASE_ISO,now));
        shutterWindow = new ExposureWindow(waitingFrame,preferences.irisHistory);
        source.sendFeedback(Component.translatable("screen.bettercaustica_photo.capture.raw_start"));
        return 1;
    }

    private double fullPhotoHalfTan() {
        return waitingFrame != null && waitingFrame.level() == Minecraft.getInstance().level
                ? waitingFrame.nativeHalfTan() : 0;
    }

    private void useViewport(Minecraft client, Throwable error) {
        if (waitingFrame == null || waitingFrame.nativeHalfTan() <= 0) return;
        waitingFrame = waitingFrame.usingViewport();
        shutterWindow = new ExposureWindow(waitingFrame,preferences.irisHistory);
        LOGGER.warn("Native photo target unavailable. Using the viewport for this exposure.",error);
        message(client,Component.translatable("screen.bettercaustica_photo.capture.buffer_fallback"));
    }

    void recordFrame(Minecraft client, RenderTarget target, double halfTan, float farMetres, boolean nativePhoto) {
        if (burst != null) {
            recordBurst(client,target,halfTan,farMetres,nativePhoto);
        }
        RenderedShot request = waitingFrame;
        ExposureWindow window = shutterWindow;
        if (request == null || request.level() != client.level || nativePhoto != (request.nativeHalfTan() > 0)) {
            return;
        }
        long now = System.nanoTime();
        window.lastRender = now;
        if (nativePhoto && window.historyRemaining > 0) {
            window.historyRemaining--;
            return;
        }
        try {
            if (window.readyToSample(now,target.width,target.height)) {
                if (window.frames.isEmpty()) {
                    window.width = target.width;
                    window.height = target.height;
                    window.halfTan = halfTan;
                    window.depth = request.rawOnly() || request.openMount() ? CompletableFuture.completedFuture(null)
                            : Z8Depth.capture(target,farMetres).exceptionally(error -> {
                        LOGGER.warn("Could not read the game depth buffer. Using the focus plane for this exposure.",error);
                        return null;
                    });
                }
                var colour = new CompletableFuture<ColourFrame>();
                var scene = SceneRadiometry.measure(client.level,client.gameRenderer.mainCamera(),halfTan,
                        target.width/(double)target.height);
                window.frames.add(new TimedFrame(now,colour,scene));
                Screenshot.takeScreenshot(target,image -> {
                    try (image) {
                        colour.complete(new ColourFrame(image.getWidth(),image.getHeight(),image.getPixels()));
                    } catch (RuntimeException error) {
                        colour.completeExceptionally(error);
                    }
                });
            }
            if (!preferences.effectiveAccumulation() || nativePhoto || window.duration <= 33_333_333L
                    || now-window.opened >= window.duration) {
                sealExposure(client,request,window);
            }
        } catch (RuntimeException error) {
            clearShutter();
            finishRendered(client,null,error);
        }
    }

    private void sealExposure(Minecraft client, RenderedShot request, ExposureWindow window) {
        clearShutter();
        var rows = new AtomicInteger();
        photoRows = request.size().height;
        renderedRows = rows;
        LOGGER.info("Camera shutter: {} s, {} frame(s), last sample at {} ms",request.seconds(),window.frames.size(),
                (window.frames.getLast().time()-window.opened)/1_000_000);
        LOGGER.info("Camera render mode: {}",request.irisPhoto() ? "Iris" : request.nativeHalfTan()>0 ? "native" : "viewport");
        if (request.irisPhoto()) {
            LOGGER.info("Iris capture history: {} frames (profile {}, setting {})",
                    window.historyFrames,window.profile.name(),window.historySelection);
        }
        var pending = window.frames.stream().map(TimedFrame::colour).toArray(CompletableFuture<?>[]::new);
        CompletableFuture.allOf(pending).thenCombine(window.depth,(ignored,z) -> z)
                .whenComplete((z,error) -> {
                    if (error == null) {
                        writeRendered(client,request,() -> exposedFrame(window,z,request.nativeHalfTan()>0),rows);
                    } else {
                        client.execute(() -> finishRendered(client,null,error));
                    }
                });
    }

    private static Z8Frame exposedFrame(ExposureWindow window, Z8Depth depth, boolean nativePhoto) {
        int[][] frames = new int[window.frames.size()][];
        for (int i = 0; i < frames.length; i++) {
            var colour = window.frames.get(i).colour().join();
            if (colour.width() != window.width || colour.height() != window.height) {
                throw new IllegalStateException("Unexpected photo source size");
            }
            frames[i] = colour.pixels();
        }
        SceneRadiometry[] scenes = window.frames.stream().map(TimedFrame::scene).toArray(SceneRadiometry[]::new);
        float[] integrated = frames.length == 1 ? null
                : Z8Frame.integrateFrames(window.width,window.height,frames,window.weights(),scenes);
        return new Z8Frame(window.width,window.height,frames[0],window.halfTan,depth,nativePhoto,scenes[0],integrated);
    }

    private void writeRendered(Minecraft client, RenderedShot request, Supplier<Z8Frame> snapshot, AtomicInteger rows) {
        var workers = workers(request.workers());
        long seed = ThreadLocalRandom.current().nextLong();
        long started = System.nanoTime();
        var render = CompletableFuture.supplyAsync(() -> {
            var frame = snapshot.get();
            LOGGER.info("Camera source {}×{}, photo {}×{}{}",frame.width(),frame.height(),
                    request.size().width,request.size().height,
                    request.rawOnly() ? " RAW" : request.openMount() ? " (open mount)" : " at "+request.optics().focalLength()+" mm");
            return Z8ImageProcessor.expose(frame,request.optics(),request.size(),request.sensor(),
                    request.seconds(),request.iso(),seed,rows,request.samples(),request.openMount());
        },workers);
        saveProcessed(client,request,workers,render,started);
    }

    /**
     * Charges the sensor from a traced frame. The lens is already in the light, so the exposure only has to
     * read it at the photo's own grid (see {@link Z8ImageProcessor#exposeLinear}).
     */
    private void writeTraced(Minecraft client, RenderedShot request, Z8Frame frame) {
        var workers = workers(request.workers());
        long seed = ThreadLocalRandom.current().nextLong();
        long started = System.nanoTime();
        var rows = new AtomicInteger();
        photoRows = request.size().height;
        renderedRows = rows;
        LOGGER.info("Camera traced source {}×{}, sensor {}×{} at {} mm f/{}",frame.width(),frame.height(),
                request.size().width,request.size().height,request.optics().focalLength(),request.optics().fNumber());
        // The display frame is linear light on the same scale as the gathered path's samples: the
        // sensor expects it times the lens's throughput and the scene's ambient scale, plus the lens's
        // field illumination. Center transmission is already in throughput(); the field profile applies
        // the same corner falloff the viewfinder preview does.
        double fluxPerRadiance = RecordingMedia.Z8_DAYLIGHT_WHITE_FLUX*request.optics().throughput()
                *frame.radiometry().scale();
        var field = request.optics().lens.field(request.optics().indicatedFocal(),request.optics().fNumber());
        boolean denoise = preferences.effectiveOidnDenoise();
        var render = CompletableFuture.supplyAsync(() -> {
            Z8Frame source = frame;
            if (denoise) {
                long denoiseStart = System.nanoTime();
                float[] filtered = OidnDenoiser.denoise(frame.integrated(),frame.width(),frame.height());
                if (filtered != null) {
                    source = new Z8Frame(frame.width(),frame.height(),frame.pixels(),frame.halfTan(),frame.depth(),
                            frame.nativePhoto(),frame.radiometry(),filtered);
                    LOGGER.info("Camera OIDN denoise: {}x{} in {} ms",frame.width(),frame.height(),
                            (System.nanoTime()-denoiseStart)/1_000_000);
                }
            }
            return Z8ImageProcessor.exposeLinear(source,request.size(),request.sensor(),request.seconds(),
                    request.iso(),seed,rows,fluxPerRadiance,field);
        },workers);
        saveProcessed(client,request,workers,render,started);
    }

    /** Writes the mosaic and the demosaiced picture once the sensor has been charged. */
    private void saveProcessed(Minecraft client, RenderedShot request, ForkJoinPool workers,
                               CompletableFuture<Z8ImageProcessor> render, long started) {
        render.thenCompose(image -> {
            if (!request.rawOnly() && !request.openMount()) {
                LOGGER.info("Camera CPU render: {} samples, {} workers, {} ms",request.samples(),
                        request.workers(),(System.nanoTime()-started)/1_000_000);
            }
            Path stem;
            try {
                stem = photoStem(client,request.time());
            } catch (IOException error) {
                return CompletableFuture.<Path>failedFuture(error);
            }
            String rawExt = rawExtension();
            var raw = request.format().raw ? writeAsync(workers,() -> RawDng.write(photoFile(stem,rawExt),
                    request.size().width,request.size().height,image.mosaic(),request.sensor(),request.exif())) : CompletableFuture.completedFuture(null);
            var png = request.format().png ? writeAsync(workers,() -> Capture.writeImage(image.cmos(),photoFile(stem,"png"),request.exif()))
                    : CompletableFuture.completedFuture(null);
            return CompletableFuture.allOf(raw,png).thenApply(ignored -> stem);
        }).whenComplete((directory,error) -> {
            workers.shutdown();
            if (error == null && !request.rawOnly() && !request.openMount()) {
                LOGGER.info("Camera CPU: {} samples, {} workers, {} ms including file export",
                        request.samples(),request.workers(),(System.nanoTime()-started)/1_000_000);
            }
            client.execute(() -> {
                if (request.rawOnly() && error == null) {
                    renderedRows = null;
                    message(client,Component.translatable("screen.bettercaustica_photo.capture.raw_saved", photoFile(directory,rawExtension()).toAbsolutePath()));
                } else {
                    finishRendered(client,directory,error);
                }
            });
        });
    }



    /**
     * The exposure's own thread pool. Its threads are daemons: a photograph still developing when the player
     * quits must not keep the process alive, and a non-daemon pool that a long exposure outlives is exactly
     * how the client ends up hanging in its shutdown watchdog.
     */
    private static ForkJoinPool workers(int threads) {
        return new ForkJoinPool(Math.max(1,threads),pool -> {
            var thread = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
            thread.setDaemon(true);
            return thread;
        },null,false);
    }

    @FunctionalInterface
    private interface ImageWriter { void write() throws IOException; }

    private static CompletableFuture<Void> writeAsync(ForkJoinPool pool, ImageWriter writer) {
        return CompletableFuture.runAsync(() -> {
            try {
                writer.write();
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        },pool);
    }

    private void finishRendered(Minecraft client, Path directory, Throwable error) {
        renderedRows = null;
        finishWriting(client,directory,error);
    }

    private LiteralArgumentBuilder<FabricClientCommandSource> preset(String name, Optics.Lens lens) {
        var shutter = argument("shutterSeconds",DoubleArgumentType.doubleArg(0.0001,2))
                .executes(context -> start(context,lens,RecordingMedia.BASE_ISO));
        shutter.then(argument("iso",IntegerArgumentType.integer(RecordingMedia.BASE_ISO,RecordingMedia.MAX_ISO))
                .executes(context -> start(context,lens,IntegerArgumentType.getInteger(context,"iso"))));
        return literal(name)
                .executes(context -> start(context.getSource(),lens,2,2.8,1.0/60,RecordingMedia.BASE_ISO))
                .then(argument("focusMeters",DoubleArgumentType.doubleArg(0.12,128))
                        .then(argument("fNumber",DoubleArgumentType.doubleArg(1.8,22)).then(shutter)));
    }

    private int start(CommandContext<FabricClientCommandSource> context, Optics.Lens lens, int cmosIso) {
        return start(context.getSource(),lens,DoubleArgumentType.getDouble(context,"focusMeters"),
                DoubleArgumentType.getDouble(context,"fNumber"),
                DoubleArgumentType.getDouble(context,"shutterSeconds"),cmosIso);
    }

    private int start(FabricClientCommandSource source, Optics.Lens lens, double focusMeters,
                      double fNumber, double seconds, int cmosIso) {
        String error = begin(source.getClient(),lens,focusMeters,fNumber,seconds,cmosIso);
        if (error != null) {
            source.sendError(Component.translatable(error));
            return 0;
        }
        source.sendFeedback(Component.translatable("screen.bettercaustica_photo.capture.start", cmosIso));
        return 1;
    }

    private String begin(Minecraft client, Optics.Lens lens, double focusMeters,
                         double fNumber, double seconds, int cmosIso) {
        if (busy()) {
            return "screen.bettercaustica_photo.capture.busy";
        }
        var view = client.gameRenderer.mainCamera();
        if (client.level == null || !view.isInitialized()) {
            return "screen.bettercaustica_photo.capture.no_world";
        }
        Optics.Camera optics = lens.focus(focusMeters * 1000, fNumber);
        var scene = new WorldScene(client.level, view);
        long seed = ThreadLocalRandom.current().nextLong();
        var capture = new Capture(optics,scene,96,64,12,seconds,seed);
        shot = new Shot(capture,client.level,cmosIso,LocalDateTime.now());
        return null;
    }

    boolean burstActive() { return burst != null && burst.active; }
    boolean burstRendering() { return burstRendering; }
    int burstCount() { return burst == null ? 0 : burst.frames.size(); }

    boolean startBurst(Minecraft client, Z8Settings settings, Z8Settings.Exposure exposure) {
        if (burst != null || busy() || client.level == null || !client.gameRenderer.mainCamera().isInitialized()) {
            return false;
        }
        boolean openMount = heldCamera(client) == 0;
        var optics = openMount ? null : settings.lensExposure(exposure.aperture());
        var now = LocalDateTime.now();
        var request = new RenderedShot(client.level,optics,settings.photoSize.sensor(),0,false,
                exposure.seconds(),exposure.iso(),settings.photoSize,preferences.samples(),preferences.workers(),
                openMount,settings.photoFormat,now,CameraExif.capture(settings,optics,settings.photoSize,exposure.seconds(),exposure.iso(),now));
        var session = new BurstSession(request);
        session.nextSampleTime = 0L;
        burst = session;
        return true;
    }

    /**
     * Ends an active burst. Returns true only when at least two frames were captured and queued for
     * group rendering; a shorter press returns false after releasing its samples so the caller can
     * take a normal accumulated single shot instead.
     */
    boolean endBurst(Minecraft client) {
        BurstSession session = burst;
        if (session == null || !session.active) {
            return false;
        }
        session.active = false;
        burst = null;
        if (session.frames.size() < 2) {
            for (BurstFrame item : session.frames) {
                item.release();
            }
            session.frames.clear();
            return false;
        }
        developBurst(client,burstGroupDir(client,session.request),session.request,new ArrayList<>(session.frames));
        return true;
    }

    private void recordBurst(Minecraft client, RenderTarget target, double halfTan, float farMetres, boolean nativePhoto) {
        BurstSession session = burst;
        if (session == null || nativePhoto || session.request.level() != client.level) {
            return;
        }
        if (!session.active) {
            return;
        }
        long now = System.nanoTime();
        if (now < session.nextSampleTime) {
            return;
        }
        if (session.frames.size() >= MAX_BURST_FRAMES) {
            endBurst(client);
            return;
        }
        session.nextSampleTime = now+BURST_INTERVAL_NANOS;
        captureBurstFrame(client,target,halfTan,farMetres,session);
    }

    private void captureBurstFrame(Minecraft client, RenderTarget target, double halfTan, float farMetres,
                                   BurstSession session) {
        var request = session.request;
        if (session.depth == null) {
            session.depth = request.openMount() || request.optics() == null
                    ? CompletableFuture.completedFuture(null)
                    : Z8Depth.capture(target,farMetres).exceptionally(error -> {
                        LOGGER.warn("Could not read depth for burst frame; using focus plane.",error);
                        return null;
                    });
        }
        var scene = SceneRadiometry.measure(client.level,client.gameRenderer.mainCamera(),halfTan,
                target.width/(double)target.height);
        var colour = new CompletableFuture<ColourFrame>();
        session.frames.add(new BurstFrame(request,halfTan,LocalDateTime.now(),
                new TimedFrame(System.nanoTime(),colour,scene),session.depth));
        if (session.active) {
            playShutter();
        }
        try {
            Screenshot.takeScreenshot(target,image -> {
                try (image) {
                    colour.complete(new ColourFrame(image.getWidth(),image.getHeight(),image.getPixels()));
                } catch (RuntimeException error) {
                    colour.completeExceptionally(error);
                }
            });
        } catch (RuntimeException error) {
            colour.completeExceptionally(error);
        }
    }

    private void developBurst(Minecraft client, Path outputDir, RenderedShot template, List<BurstFrame> items) {
        burstRendering = true;
        burstSaved.set(0);
        burstFailed.set(0);
        burstTotal = items.size();
        LOGGER.info("Camera burst developing {} frames into {}",items.size(),outputDir);
        if (burstExecutor == null) {
            burstExecutor = Executors.newSingleThreadExecutor(r -> {
                var thread = new Thread(r,"bettercaustica burst developer");
                thread.setDaemon(true);
                return thread;
            });
        }
        var pool = burstExecutor;
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int i = 0; i < items.size(); i++) {
            int index = i;
            chain = chain.thenRunAsync(() -> {
                try {
                    BurstFrame item = items.get(index);
                    if (item != null) {
                        developOneBurstFrame(client,outputDir,item);
                        item.release();
                        burstSaved.incrementAndGet();
                    }
                } catch (Throwable error) {
                    LOGGER.error("Could not develop burst photo {}",index,error);
                    burstFailed.incrementAndGet();
                }
            },pool);
        }
        chain.whenComplete((ignored,error) -> client.execute(() -> {
            burstRendering = false;
            items.clear();
            int ok = burstSaved.get(), total = burstTotal;
            if (ok > 0) {
                message(client,Component.translatable("screen.bettercaustica_photo.capture.burst_done",ok,total));
            } else {
                message(client,Component.translatable("screen.bettercaustica_photo.capture.save_failed"));
            }
        }));
    }

    private void developOneBurstFrame(Minecraft client, Path outputDir, BurstFrame item) throws IOException {
        var request = item.template.at(item.stamp);
        ColourFrame colour = item.frame.colour().join();
        Z8Depth depth = item.depth.join();
        var frame = new Z8Frame(colour.width(),colour.height(),colour.pixels(),item.halfTan,depth,false,
                item.frame.scene(),null);
        long seed = ThreadLocalRandom.current().nextLong();
        var rows = new AtomicInteger();
        var image = Z8ImageProcessor.expose(frame,request.optics(),request.size(),request.sensor(),
                request.seconds(),request.iso(),seed,rows,request.samples(),request.openMount());
        Path stem = photoStem(outputDir,request.time());
        if (request.format().raw) {
            RawDng.write(photoFile(stem,rawExtension()),request.size().width,request.size().height,image.mosaic(),request.sensor(),request.exif());
        }
        if (request.format().png) {
            Capture.writeImage(image.cmos(),photoFile(stem,"png"),request.exif());
        }
        client.execute(() -> photos.add(stem));
    }

    private void tick(Minecraft client) {
        if (liveShot != null && (liveShot.level() != client.level
                || System.nanoTime() - liveShotStartedNanos > 15_000_000_000L)) {
            cancelLiveShot();
        }
        if (look != null && look.isAttached() && !(client.gui.screen() instanceof Z8Screen)) {
            look.detach(client);
        }
        if (burst != null && burst.active
                && (burst.request.level() != client.level || !(client.gui.screen() instanceof Z8Screen)
                        || !client.isWindowActive())) {
            endBurst(client);
        }
        if (motionPhotoPendingShot != null) {
            if (TracedCamera.busy()) {
                tracedShot = motionPhotoPendingShot;
                motionPhotoPendingShot = null;
                message(client,Component.translatable("screen.bettercaustica_photo.capture.tracing_started",
                        TracedCamera.width(),TracedCamera.height(),tracedShot.samples()));
            } else if (motionPhotoPendingShot.level() != client.level
                    || System.nanoTime() - motionPhotoPendingSince > 8_000_000_000L) {
                var lost = motionPhotoPendingShot;
                motionPhotoPendingShot = null;
                TracedCamera.cancel();
                if (lost.level() == client.level) {
                    TracedCamera.release();
                    message(client,Component.translatable("screen.bettercaustica_photo.capture.traced_failed"));
                }
            }
        }
        if (tracedShot != null && (tracedShot.level() != client.level || !TracedCamera.busy())) {
            // Either the world changed under the exposure or the trace stopped without a frame; a photograph
            // that will never arrive must not wedge the shutter.
            var pending = tracedShot;
            tracedShot = null;
            if (pending.level() == client.level) {
                TracedCamera.release();
                message(client,Component.translatable("screen.bettercaustica_photo.capture.traced_failed"));
            }
        }
        if (waitingFrame != null && waitingFrame.level() != client.level) {
            clearShutter();
        } else if (waitingFrame != null && shutterWindow.frames.isEmpty()
                && System.nanoTime()-shutterWindow.lastRender >= NO_FRAME_TIMEOUT) {
            clearShutter();
            message(client,Component.translatable("screen.bettercaustica_photo.capture.no_frame"));
        } else if (waitingFrame != null && !shutterWindow.frames.isEmpty()
                && System.nanoTime()-shutterWindow.opened >= shutterWindow.duration) {
            sealExposure(client,waitingFrame,shutterWindow);
        }
        var stack = heldCameraStack(client);
        int held = focalOf(stack);
        if (held >= 0) z8.setSensor(CameraEquipment.sensor(stack));
        if (held > 0 && held != lastHeld) {
            z8.setLens(ZoomLens.fromMountedFocal(held),held);
        }
        lastHeld = held;
        if (pendingZ8) {
            pendingZ8 = false;
            if (held >= 0 && client.level != null && client.gui.screen() == null) {
                client.gui.setScreen(new Z8Screen(this,z8,false));
            }
        }
        boolean canOpen = held >= 0 && client.level != null && client.gui.screen() == null;
        boolean raise = keys.get(RAISE).consumeClick();
        boolean view = keys.get(VIEW).consumeClick();
        boolean openSettings = keys.get(SETTINGS).consumeClick();
        boolean assembly = keys.get(ASSEMBLY).consumeClick();
        for (var action : CameraKeys.Action.values()) {
            while (keys.get(action).consumeClick()) {}
        }
        if ((pendingSettings && client.gui.screen() == null) || (canOpen && openSettings)) {
            pendingSettings = false;
            client.gui.setScreen(new CameraSettingsScreen(this,null));
        } else if (canOpen && assembly) {
            openAssembly(client);
        } else if (canOpen && (raise || view)) {
            client.gui.setScreen(new Z8Screen(this,z8,view));
        }
        Shot current = shot;
        if (current == null) {
            return;
        }
        if (client.level != current.level()) {
            shot = null;
            message(client, Component.translatable("screen.bettercaustica_photo.capture.world_changed"));
            return;
        }
        if (!current.capture().advance(48)) {
            return;
        }

        shot = null;
        exporting = true;
        CompletableFuture.supplyAsync(() -> {
            try {
                Path destination = photoStem(client,current.time());
                current.capture().writeCmosFiles(photoFile(destination,"png"),photoFile(destination,rawExtension()),current.cmosIso());
                return destination;
            } catch (IOException exception) {
                throw new java.io.UncheckedIOException(exception);
            }
        }).whenComplete((destination, error) -> client.execute(() -> {
            exporting = false;
            finishWriting(client,destination,error);
        }));
    }

    /** Dedicated camera output root; all camera files go here instead of the shared screenshots folder. */
    private static Path photoRoot(Minecraft client) {
        String configured = instance != null && instance.preferences != null ? instance.preferences.outputDir : "photos";
        if (configured == null || configured.trim().isEmpty()) {
            configured = "photos";
        }
        Path root = Path.of(configured.trim());
        return (root.isAbsolute() ? root : client.gameDirectory.toPath().resolve(root)).normalize();
    }

    private static Path burstGroupDir(Minecraft client, RenderedShot sessionRequest) {
        return photoRoot(client).resolve("burst-"+BURST_GROUP_TIME.format(sessionRequest.time()));
    }

    private static Path photoStem(Minecraft client, LocalDateTime time) throws IOException {
        return photoStem(photoRoot(client),time);
    }

    private static Path photoStem(Path directory, LocalDateTime time) throws IOException {
        Files.createDirectories(directory);
        Path stem = directory.resolve(PHOTO_TIME.format(time));
        for (int offset = 1; Files.exists(photoFile(stem,"png")) || Files.exists(photoFile(stem,"dng"))
                || Files.exists(photoFile(stem,"NEF")); offset++) {
            stem = directory.resolve(PHOTO_TIME.format(time.plusNanos(offset*1_000_000L)));
        }
        return stem;
    }

    static Path photoFile(Path stem, String extension) { return stem.resolveSibling(stem.getFileName()+"."+extension); }

    private void finishWriting(Minecraft client, Path destination, Throwable error) {
        if (error == null) {
            photos.add(destination);
            message(client,Component.translatable("screen.bettercaustica_photo.capture.saved", destination.toAbsolutePath()));
        } else {
            LOGGER.error("Could not save camera images",error);
            message(client,Component.translatable("screen.bettercaustica_photo.capture.save_failed"));
        }
    }

    private static void message(Minecraft client, Component text) {
        if (client.player != null) {
            client.player.sendSystemMessage(text);
        }
    }
}

