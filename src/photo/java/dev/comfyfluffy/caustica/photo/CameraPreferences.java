package dev.comfyfluffy.caustica.photo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.slf4j.LoggerFactory;

final class CameraPreferences {
    enum RenderMode { VIEWPORT, NATIVE, IRIS }

    static final int MIN_SAMPLES = 16;
    static final int MAX_SAMPLES = 1024;
    private final Path file;
    private int apertureSamples = 24;
    private int previewThreadLimit;
    boolean allCores = true;
    boolean touchFocus = true;
    boolean extendedIso, starlightView;
    /** Multi-frame exposure averaging; off takes a single frame so motion is not smeared. */
    boolean accumulation = true;
    /** OIDN denoise for traced frames; also the permission for adaptive accumulation to denoise. */
    boolean oidnDenoise = true;
    /**
     * Lets bettercaustica's DLSS state drive accumulation and OIDN denoise: DLSS on takes single frames
     * with OIDN off, DLSS off accumulates and denoises when {@link #oidnDenoise} permits it. While on,
     * the accumulation and denoise switches are locked.
     */
    boolean adaptiveAccumulation = false;
    /** Mouse-look capture in the viewfinder (Alt releases it); default on. */
    boolean mouseLook = true;
    /** Whether Alt releases mouse-look while held or toggles the release. */
    enum AltMode { HOLD, TOGGLE }
    AltMode mouseLockAltMode = AltMode.TOGGLE;
    /** Lens shake setting: under mouse lock, horizontal mouse motion tilts the lens instead of yawing. */
    boolean lensShake = false;
    /** Burst shooting at 10 frames per second while holding the shutter in mouse lock. */
    boolean burstShoot = true;
    /** DSLR-style focal-plane curtain overlay on single shots; off by default since Z8 is mirrorless. */
    boolean slrShutterCurtain = false;
    /** When true, write RAW files with a .NEF suffix (payload stays standard DNG); default .DNG. */
    boolean rawNefExtension = false;
    /** Dedicated output folder for all camera photos (relative to game dir or absolute path). */
    String outputDir = "photos";
    RenderMode renderMode = RenderMode.NATIVE;
    IrisCaptureProfile.Selection irisHistory = IrisCaptureProfile.Selection.AUTO;

    CameraPreferences(Path file) {
        this.file = file;
        if (!Files.exists(file)) return;
        var values = new Properties();
        try (var input = Files.newInputStream(file)) {
            values.load(input);
            touchFocus = Boolean.parseBoolean(values.getProperty("touchFocus", "true"));
            allCores = Boolean.parseBoolean(values.getProperty("allCores", "true"));
            extendedIso = Boolean.parseBoolean(values.getProperty("extendedIso","false"));
            starlightView = Boolean.parseBoolean(values.getProperty("starlightView","false"));
            accumulation = Boolean.parseBoolean(values.getProperty("accumulation","true"));
            oidnDenoise = Boolean.parseBoolean(values.getProperty("oidnDenoise","true"));
            adaptiveAccumulation = Boolean.parseBoolean(values.getProperty("adaptiveAccumulation","false"));
            mouseLook = Boolean.parseBoolean(values.getProperty("mouseLook","true"));
            mouseLockAltMode = parseAltMode(values.getProperty("mouseLockAltMode","TOGGLE"));
            lensShake = Boolean.parseBoolean(values.getProperty("lensShake","false"));
            burstShoot = Boolean.parseBoolean(values.getProperty("burstShoot","true"));
            slrShutterCurtain = Boolean.parseBoolean(values.getProperty("slrShutterCurtain","false"));
            rawNefExtension = Boolean.parseBoolean(values.getProperty("rawNefExtension","false"));
            outputDir = values.getProperty("outputDir","photos");
            setSamples(Integer.parseInt(values.getProperty("apertureSamples", "24")));
            setPreviewThreadLimit(Integer.parseInt(values.getProperty("previewThreads","0")));
            String savedMode = values.getProperty("renderMode",RenderMode.NATIVE.name());
            renderMode = savedMode.equals("PATH") ? RenderMode.NATIVE : RenderMode.valueOf(savedMode);
            irisHistory = IrisCaptureProfile.Selection.valueOf(values.getProperty("irisHistory","AUTO"));
        } catch (IOException | IllegalArgumentException error) {
            LoggerFactory.getLogger("bettercaustica_photo").warn("Could not read camera settings",error);
        }
    }

    private static AltMode parseAltMode(String value) {
        for (AltMode mode : AltMode.values()) {
            if (mode.name().equals(value)) return mode;
        }
        return AltMode.TOGGLE;
    }

    int samples() { return apertureSamples; }
    void setSamples(int value) { apertureSamples = Math.clamp(value,MIN_SAMPLES,MAX_SAMPLES); }
    /** Whether traced exposures accumulate frames, after the adaptive accumulation rule. */
    boolean effectiveAccumulation() {
        return adaptiveAccumulation ? !TracedCamera.dlssActive() : accumulation;
    }
    /** Whether traced frames are filtered by OIDN, after the adaptive accumulation rule. */
    boolean effectiveOidnDenoise() {
        return adaptiveAccumulation ? !TracedCamera.dlssActive() && oidnDenoise : oidnDenoise;
    }
    static int availableProcessors() { return Math.clamp(Runtime.getRuntime().availableProcessors(),1,32767); }
    int workers() { return allCores ? availableProcessors() : Math.max(1,availableProcessors()-1); }
    int previewThreadLimit() { return Math.min(previewThreadLimit,availableProcessors()); }
    void setPreviewThreadLimit(int limit) { previewThreadLimit = Math.clamp(limit,0,availableProcessors()); }
    int previewWorkers() {
        int limit = previewThreadLimit();
        return limit == 0 ? Math.max(1,availableProcessors()/4) : limit;
    }

    void save() throws IOException {
        Files.createDirectories(file.getParent());
        var values = new Properties();
        values.setProperty("apertureSamples",Integer.toString(samples()));
        values.setProperty("previewThreads",Integer.toString(previewThreadLimit()));
        values.setProperty("allCores",Boolean.toString(allCores));
        values.setProperty("touchFocus",Boolean.toString(touchFocus));
        values.setProperty("extendedIso",Boolean.toString(extendedIso));
        values.setProperty("starlightView",Boolean.toString(starlightView));
        values.setProperty("accumulation",Boolean.toString(accumulation));
        values.setProperty("oidnDenoise",Boolean.toString(oidnDenoise));
        values.setProperty("adaptiveAccumulation",Boolean.toString(adaptiveAccumulation));
        values.setProperty("mouseLook",Boolean.toString(mouseLook));
        values.setProperty("mouseLockAltMode",mouseLockAltMode.name());
        values.setProperty("lensShake",Boolean.toString(lensShake));
        values.setProperty("burstShoot",Boolean.toString(burstShoot));
        values.setProperty("slrShutterCurtain",Boolean.toString(slrShutterCurtain));
        values.setProperty("rawNefExtension",Boolean.toString(rawNefExtension));
        values.setProperty("outputDir",outputDir == null ? "photos" : outputDir);
        values.setProperty("renderMode",renderMode.name());
        values.setProperty("irisHistory",irisHistory.name());
        try (var output = Files.newOutputStream(file)) {
            values.store(output,"Dream Studio client settings");
        }
    }
}
