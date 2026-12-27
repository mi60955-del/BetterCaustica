package dev.comfyfluffy.caustica;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.electronwill.nightconfig.core.file.FileNotFoundAction;
import com.electronwill.nightconfig.toml.TomlFormat;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.UnaryOperator;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central mutable runtime configuration. Each setting resolves its value, in order of precedence, from a
 * {@code -Dcaustica.*} system property, then the {@code config/bettercaustica.toml} file, then a hardcoded
 * default. The settings UI and any other code call the same {@code set(...)} methods, and {@link #save()}
 * writes the current values back to the TOML file.
 *
 * <p>The system property namespace ({@code caustica.rt.foo}) and the TOML layout are independent: the file
 * uses real nested tables (e.g. {@code [water]} with a {@code fog-density} key) grouped for readability,
 * while the property namespace stays flat and dotted for convenient one-off {@code -D} overrides.
 */
public final class CausticaConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("Caustica");
    private static final List<RuntimeSetting<?>> SETTINGS = new CopyOnWriteArrayList<>();

    private static final Path CONFIG_PATH = resolveConfigPath();
    private static final CommentedFileConfig FILE = loadFile(CONFIG_PATH);

    private CausticaConfig() {
    }

    public static List<RuntimeSetting<?>> settings() {
        return List.copyOf(SETTINGS);
    }

    public static Path configPath() {
        return CONFIG_PATH;
    }

    /**
     * Forces every settings holder to class-initialize so all settings are registered (and have applied
     * their file values). Call before {@link #save()} to write a complete file, and once at startup so the
     * file round-trips the full surface even for settings the renderer has not touched yet. Holders are
     * discovered reflectively rather than listed by hand: the list is exactly the kind of thing a new
     * holder forgets to join, and a missed holder silently drops its whole TOML section from first-run
     * files.
     */
    public static void ensureRegistered() {
        ensureRegistered(CausticaConfig.class);
    }

    private static void ensureRegistered(Class<?> root) {
        for (Class<?> holder : root.getDeclaredClasses()) {
            try {
                Class.forName(holder.getName(), true, CausticaConfig.class.getClassLoader());
            } catch (Throwable t) {
                LOGGER.warn("Could not initialize settings holder {}", holder.getName(), t);
            }
            ensureRegistered(holder);
        }
    }

    /** Writes the default config file if it does not exist yet. */
    public static void saveIfMissing() {
        ensureRegistered();
        if (FILE.valueMap().isEmpty()) {
            save();
        }
    }

    /** Serializes all registered settings to the TOML config file. */
    public static synchronized void save() {
        ensureRegistered();
        writeComments();
        int failed = 0;
        for (RuntimeSetting<?> setting : SETTINGS) {
            try {
                setting.writeToFile(FILE);
            } catch (RuntimeException e) {
                // A path that lands under another setting's LEAF — say "volume.fog" being a boolean
                // while "volume.fog-layer-sun" claims to be a table under it — makes NightConfig
                // refuse the write. Letting that escape would abort the save out of whichever screen
                // triggered it, and an exception thrown inside Screen.removed leaves the stack stuck:
                // the settings page then cannot be closed at all. One bad path must not cost every
                // other setting, so report it and keep going.
                failed++;
                LOGGER.error("Could not write setting '{}' to {}: {}", setting.tomlPath(), CONFIG_PATH,
                        e.toString());
            }
        }
        if (failed > 0) {
            LOGGER.error("{} setting(s) were not written to {}; the file keeps their previous values",
                    failed, CONFIG_PATH);
        }
        FILE.save();
    }

    private static void writeComments() {
        FILE.setComment("enabled",
                " BetterCaustica ray-tracing settings. A matching -Dcaustica.* system property overrides a value here.");
        FILE.setComment("volume",
                " Clouds and air fog. quality is the preset that writes cloud-mode, cloud-vol-quality\n"
                        + " and fog; the individual keys stay the truth afterwards.\n"
                        + " fog enables the uniform height fog, fog-base scales its sea-level density,\n"
                        + " fog-height the e-folding altitude, rain-fog the weather's own haze and\n"
                        + " fog-rain how strongly it hazes the view, fog-haze the far sky haze and fog-sun\n"
                        + " the sun's in-scatter. fog-layer is the strength of the patchy band between\n"
                        + " fog-layer-bottom and fog-layer-top, with its own falloff, coverage, sky light,\n"
                        + " sunlight, absorption and veil.\n"
                        + " cloud-mode picks the layer: 0 off, 1 the marched cumulus deck, 2\n"
                        + " vanilla's box layer. cloud-speed sets how fast the deck drifts, and\n"
                        + " cloud-flat-speed the same for the box layer, independently; both drift\n"
                        + " along the rain's wind direction (sky.rain-streak-wind-angle), and\n"
                        + " cloud-evolution sets how fast the shapes themselves change, on its own\n"
                        + " clock; cloud-rain how strongly weather closes it; cloud-vol-* are the deck's own\n"
                        + " numbers, and the ones vanilla's box layer also reads are coverage and\n"
                        + " scale; it always sits at 192, where vanilla puts its clouds.\n"
                        + " cloud-shadow lets the deck shadow the sun; cloud-half-res walks the marched\n"
                        + " deck once per 2x2 block and reads it back on the camera ray; edge-fade\n"
                        + " dissolves the render edge toward the sky. The flat cloud layer is on by default and\n"
                        + " the air fog ships off, so a fresh config starts with clouds over a clear\n"
                        + " atmosphere; every number below is the value a frame uses.");
        FILE.setComment("terrain",
                " Controls terrain loading. Higher limits can load terrain faster but use more CPU and GPU time.");
        FILE.setComment("materials",
                " Material response. specular-reflection scales the F0 (mirror reflectance) of every opaque\n"
                        + " surface and specular-gloss divides its roughness alpha, so together they control how\n"
                        + " strong and how tight the sun, block-light and reflected-world highlights read. 1 is\n"
                        + " the authored material. The parallax and LabPBR controls live here too.");
        FILE.setComment("foliage",
                " Wind sway for ray-traced foliage inside foliage.sway-radius blocks of the camera: thin\n"
                        + " upright plants (grass, flowers, crops, vines) bend with the wind, and leaf blocks\n"
                        + " from the minecraft:leaves tag move as a canopy, instead of standing still. Foliage\n"
                        + " is traced from its own acceleration structure because its vertices move;\n"
                        + " sway-strength is the tip throw in percent of a quarter block, sway-period the seconds\n"
                        + " one swing takes, and sway-radius trades frame time for the area that moves. Off\n"
                        + " leaves every section's foliage as the static geometry it was meshed as.");
        FILE.setComment("time-warp",
                " Fast-forwards the animation clocks for a moment when the dimension's day clock jumps\n"
                        + " (a time-of-day command or waking from sleep): the cloud/fog drift, the water\n"
                        + " waves and the foliage sway each race on a smooth speed curve, scaled to the size\n"
                        + " of the jump, then ease back. Each switch is independent, and all apply immediately.");
        FILE.setComment("frame-generation",
                " Presents each rendered frame plus extra generated frames, so a 40 fps render shows as 80.\n"
                        + " backend picks who generates them: dlss is NVIDIA's (needs supported hardware),\n"
                        + " fsr is AMD FidelityFX (runs on any Vulkan 1.3 device), self interpolates from\n"
                        + " this mod's own motion vectors, and duplicate presents the rendered frame twice\n"
                        + " without interpolating anything, which measures the present path alone.\n"
                        + " multi-frame-count sets generated frames per rendered frame (1 = 2x, 2 = 3x).\n"
                        + " FSR generates one per frame, so it caps itself at 1.\n"
                        + " The backend's feature is built against the live swapchain, so switching it\n"
                        + " applies on the next launch.\n"
                        + " debug-view selects what the self backend writes: 0 the interpolated frame,\n"
                        + " 1 motion magnitude, 2 whether a pixel had a history sample, 3 history only.");
        FILE.setComment("reflex",
                " NVIDIA Reflex. Requires supported NVIDIA hardware and drivers.\n"
                        + " minimum-interval-us controls frame limiting; 0 disables the limit.");
        FILE.setComment("lights",
                " Controls direct lighting from glowing blocks such as torches, glowstone, and lava.\n"
                        + " ris-candidates is how many emitters each surface tests per frame (0-16); it\n"
                        + " takes effect on the next frame, but crossing 0 only restamps terrain that is\n"
                        + " re-meshed afterwards. stats, dump, and dump-radius are debugging options.");
        FILE.setComment("tonemap",
                " Controls the final image. gamma applies either way: 1 is neutral, lower brightens midtones.\n"
                        + " advanced-grading on (default) uses AgX, with agx-gain and agx-saturation\n"
                        + " tuned to land near the authored look's brightness and colorfulness.\n"
                        + " advanced-grading off uses the authored look, where look-enabled\n"
                        + " applies the look package's scene-referred LMT - turn that off to see the\n"
                        + " exposed image straight through ACES 2.0 - and look-override names a different\n"
                        + " .bin LMT beside the package's look.json (authoring aid; no rebuild needed, but\n"
                        + " the TOML is read once at startup, so a change applies on the next launch.\n"
                        + " purkinje is the dark-adaptation colour shift (reds dim, blue-green holds),\n"
                        + " needs auto exposure, and purkinje-strength 1 is the CIE mesopic response.");
        FILE.setComment("exposure",
                " Controls automatic exposure. manual-ev sets exposure in manual mode and adjusts it in auto mode.\n"
                        + " adapt-darken and adapt-brighten control adjustment speed in seconds.\n"
                        + " sky-weight-cap and emissive-weight-cap limit how much bright areas affect exposure.");
        FILE.setComment("hdr",
                " HDR display output. Requires operating system and display support.\n"
                        + " ui-nits controls UI brightness; peak-nits must be one of "
                        + joinNumbers(Rt.Hdr.PEAK_NITS_STEPS) + ".");
        FILE.setComment("screenshots",
                " exr-enabled saves an ACEScg EXR beside the normal F2 PNG while ray tracing is active.");
        FILE.setComment("motion-blur",
                " Screen-space shutter blur in scene-linear HDR before tone mapping, never touching HUD\n"
                        + " or menus. camera-strength and object-strength scale camera motion and object\n"
                        + " motion separately: 0.5 is a 180-degree cinema shutter (half the frame interval).\n"
                        + " samples sets gather taps and max-blur caps streak length as a fraction of\n"
                        + " screen height. All keys apply live.");
        FILE.setComment("still",
                " samples is how many frames the still-render hotkey sums into one PNG. Moving the\n"
                        + " camera restarts the count. infinite ignores samples and keeps accumulating\n"
                        + " until the key is pressed again. resolution-switch resizes the window to\n"
                        + " width x height for the run and restores it afterwards; 0 for either keeps\n"
                        + " the current window dimension.");
        FILE.setComment("composite",
                " Per-frame render budget and the water: spp is rays per pixel, max-bounces the\n"
                        + " bounce depth, water-waves/-opacity/-wave-height/-wave-size/-wave-speed/-reflection\n"
                        + " shape and tint the animated surface, and water-fog/-fog-density/-fog-anisotropy/\n"
                        + " -fog-ambient give the body its own in-scatter. debug-view is a diagnostic switch.");
        FILE.setComment("entities",
                " Ray-traced entities: max-ordinary-entities and block-entities.max-entities cap the\n"
                        + " traced entity count, textures.max-textures the entity albedo atlas, and pbr\n"
                        + " toggles LabPBR shading for entities. Changing the caps needs a restart.");
        FILE.setComment("particles",
                " Ray-traced particles. max-particles caps how many are traced; needs a restart.");
        FILE.setComment("overlay",
                " block-outline.enabled renders the targeted block's outline through the RT overlay path.");
        FILE.setComment("sky",
                " Vanilla sun and moon discs drawn by the RT sky. Turning them off leaves only the\n"
                        + " physically shaded atmosphere.");
        FILE.setComment("god-rays",
                " Screen-space sun shafts: a post-process gather of the frame's bright sky along every\n"
                        + " pixel's line to the sun. strength is the added light, density how far the line\n"
                        + " reaches, decay how fast it dims toward the sun, resolution the image divisor\n"
                        + " and samples the taps per pixel.");
        FILE.setComment("dlss-rr",
                " NVIDIA DLSS Ray Reconstruction: denoises and upscales the path-traced image.\n"
                        + " quality picks the render-percentage mode, preset forces a driver preset (0 =\n"
                        + " let the driver choose). Requires supported NVIDIA hardware and drivers.");
        FILE.setComment("frame-stats",
                " frame-stats.enabled writes per-frame counters to rt-frame-stats/frame.csv for tuning\n"
                        + " and bug reports.");
        FILE.setComment("diagnostics",
                " heavy-crash-diagnostics enables vendor Vulkan diagnostics and a full crash dump on\n"
                        + " device loss: much slower acceleration structure builds and a measurable\n"
                        + " framerate cost, so only while chasing a live crash.");
        FILE.setComment("ngx",
                " path points at a custom ngxshim.dll/directory when debugging the shim itself.\n"
                        + " Leave empty to use the bundled natives.");
        FILE.setComment("ffx",
                " path points at a custom ffxshim.dll/directory when debugging the shim itself.\n"
                        + " Leave empty to use the bundled natives.");
    }

    private static String joinNumbers(List<Integer> values) {
        StringBuilder out = new StringBuilder();
        for (Integer value : values) {
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(value);
        }
        return out.toString();
    }

    private static Path resolveConfigPath() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve("bettercaustica.toml");
        } catch (Throwable t) {
            return Path.of("config", "bettercaustica.toml");
        }
    }

    private static CommentedFileConfig loadFile(Path path) {
        CommentedFileConfig config = CommentedFileConfig.builder(path, TomlFormat.instance())
                .onFileNotFound(FileNotFoundAction.CREATE_EMPTY)
                .preserveInsertionOrder()
                .sync()
                .build();
        try {
            config.load();
        } catch (Exception e) {
            LOGGER.warn("Failed to read Caustica config {}: {}", path, e.toString());
            // Whatever parsed is unreliable and saveIfMissing would rebuild the file from defaults;
            // keep the original bytes under a .broken name so the user's values are not lost.
            preserveBrokenConfig(path);
            config.clear();
        }
        return config;
    }

    private static void preserveBrokenConfig(Path path) {
        try {
            Path broken = path.resolveSibling(path.getFileName() + ".broken");
            java.nio.file.Files.move(path, broken, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            LOGGER.warn("Preserved the unparseable config as {}", broken);
        } catch (Exception moveFailure) {
            LOGGER.warn("Could not preserve the unparseable config", moveFailure);
        }
    }

    private static Boolean fileBoolean(String tomlPath) {
        Object value = FILE.contains(tomlPath) ? FILE.get(tomlPath) : null;
        if (value instanceof Boolean b) {
            return b;
        }
        // A hand-edited TOML can hold any type for any key. The generic cast these accessors relied on
        // would explode inside a holder's static initializer; an unexpected type falls back to the
        // setting's default instead.
        if (value != null) {
            LOGGER.warn("Caustica config '{}' is a {}, expected a boolean; using the default",
                    tomlPath, value.getClass().getSimpleName());
        }
        return null;
    }

    private static Number fileNumber(String tomlPath) {
        Object value = FILE.contains(tomlPath) ? FILE.get(tomlPath) : null;
        if (value instanceof Number n) {
            return n;
        }
        if (value != null) {
            LOGGER.warn("Caustica config '{}' is a {}, expected a number; using the default",
                    tomlPath, value.getClass().getSimpleName());
        }
        return null;
    }

    private static String fileString(String tomlPath) {
        Object value = FILE.contains(tomlPath) ? FILE.get(tomlPath) : null;
        if (value instanceof String str) {
            return str;
        }
        if (value != null) {
            LOGGER.warn("Caustica config '{}' is a {}, expected a string; using the default",
                    tomlPath, value.getClass().getSimpleName());
        }
        return null;
    }

    public interface RuntimeSetting<T> {
        /** The {@code -Dcaustica.*} system property name that overrides this setting. */
        String key();

        /** The dotted path of this setting inside the nested {@code config/bettercaustica.toml} tables. */
        String tomlPath();

        T defaultValue();

        T get();

        void set(T value);

        /** Writes this setting's current value into the given config at {@link #tomlPath()}. */
        void writeToFile(CommentedConfig config);
    }

    public static final class BooleanSetting implements RuntimeSetting<Boolean> {
        private final String key;
        private final String tomlPath;
        private final boolean defaultValue;
        private volatile boolean value;

        private BooleanSetting(String key, String tomlPath, boolean defaultValue) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = defaultValue;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Boolean defaultValue() {
            return defaultValue;
        }

        @Override
        public Boolean get() {
            return value;
        }

        public boolean value() {
            return value;
        }

        @Override
        public void set(Boolean value) {
            this.value = value != null ? value : defaultValue;
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private boolean resolveInitial() {
            String prop = System.getProperty(key);
            if (prop != null) {
                return Boolean.parseBoolean(prop.trim());
            }
            Boolean fromFile = fileBoolean(tomlPath);
            return fromFile != null ? fromFile : defaultValue;
        }
    }

    public static final class IntSetting implements RuntimeSetting<Integer> {
        private final String key;
        private final String tomlPath;
        private final int defaultValue;
        private final IntUnaryOperator sanitize;
        private volatile int value;

        private IntSetting(String key, String tomlPath, int defaultValue, IntUnaryOperator sanitize) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = sanitize.applyAsInt(defaultValue);
            this.sanitize = sanitize;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Integer defaultValue() {
            return defaultValue;
        }

        @Override
        public Integer get() {
            return value;
        }

        public int value() {
            return value;
        }

        @Override
        public void set(Integer value) {
            this.value = sanitize.applyAsInt(value != null ? value : defaultValue);
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private int resolveInitial() {
            String prop = System.getProperty(key);
            if (prop != null) {
                try {
                    return sanitize.applyAsInt(Integer.parseInt(prop.trim()));
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            }
            Number fromFile = fileNumber(tomlPath);
            return fromFile != null ? sanitize.applyAsInt(fromFile.intValue()) : defaultValue;
        }
    }

    public static final class FloatSetting implements RuntimeSetting<Float> {
        private final String key;
        private final String tomlPath;
        private final float defaultValue;
        // Maps a raw external number (system property, file, or the constructor's raw default) into the
        // stored value domain, e.g. degrees -> radians.
        private final DoubleUnaryOperator inputTransform;
        // Inverse of inputTransform: maps the stored value domain back to the raw external domain (e.g.
        // radians -> degrees) for writeToFile, so a value round-trips through the file unchanged instead
        // of having inputTransform re-applied to an already-transformed number on the next load.
        private final DoubleUnaryOperator outputTransform;
        // Idempotent guard on a value-domain number (clamp / finite check); safe to apply to any source.
        private final DoubleUnaryOperator valueClamp;
        private volatile float value;

        private FloatSetting(String key, String tomlPath, float rawDefault, DoubleUnaryOperator inputTransform,
                             DoubleUnaryOperator outputTransform, DoubleUnaryOperator valueClamp) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.inputTransform = inputTransform;
            this.outputTransform = outputTransform;
            this.valueClamp = valueClamp;
            this.defaultValue = (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(rawDefault));
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Float defaultValue() {
            return defaultValue;
        }

        @Override
        public Float get() {
            return value;
        }

        public float value() {
            return value;
        }

        @Override
        public void set(Float value) {
            if (value == null) {
                this.value = defaultValue;
            } else {
                this.value = (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(value));
            }
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            // Round-trip through Float.toString() so the file gets the shortest decimal that reproduces
            // this float (e.g. "0.6"), not outputTransform's raw double with float's binary noise spelled
            // out to 17 digits (e.g. 0.6000000487130328).
            float raw = (float) outputTransform.applyAsDouble(value);
            config.set(tomlPath, Double.parseDouble(Float.toString(raw)));
        }

        private float resolveInitial() {
            String prop = System.getProperty(key);
            if (prop != null) {
                try {
                    return (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(Double.parseDouble(prop.trim())));
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            }
            Number fromFile = fileNumber(tomlPath);
            if (fromFile == null) {
                return defaultValue;
            }
            return (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(fromFile.doubleValue()));
        }
    }

    public static final class StringSetting implements RuntimeSetting<String> {
        private final String key;
        private final String tomlPath;
        private final String defaultValue;
        private final UnaryOperator<String> sanitize;
        private volatile String value;

        private StringSetting(String key, String tomlPath, String defaultValue, UnaryOperator<String> sanitize) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = sanitize.apply(defaultValue);
            this.sanitize = sanitize;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public String defaultValue() {
            return defaultValue;
        }

        @Override
        public String get() {
            return value;
        }

        @Override
        public void set(String value) {
            this.value = sanitize.apply(value != null ? value : defaultValue);
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private String resolveInitial() {
            String prop = System.getProperty(key);
            if (prop != null) {
                return sanitize.apply(prop);
            }
            String fromFile = fileString(tomlPath);
            return sanitize.apply(fromFile != null ? fromFile : defaultValue);
        }
    }

    public static final class OptionalStringSetting implements RuntimeSetting<String> {
        private final String key;
        private final String tomlPath;
        private volatile String value;

        private OptionalStringSetting(String key, String tomlPath) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public String defaultValue() {
            return null;
        }

        @Override
        public String get() {
            return value;
        }

        @Override
        public void set(String value) {
            this.value = value;
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            if (value != null) {
                config.set(tomlPath, value);
            } else {
                config.remove(tomlPath);
            }
        }

        private String resolveInitial() {
            String prop = System.getProperty(key);
            return prop != null ? prop : fileString(tomlPath);
        }
    }

    public static final class Rt {
        public static final BooleanSetting ENABLED = bool("caustica.rt", "enabled", true);
        public static final IntSetting WORKER_THREADS =
                intAtLeast("caustica.rt.workerThreads", "worker-threads", defaultWorkerThreads(), 1);

        private Rt() {
        }

        public static final class Composite {
            public static final IntSetting DEBUG_VIEW = intValue("caustica.rt.debugView", "composite.debug-view", 0);
            public static final IntSetting SPP = intAtLeast("caustica.rt.spp", "composite.spp", 1, 1);
            public static final IntSetting MAX_BOUNCES =
                    clampedInt("caustica.rt.maxBounces", "composite.max-bounces", 4, 2, 8);
            /**
             * Clamp Direct — Cycles' Sample Clamp, applied to the one contribution the path adds at its
             * first shaded vertex. A contribution whose channel sum exceeds three times the dial is
             * scaled down to that sum, so the clamp can only lower a sample and never shifts its hue.
             *
             * <p>The unit is the pre-exposed image the still accumulator sums, i.e. the frame's own key
             * level, not absolute radiance: one number then means the same thing in a cave and at noon.
             * 0 disables it, which is Cycles' own default here. On: the clamp removes the isolated
             * specular glints a one-sample estimator turns into dots, at the price of darkening every
             * glossy highlight brighter than it.
             */
            public static final FloatSetting CLAMP_DIRECT =
                    clampedFloat("caustica.rt.clampDirect", "composite.clamp-direct", 0.0f, 0.0f, 50.0f);
            /**
             * Clamp Indirect — the same clamp for every contribution past the first shaded
             * vertex, including the sky and the emission a deeper ray lands on. 10 is Cycles' value,
             * and it is the default here too: the deeper contributions are what a single sample turns
             * into a firefly, and a frame has no reconstructor that would hide one. Direct stays off,
             * so the first vertex keeps its specular glints. 0 disables the clamp on either dial.
             */
            public static final FloatSetting CLAMP_INDIRECT =
                    clampedFloat("caustica.rt.clampIndirect", "composite.clamp-indirect", 10.0f, 0.0f, 50.0f);
            /**
             * Filter Glossy — Cycles' blur of the glossy lobes a path meets after taking an unlikely
             * sampling decision. A path whose rarest bounce so far had probability p widens every glossy
             * lobe it reaches to the GGX alpha sqrt(1 - p / dial) / 2, so the sample that would have
             * landed on one texel spreads over the lobe instead. 1 is Cycles' default and visibly
             * softens reflections behind a diffuse or a glass bounce; 0 disables it and leaves every
             * authored roughness alone.
             */
            public static final FloatSetting FILTER_GLOSSY =
                    clampedFloat("caustica.rt.filterGlossy", "composite.filter-glossy", 1.0f, 0.0f, 4.0f);
            /**
             * Path-continuation Russian roulette in the indirect pass. Off forces every path to the
             * bounce cap: an unbiased (noisier, slower) estimator meant for A/B comparisons of
             * deeper-bounce changes, not a look setting.
             */
            public static final BooleanSetting RR_ENABLED =
                    bool("caustica.rt.rrEnabled", "composite.russian-roulette", true);
            /**
             * Fused trace: one dispatch that runs the camera ray, its guides and the bounce loop instead
             * of the primary/indirect pair. Read per frame, so a change takes effect on the next frame.
             * The renderer keeps the two-pass pipeline on a frame that has reservoir temporal reuse or
             * indirect subsampling on, because a fused dispatch would let the path loop read pass A output
             * of pixels no invocation has written yet.
             */
            public static final BooleanSetting MONOLITHIC_TRACE =
                    bool("caustica.rt.monolithicTrace", "composite.monolithic-trace", false);
            public static final BooleanSetting WATER_WAVES =
                    bool("caustica.rt.waterWaves", "composite.water-waves", true);
            /**
             * Multiplier on water's per-channel Beer-Lambert absorption. 3 is the authored look, the
             * underwater coefficient the shader carries (red dies about four times as fast as blue), 0
             * is fully clear water, and the range stops at 4 so a murky body never becomes a wall. The
             * biome tint only bends the channel ratio, so this scales the murk without washing the hue
             * out.
             */
            public static final FloatSetting WATER_OPACITY =
                    clampedFloat("caustica.rt.waterOpacity", "composite.water-opacity", 3.0f, 0.0f, 4.0f);
            /**
             * The water body's own in-scatter: the haze a submerged camera sees between itself and
             * whatever it is looking at. Off leaves the body purely absorbing, which is what the water
             * looked like before it had a medium.
             *
             * <p>Its light is the sky irradiance above the surface, attenuated by the depth of the
             * sample, plus a closed-form sun lobe that traces no shadow ray; so it brightens with depth
             * from the surface and fades to the body's own extinction deeper down, instead of turning
             * into a flat milk veil.
             */
            public static final BooleanSetting WATER_FOG =
                    bool("caustica.rt.waterFog", "composite.water-fog", false);
            /**
             * How much of the light the water extinguishes it re-scatters instead of absorbing, as a
             * fraction of that extinction. Because it is a fraction rather than a coefficient of its
             * own, the scattering can never exceed the extinction: the fog brightens the body without
             * inventing energy, and tinted water scatters tinted light.
             */
            public static final FloatSetting WATER_FOG_DENSITY =
                    clampedFloat("caustica.rt.waterFogDensity", "composite.water-fog-density",
                            0.3f, 0.0f, 1.0f);
            /**
             * Henyey–Greenstein anisotropy of the water fog's phase function. Forward-biased values make
             * the sun's own lobe read through the surface; 0 scatters evenly in every direction.
             */
            public static final FloatSetting WATER_FOG_ANISOTROPY =
                    clampedFloat("caustica.rt.waterFogAnisotropy", "composite.water-fog-anisotropy",
                            0.0f, 0.0f, 0.95f);
            /**
             * Weight on the sky term of the water fog's in-scatter, as a multiple of the irradiance the
             * surface lets through. Underwater light is mostly the sky's, so this is the dial that
             * decides how lit the body reads; 0 leaves only the sun's own lobe.
             */
            public static final FloatSetting WATER_FOG_AMBIENT =
                    clampedFloat("caustica.rt.waterFogAmbient", "composite.water-fog-ambient",
                            0.1f, 0.0f, 2.0f);
            /**
             * Wave height as a multiple of the authored spectrum: 1 is the tuned look, 0 flattens the
             * surface to a mirror, 3 is deliberately stormy. It scales the wave gradient, so reflection
             * break-up and caustic contrast move with it.
             */
            public static final FloatSetting WATER_WAVE_HEIGHT =
                    clampedFloat("caustica.rt.waterWaveHeight", "composite.water-wave-height",
                            0.8f, 0.0f, 3.0f);
            /**
             * Rate the wave clock advances at, as a multiple of the authored one. Relative speeds inside the
             * spectrum stay physical because deep-water dispersion still sets them; only the whole sea
             * slows down or speeds up. 0 freezes it.
             */
            public static final FloatSetting WATER_WAVE_SPEED =
                    clampedFloat("caustica.rt.waterWaveSpeed", "composite.water-wave-speed",
                            0.5f, 0.0f, 3.0f);
            /**
             * Wavelength multiplier. Every component scales together, so the spectrum keeps its shape and
             * only its size changes: 0.25 is ripple-sized chop, 4 is long ocean swell. Also scales the
             * caustic pattern, which differentiates the same field.
             */
            public static final FloatSetting WATER_WAVE_SCALE =
                    clampedFloat("caustica.rt.waterWaveScale", "composite.water-wave-scale",
                            1.3f, 0.25f, 4.0f);
            /**
             * Fraction of the Fresnel reflection a water surface keeps, so it controls how much of the
             * bright sky the sea mirrors back. 1 is a perfect dielectric; lower values hand the removed
             * energy to transmission, where the water's own absorption accounts for it, so the surface goes
             * darker rather than the light disappearing. Glass and other dielectrics ignore it.
             */
            public static final FloatSetting WATER_REFLECTION =
                    clampedFloat("caustica.rt.waterReflection", "composite.water-reflection",
                            0.8f, 0.0f, 1.0f);
            /**
             * How much water every surface has available, against the porosity its own LabPBR map was
             * authored with: 0 is fully dry, 1 lets a porous material absorb everything it asked for. It
             * scales the response uniformly, so the pack's porosity map alone decides WHICH surfaces react
             * and in what proportion — this sets a manual baseline, and rain adds its own soak on top
             * ({@link #RAIN_WETNESS}).
             */
            public static final FloatSetting WETNESS =
                    clampedFloat("caustica.rt.wetness", "composite.wetness", 0.0f, 0.0f, 1.0f);
            /**
             * How much rain soaks the world on top of {@link #WETNESS}. The pushed wetness is the sum of
             * both, so a manual baseline and the weather can coexist; 0 leaves rain unable to wet
             * anything. The soak itself accumulates while it rains over a biome that can receive
             * precipitation and evaporates when it stops, so a shower keeps the ground dark and
             * reflective for a while after the rain ends. Deserts, the Nether and the End never receive
             * weather, so their ground stays dry.
             */
            public static final FloatSetting RAIN_WETNESS =
                    clampedFloat("caustica.rt.rainWetness", "composite.rain-wetness", 1.0f, 0.0f, 1.0f);
            /**
             * Fraction of level, up-facing ground that collects standing water at full soak, 0..1.
             * A puddle is a near-mirror water film: it flattens the normal map, drops roughness to the
             * water's own value and returns the reflection to the water's Fresnel, so it mirrors the
             * sky and the world around it instead of merely looking polished. 0 leaves surfaces wet
             * but never pooled. Only liquid rain pools: snow, deserts, the Nether and the End push no
             * coverage.
             */
            public static final FloatSetting PUDDLE_COVERAGE =
                    clampedFloat("caustica.rt.puddleCoverage", "composite.puddle-coverage",
                            0.5f, 0.0f, 1.0f);

            /**
             * Advance the accumulated rain soak one frame. Filling is fast (about ten seconds to most of
             * the way), drying is deliberately slow (about a minute and a half), so puddles persist
             * through a gap in the shower and do not flicker with the rain level's own ramp. The
             * exponential form makes the result independent of frame rate; {@code dt} is the same
             * clamped wave-clock step the wind and the flow fields use.
             */
            public static float rainSoak(float soak, float rain, float dt) {
                float target = Math.clamp(rain, 0.0f, 1.0f);
                float tau = target > soak ? 6.0f : 90.0f;
                float step = 1.0f - (float) Math.exp(-Math.max(dt, 0.0f) / tau);
                return Math.clamp(soak + (target - soak) * step, 0.0f, 1.0f);
            }
            /**
             * How far a parallax-displaced texel may sit below its flat position, in sprite-local UV.
             * One sprite spans one block face, so 0.25 is LabPBR's authored 25% of a block and is the
             * value that matches what a pack draws. 0, the default, disables the march entirely, which
             * is also the quickest way to tell a parallax artifact apart from everything else on a
             * surface.
             */
            public static final FloatSetting PARALLAX_DEPTH =
                    clampedFloat("caustica.rt.parallaxDepth", "composite.parallax-depth",
                            0.0f, 0.0f, 0.5f);
            // Sun/moon angular radii and the noon south tilt moved into the versioned look package
            // (look.json "sky"): they shape the sky alongside the exposure curve, the LMT and the
            // photometric anchors that were already authored there, and splitting them across two
            // sources meant a package could not fully describe its own look.
            public static final FloatSetting JITTER_SIGN_X =
                    finiteFloat("caustica.rt.jitterSignX", "composite.jitter-sign-x", 1.0f);
            public static final FloatSetting JITTER_SIGN_Y =
                    finiteFloat("caustica.rt.jitterSignY", "composite.jitter-sign-y", -1.0f);

            private Composite() {
            }
        }

        /**
         * Fast-forward animations for the moment the dimension's day clock jumps: a time-of-day command
         * or a sleep skip snaps the sun and the sky to the new time, so racing the weather and the plants
         * for a second or two makes the jump read as time passing instead of as a teleport. Each channel
         * owns an accumulator and a switch, all read per frame, so they can be tried independently.
         */
        public static final class TimeWarp {
            public static final BooleanSetting CLOUDS =
                    bool("caustica.rt.timeWarpClouds", "time-warp.clouds", true);
            public static final BooleanSetting WATER =
                    bool("caustica.rt.timeWarpWater", "time-warp.water", true);
            public static final BooleanSetting FOLIAGE =
                    bool("caustica.rt.timeWarpFoliage", "time-warp.foliage", true);

            private TimeWarp() {
            }
        }

        /**
         * Clouds and air fog: a volumetric cumulus deck on the atmosphere renderer's cloud model
         * (shape/detail noise, regional coverage, per-type height gradients, cone-sampled light
         * march), plus the uniform height fog and the patchy "sea of clouds" band from
         * Caustica-Horizon. The shaders are in itrp_volume.slang.
         *
         * <p>The deck has a second, cheaper face: {@link #CLOUD_FLAT}, which traces the vanilla cloud
         * layer as a slab of 4-block boxes and shades them from the sky, so the whole layer costs one or
         * two cell tests instead of a march. It reads the deck's coverage, rain coverage and noise
         * scale; every dial that only bounds the march, the medium or the deck's own height is inert.
         *
         * <p>The flat cloud layer is the default; cloud mode 0 compiles the cloud work out of the raygen
         * and the height fog ships off, so turning both off traces the sky as the vanilla renderer left
         * it. The numbers below are the authored values a frame uses.
         */
        public static final class Volume {
            /** No cloud work at all; the sky is bit-identical to one without a cloud layer. */
            public static final int CLOUD_OFF = 0;
            /** The volumetric cumulus deck. */
            public static final int CLOUD_MARCHED = 1;
            /**
             * Vanilla's cloud layer as the boxes it is drawn from: 12-block cells, 4 blocks tall, at
             * vanilla's own height, shaded per face. There is no medium, so a ray meets its cell after
             * one or two tests instead of a march, and the picture is the one the vanilla renderer draws.
             */
            public static final int CLOUD_FLAT = 2;

            /**
             * Which layer renders. The mode rides the frame flags (bits 21-22), so a mode-0 frame
             * selects the raygen records with the cloud code compiled out, while a flat frame reaches
             * the sky's plane path instead of the deck's march.
             */
            public static final IntSetting CLOUD_MODE =
                    clampedInt("caustica.rt.clouds.mode", "volume.cloud-mode", CLOUD_FLAT,
                            CLOUD_OFF, CLOUD_FLAT);
            /**
             * The quality preset (0 Off .. 4 Ultra). It is a trigger, not a stored tier: changing it
             * writes {@link #CLOUD_MODE}, {@link #VOL_QUALITY} and {@link #FOG_ENABLED} through
             * {@code CausticaSettings.afterChange}, and the row reads its label back from those three
             * (see {@link #currentTier}), so editing any individual control shows "Custom" rather than
             * pretending the preset still holds.
             */
            public static final IntSetting QUALITY =
                    clampedInt("caustica.rt.volume.quality", "volume.quality", 2, 0, 4);
            /** Wind speed multiplier of the marched deck: how fast its field drifts through the world. */
            public static final FloatSetting CLOUD_SPEED =
                    clampedFloat("caustica.rt.clouds.speed", "volume.cloud-speed",
                            0.5f, 0.0f, 3.0f);
            /**
             * Wind speed multiplier of the flat box layer, independent of {@link #CLOUD_SPEED}. Its grid
             * slides along the same wind the deck follows, so the boxes travel across the sky; the two
             * modes can be paced separately.
             */
            public static final FloatSetting CLOUD_FLAT_SPEED =
                    clampedFloat("caustica.rt.clouds.flatSpeed", "volume.cloud-flat-speed",
                            0.3f, 0.0f, 3.0f);
            /**
             * Shape-evolution multiplier of both cloud layers: how fast the noise volumes scroll through
             * their own height axis, which is what makes the cloud shapes change. 0 freezes them and
             * leaves the wind transporting a static pattern; the drift speeds stay independent of it.
             */
            public static final FloatSetting CLOUD_EVOLUTION =
                    clampedFloat("caustica.rt.clouds.evolution", "volume.cloud-evolution",
                            0.1f, 0.0f, 3.0f);
            /** How strongly rain thickens and closes the deck, 0..1. */
            public static final FloatSetting CLOUD_RAIN =
                    clampedFloat("caustica.rt.clouds.rain", "volume.cloud-rain",
                            0.7f, 0.0f, 1.0f);
            /**
             * Whether the deck shadows the sun. Off leaves block lights and skylight untouched and
             * removes the cloud sample from every NEE site and fog sun leg.
             */
            public static final BooleanSetting CLOUD_SHADOW =
                    bool("caustica.rt.clouds.shadow", "volume.cloud-shadow", true);
            /**
             * Walk the marched deck once per 2x2 block and let the sky miss read that image back on the
             * camera segment, instead of marching the deck at every camera miss. A quarter of the camera
             * ray's deck work for a picture the deck's own softness hides; every other ray — reflections,
             * diffuse continuations — keeps its own march. Inert unless the layer is the marched deck.
             */
            public static final BooleanSetting CLOUD_HALF_RES =
                    bool("caustica.rt.clouds.halfRes", "volume.cloud-half-res", false);

            // ---- The marched deck's option set. ----
            /** Absolute base altitude of the marched deck (blocks); the flat layer ignores it and sits at 192. */
            public static final FloatSetting VOL_ALTITUDE =
                    clampedFloat("caustica.rt.clouds.volAltitude", "volume.cloud-vol-altitude",
                            1200.0f, 100.0f, 3000.0f);
            /** Deck thickness (blocks). */
            public static final FloatSetting VOL_THICKNESS =
                    clampedFloat("caustica.rt.clouds.volThickness", "volume.cloud-vol-thickness",
                            300.0f, 100.0f, 3000.0f);
            /** Clear-sky coverage of the deck, 0..1 (higher fills more sky). */
            public static final FloatSetting VOL_COVERAGE =
                    clampedFloat("caustica.rt.clouds.volCoverage", "volume.cloud-vol-coverage",
                            0.35f, 0.05f, 0.98f);
            /** Rain coverage of the deck, 0..1. */
            public static final FloatSetting VOL_RAIN_COVERAGE =
                    clampedFloat("caustica.rt.clouds.volRainCoverage", "volume.cloud-vol-rain-coverage",
                            0.96f, 0.05f, 0.98f);
            /** Density multiplier of the marched deck. */
            public static final FloatSetting VOL_DENSITY =
                    clampedFloat("caustica.rt.clouds.volDensity", "volume.cloud-vol-density",
                            1.36f, 0.01f, 3.0f);
            /** Noise scale multiplier of the marched deck. */
            public static final FloatSetting VOL_SCALE =
                    clampedFloat("caustica.rt.clouds.volScale", "volume.cloud-vol-scale",
                            1.7f, 0.1f, 3.0f);
            /** Sunlight strength of the marched deck, clear sky. */
            public static final FloatSetting VOL_SUNLIGHT =
                    clampedFloat("caustica.rt.clouds.volSunlight", "volume.cloud-vol-sunlight",
                            8.0f, 0.0f, 8.0f);
            /** Rain density override; 0 keeps the clear-sky value. */
            public static final FloatSetting VOL_RAIN_DENSITY =
                    clampedFloat("caustica.rt.clouds.volRainDensity", "volume.cloud-vol-rain-density",
                            0.0f, 0.0f, 4.0f);
            /** Rain scale override; 0 keeps the clear-sky value. */
            public static final FloatSetting VOL_RAIN_SCALE =
                    clampedFloat("caustica.rt.clouds.volRainScale", "volume.cloud-vol-rain-scale",
                            0.0f, 0.0f, 4.0f);
            /** Sunlight strength of the marched deck in rain. */
            public static final FloatSetting VOL_RAIN_SUNLIGHT =
                    clampedFloat("caustica.rt.clouds.volRainSunlight", "volume.cloud-vol-rain-sunlight",
                            0.4f, 0.0f, 8.0f);
            /** Skylight strength of the marched deck. */
            public static final FloatSetting VOL_SKYLIGHT =
                    clampedFloat("caustica.rt.clouds.volSkylight", "volume.cloud-vol-skylight",
                            1.0f, 0.0f, 4.0f);
            /** Base shape-noise frequency in XZ (tiles per scaled block); the vertical axis spans the deck. */
            public static final FloatSetting VOL_BASE_NOISE =
                    clampedFloat("caustica.rt.clouds.volBaseNoise", "volume.cloud-vol-base-noise",
                            0.0007f, 0.0001f, 0.005f);
            /** Detail-noise frequency in XZ (tiles per scaled block); the vertical axis spans the deck. */
            public static final FloatSetting VOL_DETAIL_NOISE =
                    clampedFloat("caustica.rt.clouds.volDetailNoise", "volume.cloud-vol-detail-noise",
                            0.007f, 0.001f, 0.05f);
            /** Strength of the detail erosion. */
            public static final FloatSetting VOL_DETAIL_STRENGTH =
                    clampedFloat("caustica.rt.clouds.volDetailStrength", "volume.cloud-vol-detail-strength",
                            2.6f, 0.0f, 3.0f);
            /** Offset of the low-frequency coverage field. */
            public static final FloatSetting VOL_COVERAGE_OFFSET =
                    clampedFloat("caustica.rt.clouds.volCoverageOffset", "volume.cloud-vol-coverage-offset",
                            0.68f, 0.0f, 1.0f);
            /** Step-budget multiplier: the deck's quality dial (the camera march's sample count). */
            public static final FloatSetting VOL_QUALITY =
                    clampedFloat("caustica.rt.clouds.volQuality", "volume.cloud-vol-quality",
                            0.4f, 0.4f, 3.0f);
            /**
             * Far end of the deck's march, in blocks: a camera ray stops walking the deck after this
             * distance even where the shell above it reaches further. A ray at the horizon can cross a
             * hundred kilometres of deck, so cutting the far end is the cheapest way to buy frame time,
             * and what it costs is the horizon's cloud wall.
             */
            public static final FloatSetting VOL_MAX_MARCH =
                    clampedFloat("caustica.rt.clouds.volMaxMarch", "volume.cloud-vol-max-march",
                            1000.0f, 1000.0f, 20000.0f);
            /**
             * Empty-space step multiplier: air the deck does not fill is crossed this many small steps at
             * a time, and the march drops back to single steps once density appears. The shortcut is only
             * paid where nothing was found, so rising it leaves the cloud bodies alone; what it can miss is
             * a wisp thinner than one large step passing between two samples, and 1 turns it off.
             */
            public static final FloatSetting VOL_EMPTY_STEP =
                    clampedFloat("caustica.rt.clouds.volEmptyStep", "volume.cloud-vol-empty-step",
                            2.0f, 1.0f, 8.0f);

            /**
             * Master switch of the air fog: the uniform height fog plus, if {@link #FOG_LAYER} is above
             * zero, the patchy band. Requires a dimension with sky light — the fog's ambient term is the
             * sky dome, which has no meaning where the sky does not light the world.
             */
            public static final BooleanSetting FOG_ENABLED =
                    bool("caustica.rt.fog.enabled", "volume.fog", false);
            /**
             * Multiplier on the uniform fog's base density (the reference is 0.0006/block at sea level,
             * thinning with height). 0 leaves only the patchy band and the sky's own haze.
             */
            public static final FloatSetting FOG_BASE =
                    clampedFloat("caustica.rt.fog.base", "volume.fog-base", 0.3f, 0.0f, 1.0f);
            /** Height falloff of the uniform fog (blocks): density drops by e every this many blocks. */
            public static final FloatSetting FOG_HEIGHT =
                    clampedFloat("caustica.rt.fog.height", "volume.fog-height", 24.0f, 16.0f, 256.0f);
            /**
             * Switch for the weather's own haze: the rain's aerial perspective and the extra thickness it
             * gives the uniform fog. Independent of {@link #FOG_ENABLED}, because the aerial perspective
             * needs no height fog; {@link #FOG_RAIN} scales everything this switch turns on.
             */
            public static final BooleanSetting RAIN_FOG_ENABLED =
                    bool("caustica.rt.fog.rainEnabled", "volume.rain-fog", false);
            /**
             * Gain on the rain fog that {@link #RAIN_FOG_ENABLED} switches: the rain's aerial perspective
             * and how much it thickens the uniform fog. The two are one dial because they are one
             * perception — a downpour closing the view in. {@code 0} makes the weather's haze inert
             * without moving the switch.
             */
            public static final FloatSetting FOG_RAIN =
                    clampedFloat("caustica.rt.fog.rain", "volume.fog-rain", 0.0f, 0.0f, 4.0f);
            /** Strength of the far-distance sky haze that distant terrain fades into. */
            public static final FloatSetting FOG_HAZE =
                    clampedFloat("caustica.rt.fog.haze", "volume.fog-haze", 1.0f, 0.0f, 2.0f);
            /** Gain on the sun's in-scatter through the uniform fog. */
            public static final FloatSetting FOG_SUN =
                    clampedFloat("caustica.rt.fog.sun", "volume.fog-sun", 1.0f, 0.0f, 8.0f);
            /**
             * Strength of the patchy band between {@link #FOG_LAYER_BOTTOM} and {@link #FOG_LAYER_TOP}.
             * 0 is off; the ITRP look runs it at 1 with the band low enough to read as ground mist.
             */
            public static final FloatSetting FOG_LAYER =
                    clampedFloat("caustica.rt.fog.layer", "volume.fog-layer", 0.0f, 0.0f, 4.0f);
            /** Absolute Y of the band's lower cutoff. */
            public static final FloatSetting FOG_LAYER_BOTTOM =
                    clampedFloat("caustica.rt.fog.layerBottom", "volume.fog-layer-bottom",
                            30.0f, -64.0f, 320.0f);
            /** Absolute Y of the band's densest height. */
            public static final FloatSetting FOG_LAYER_TOP =
                    clampedFloat("caustica.rt.fog.layerTop", "volume.fog-layer-top",
                            100.0f, -64.0f, 320.0f);
            /** How many blocks the band takes to fade above its centre. */
            public static final FloatSetting FOG_LAYER_FALLOFF =
                    clampedFloat("caustica.rt.fog.layerFalloff", "volume.fog-layer-falloff",
                            40.0f, 1.0f, 100.0f);
            /** Patch coverage of the band's noise field, 0..1. */
            public static final FloatSetting FOG_LAYER_COVERAGE =
                    clampedFloat("caustica.rt.fog.layerCoverage", "volume.fog-layer-coverage",
                            0.6f, 0.0f, 1.0f);
            /** Ambient (sky) gain on the band's in-scatter. */
            public static final FloatSetting FOG_LAYER_LIGHT =
                    clampedFloat("caustica.rt.fog.layerLight", "volume.fog-layer-light",
                            1.0f, 0.0f, 10.0f);
            /** Sun gain on the band's in-scatter. */
            public static final FloatSetting FOG_LAYER_SUN =
                    clampedFloat("caustica.rt.fog.layerSun", "volume.fog-layer-sun",
                            1.0f, 0.0f, 5.0f);
            /** Self-absorption of the band: higher values keep the sun out of thick wisps. */
            public static final FloatSetting FOG_LAYER_ABSORB =
                    clampedFloat("caustica.rt.fog.layerAbsorb", "volume.fog-layer-absorb",
                            1.0f, 0.1f, 10.0f);
            /** Even veil inside the band, 0..1: blends a distant background into the haze. */
            public static final FloatSetting FOG_LAYER_VEIL =
                    clampedFloat("caustica.rt.fog.layerVeil", "volume.fog-layer-veil",
                            0.0f, 0.0f, 1.0f);
            /**
             * Steps in the patchy band's march. The band is the only part of the fog that marches — the
             * uniform fog is one sampled scatter point per segment — so its cost is this number times two
             * value-noise fetches. A low count reads as thicker, more continuous banks; a high one
             * separates the wisps but resolves their edges against the sky.
             */
            public static final IntSetting FOG_LAYER_STEPS =
                    clampedInt("caustica.rt.fog.layerSteps", "volume.fog-layer-steps", 12, 2, 32);
            /**
             * Sky samples folded into the uniform fog's horizon average. Every fogged segment reads this
             * ring to find the colour it fades toward, so it multiplies with the segment count rather than
             * with distance; fewer samples keep the average's brightness but coarsen its colour, which
             * shows as a faint banding in a sunset haze.
             */
            public static final IntSetting FOG_HAZE_SAMPLES =
                    clampedInt("caustica.rt.fog.hazeSamples", "volume.fog-haze-samples", 8, 2, 16);

            // ---- The render edge's fade (volume.slang). Not a medium: a blend toward the sky. ----
            public static final BooleanSetting EDGE_FADE_ENABLED =
                    bool("caustica.rt.volume.edgeFade", "volume.edge-fade", false);
            /** Coverage the fade reaches at the end of its band, 0..1. */
            public static final FloatSetting EDGE_FADE_OPACITY =
                    clampedFloat("caustica.rt.volume.edgeFadeOpacity", "volume.edge-fade-opacity",
                            0.30f, 0.0f, 1.0f);
            /** Fraction of the render distance that stays untouched before the fade begins, 0..0.95. */
            public static final FloatSetting EDGE_FADE_START =
                    clampedFloat("caustica.rt.volume.edgeFadeStart", "volume.edge-fade-start",
                            0.95f, 0.0f, 0.95f);

            /**
             * What one tier turns on, and the numbers it writes where it differs from the defaults. Pure
             * and separate from {@link #applyQuality} so the table can be reasoned about (and tested)
             * without a settings store behind it.
             *
             * <p>The thresholds climb one effect at a time: above Off the marched deck comes back, the air
             * fog comes on with it, and each tier above Low raises the deck's step budget. Past 1.5 the
             * extra steps stop changing the image, so High and Ultra buy headroom for heavy weather.
             */
            public record QualityTier(int cloudMode, float volQuality, boolean fog) {
            }

            public static QualityTier qualityTier(int tier) {
                int t = Math.clamp(tier, 0, 4);
                return new QualityTier(
                        t >= 1 ? CLOUD_MARCHED : CLOUD_OFF,
                        switch (t) {
                            case 0, 1 -> 1.0f;
                            case 2 -> 1.5f;
                            case 3 -> 2.0f;
                            default -> 3.0f;
                        },
                        t >= 1);
            }

            /**
             * The tier whose numbers the individual controls currently hold, or -1 when they spell no
             * tier at all. This is what the preset row shows, so the label is a readback of the page
             * rather than a memory of the last click.
             */
            public static int currentTier() {
                for (int tier = 0; tier <= 4; tier++) {
                    QualityTier q = qualityTier(tier);
                    if (q.cloudMode() == CLOUD_MODE.value()
                            && Math.abs(q.volQuality() - VOL_QUALITY.value()) < 1.0e-4f
                            && q.fog() == FOG_ENABLED.value()) {
                        return tier;
                    }
                }
                return -1;
            }

            /**
             * The one option whose value means "write these other ones". It is a write rather than a
             * multiplier: afterwards the individual controls hold the tier's numbers and are the truth.
             */
            public static void applyQuality(int tier) {
                QualityTier q = qualityTier(tier);
                CLOUD_MODE.set(q.cloudMode());
                VOL_QUALITY.set(q.volQuality());
                FOG_ENABLED.set(q.fog());
            }

            private Volume() {
            }
        }

        /**
         * Material response: how much of what a surface's own textures say about it the renderer honours.
         *
         * <p>These sit above the individual LabPBR channels so a player can isolate one channel against the
         * rest — a pack's emissive map against the block light around it, or porosity against wetness —
         * without editing the pack. The texture channels are honoured by default; the two optional
         * parallax passes, height-map self-shadowing and entity height fields, start off.
         */
        public static final class Materials {
            /**
             * Ceiling on the per-hit parallax march's layer budget, in steps. The march derives its own
             * count from how far the displaced texel has to travel and caps it here, so this is the height
             * fetch count a frame pays for: higher resolves steeper views, lower is cheaper.
             */
            public static final IntSetting PARALLAX_LAYERS =
                    clampedInt("caustica.rt.materials.parallaxLayers", "materials.parallax-layers",
                            8, 8, 64);
            /**
             * How a displaced texel is turned into a position, as PARALLAX_STYLE_* below.
             *
             * <p>Sharp snaps the offset onto the shading texel grid once it spans a whole texel and orients
             * the band a step uncovers as a wall, so authored hard edges — plank grooves, brick bevels, cut
             * stone — read as cut geometry. Smooth keeps the offset continuous and reads the height field a
             * mip coarser, so the same relief reads as a rounded bevel carried by the material's own normal
             * map instead of a stair. Smooth costs the displacement of detail thinner than that mip.
             */
            public static final IntSetting PARALLAX_STYLE =
                    clampedInt("caustica.rt.materials.parallaxStyle", "materials.parallax-style",
                            Materials.PARALLAX_STYLE_SHARP, Materials.PARALLAX_STYLE_SMOOTH,
                            Materials.PARALLAX_STYLE_SHARP);
            /**
             * Shadow a height-mapped surface with its own relief: the march walks from the displaced texel
             * toward the sun through the same height field, so a groove the light cannot reach into
             * darkens. Only surfaces that already carry a height field pay for it, and only on the texels
             * the base march actually displaced.
             */
            public static final BooleanSetting PARALLAX_SHADOW =
                    bool("caustica.rt.materials.parallaxShadow", "materials.parallax-shadow", true);
            /** Run height-field parallax on entities as well as on terrain. */
            public static final BooleanSetting ENTITY_PARALLAX =
                    bool("caustica.rt.materials.entityParallax", "materials.entity-parallax", false);
            /** Honour the emissiveness a pack authored in its own specular map (_s alpha). */
            public static final BooleanSetting TEXTURE_EMISSION =
                    bool("caustica.rt.materials.textureEmission", "materials.texture-emission", true);
            /**
             * Honour emission authored by block state and block light instead of by a texture: a glowing
             * block state, and the light level a block model's cutout/translucent quads carry.
             */
            public static final BooleanSetting BLOCK_EMISSION =
                    bool("caustica.rt.materials.blockEmission", "materials.block-emission", true);
            /** Honour labPBR subsurface scattering (_s blue above the porosity split). */
            public static final BooleanSetting SUBSURFACE =
                    bool("caustica.rt.materials.subsurface", "materials.subsurface", true);
            /**
             * Honour labPBR porosity (_s blue at or below the porosity split). Porosity is what lets a wet
             * surface absorb water and darken, so switching it off keeps the wet sheen and drops the
             * absorption — the difference between "the world is wet" and "this material drinks it".
             */
            public static final BooleanSetting POROSITY =
                    bool("caustica.rt.materials.porosity", "materials.porosity", true);
            /**
             * Multiplier on every opaque surface's specular reflectance (F0): the strength of the
             * highlight and reflection the sun, moon, block lights and the traced world leave on
             * terrain, entities and distant LOD. 1 keeps the F0 a LabPBR pack or the block heuristic
             * authored, 2 doubles it, and each channel is clamped to a perfect mirror. The diffuse
             * colour is untouched, but the mirror lobe's share of the total reflection grows with it.
             * Glass and water keep their own Fresnel interfaces.
             */
            public static final FloatSetting SPECULAR_REFLECTION =
                    clampedFloat("caustica.rt.materials.specularReflection", "materials.specular-reflection",
                            2.0f, 0.0f, 4.0f);
            /**
             * How tightly an opaque surface's specular highlight and reflection focus, as a divisor on
             * its GGX roughness alpha: 1 keeps the authored roughness, 1.5 makes the lobe 1.5 times
             * narrower and brighter, 0.25 spreads it almost to a matte finish. Applied alongside
             * {@link #SPECULAR_REFLECTION} to the same opaque surfaces.
             */
            public static final FloatSetting SPECULAR_GLOSS =
                    clampedFloat("caustica.rt.materials.specularGloss", "materials.specular-gloss",
                            1.5f, 0.25f, 4.0f);
            /**
             * Strength of the single-bounce mirror light path: sunlight or moonlight reflected once
             * off a near-mirror surface (polished metal or stone, glass, water) onto nearby surfaces.
             * 0 disables the extra probe rays, 1 is the physically scaled response, and higher values
             * exaggerate the bounce light. Mirror surfaces themselves use the same specular reflection
             * and gloss dials as every other opaque material.
             */
            public static final FloatSetting MIRROR_BOUNCE =
                    clampedFloat("caustica.rt.materials.mirrorBounce", "materials.mirror-bounce",
                            1.0f, 0.0f, 4.0f);

            // The push-constant bit each switch occupies, mirroring MATERIAL_TOGGLE_* in world_common.slang.
            // RtMaterialLayoutTest checks these against the shader source, since the shader's copy is the
            // one that interprets them.
            public static final int TOGGLE_TEXTURE_EMISSION = 1;
            public static final int TOGGLE_BLOCK_EMISSION = 2;
            public static final int TOGGLE_SUBSURFACE = 4;
            public static final int TOGGLE_POROSITY = 8;
            public static final int TOGGLE_ENTITY_PARALLAX = 16;
            public static final int TOGGLE_PARALLAX_SHADOW = 32;

            // Values of PARALLAX_STYLE, mirroring PARALLAX_STYLE_* in world_common.slang.
            public static final int PARALLAX_STYLE_SMOOTH = 0;
            public static final int PARALLAX_STYLE_SHARP = 1;
            /** The two styles the control cycles, in the order it cycles them. */
            public static final List<Integer> PARALLAX_STYLES =
                    List.of(PARALLAX_STYLE_SMOOTH, PARALLAX_STYLE_SHARP);

            private Materials() {
            }
        }

        public static final class Sky {
            /**
             * Draw the sun the way vanilla does: the resource pack's own sprite, painted across a gnomonic
             * square about 33 degrees wide. Off substitutes a circular disc at the angular radius the
             * lighting already uses, so the drawn body and the penumbra it casts stop disagreeing.
             */
            public static final BooleanSetting VANILLA_SUN =
                    bool("caustica.rt.vanillaSun", "sky.vanilla-sun", false);
            /**
             * The same choice for the moon. Off renders a sphere rather than a sprite: the terminator, and
             * therefore the phase, comes out of the sun direction instead of being read from a texture.
             */
            public static final BooleanSetting VANILLA_MOON =
                    bool("caustica.rt.vanillaMoon", "sky.vanilla-moon", false);
            /**
             * Draw aurora curtains over a snowy night. The gate is the camera biome's precipitation type:
             * SNOW is a property of the biome's temperature, so it stays true through a clear night and
             * the curtains do not wait for a storm. They fade in through civil twilight, follow the sky's
             * weather dimming, and are evaluated as an emissive sky layer so the cloud deck still occludes
             * them. A snowfield under them also receives their green through the diffuse sky basis.
             */
            public static final BooleanSetting AURORA =
                    bool("caustica.rt.aurora", "sky.aurora", true);
            /**
             * How strongly rain and thunder dim the sky and the light it delivers, 0..1. 1 follows
             * vanilla's own curve (each weather level removes up to 5/16 of the sky light, with the
             * lightmap's 20% floor); 0 leaves the atmosphere clear above a storm. The cloud deck has
             * its own rain response, so this dial is what makes the rain itself close the light down
             * even when no cloud is visible or the cloud feature is off.
             */
            public static final FloatSetting RAIN_SKY_DARKENING =
                    clampedFloat("caustica.rt.rainSkyDarkening", "sky.rain-darkening",
                            1.0f, 0.0f, 1.0f);
            /**
             * Draw falling weather while it precipitates: streaks where the biome's precipitation is
             * liquid, flakes where it freezes on the way down. Vanilla's own weather is cancelled along
             * with the rest of its rendering, so without this a storm darkens, wets and puddles the world
             * with nothing visibly falling. The pass closes where the biome never precipitates or the eye
             * is sheltered from the sky, and the Nether and the End have no weather at all.
             */
            public static final BooleanSetting RAIN_STREAKS =
                    bool("caustica.rt.rainStreaks", "sky.rain-streaks", true);
            /**
             * Drops in the field at full weather, over a disc about 22 blocks across around the player.
             * What the setting buys is how dense the weather reads, not how far it reaches: the disc is
             * fixed, so a low count is sparse rain in the same volume rather than rain confined to a
             * smaller one. Snow draws this count at a multiple, because a flake is a far smaller mark on
             * the screen than a streak.
             */
            public static final IntSetting RAIN_STREAK_DENSITY =
                    intAtLeast("caustica.rt.rainStreakDensity", "sky.rain-streak-density", 2000, 0);
            /**
             * Streak length in blocks: the motion blur a falling drop leaves over one frame. Longer
             * streaks read as heavier, faster rain; short ones read as a drizzle. Purely visual — the
             * speed the drops fall at is not a setting. Snow ignores it: a flake is a body rather than a
             * smear, so there is no length to draw.
             */
            public static final FloatSetting RAIN_STREAK_LENGTH =
                    clampedFloat("caustica.rt.rainStreakLength", "sky.rain-streak-length",
                            0.5f, 0.2f, 4.0f);
            /**
             * How strongly the drops read against the scene, 0..1. They are lit by the sky overhead, so
             * the weather is brightest at noon and nearly vanishes into an overcast night; this dial is
             * what makes that light visible at all, and 0 is the way to turn the field off without losing
             * the rest of the weather.
             */
            public static final FloatSetting RAIN_STREAK_BRIGHTNESS =
                    clampedFloat("caustica.rt.rainStreakBrightness", "sky.rain-streak-brightness",
                            0.8f, 0.0f, 1.0f);
            /**
             * Streak width across the fall direction, in blocks. About a centimetre and a half is a little
             * over a pixel at the far edge of the drop disc; the shader widens anything narrower than a
             * pixel back to its coverage, so this reads as the near-field thickness. Snow scales its
             * flake from the same value at a large multiple of it, since a flake drawn at a water drop's
             * thickness would be sub-pixel everywhere.
             */
            public static final FloatSetting RAIN_STREAK_WIDTH =
                    clampedFloat("caustica.rt.rainStreakWidth", "sky.rain-streak-width",
                            0.015f, 0.002f, 0.08f);
            /**
             * Horizontal wind speed the streaks fall through, in blocks per second. The streaks lean along
             * it and the drops drift with it, so the slant and the motion agree; 0 is vertical rain.
             */
            public static final FloatSetting RAIN_STREAK_WIND_SPEED =
                    clampedFloat("caustica.rt.rainStreakWindSpeed", "sky.rain-streak-wind-speed",
                            2.0f, 0.0f, 24.0f);
            /** Wind azimuth in degrees; 0 blows toward +X (east), the same axis the fog and cloud wind use. */
            public static final FloatSetting RAIN_STREAK_WIND_ANGLE =
                    clampedFloat("caustica.rt.rainStreakWindAngle", "sky.rain-streak-wind-angle",
                            0.0f, 0.0f, 360.0f);

            /**
             * Snowflake diameter across its camera-facing quad, in blocks. A flake is a body rather than a
             * smear, so this is the size of the whole mark: a few centimetres is a flake that still covers
             * a couple of texels at the edge of the drop disc, and anything above about ten is a chunk of
             * snow rather than a flake.
             */
            public static final FloatSetting SNOW_FLAKE_SIZE =
                    clampedFloat("caustica.rt.snowFlakeSize", "sky.snow-flake-size",
                            0.09f, 0.02f, 0.4f);
            /**
             * Flakes in the field at full weather, over the same disc the rain count uses. Snow wants a
             * far higher count than rain for the same reading: a streak is long enough to be seen across
             * the view, a flake past a few blocks is barely a texel.
             */
            public static final IntSetting SNOW_FLAKE_COUNT =
                    intAtLeast("caustica.rt.snowFlakeCount", "sky.snow-flake-count", 2000, 0);
            /**
             * How fast a flake falls, in blocks per second. Snow is carried down by the air rather than
             * dropped by gravity, so this is a fraction of the rain's fixed rate; at the rain's speed the
             * field reads as a white blizzard.
             */
            public static final FloatSetting SNOW_FALL_SPEED =
                    clampedFloat("caustica.rt.snowFallSpeed", "sky.snow-fall-speed",
                            1.7f, 0.2f, 8.0f);
            /**
             * How far a flake wanders from its line of fall, in blocks. Each flake swings on its own slow
             * orbit, and this is that orbit's radius: 0 drops every flake dead straight, which is what
             * separates snow from gravel falling.
             */
            public static final FloatSetting SNOW_SWIRL =
                    clampedFloat("caustica.rt.snowSwirl", "sky.snow-swirl",
                            0.45f, 0.0f, 2.0f);
            /**
             * How strongly the flakes read against the scene, 0..1, on the same footing as the rain's
             * brightness. A flake is lit by the sky overhead but has to be brighter than it to be seen
             * at all: at the rain's level a white speck over a blue sky is a slightly different blue.
             */
            public static final FloatSetting SNOW_BRIGHTNESS =
                    clampedFloat("caustica.rt.snowBrightness", "sky.snow-brightness",
                            0.8f, 0.0f, 1.0f);
            /**
             * Draw the rainbow a passing shower leaves behind. The bow appears once the falling rain
             * has eased and the sun is out behind the player, fades with the sun's elevation, and
             * dries away with the ground's wetness, so it is a memory of the weather rather than a
             * permanent fixture. Drawn by the sky itself, so a running still render captures it.
             */
            public static final BooleanSetting RAINBOW =
                    bool("caustica.rt.rainbow", "sky.rainbow", true);
            /**
             * Rain on the camera while liquid rain is falling on an unsheltered eye: drops slide down
             * the glass with thin trails and bend the scene behind them through their own lens
             * gradient, while a fine mist of beads breathes around them. Nothing is painted on top:
             * the picture itself is refracted, so it survives into still renders and dims with the
             * scene. 0 dries the lens.
             */
            public static final BooleanSetting SCREEN_DROPLETS =
                    bool("caustica.rt.screenDroplets", "sky.screen-droplets", true);

            /**
             * The exposure shift a storm asks for, in EV: how much darker the frame is <em>presented</em>
             * than the meter alone would make it, 0 at clear weather and negative in rain.
             *
             * <p>The dimming this mirrors is a uniform scale on every radiometric input, and a uniform
             * scale is exactly what auto-exposure removes: left to the meter, a storm and a clear sky
             * present the same picture. This is the part the eye does not adapt away — the same fraction
             * vanilla's own frame loses, because vanilla has no meter to renormalise it — and it is what
             * makes the weather read as weather. The curve's compensation is shifted by it, so it holds
             * for the whole frame rather than for any one surface.
             */
            public static float stormExposureStops(float rainLevel, float thunderLevel) {
                float rainDim = 1.0f - (5.0f / 16.0f) * Math.clamp(rainLevel, 0.0f, 1.0f);
                float thunderDim = 1.0f - (5.0f / 16.0f) * Math.clamp(thunderLevel, 0.0f, 1.0f);
                // The same curve sky.slang applies to the sky's radiometric inputs, already weighted by
                // the dial the player sees: the presented darkening tracks the light the frame loses.
                float dim = 0.8f * rainDim * thunderDim + 0.2f;
                float applied = 1.0f + RAIN_SKY_DARKENING.value() * (dim - 1.0f);
                return (float) (-Math.log(applied) / Math.log(2.0));
            }

            private Sky() {
            }
        }

        public static final class Terrain {
            // External keys retain their historical "per-tick" names for config compatibility; terrain
            // streaming is render-pass driven and these Java names reflect the actual scheduling unit.
            public static final IntSetting ASYNC_DISPATCH_PER_PASS =
                    intAtLeast("caustica.rt.asyncDispatchPerTick", "terrain.async-dispatch-per-tick", 32, 0);
            public static final IntSetting COMPLETION_RESULTS_PER_PASS =
                    intAtLeast("caustica.rt.sectionResultsPerTick", "terrain.section-results-per-tick", 32, 0);
            public static final IntSetting MAX_INFLIGHT_SECTIONS =
                    intAtLeast("caustica.rt.maxInflightSections", "terrain.max-inflight-sections", 32, 0);
            public static final IntSetting SECTION_TABLE_INITIAL_CAPACITY =
                    intAtLeast("caustica.rt.sectionTableInitialCapacity", "terrain.section-table-initial-capacity", 512, 1);
            public static final IntSetting REBASE_DISTANCE_BLOCKS =
                    intAtLeast("caustica.rt.rebaseDistanceBlocks", "terrain.rebase-distance-blocks", 128, 0);
            public static final BooleanSetting BLAS_COMPACTION =
                    bool("caustica.rt.blasCompaction", "terrain.blas-compaction", false);

            private Terrain() {
            }
        }

        /**
         * Wind sway for the traced foliage. Three rules mark a block's geometry as swayable: thin upright
         * vegetation whose model is made of vertical planes and which has no collision box — ferns,
         * flowers, crops, sugar cane, vines — plus two whitelists that answer "moves anyway" where the
         * shape test cannot see it: {@link net.minecraft.tags.BlockTags#LEAVES}, and short/tall grass,
         * whose models are picked per position. A plant stores each marked vertex's height up its own
         * plant as the bend weight, and its phase keyed to the block it stands on so its own cross planes
         * lean together; a leaf block stores a weight of 1 and a phase keyed to the vertex, so a canopy
         * deforms as one continuous field. A section's cutout triangles then live in their own acceleration
         * structure so they can be rewritten without touching the world's static geometry; see
         * {@code RtFoliageSway}.
         */
        public static final class Foliage {
            public static final BooleanSetting SWAY_ENABLED =
                    bool("caustica.rt.foliageSway", "foliage.sway", true);
            /**
             * Tip throw of the bend, in percent of a quarter block: 100 moves the top of a plant by
             * 0.25 blocks at the peak of the gust. The weight ramps with height up the plant, so a
             * crop's lower half barely moves; leaves take the full weight, because a leaf cube has to
             * stay a cube or the canopy would crack open between blocks.
             */
            public static final FloatSetting SWAY_STRENGTH =
                    clampedFloat("caustica.rt.foliageSwayStrength", "foliage.sway-strength", 0.4f, 0f, 1f);
            /**
             * Seconds for one full swing. A gust is one slow cycle with two faster ripples riding on
             * it, so this is the period a plant visibly returns in; shorter reads as a stiffer breeze.
             */
            public static final FloatSetting SWAY_PERIOD =
                    clampedFloat("caustica.rt.foliageSwayPeriod", "foliage.sway-period", 4.0f, 0.2f, 4f);
            /**
             * How far from the camera a section keeps its plants in motion, in blocks. Every section
             * inside this radius rebuilds its foliage acceleration structure each frame, so this is
             * the dial that costs frame time; past it the plants are the static geometry they were
             * meshed as.
             */
            public static final IntSetting SWAY_RADIUS =
                    clampedInt("caustica.rt.foliageSwayRadius", "foliage.sway-radius", 24, 0, 96);

            private Foliage() {
            }

            /**
             * The bend's peak throw in blocks for a fully weighted vertex, or zero when sway is switched
             * off. Everything downstream treats a zero throw as "no wind": sections go back to the
             * geometry they were meshed with and their motion lanes are cleared.
             */
            public static float swayThrow() {
                return SWAY_ENABLED.value() ? SWAY_STRENGTH.value() * 0.25f : 0f;
            }
        }

        /**
         * Distant Horizons LOD integration. When the DH mod is installed, the far terrain it has already
         * built is traced as its own exact rectangles, so the world does not end at the render distance.
         * All of this is inert without DH present.
         */
        public static final class Dh {
            /**
             * Master switch. Requires the Distant Horizons mod; when it is absent every other setting
             * here does nothing and the renderer behaves as if this group did not exist.
             */
            public static final BooleanSetting LOD_ENABLED =
                    bool("caustica.rt.dhLod", "dh.lod", true);
            /**
             * How far the LOD field extends from the player, in blocks. 0 keeps every section DH still
             * asks for, so raising DH's own render distance extends the traced horizon with it. A lower
             * value stops admitting sections past that distance, which trades horizon for VRAM. A
             * non-zero cap is also the end the LOD field's own fade dissolves (dh.lod-fade): an uncapped
             * field has no end the CPU can name, so that fade stays off.
             */
            public static final IntSetting MAX_DISTANCE =
                    intAtLeast("caustica.rt.dhLodMaxDistance", "dh.lod-max-distance", 4096, 0);
            /**
             * The LOD field's own far fade: dissolves the far end of the traced Distant Horizons field
             * toward the sky. Independent of the render edge's fade (volume.edge-fade) in every dial — that
             * one only touches the traced world inside the render distance, this one only touches LOD
             * rectangles beyond it.
             */
            public static final BooleanSetting LOD_FADE_ENABLED =
                    bool("caustica.rt.dhLodFade", "dh.lod-fade", true);
            /** Coverage the LOD fade reaches at dh.lod-max-distance, 0..1. */
            public static final FloatSetting LOD_FADE_OPACITY =
                    clampedFloat("caustica.rt.dhLodFadeOpacity", "dh.lod-fade-opacity", 0.8f, 0.0f, 1.0f);
            /**
             * Where the LOD fade begins, in blocks from the eye. The band still ends at
             * dh.lod-max-distance, so this is how much of the far field stays solid. It is held at or
             * beyond the render distance — the LOD fade never reaches inside the radius the render edge's
             * fade owns — and at or below the cap, where it collapses to nothing.
             */
            public static final IntSetting LOD_FADE_START =
                    intAtLeast("caustica.rt.dhLodFadeStart", "dh.lod-fade-start", 0, 0);
            /**
             * Distant lamps, windows and lava sheets at night. DH reports both a per-quad material class
             * and a per-face block-light level; off drops both, which leaves the far field unlit by
             * emissives — slightly flatter at night, but never wrong.
             */
            public static final BooleanSetting EMISSIVE =
                    bool("caustica.rt.dhLodEmissive", "dh.lod-emissive", true);
            /**
             * Use DH's own block-ratio atlas so a far LOD face carries the block's texture instead of one
             * average colour. Off keeps the flat colour; it is also the fallback when DH's atlas is
             * unavailable for the installed version.
             */
            public static final BooleanSetting TEXTURES =
                    bool("caustica.rt.dhLodTextures", "dh.lod-textures", true);

            private Dh() {
            }
        }

        /** RIS block-emitter lights. {@code ris-candidates = 0}, the default, disables everything. */
        public static final class Lights {
            /**
             * RIS candidate count M per diffuse vertex. Read per frame from the push constants, so a
             * change takes effect on the next frame — including from zero: every section carries its
             * emitter records and NEE membership from the mesher, and the terrain publishes the light
             * hierarchy only while this is above zero. Switching emitter NEE on therefore publishes the
             * already-resident sections instead of waiting for them to be re-meshed.
             */
            public static final IntSetting RIS_CANDIDATES =
                    clampedInt("caustica.rt.risCandidates", "lights.ris-candidates", 0, 0, 16);
            /**
             * Emitters whose emissive footprint covers less than this fraction of their bounding rectangle
             * stay out of the light list and are gathered only on path hits: a thin sprite texel smeared
             * over a large rectangle would sample as a soft panel instead of a small bright one. Applied
             * when a section's records are collected, so a change reaches a section on its next mesh.
             */
            public static final FloatSetting MIN_FILL_RATIO =
                    finiteFloat("caustica.rt.lightMinFillRatio", "lights.min-fill-ratio", 0.0f);
            public static final BooleanSetting TEMPORAL_REUSE =
                    bool("caustica.rt.lightTemporalReuse", "lights.temporal-reuse", false);
            /**
             * How many effective samples one bounce-0 reservoir may accumulate before it stops admitting
             * history. This is the bias/variance dial of the temporal merge: at the candidate count the
             * merge contributes nothing and shading is single-frame only, and every step above narrows the
             * weight estimate while keeping the survivor's single shadow-ray test, which is what decides
             * whether reuse pays for itself against a temporal upscaler.
             */
            public static final IntSetting TEMPORAL_HISTORY =
                    clampedInt("caustica.rt.lightTemporalHistory", "lights.temporal-history", 24, 8, 256);
            /**
             * Replaces the spatial + two-layer temporal merge with a merge against this pixel's own
             * previous reservoir only, keeping this frame's survivor and a fixed 8-sample ceiling. Exists
             * as the simple reference the full merge can be judged against: nothing it produces depends on
             * a neighbouring texel. Honoured only while {@link #TEMPORAL_REUSE} is on, and read from the
             * frame flags, so it applies on the next frame.
             */
            public static final BooleanSetting SIMPLE_TEMPORAL_REUSE =
                    bool("caustica.rt.simpleTemporalReuse", "lights.simple-temporal-reuse", false);
            /**
             * Vertices at or beyond this indirect depth stop tracing the emitter shadow ray and treat the
             * sample as unoccluded. 0 keeps every ray; each step trades occlusion accuracy in the dimmer
             * indirect light for frame time.
             */
            public static final IntSetting SHADOW_SKIP_DEPTH =
                    clampedInt("caustica.rt.shadowSkipDepth", "lights.shadow-skip-depth", 0, 0, 16);
            /**
             * Budget the emitter candidates by shading depth: the first shaded surface draws the full
             * count, later surfaces a quarter of it, a path stops resampling emitters after the second
             * shaded surface, and a light-grid cell that proposes no light span skips the walk and its
             * shadow ray. Read from the frame flags, so it applies on the next frame. Off keeps a uniform
             * batch at every shaded surface.
             */
            public static final BooleanSetting RIS_TIERED =
                    bool("caustica.rt.risTiered", "lights.ris-tiered", false);
            /**
             * Keep the backup reservoir layer, whose only job is to spend a second shadow ray on a fully
             * occluded primary. Off drops the layer, its keep stream, its history images and that ray.
             * Read from the frame flags, so it applies on the next frame.
             */
            public static final BooleanSetting RIS_BACKUP_LAYER =
                    bool("caustica.rt.risBackupLayer", "lights.ris-backup-layer", false);
            /**
             * NVIDIA RTXDI's ReSTIR DI stages resample and shade the direct light the emitters cast onto
             * the visible surface, replacing this renderer's bounce-0 emitter RIS while it runs: its
             * reservoirs carry RTXDI's own history encoding and temporal reprojection. The stages compile
             * into a separate raygen, so a build without the RTXDI shader library silently keeps the
             * built-in estimator, and toggling this applies on the next frame.
             */
            public static final BooleanSetting RTXDI_DI =
                    bool("caustica.rt.rtxdi", "rtxdi.enabled", true);
            /**
             * Emitter candidates per pixel for the RTXDI initial reservoir. They are drawn from the same
             * section light grid and global alias table the built-in emitter RIS uses, so this trades
             * shadow rays for variance exactly like lights.ris-candidates does; the temporal and spatial
             * stages then amortise whatever survives across frames.
             */
            public static final IntSetting RTXDI_SAMPLES =
                    clampedInt("caustica.rt.rtxdiSamples", "rtxdi.samples", 12, 1, 32);
            /**
             * Replace the emitter sampler's two static distributions (the global power alias table and the
             * per-section distance-weighted one) with NEE-AT's baked pair: a global distribution over every
             * emitter that blends emitted power with the feedback lights accumulated on screen, and a
             * per-screen-tile distribution over the emitters that lit that tile last frame.
             *
             * <p>Only where candidates come from changes. The candidate is still weighted by the probability
             * the sampler reports for it, so the reservoir's estimate, its temporal and spatial reuse and
             * its shadow-ray shading are the same estimator as before. The distributions are rebuilt on the
             * GPU once per frame from the previous frame's results, so a change applies on the next frame
             * and needs no rebuild of the light hierarchy.
             *
             * <p>Requires {@link #RIS_CANDIDATES} above zero: NEE-AT changes that sampler's distributions,
             * it does not add a second one. Mutually exclusive with {@link #RTXDI_DI}, which owns the same
             * bounce-0 emitter term through its own raygen.
             */
            public static final BooleanSetting NEE_AT =
                    bool("caustica.rt.neeAt", "lights.nee-at", false);
            /**
             * Let NEE-AT sample the screen-tile distributions, not only the global one. The tiles are what
             * make the sampler propose lights that are local in the image rather than local in the world,
             * which is where most of its benefit comes from; off leaves the global distribution alone and
             * exists to separate that benefit from the cost of building the tiles.
             */
            public static final BooleanSetting NEE_AT_LOCAL =
                    bool("caustica.rt.neeAtLocal", "lights.nee-at-local", true);
            /**
             * How far the baked distributions follow the measured feedback instead of the emitter-power
             * prior, in percent. At 0 every distribution is the static power distribution and only the
             * tile membership of the local CDF differs from the built-in sampler; at 100 it follows
             * feedback alone, which converges faster but can over-commit to what one frame happened to see.
             */
            public static final IntSetting NEE_AT_FEEDBACK =
                    clampedInt("caustica.rt.neeAtFeedback", "lights.nee-at-feedback", 65, 0, 100);
            /**
             * Trace the indirect path for a subset of pixels and rebuild the full-resolution image with a
             * depth-aware upsample. 0 traces every pixel; 2 traces one pixel per 2x2 block; 3 traces two of
             * every three pixels per axis. The guides stay full resolution, so the upscaler still
             * reprojects and denoises a full-resolution image.
             */
            public static final IntSetting INDIRECT_SUBSAMPLE =
                    clampedInt("caustica.rt.indirectSubsample", "lights.indirect-subsample", 0, 0, 3);
            /**
             * Per-pixel adaptive samples for the indirect path. 0 keeps the composite spp; a positive cap
             * lets a pixel whose bounce-0 reservoir ended fully occluded climb one sample per frame up to
             * this many, and lets a pixel whose reservoir found light decay back to the base count. The
             * trigger is the same failure the backup layer is there to cover, so the extra samples buy
             * variance reduction exactly where the single-sample estimate is weakest.
             */
            public static final IntSetting ADAPTIVE_SPP =
                    clampedInt("caustica.rt.adaptiveSpp", "lights.adaptive-spp", 0, 0, 8);
            /**
             * Serve the indirect walk's second and later bounces from the camera-centred probe radiance
             * grid instead of tracing them. The probes are refreshed from the previous frame's visible
             * radiance, so the cache carries the low-frequency indirect light and the walk keeps its live
             * direct lighting; a miss or an unrefreshed neighbourhood falls back to the traced path.
             */
            public static final BooleanSetting RADIANCE_CACHE =
                    bool("caustica.rt.radianceCache", "lights.radiance-cache", false);
            public static final BooleanSetting STATS = bool("caustica.rt.lightStats", "lights.stats", false);
            public static final BooleanSetting DUMP = bool("caustica.rt.lightDump", "lights.dump", false);
            public static final IntSetting DUMP_RADIUS =
                    intAtLeast("caustica.rt.lightDumpRadius", "lights.dump-radius", 12, 1);

            private Lights() {
            }
        }

        public static final class Entities {
            public static final BooleanSetting ENABLED = bool("caustica.rt.entities", "entities.enabled", true);
            public static final BooleanSetting PARTICLES_ENABLED =
                    bool("caustica.rt.particles", "particles.enabled", true);
            public static final BooleanSetting GLOW_ENABLED =
                    bool("caustica.rt.glow", "entities.glow.enabled", true);
            public static final BooleanSetting NAME_TAGS_ENABLED =
                    bool("caustica.rt.nameTags", "entities.name-tags.enabled", true);
            /**
             * Traces the first-person camera owner for secondary rays (reflections/shadows/GI) so the
             * player sees themselves in water as others would; off excludes the body from every ray.
             * Primary rays never include it in first person either way.
             */
            public static final BooleanSetting SELF_ENABLED =
                    bool("caustica.rt.traceSelf", "entities.trace-self.enabled", true);
            /** Debug-only: render each model submission twice and require bitwise-identical CPU captures. */
            public static final BooleanSetting CAPTURE_PARITY =
                    bool("caustica.rt.entityCaptureParity", "entities.debug.capture-parity", false);
            public static final IntSetting MAX_ORDINARY_ENTITIES =
                    intAtLeast("caustica.rt.maxOrdinaryEntities", "entities.max-ordinary-entities", 1024, 0);
            public static final IntSetting MAX_BLOCK_ENTITIES =
                    intAtLeast("caustica.rt.maxBlockEntities", "entities.block-entities.max-entities", 1024, 0);
            public static final IntSetting MAX_PARTICLES =
                    intAtLeast("caustica.rt.maxParticles", "particles.max-particles", 1024, 0);
            public static final IntSetting BE_VIEW_CHUNKS =
                    intAtLeast("caustica.rt.beViewChunks", "entities.block-entities.view-chunks", 8, 0);
            public static final IntSetting BE_BUILDS_PER_FRAME =
                    intAtLeast("caustica.rt.beBuildsPerFrame", "entities.block-entities.builds-per-frame", 64, 0);
            public static final BooleanSetting REFIT_ENABLED =
                    bool("caustica.rt.entityRefit", "entities.refit.enabled", true);

            private Entities() {
            }

            public static int maxEntities() {
                // Saturating, not exact: the three settings are bounded individually, but their sum must
                // survive a hand-edited TOML with huge values, where addExact would throw on the render
                // path the first time it summed them.
                long total = (long) MAX_ORDINARY_ENTITIES.value() + MAX_BLOCK_ENTITIES.value()
                        + MAX_PARTICLES.value();
                return (int) Math.min(total, Integer.MAX_VALUE);
            }

            public static int entityListCapacity() {
                return Math.max(16, maxEntities());
            }

            public static int entityMapCapacity() {
                // Fastutil expected-size constructors apply their own load-factor headroom.
                return Math.max(16, MAX_ORDINARY_ENTITIES.value());
            }
        }

        public static final class EntityTextures {
            public static final IntSetting MAX_TEXTURES =
                    // 1024, not 256: a world full of item-frame maps, paintings and banners allocates one
                    // bindless slot per distinct texture (one map = one DynamicTexture), and 256 was
                    // exhaustible within seconds in a showcase world — after which every mob degraded.
                    // The recycleColdestSlot LRU bounds the damage, but a capacity that already covers the
                    // live working set keeps it from churning descriptor writes at all.
                    intAtLeast("caustica.rt.maxEntityTextures", "entities.textures.max-textures", 1024, 1);
            public static final BooleanSetting PBR = bool("caustica.rt.entityPbr", "entities.textures.pbr", true);

            private EntityTextures() {
            }
        }

        public static final class Overlay {
            public static final BooleanSetting BLOCK_OUTLINE_ENABLED =
                    bool("caustica.rt.blockOutline", "overlay.block-outline.enabled", true);

            private Overlay() {
            }
        }

        public static final class DlssRr {
            public static final BooleanSetting ENABLED = bool("caustica.rt.dlssRr", "dlss-rr.enabled", true);
            public static final IntSetting PRESET = intValue("caustica.rt.dlssRr.preset", "dlss-rr.preset", 6);

            /**
             * Caps isolated single-texel spikes in the traced frame before DLSS-RR reconstructs it: a texel
             * is pulled down to twice its 3x3 neighbourhood mean only when it is also brighter than every
             * neighbour, so clustered highlights and edges are untouched. A 1 spp frame in a dark scene is
             * exactly where that description fits a large share of texels — the relative noise there is well
             * over 100% — and every texel it catches loses its excess before the reconstructor averages it,
             * so the shadow tail collapses and specular surfaces that are made of isolated glints go dark.
             * Off hands the trace to DLSS-RR unmodified.
             */
            public static final BooleanSetting FIREFLY_CLAMP =
                    bool("caustica.rt.dlssRr.fireflyClamp", "dlss-rr.firefly-clamp", false);

            // NVSDK_NGX_PerfQuality_Value. Per NVIDIA's DLSS-RR programming guide, Ray Reconstruction only
            // supports Performance(0), Balanced(1), Quality(2), Ultra-Performance(3), and DLAA(5) —
            // Ultra Quality(4) is not a valid PerfQualityValue for RR (its optimal-settings query returns a
            // zeroed render size for it) and is deliberately excluded here.
            public static final List<Integer> QUALITY_STEPS = List.of(3, 0, 1, 2, 5);
            public static final IntSetting QUALITY =
                    intChoice("caustica.rt.dlssRr.quality", "dlss-rr.quality", 0, QUALITY_STEPS);

            private DlssRr() {
            }
        }

        /**
         * Frame generation: the extra-present loop plus whichever backend fills the generated frame.
         * Default off. A backend this hardware or driver cannot run reports itself unavailable and the
         * extra-present loop stays off; the rendered frame is still presented normally, and another
         * backend can be chosen at the next launch.
         */
        public static final class Fg {
            public static final String DLSS = "dlss";
            public static final String FSR = "fsr";
            public static final String SELF = "self";
            public static final String DUPLICATE = "duplicate";
            public static final List<String> BACKENDS = List.of(DLSS, FSR, SELF, DUPLICATE);

            public static final BooleanSetting ENABLED = bool("caustica.rt.fg", "frame-generation.enabled", false);
            public static final IntSetting MULTI_FRAME_COUNT =
                    intAtLeast("caustica.rt.fg.multiFrameCount", "frame-generation.multi-frame-count", 1, 1);
            public static final StringSetting BACKEND = string("caustica.rt.fg.backend",
                    "frame-generation.backend", FSR,
                    v -> BACKENDS.contains(v) ? v : FSR);
            public static final IntSetting DEBUG_VIEW =
                    intAtLeast("caustica.rt.fg.debugView", "frame-generation.debug-view", 0, 0);

            private Fg() {
            }
        }

        /**
         * NVIDIA Reflex ({@code VK_NV_low_latency2}). Default on; gated additionally by device support.
         * The renderer configures the swapchain latency mode, paces frames with {@code vkLatencySleepNV},
         * and emits simulation, render-submit, and present latency markers.
         */
        public static final class Reflex {
            public static final BooleanSetting ENABLED = bool("caustica.rt.reflex", "reflex.enabled", true);
            public static final BooleanSetting LOW_LATENCY_BOOST =
                    bool("caustica.rt.reflex.boost", "reflex.low-latency-boost", false);
            public static final IntSetting MINIMUM_INTERVAL_US =
                    intAtLeast("caustica.rt.reflex.minIntervalUs", "reflex.minimum-interval-us", 0, 0);

            private Reflex() {
            }
        }

        public static final class Exposure {
            // Control points are measured-EV100 : compensation-EV, and compensation is exactly where the
            // frame's metered median lands: rendered = key * 2^comp, i.e. comp is EV from mid grey.
            //
            // Four points and only four (RtLookPackage rejects any other count), flat outside the ends, so
            // "-2:-3" doubles as the deepest-night lift and "15:1.0" as the brightest-day ceiling. The
            // segments compress 17 EV of scene range (-2..15) into 4 EV of rendered difference; the
            // diagnostics print 1 - the local slope, so 0.75 / 0.67 / 0.86.
            //
            // The absolute multiplier that lands a frame on that rendered level is
            //     log2(exposure) = log2(key) + comp - (evScene - 3) = 0.53 + comp - evScene,
            // because a scene value is cd/m2 and EV100 = log2(8L). Measured in game: a night frame
            // metering EV100 2.9 asks for -4.05 EV, a noon frame metering 15.4 asks for -13.9 EV.
            //
            // That is what minEv/maxEv below bound, and it makes max-ev = -2 a night-sky-only guard: it
            // engages once the metered median drops below about EV100 -0.5, which stops a frame of nearly
            // nothing but sky from being boosted into grey mush. A night frame with any lit ground in it
            // never reaches it.
            //
            // Because the curve sets the MEDIAN, adding scene light cannot brighten a surface: the
            // controller cancels it. Forcing a full moon over a crescent one lifted the night sky 3 EV and
            // the sand it over 0.7 EV. Only the curve or the metering moves how bright night reads.
            //
            // Daylight shade and a lit interior at night measure the SAME (~EV 7), so no luminance-only
            // curve can separate them -- what does is the asymmetric temporal adaptation below, which
            // holds a low exposure when you step from noon sun into shade. That is a real limit of this
            // controller, not a tuning miss.
            public static final StringSetting MODE =
                    string("caustica.rt.exposure.mode", "exposure.mode", "auto", Exposure::sanitizeMode);
            public static final FloatSetting MANUAL_EV =
                    clampedFloat("caustica.rt.exposure.manualEv", "exposure.manual-ev",
                            0.3f, -15.0f, 15.0f);
            public static final FloatSetting KEY = exposureScale("caustica.rt.exposure.key", "exposure.key", 0.18f);
            /**
             * How far night is moved off where the curve would place it, in EV. Negative darkens, positive
             * brightens, and 0 is the authored night.
             *
             * <p>Gate this on the world rather than on the metered scene level, and the reason is the
             * curve's own shape: compensation is a single frame-global number set by the metered median, so
             * a night frame that happens to hold a lit window or a lantern meters bright and the curve asks
             * for nothing at all -- exactly the frame the control exists for. The gate is the world's own
             * clock, so it says what the sky looks like regardless of where the camera points, and a
             * dimension with no sky light is never moved.
             *
             * <p>The offset is folded into the curve's two night control points, so it is full at and below
             * the first one and tapers to nothing at EV100 8, which leaves midday exactly as the look
             * package set it.
             */
            public static final FloatSetting NIGHT_LIFT =
                    clampedFloat("caustica.rt.exposure.nightLift", "exposure.night-lift",
                            -1.5f, -6.0f, 6.0f);
            /**
             * Adaptation time constants in seconds, applied in EV space by the resolve. Named for what
             * the SCENE did: walking into a dark cave is "darken" (exposure has to rise), stepping back
             * out is "brighten".
             *
             * <p>Asymmetric on purpose, and in the direction human vision actually works — light
             * adaptation takes seconds, dark adaptation takes minutes. Every shipping game compresses
             * that, but keeping the sign right is what makes a sunrise read as a sunrise instead of as a
             * lens. The names describe the scene change, not the inverse movement of the exposure multiplier.
             */
            public static final FloatSetting ADAPT_DARKEN =
                    exposureScale("caustica.rt.exposure.adaptDarken", "exposure.adapt-darken", 2.01f);
            public static final FloatSetting ADAPT_BRIGHTEN =
                    exposureScale("caustica.rt.exposure.adaptBrighten", "exposure.adapt-brighten", 0.4f);
            public static final FloatSetting LOW_PERCENTILE =
                    clampedFloat("caustica.rt.exposure.lowPercentile", "exposure.low-percentile", 0.50f, 0.0f, 1.0f);
            public static final FloatSetting HIGH_PERCENTILE =
                    clampedFloat("caustica.rt.exposure.highPercentile", "exposure.high-percentile", 0.95f, 0.0f, 1.0f);
            public static final IntSetting STRIDE =
                    clampedInt("caustica.rt.exposure.stride", "exposure.stride", 2, 1, 8);
            public static final FloatSetting CENTER_WEIGHT_SIGMA =
                    clampedFloat("caustica.rt.exposure.centerWeightSigma",
                            "exposure.center-weight-sigma", 0.35f, 0.01f, 2.0f);
            public static final FloatSetting CENTER_WEIGHT_FLOOR =
                    clampedFloat("caustica.rt.exposure.centerWeightFloor",
                            "exposure.center-weight-floor", 0.15f, 0.0f, 1.0f);
            public static final FloatSetting SKY_WEIGHT_CAP =
                    clampedFloat("caustica.rt.exposure.skyWeightCap",
                            "exposure.sky-weight-cap", 0.25f, 0.0f, 1.0f);
            public static final FloatSetting EMISSIVE_WEIGHT_CAP =
                    clampedFloat("caustica.rt.exposure.emissiveWeightCap",
                            "exposure.emissive-weight-cap", 0.10f, 0.0f, 1.0f);
            /**
             * Pre-exposure: raygen multiplies scene radiance by the previous frame's exposure before
             * the fp16 write, and the display pass divides it back out, so stored values sit near
             * {@code key} instead of spanning the ~26 EV physical photometric units require. The two
             * cancel algebraically, so <b>toggling this must not change the
             * image</b>; it exists as an A/B switch for exactly that check, and as an escape hatch
             * if DLSS-RR ever proves sensitive to its history being at the previous frame's scale.
             */
            public static final BooleanSetting PRE_EXPOSURE =
                    bool("caustica.rt.exposure.preExposure", "exposure.pre-exposure", true);

            private Exposure() {
            }

            /**
             * Bounds on the ABSOLUTE exposure multiplier, authored alongside the curve in the look package.
             * Measured demand runs from -13.9 EV on a noon frame to -4.1 EV on a night frame carrying lit
             * ground, so max-ev = -2 engages only once the metered median drops below about EV100 -0.5 --
             * a frame of nearly nothing but night sky -- where it stops the controller from boosting the
             * sky into grey mush.
             *
             * <p>min-ev deliberately does not cover a zoomed-in sun, which asks for about -20.8: letting
             * the whole frame go black because the sun is in shot is worse than clamping it, and the sky
             * metering cap already bounds the sun's share.
             */
            public static float minEv() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().minEv();
            }

            public static float maxEv() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().maxEv();
            }

            public static String curve() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().curve();
            }

            /**
             * Sanity bound on an exposure multiplier, not an artistic one. It must remain below the
             * 3.8e-6 multiplier requested by {@code -18 EV}; min-ev/max-ev provides the artistic bound.
             */
            public static float clampScale(float value) {
                return Math.clamp(value, 1.0e-8f, 1.0e8f);
            }

            private static String sanitizeMode(String value) {
                if ("auto".equalsIgnoreCase(value)) {
                    return "auto";
                }
                if ("manual".equalsIgnoreCase(value)) {
                    return "manual";
                }
                return "auto";
            }

        }

        /** Scene-referred look transform and baked SDR/HDR ACES display transforms. */
        public static final class Tonemap {
            public static final FloatSetting GAMMA =
                    clampedFloat("caustica.rt.tonemap.gamma", "tonemap.gamma", 1.0f, 0.1f, 5.0f);

            /**
             * The Purkinje shift: as the eye adapts to dim light its sensitivity peak moves from
             * 555 nm to about 507 nm, so saturated red loses nearly all of its apparent brightness
             * while blue-green holds. The display pass applies the CIE 191:2010 mesopic re-weighting
             * to the exposed scene-linear image, before either display transform, so it reaches the
             * authored look, AgX and the HDR image alike. The scotopic basis it needs is baked from
             * CIE 018:2019 tables by {@code tools/bake_scotopic_basis.py}.
             *
             * <p>Needs auto exposure. The shift adapts to the metered ABSOLUTE scene luminance
             * ({@code ExposureState.evScene}), and the meter only refreshes that in auto mode — with
             * {@link Exposure#MODE} on manual there is no luminance to adapt to and this is skipped.
             * Read per frame, so it is safe to expose as a live toggle; it rebuilds nothing.
             */
            public static final BooleanSetting PURKINJE =
                    bool("caustica.rt.tonemap.purkinje", "tonemap.purkinje", true);

            /**
             * Scale on the Purkinje deviation from the working-space neutral, which always keeps its
             * brightness. 1 is the CIE mesopic response itself; below 1 weakens the red collapse, above
             * 1 deepens it. Only read while {@link #PURKINJE} is on.
             */
            public static final FloatSetting PURKINJE_STRENGTH =
                    clampedFloat("caustica.rt.tonemap.purkinjeStrength", "tonemap.purkinje-strength",
                            1.1f, 0.0f, 2.0f);

            /**
             * Selects which grading the display pass applies. True — the default — is the advanced
             * grading: AgX on the exposed image, with no look package involved and its own
             * exposure/saturation controls. False is the authored grading: the look package's LMT
             * followed by the baked ACES 2.0 output transform, which is what {@link #LOOK_ENABLED} and
             * {@link #LOOK_OVERRIDE} shape.
             *
             * <p>Read per frame, so it is safe to expose as a live toggle; it rebuilds nothing.
             */
            public static final BooleanSetting ADVANCED_GRADING =
                    bool("caustica.rt.tonemap.advancedGrading", "tonemap.advanced-grading", true);

            /**
             * AgX incident-exposure gain: the multiplier on scene-linear ACEScg before AgX's log2
             * encoding step around its 0.18 mid-grey pivot. Required because the authored LMT contributes
             * a large exposure offset that AgX has no equivalent of, so the same auto-exposure curve
             * leaves the image far too bright without it. Only read while {@link #ADVANCED_GRADING} is on.
             */
            public static final FloatSetting AGX_GAIN =
                    clampedFloat("caustica.rt.tonemap.agxGain", "tonemap.agx-gain", 0.7f, 0.02f, 8.0f);

            /**
             * Chroma scale applied to AgX's linear BT.709 output. AgX spends most of its 14-stop range on
             * the highlight shoulder, which flattens chroma, so on a photometric scene it lands well below
             * the authored look's saturation and needs this to be brought back up. 1 is AgX's own output.
             * Only read while {@link #ADVANCED_GRADING} is on.
             */
            public static final FloatSetting AGX_SATURATION =
                    clampedFloat("caustica.rt.tonemap.agxSaturation", "tonemap.agx-saturation", 1.15f, 0.0f, 3.0f);

            /**
             * Contrast blend on AgX's log-encoded value: 0 replaces the published contrast curve with the
             * identity, 1 is AgX's own curve, and above 1 extrapolates the S-curve's deviation for a
             * punchier render. Only read while {@link #ADVANCED_GRADING} is on.
             */
            public static final FloatSetting AGX_CONTRAST =
                    clampedFloat("caustica.rt.tonemap.agxContrast", "tonemap.agx-contrast", 1.05f, 0.0f, 2.0f);

            /**
             * Width in stops of AgX's log2 encoding window around mid grey. The published transform uses
             * 14; the default widens it to 16, spending more of the curve on the highlight shoulder
             * (softer rolloff, lower contrast), while a narrower window compresses the same scene into
             * fewer stops. Only read while {@link #ADVANCED_GRADING} is on.
             */
            public static final FloatSetting AGX_RANGE =
                    clampedFloat("caustica.rt.tonemap.agxRange", "tonemap.agx-range", 16.0f, 10.0f, 20.0f);

            /**
             * Runtime multiplier on the look package's authored bloom strength. 1 keeps the authored
             * value; 0 removes the scene-referred highlight bloom from the exposed image before either
             * display transform. Read per frame, so it is live and rebuilds nothing.
             */
            public static final FloatSetting BLOOM_STRENGTH =
                    clampedFloat("caustica.rt.tonemap.bloomStrength", "tonemap.bloom-strength", 1.0f, 0.0f, 3.0f);

            /**
             * Scene-referred look transform (LMT), part of the authored grading. False skips the
             * {@code applyLook} sample entirely, so the exposed ACEScg image goes straight to the ACES
             * 2.0 display transform. This is the quickest way to tell whether a given look is what is
             * flattening the image — the LMT is a baked 65³ CLUT and iterating on it otherwise means a
             * full rebuild.
             *
             * <p>Do not read this as "the look package is optional": exposure, the LMT and the
             * photometric anchors are one authored look. This switch exists for authoring and A/B
             * diagnosis, and the default remains true so a shipped build is unchanged.
             */
            public static final BooleanSetting LOOK_ENABLED =
                    bool("caustica.rt.tonemap.lookEnabled", "tonemap.look-enabled", true);

            /**
             * Which LMT inside the active look package to sample, by bare file name of a
             * {@code .bin} CLUT that sits beside {@code look.json}. Empty uses the
             * package's own {@code lmt.resource}, and the shipped default names
             * {@code lmt_toe_mid.bin}. The file must still satisfy {@link
             * dev.comfyfluffy.caustica.rt.pipeline.RtToneLut}'s header + shaper contract, and a bad
             * name falls back to the packaged LMT with a warning rather than failing the frame.
             */
            public static final StringSetting LOOK_OVERRIDE =
                    string("caustica.rt.tonemap.lookOverride", "tonemap.look-override", "lmt_toe_mid.bin",
                            Tonemap::sanitizeLmtName);

            private Tonemap() {
            }

            /**
             * Rejects anything that could escape the look package's directory when concatenated onto it.
             * A rejected value is swallowed to empty (the packaged LMT) instead of throwing, because this
             * is read while building the display pipeline and a typo should not take the renderer down.
             */
            private static String sanitizeLmtName(String value) {
                if (value == null) {
                    return "";
                }
                String trimmed = value.trim();
                if (trimmed.isEmpty() || trimmed.contains("/") || trimmed.contains("\\")
                        || ".".equals(trimmed) || "..".equals(trimmed)) {
                    return "";
                }
                return trimmed.endsWith(".bin") ? trimmed : trimmed + ".bin";
            }
        }

        /**
         * Lens flare: the artifacts a real lens leaves on the exposed image, added scene-referred right
         * after bloom so the display transform grades them like light rather than like pixels.
         *
         * <p>Three artifacts share one chain. The starburst is the diffraction pattern of the aperture's
         * blades: rays leaving each bright source along a fixed set of angles. It needs a source image of
         * its own instead of bloom's glow, because a glow has no edge — a gather from it only smears a
         * disc, while a compact source with a defined rim resolves into spikes. The halos are the
         * aperture's own image thrown back onto the sensor at a radius that depends on wavelength;
         * sampling each colour channel at a slightly different radius is the dispersion, and squashing the
         * ring vertically is the aperture's shape projected off axis. The dirt is the front element's
         * dust: out-of-focus specks that light up where the bloom glow reaches them, so it is a masked
         * multiply of that glow rather than a light source of its own.
         *
         * <p>The flare image is {@link #RESOLUTION} times smaller than the display in each axis and the source
         * field is an eighth, which is what makes a few hundred taps per texel affordable; every artifact is
         * smooth by nature, so its size never shows as pixels. {@link #SAMPLE_RATE} scales
         * the number of taps the two gathers take, so the chain has one dial for its dominant cost on top of
         * the per-artifact counts. With {@link #ENABLED} off the chain is skipped and the display mapper does
         * not even sample its image.
         * {@link #STARBURST_ENABLED}, {@link #HALO_ENABLED} and {@link #DIRT_ENABLED}
         * split the three artifacts apart, and with all three off the chain stops as well: a flare image of
         * zeros costs the same as no flare image at all. All values are read per frame, so they are live and
         * rebuild nothing.
         */
        public static final class Lens {
            /**
             * Gates the two lens dispatches and the display pass's fetch of their result. Off costs
             * nothing and leaves the image exactly as bloom left it.
             */
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.lens.enabled", "lens.enabled", false);

            /**
             * Divisor on the display size for the flare image: it is {@code display / resolution} wide and
             * tall, so its texel count falls with the square. The gathers run at that size, so this is the
             * chain's resolution dial: 4 is the default, giving rings and rays their finest faceting at
             * sixteen times the cost of 16; 8 halves that cost in each axis with no artifact visibly
             * faceted.
             *
             * <p>The source field the gathers read does not follow this dial; it keeps its own eighth, because
             * a ray is as wide as the source texels that launch it, so a finer source would fan every star out
             * into a wedge. Unlike the other lens settings a change here reallocates the flare image on the next
             * frame instead of only changing a push constant; nothing outside the chain reads it, so that is not
             * a pipeline rebuild.
             */
            public static final IntSetting RESOLUTION =
                    clampedInt("caustica.rt.lens.resolution", "lens.resolution", 4, 4, 16);

            /**
             * Multiplier on the tap counts of both gathers, i.e. {@link #SAMPLES} and {@link #HALO_TAPS}.
             * The per-artifact counts shape one ray or one ring; this dial moves both at once, which is
             * what trades the chain's cost against faceting when {@link #RESOLUTION} has already been
             * pushed as low as the look allows. The default 2.0 doubles both counts.
             */
            public static final FloatSetting SAMPLE_RATE =
                    clampedFloat("caustica.rt.lens.sampleRate", "lens.sample-rate", 2.0f, 0.25f, 2.0f);

            /**
             * Gates the starburst alone. Off skips the source reduction when the halo is off as well,
             * because the dust is lit by bloom and needs no source field.
             */
            public static final BooleanSetting STARBURST_ENABLED =
                    bool("caustica.rt.lens.starburstEnabled", "lens.starburst-enabled", true);

            /**
             * Overall scale on the starburst. 0 removes the spikes while keeping the halo and the dirt,
             * which is how the aperture's pattern is told apart from the rest. The default 0.25 makes
             * the star read plainly around the sun and strong lamps.
             */
            public static final FloatSetting STARBURST =
                    clampedFloat("caustica.rt.lens.starburst", "lens.starburst", 0.25f, 0.0f, 3.0f);

            /**
             * Number of spike rays per source, i.e. the aperture's blade count as it reads on screen.
             * Each entry is a line through the source, so the star shows twice as many arms as this
             * count; the default 4 draws an eight-armed star at even spacing.
             */
            public static final IntSetting SPIKES =
                    clampedInt("caustica.rt.lens.spikes", "lens.spikes", 4, 3, 12);

            /**
             * How far the spikes reach, as a fraction of the frame's height in the flare image's
             * coordinates. The spike's weight falls off exponentially with distance, so this is the length
             * at which the ray has faded to nothing rather than a hard cut.
             */
            public static final FloatSetting SPIKE_LENGTH =
                    clampedFloat("caustica.rt.lens.spikeLength", "lens.spike-length", 0.2f, 0.02f, 0.8f);

            /**
             * Gates the halo rings alone. Like {@link #STARBURST_ENABLED} it also decides whether the
             * source field is worth building.
             */
            public static final BooleanSetting HALO_ENABLED =
                    bool("caustica.rt.lens.haloEnabled", "lens.halo-enabled", false);

            /**
             * Overall scale on the halo rings. 1 applies the shader's full ring gain, 0 removes the
             * rings and keeps the spikes and the dirt.
             */
            public static final FloatSetting HALO =
                    clampedFloat("caustica.rt.lens.halo", "lens.halo", 0.05f, 0.0f, 3.0f);

            /**
             * Radius of the halo ring, in flare-image coordinates. Real rings sit far out, near where the
             * aperture's image lands relative to the optical axis; this radius is measured from each
             * source rather than from the axis, which keeps a source's own ring around it.
             */
            public static final FloatSetting HALO_RADIUS =
                    clampedFloat("caustica.rt.lens.haloRadius", "lens.halo-radius", 0.04f, 0.01f, 0.6f);

            /**
             * Radial spread between the colour channels of the halo. Each channel samples at
             * {@code radius * (1 + dispersion * chroma)} with chroma 1 for red, 0 for green and -1 for
             * blue, so the ring runs blue on the inside and orange on the outside; 0 makes it neutral
             * white. The shift is a fraction of the radius, so the fringe stays proportional when
             * {@link #HALO_RADIUS} changes; a large value separates the channels into three distinct
             * rings instead of tinting the edges of one.
             */
            public static final FloatSetting DISPERSION =
                    clampedFloat("caustica.rt.lens.dispersion", "lens.dispersion", 0.29f, 0.0f, 1.0f);

            /**
             * Gates the dust alone. It costs one bloom fetch per lens texel, so it is also the cheapest
             * artifact to switch off on its own.
             */
            public static final BooleanSetting DIRT_ENABLED =
                    bool("caustica.rt.lens.dirtEnabled", "lens.dirt-enabled", false);

            /**
             * Scale on the lens dirt. 1 applies the shader's authored density, 0 removes the dust
             * entirely; the default 0.85 is slightly lighter.
             */
            public static final FloatSetting DIRT =
                    clampedFloat("caustica.rt.lens.dirt", "lens.dirt", 0.85f, 0.0f, 3.0f);

            /**
             * Multiplier on the dust's spatial frequency. Above 1 the specks shrink and multiply, below 1
             * they grow into smudges (the default 0.25 reads as soft smudges); the frequencies themselves
             * are authored per lens-image height, so this stays a relative dial and does not tie the look
             * to the render resolution.
             */
            public static final FloatSetting DIRT_SCALE =
                    clampedFloat("caustica.rt.lens.dirtScale", "lens.dirt-scale", 0.25f, 0.25f, 4.0f);

            /**
             * Taps per spike ray. They march out at a uniform spacing and each texel slides the chain by
             * its own random phase, so a handful already resolves into a continuous ray; the dial is here
             * because this is the chain's dominant cost, and every tap is read on both sides of the ray.
             */
            public static final IntSetting SAMPLES =
                    clampedInt("caustica.rt.lens.samples", "lens.samples", 16, 8, 32);

            /**
             * Taps around each halo ring. The ring is smooth, so this trades a visible faceting against
             * the chain's second-largest cost.
             */
            public static final IntSetting HALO_TAPS =
                    clampedInt("caustica.rt.lens.haloTaps", "lens.halo-taps", 8, 8, 48);

            private Lens() {
            }
        }

        /**
         * Screen-space god rays: the sun's light scattered by the air, gathered as radial beams from the
         * frame itself instead of traced through the fog. The pass marches each display texel toward the
         * sun's projected position and accumulates the sky's over-bright light on the way, so geometry
         * that hides the sun (a canopy, a window bar, a ridge) carves the beams out of the glow. It is a
         * post effect at display resolution divided by {@link #RESOLUTION}, added before the tone curve
         * with the bloom and the lens flare.
         *
         * <p>This is not the path tracer's volumetric in-scatter: that term is real light and costs the
         * volume raygen's registers. This chain exists to draw the same-looking shafts at a post-process
         * price, and it depends on the sun being up and on or near the frame.
         */
        public static final class GodRays {
            /**
             * Gates the gather and the display pass's fetch of its result. Off costs nothing and leaves
             * the image exactly as the lens flare left it.
             */
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.godRays.enabled", "god-rays.enabled", false);

            /**
             * Scale on the gathered beams. 1 applies the shader's authored gain, 0 removes the effect
             * while keeping the switch on (and the pass running).
             */
            public static final FloatSetting STRENGTH =
                    clampedFloat("caustica.rt.godRays.strength", "god-rays.strength", 3.0f, 0.0f, 3.0f);

            /**
             * How much of the way to the sun the gather reaches, as a fraction of the screen distance
             * from the pixel to the sun. Below 1 every beam ends short of the source, which shortens
             * the streaks and keeps the sun's own glare tighter.
             */
            public static final FloatSetting DENSITY =
                    clampedFloat("caustica.rt.godRays.density", "god-rays.density", 1.0f, 0.25f, 1.0f);

            /**
             * Per-tap decay of the gather. It is what fades a beam toward the sun and what keeps a
             * distant pixel from receiving the source's own glare: the taps that reach the sun are the
             * last ones and carry this raised to the sample count. Lower values make shorter, more
             * local rays; values near 1 reach across the whole frame and add a visible glow.
             */
            public static final FloatSetting DECAY =
                    clampedFloat("caustica.rt.godRays.decay", "god-rays.decay", 0.9f, 0.80f, 1.0f);

            /**
             * Divisor on the display size for the rays image: it is {@code display / resolution} wide
             * and tall, so its texel count falls with the square. Every beam is a low-frequency streak,
             * so 4 (a sixteenth of the pixels) keeps them smooth; 2 doubles the cost in each axis and
             * sharpens the narrowest gaps, while 8 is the cheap end.
             */
            public static final IntSetting RESOLUTION =
                    clampedInt("caustica.rt.godRays.resolution", "god-rays.resolution", 2, 2, 16);

            /**
             * Taps taken along each line to the sun. The dominant cost of the chain: every tap reads the
             * scene and the depth guide. A few dozen are enough because the taps are spread over the
             * whole line and each texel's phase is jittered, so the chain reads as continuous.
             */
            public static final IntSetting SAMPLES =
                    clampedInt("caustica.rt.godRays.samples", "god-rays.samples", 64, 8, 96);

            private GodRays() {
            }
        }

        /**
         * Lens glare: energy-conserving physical bloom and lens scattering plus bright-pixel and solar
         * flare artifacts (clean-room optical implementation inspired by Ray's glare techniques).
         *
         * <p>Runs as its own chain between the existing lens/god-rays effects and the display mapper,
         * into its own image, so existing {@code [tonemap]} bloom and {@code [lens]} settings keep their
         * exact behaviour and both can be compared independently. All values are read per frame and
         * rebuild nothing except {@link #RESOLUTION}, which resizes the screen-flare gather image.
         */
        public static final class Glare {
            /** Master switch. Off skips every glare dispatch and leaves the display mapper input untouched. */
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.glare.enabled", "glare.enabled", false);

            /** Overall multiplier on all glare effects. 1 is the authored look, 0 leaves the frame unchanged. */
            public static final FloatSetting STRENGTH =
                    clampedFloat("caustica.rt.glare.strength", "glare.strength", 1.0f, 0.0f, 3.0f);

            /** Energy-conserving physical bloom mix from the unthresholded pyramid (1 = authored mix). */
            public static final FloatSetting BLOOM =
                    clampedFloat("caustica.rt.glare.bloom", "glare.bloom", 1.0f, 0.0f, 2.0f);

            /** Per-octave weight decay of the physical bloom PSF: lower keeps glow tighter, higher spreads wider. */
            public static final FloatSetting BLOOM_SPREAD =
                    clampedFloat("caustica.rt.glare.bloomSpread", "glare.bloom-spread", 0.78f, 0.5f, 0.95f);

            /** Spherical-aberration soft glow from narrow pyramid bands. */
            public static final FloatSetting SOFT_FOCUS =
                    clampedFloat("caustica.rt.glare.softFocus", "glare.soft-focus", 0.25f, 0.0f, 1.0f);

            /** Distance-weighted wide-band haze over far terrain and sky. */
            public static final FloatSetting BLOOM_FOG =
                    clampedFloat("caustica.rt.glare.bloomFog", "glare.bloom-fog", 0.22f, 0.0f, 1.0f);

            /** Lens/barrel scatter veil: widest-band haze plus the sun's wide Lorentzian veil. */
            public static final FloatSetting VEILING_GLARE =
                    clampedFloat("caustica.rt.glare.veilingGlare", "glare.veiling-glare", 0.6f, 0.0f, 2.0f);

            /** Energy-conserving point spread of above-white highlights into mip tails. */
            public static final FloatSetting POINT_SPREAD =
                    clampedFloat("caustica.rt.glare.pointSpread", "glare.point-spread", 0.7f, 0.0f, 2.0f);

            /** Red-orange film halation around strong lights. */
            public static final FloatSetting HALATION =
                    clampedFloat("caustica.rt.glare.halation", "glare.halation", 0.4f, 0.0f, 2.0f);

            /** Diffraction starburst strength for both sun and bright pixels. */
            public static final FloatSetting STARBURST =
                    clampedFloat("caustica.rt.glare.starburst", "glare.starburst", 1.0f, 0.0f, 3.0f);

            /** Aperture blade count: even counts give that many rays, odd counts twice as many. */
            public static final IntSetting BLADES =
                    clampedInt("caustica.rt.glare.blades", "glare.blades", 7, 3, 12);

            /** Starburst ray length multiplier. */
            public static final FloatSetting STAR_LENGTH =
                    clampedFloat("caustica.rt.glare.starLength", "glare.star-length", 1.0f, 0.2f, 2.5f);

            /** Internal-reflection ghost strength from the paraxial lens prescription. */
            public static final FloatSetting GHOSTS =
                    clampedFloat("caustica.rt.glare.ghosts", "glare.ghosts", 1.0f, 0.0f, 3.0f);

            /** Coating mode: 0 = multi-coat, 1 = single-coat, 2 = uncoated. */
            public static final IntSetting COATING =
                    clampedInt("caustica.rt.glare.coating", "glare.coating", 0, 0, 2);

            /** Horizontal anamorphic blue streak strength from sun and bright pixels. */
            public static final FloatSetting STREAK =
                    clampedFloat("caustica.rt.glare.streak", "glare.streak", 0.6f, 0.0f, 2.0f);

            /** Multiplier on the bright-pixel screen flare gather (sun analytic terms unaffected). */
            public static final FloatSetting SCREEN_FLARE =
                    clampedFloat("caustica.rt.glare.screenFlare", "glare.screen-flare", 1.0f, 0.0f, 2.0f);

            /** Divisor on display size for the bright-pixel screen gather image (2, 4 or 8). */
            public static final IntSetting RESOLUTION =
                    clampedInt("caustica.rt.glare.resolution", "glare.resolution", 4, 2, 8);

            private Glare() {
            }
        }

        /**
         * Depth of field: the camera's pinhole becomes a thin lens, so surfaces off the focal plane
         * blur by their circle of confusion. Two implementations share the focus, aperture and rack
         * settings and are picked by {@link #MODE}:
         *
         * <p><em>Traced</em> (mode 1) makes the primary pass sample a point of the aperture instead
         * of a point of the sensor and re-aims that ray at the plane it is focused on. Everything on
         * that plane keeps the radiance the pinhole would have gathered; everything off it lands off
         * its pixel by its circle of confusion, and the denoiser averages a run of aperture points
         * into the disc. One sample per pixel per frame is the whole budget — the same contract the
         * sun's square angular extent runs on, where per-frame shadow-ray jitter becomes a soft
         * penumbra. Unlike every other image control this one changes what the trace sees rather than
         * what happens to its result: the defocused light arrives through real geometry, reflects,
         * refracts and scatters on the way in, and a pane of glass in front of the focal plane blurs
         * for the same reason the wall behind it does.
         *
         * <p><em>Post</em> (mode 2) leaves the trace pinhole and defocuses the display mapper's
         * result with a gather over the depth the primary pass published, so it costs no trace time,
         * needs no denoiser to converge, and works on hardware DLSS-RR does not run on — at the price
         * of gathering the defocus rather than tracing it: light that would have arrived from off
         * pixel through the aperture (a blade edge inside the blur, a refracted wall behind the
         * focal plane) is approximated by the gathered neighbourhood instead of rendered.
         *
         * <p>All settings are read per frame and rebuild nothing. Mode 0 pushes a zero radius, which
         * is the raygen's own gate back to the pinhole camera.
         */
        public static final class DepthOfField {
            /** The three implementations the mode control cycles, in the order it cycles them. */
            public static final List<Integer> MODES = List.of(0, 1, 2);
            /**
             * Picks the implementation: 0 off, 1 the traced lens, 2 the post-process gather. A
             * config written before the modes existed carried a {@code dof.enabled} boolean instead;
             * its value migrates here once and the stale key is dropped, so a player who had the
             * traced lens on keeps exactly that.
             */
            public static final IntSetting MODE =
                    intChoice("caustica.rt.dof.mode", "dof.mode", migratedDofMode(), MODES);

            /**
             * The migration {@link #MODE}'s fallback reads: 1 when the legacy {@code dof.enabled}
             * key was present and true, 0 otherwise. Runs before the setting constructor touches the
             * file, so a config that already carries {@code dof.mode} never reaches the legacy path.
             */
            private static int migratedDofMode() {
                if (fileNumber("dof.mode") != null) {
                    return 0; // the file's own value wins; this fallback is not used
                }
                Boolean legacy = fileBoolean("dof.enabled");
                if (legacy != null) {
                    FILE.remove("dof.enabled");
                }
                return Boolean.TRUE.equals(legacy) ? 1 : 0;
            }

            /**
             * Focus on whatever the centre of the view is looking at, by a CPU raycast along the camera's
             * own axis, instead of at {@link #FOCUS_BLOCKS}. The probe is the only cheap answer to "how far
             * away is the middle of this frame": the trace is one sample per pixel and cannot know until
             * the next frame, and reading the depth guide back would stall the GPU for a number the player
             * can dial instead.
             */
            public static final BooleanSetting AUTO_FOCUS =
                    bool("caustica.rt.dof.autoFocus", "dof.auto-focus", true);

            /**
             * Whether the meter may focus on what a reflection shows instead of on the surface carrying it.
             * A plane reflector images whatever it reflects as far behind itself as that thing is in front,
             * so water at arm's length mirroring a mountain six blocks away is showing something nine blocks
             * out, and focusing on the water is focusing on the wrong thing. With this on, a pixel whose
             * mirror lobe is a real share of the light it sends back — a metal, a grazing water face, a
             * polished floor seen edge-on — reports the reflected image's distance to the meter, and the
             * plane racks onto whatever the reflection holds.
             *
             * <p>The distance is measured by the specular guide probe that already traces the mirror ray for
             * DLSS-RR's motion vectors, so the feature costs no ray of its own; what changes is which
             * distance that probe reports. Only autofocus reads it — a manual focus is a distance the player
             * dials, and a reflected image cannot be dialled by eye, so the depth image every other reader
             * gets stays the surface's. Off restores a meter that measures each pixel's own surface, which
             * is the frame the lens focused on before this switch existed.
             */
            public static final BooleanSetting REFLECTION_FOCUS =
                    bool("caustica.rt.dof.reflectionFocus", "dof.reflection-focus", false);

            /**
             * How far down the view axis the focal plane sits, in blocks. The plane is parallel to the
             * sensor, which is what a lens focuses, so this is a distance along the axis rather than a
             * radius around the eye. Used as the focus when {@link #AUTO_FOCUS} is off, and by the probe
             * as the distance to fall back to when the axis reaches nothing.
             */
            public static final FloatSetting FOCUS_BLOCKS =
                    clampedFloat("caustica.rt.dof.focusBlocks", "dof.focus-distance", 2.3f, 0.5f, 512.0f);

            /**
             * How long the focal plane takes to reach a new focus: the glide is tuned to have covered 99% of
             * the defocus it had left once this many seconds have passed, and it measures that defocus in
             * dioptres, so the number is the duration a player watches rather than a time constant. The
             * target moves whenever the view axis finds a different surface, and a walk past a fence would
             * fire the plane at every post without a glide; this dial decides whether the room snaps or
             * breathes around the turn. The frame the feature is switched on starts at the target instead of
             * gliding in from nothing.
             */
            public static final FloatSetting RACK_SECONDS =
                    clampedFloat("caustica.rt.dof.rackSeconds", "dof.rack-time", 0.4f, 0.02f, 1.0f);

            /**
             * The lens's radius in blocks. One number sets how wide the lens opens: a surface at range
             * spreads over radius / range of the frame's tangent span, so the focal plane is the only
             * place that stays sharp and everything else softens by its distance from the lens rather than
             * from that plane. 0.10 is a 10 cm lens: at an eight-block focus the horizon carries a
             * wide veil and a wall within a block of the eye dissolves. 0 is a pinhole camera and the
             * frame is as sharp as it was without the feature.
             */
            public static final FloatSetting APERTURE =
                    clampedFloat("caustica.rt.dof.aperture", "dof.aperture", 0.1f, 0.0f, 0.10f);

            /**
             * Whether the lens's blur is capped at all. Off leaves the dial as the only control, which is
             * the physically correct camera: a surface's disc is as wide as the aperture makes it, so a
             * wall half a block from the eye dissolves entirely and the horizon softens without limit as
             * the focal plane comes close. On holds every layer inside {@link #MAX_BLUR_PIXELS}, because a
             * disc wider than what one aperture point per frame can fill comes back from the denoiser as a
             * mosaic rather than a blur.
             */
            public static final BooleanSetting BLUR_CAP =
                    bool("caustica.rt.dof.blurCap", "dof.blur-cap", false);

            /**
             * The cap itself, in pixels of the finished frame: the widest circle of confusion any layer is
             * allowed, foreground and horizon alike. The lens radius is narrowed per pixel against the
             * depth that pixel showed last frame to hold to it, so lowering this trades blur for the
             * denoiser's ability to resolve it; 14 is where a 4 cm lens stops turning a close wall into
             * texel-scale blocks, and 4 keeps the frame nearly sharp while still closing the focal plane.
             */
            public static final FloatSetting MAX_BLUR_PIXELS =
                    clampedFloat("caustica.rt.dof.maxBlurPixels", "dof.max-blur", 14.0f, 2.0f, 48.0f);

            /**
             * Whether the cap is applied per pixel as well as to the horizon. On reads the depth each pixel
             * showed last frame out of the guide pass and narrows that pixel's lens to the disc the cap
             * allows at that depth, which is what stops a close wall from dissolving into blocks of colour.
             * Off leaves the horizon bound alone, so the only disc held to {@link #MAX_BLUR_PIXELS} is the
             * one the focus distance itself sets: everything nearer the eye than the focal plane blurs by
             * however wide the aperture asks, and the frame's foreground goes the way of a real lens held
             * an inch from a fence. Traced mode only; the post-process gather always bounds its kernel at
             * {@link #MAX_BLUR_PIXELS}, because it has no temporal accumulation to fill an unbounded disc.
             */
            public static final BooleanSetting PER_PIXEL_CAP =
                    bool("caustica.rt.dof.perPixelCap", "dof.per-pixel-cap", false);

            /**
             * The post-process aperture's blade count: 0 is a circular aperture, 3 or more cuts the
             * opening into that many straight blades and reshapes the bokeh highlights accordingly. The
             * polygon is renormalised to the circle's area in the gather, so the blade count changes the
             * shape of the defocus without changing its brightness. Post mode only.
             */
            public static final IntSetting BLADES =
                    clampedInt("caustica.rt.dof.blades", "dof.blades", 6, 0, 12);

            /**
             * The post-process aperture polygon's rotation, in degrees. Only visible with
             * {@link #BLADES} at 3 or more, and only in the bokeh highlights a point light throws, where
             * the blades' orientation is what the eye reads. Post mode only.
             */
            public static final FloatSetting BLADE_ROTATION =
                    clampedFloat("caustica.rt.dof.bladeRotation", "dof.blade-rotation", 45.0f, 0.0f, 180.0f);

            /**
             * The lens's cat-eye, 0..1: how much the barrel eclipses the aperture for bundles arriving
             * toward the frame's edges. Off-axis the entrance pupil is the aperture stop and the
             * barrel's opening drawn over each other, the opening displaced toward the frame's centre;
             * their overlap is the bokeh highlight's shape -- the aperture's own round arc on the
             * centre-facing side, the outer side bitten into by the barrel, deepening to the crescent
             * a real wide-open lens puts on corner highlights. The corner of the frame, the farthest
             * point from the axis, is eclipsed hardest. Either lens renormalises what the clip leaves
             * -- the traced one by sampling only inside the overlap, the post gather by its weighted
             * mean -- so the strength reshapes the defocus without darkening the frame. 0 keeps the
             * opening the same shape everywhere. Both lens modes.
             */
            public static final FloatSetting CAT_EYE =
                    clampedFloat("caustica.rt.dof.catEye", "dof.cat-eye", 0.5f, 0.0f, 1.0f);

            /**
             * The lens's field swirl, 0..1: how strongly off-axis astigmatism stretches a bokeh
             * highlight tangentially around the frame's centre. Real field astigmatism grows with the
             * square of the field angle, so the centre of the frame keeps round bokeh while the corners
             * draw the long tangential ellipses that make a Petzval-type lens's background look like it
             * rotates around the axis. The traced lens compresses each aperture sample's radial
             * component (never taking a sample outside the opening); the post gather maps the disc back
             * into the aperture's circular frame and renormalises by its weighted mean. Both keep the
             * brightness unchanged, and 0 keeps every highlight circular. Both lens modes.
             */
            public static final FloatSetting SWIRL =
                    clampedFloat("caustica.rt.dof.swirl", "dof.swirl", 0.7f, 0.0f, 1.0f);

            /**
             * Whether the buffers DLSS-RR reconstructs from describe what the pinhole ray hit rather than
             * what the aperture point hit. On walks the first segment a second time per pixel on the
             * pinhole ray, guides only, so normal, albedo, depth and motion vectors land on the surface
             * this pixel is standing in front of: the reconstruction assumes a pinhole camera, and a lens
             * sample moves its guides off the pixel every frame, which it reads as detail to paint over.
             * Off saves that walk and lets the guides carry the aperture point, which softens the frame
             * into a smear instead of a blur.
             */
            public static final BooleanSetting PINHOLE_GUIDES =
                    bool("caustica.rt.dof.pinholeGuides", "dof.pinhole-guides", false);

            private DepthOfField() {
            }
        }

        /**
         * Display-referred sharpening of the finished display image.
         *
         * <p>What is being restored is the softness DLSS-RR's upscale leaves behind, and that softness exists
         * at display resolution, in display code values. Sharpening there costs a 3x3 high pass over the
         * finished image; sharpening before the display transform would need a full ACES/AgX evaluation per
         * tap, because the edge being restored only exists in the graded image. With DLSS-RR off the traced
         * frame already arrives at display resolution, so the same pass reads as an ordinary unsharp mask.
         *
         * <p>Both settings are read per frame, so they are live and rebuild nothing: the pass stays in the
         * frame graph either way and reproduces its input exactly when it is off or set to 0.00.
         */
        public static final class Sharpen {
            /**
             * Adds the high-passed detail back at {@link #AMOUNT}. Off leaves the image exactly as DLSS-RR
             * reconstructed it, which is the reference to compare against.
             */
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.sharpen.enabled", "sharpen.enabled", true);

            /**
             * How much of the high-pass term is added back. 0.00 is a straight copy, 1.00 is a plain unsharp
             * mask over a 3x3 texel neighbourhood, and above that the difference keeps growing until the
             * clamps at the ends of the code-value range flatten it. The default 0.6 restores more of the
             * upscale's lost texel-scale detail, at the cost of stronger ringing on high-contrast edges.
             */
            public static final FloatSetting AMOUNT =
                    clampedFloat("caustica.rt.sharpen.amount", "sharpen.amount", 0.6f, 0.0f, 2.0f);

            private Sharpen() {
            }
        }

        /**
         * Screen-space shutter blur applied to the scene-linear display source before tone mapping.
         * Runs on the world only, after the denoiser and before the display mapper, so UI and menus
         * are never blurred and SDR and PQ HDR share one gather.
         *
         * <p>Every setting is read per frame and rebuilds nothing. Off skips the whole chain and feeds
         * the display mapper its ordinary source directly, so a disabled frame pays no pass at all.
         */
        public static final class MotionBlur {
            /** Master switch. Off by default; toggling it never rebuilds resources. */
            public static final BooleanSetting ENABLED =
                    bool("caustica.rt.motionBlur.enabled", "motion-blur.enabled", false);

            /**
             * Scale on camera-induced motion (turning and translation). 0.5 integrates over half the
             * previous frame interval (a 180-degree cinema shutter), 1.0 over the full interval. 0
             * leaves camera motion unblurred while object motion can still blur.
             */
            public static final FloatSetting CAMERA_STRENGTH =
                    clampedFloat("caustica.rt.motionBlur.cameraStrength", "motion-blur.camera-strength",
                            0.5f, 0.0f, 2.0f);

            /**
             * Scale on surfaces' motion relative to the camera (entities, items, particles, swaying
             * foliage). Same shutter scale as {@link #CAMERA_STRENGTH}; setting camera strength to 0
             * and this above 0 gives object-only motion blur.
             */
            public static final FloatSetting OBJECT_STRENGTH =
                    clampedFloat("caustica.rt.motionBlur.objectStrength", "motion-blur.object-strength",
                            0.5f, 0.0f, 2.0f);

            /** Taps gathered along each pixel's shutter line. Cost scales linearly in the gather. */
            public static final IntSetting SAMPLES =
                    clampedInt("caustica.rt.motionBlur.samples", "motion-blur.samples", 24, 8, 64);

            /**
             * Longest allowed blur streak as a fraction of the display height (0.08 = 8% of screen
             * height), so a whip-pan blurs strongly without smearing whole objects off screen.
             */
            public static final FloatSetting MAX_BLUR =
                    clampedFloat("caustica.rt.motionBlur.maxBlur", "motion-blur.max-blur",
                            0.08f, 0.01f, 0.30f);

            private MotionBlur() {
            }
        }

        /** Render-frame timing + hitch logging. See {@code RtFrameStats}. */
        public static final class FrameStats {
            public static final BooleanSetting ENABLED = bool("caustica.rt.frameStats", "frame-stats.enabled", false);

            private FrameStats() {
            }
        }

        /** Optional high-dynamic-range screenshot output paired with vanilla's F2 PNG. */
        public static final class Screenshots {
            public static final BooleanSetting EXR_ENABLED =
                    bool("caustica.rt.screenshots.exr", "screenshots.exr-enabled", false);

            private Screenshots() {
            }
        }

        /**
         * The accumulated still render the hotkey runs: how many frames of one viewpoint it sums before it
         * divides them out into the saved PNG, and whether the run first resizes the window to give the
         * picture more samples than the display has pixels.
         */
        public static final class Still {
            /**
             * Frames per run. The run averages what it gets, so this is the noise-reduction dial and the
             * waiting time at the same time; a viewpoint change restarts the count without changing it.
             * Ignored while {@link #INFINITE} is on.
             */
            public static final IntSetting SAMPLES =
                    clampedInt("caustica.rt.still.samples", "still.samples", 528, 4, 1024);
            /**
             * Keep summing until the key is pressed again instead of stopping at {@link #SAMPLES}. The
             * screen shows the mean as it converges, so a vanilla F2 capture takes the accumulated picture
             * at any point; the stopping press resolves and saves the run.
             */
            public static final BooleanSetting INFINITE =
                    bool("caustica.rt.still.infinite", "still.infinite", true);
            /**
             * Resize the window to {@link #WIDTH} x {@link #HEIGHT} for the duration of a run, then put it
             * back. The render target, the display chain and the saved PNG all follow the window, so a
             * picture can be accumulated larger than the desktop; leaving fullscreen is never done
             * automatically, and a fullscreen run keeps the display's own size.
             */
            public static final BooleanSetting RESOLUTION_SWITCH =
                    bool("caustica.rt.still.resolutionSwitch", "still.resolution-switch", false);
            /** Window width a run switches to, in screen pixels; 0 keeps the current width. */
            public static final IntSetting WIDTH =
                    clampedInt("caustica.rt.still.width", "still.width", 3840, 0, 7680);
            /** Window height a run switches to, in screen pixels; 0 keeps the current height. */
            public static final IntSetting HEIGHT =
                    clampedInt("caustica.rt.still.height", "still.height", 2160, 0, 4320);
            /**
             * Filter the accumulated mean with the guide buffers before the display chain maps it. A run
             * without DLSS-RR sums raw frames, so its mean is white noise at about 1/sqrt(samples) of one
             * frame; the filter removes the part of that noise whose neighbours received the same light and
             * leaves material and silhouette edges alone. It cannot invent detail the sample count did not
             * reach. A run with DLSS-RR on is already reconstructed and skips this.
             */
            public static final BooleanSetting DENOISE =
                    bool("caustica.rt.still.denoise", "still.denoise", false);
            /** How much of the filter the mean takes: 100% is the whole kernel, 0% leaves the raw mean. */
            public static final FloatSetting DENOISE_STRENGTH =
                    clampedFloat("caustica.rt.still.denoiseStrength", "still.denoise-strength",
                            1.0f, 0.0f, 1.0f);
            /**
             * Sum with the estimator the earlier builds used: every sample is capped at eight times its
             * pixel's running mean, and the accumulator records no second moment. It is kept so a picture
             * taken with it stays reproducible, not because it measures better — the cap only ever lowers a
             * value, so it darkens the mean and flattens the edges it catches, and a spike that lands on the
             * first sample stays in the sum for the whole run. The filter also falls back to a fixed
             * 2/sqrt(N) tolerance, since a capped run has no measured noise to gate its taps with. Latched
             * when a run starts.
             */
            public static final BooleanSetting LEGACY_ACCUMULATION =
                    bool("caustica.rt.still.legacyAccumulation", "still.legacy-accumulation", false);

            private Still() {
            }
        }

        /** Startup Vulkan inventory + {@code VK_EXT_device_fault} reporting on device loss. See {@code VulkanDiagnostics}. */
        public static final class Diagnostics {
            /** Heavy driver-side crash diagnostics: vendor diagnostics-config extensions (shader debug
             * info, resource tracking, automatic checkpoints, shader error reporting) and the
             * {@code deviceFaultVendorBinary} feature (vendor-format crash dump on device loss). Off by
             * default: measured ~10x BLAS build time / -20% fps when enabled. Plain {@code deviceFault}
             * reporting (fault addresses + vendor records) is always on and unaffected. Turn on only
             * while chasing a live device-loss crash. */
            public static final BooleanSetting HEAVY_CRASH_DIAGNOSTICS =
                    bool("caustica.rt.heavyCrashDiagnostics", "diagnostics.heavy-crash-diagnostics", false);

            private Diagnostics() {
            }
        }

        /**
         * HDR display output. When enabled the swapchain is created in PQ (ST.2084/HDR10 — the display-ready
         * encoding both HDR10 swapchains and DLSS Frame Generation require; whatever pixel format the surface
         * pairs with that color space, commonly a 10-bit UNORM), falling back to SDR if the surface doesn't
         * advertise it. The ACES LUT owns scene-to-display mapping; {@code uiNits} places SDR-authored UI
         * in that PQ output, while {@code peakNits} selects the LUT's mastering target.
         */
        public static final class Hdr {
            public static final BooleanSetting ENABLED = bool("caustica.rt.hdr", "hdr.enabled", false);
            public static final FloatSetting UI_NITS =
                    clampedFloat("caustica.rt.hdr.uiNits", "hdr.ui-nits", 200.0f, 80.0f, 500.0f);

            // ACES HDR LUTs are available only for these mastering targets.
            public static final List<Integer> PEAK_NITS_STEPS = List.of(500, 1000, 2000, 4000);
            public static final IntSetting PEAK_NITS =
                    intChoice("caustica.rt.hdr.peakNits", "hdr.peak-nits", 1000, PEAK_NITS_STEPS);

            // Surface capability and current swapchain state are separate: HDR controls remain available
            // while the swapchain is native SDR, so enabling HDR can recreate it in PQ.
            private static volatile boolean SWAPCHAIN_PQ_AVAILABLE = false;
            private static volatile boolean SWAPCHAIN_PQ_ACTIVE = false;

            private Hdr() {
            }

            public static void setSwapchainPqAvailable(boolean available) {
                SWAPCHAIN_PQ_AVAILABLE = available;
            }

            public static void setSwapchainPqActive(boolean active) {
                SWAPCHAIN_PQ_ACTIVE = active;
            }

            /**
             * Whether this session's surface can create a PQ swapchain, independent of which format the
             * current swapchain uses.
             */
            public static boolean swapchainPqAvailable() {
                return SWAPCHAIN_PQ_AVAILABLE;
            }

            /** Whether the currently configured swapchain is HDR10/PQ rather than native SDR. */
            public static boolean swapchainPqActive() {
                return SWAPCHAIN_PQ_ACTIVE;
            }

            /**
             * Whether the HDR display path (world HDR + PQ swapchain + UI overlay) should be active this
             * frame. The option invalidates the surface configuration after changing {@link #ENABLED};
             * the ordinary resize/configure path recreates the swapchain in SDR or PQ.
             */
            public static boolean enabled() {
                return SWAPCHAIN_PQ_ACTIVE && ENABLED.value();
            }

            /** Absolute brightness assigned to SDR-authored UI in the PQ output. */
            public static float uiNits() {
                return UI_NITS.value();
            }

        }
    }

    public static final class Ngx {
        public static final OptionalStringSetting PATH = optionalString("caustica.ngx.path", "ngx.path");

        private Ngx() {
        }
    }

    /**
     * FidelityFX. {@code path} points at {@code ffxshim.dll} or a directory holding it and
     * {@code amd_fidelityfx_vk.dll}, which is how a locally built SDK drop is tested without
     * rebuilding the mod. Unset uses the natives bundled in the jar.
     */
    public static final class Ffx {
        public static final OptionalStringSetting PATH = optionalString("caustica.ffx.path", "ffx.path");

        private Ffx() {
        }
    }

    private static BooleanSetting bool(String key, String tomlPath, boolean fallback) {
        return new BooleanSetting(key, tomlPath, fallback);
    }

    private static StringSetting string(String key, String tomlPath, String fallback, UnaryOperator<String> sanitize) {
        return new StringSetting(key, tomlPath, fallback, sanitize);
    }

    private static OptionalStringSetting optionalString(String key, String tomlPath) {
        return new OptionalStringSetting(key, tomlPath);
    }

    private static IntSetting intValue(String key, String tomlPath, int fallback) {
        return new IntSetting(key, tomlPath, fallback, v -> v);
    }

    private static IntSetting intAtLeast(String key, String tomlPath, int fallback, int min) {
        return new IntSetting(key, tomlPath, fallback, v -> Math.max(min, v));
    }

    private static IntSetting intChoice(String key, String tomlPath, int fallback, List<Integer> choices) {
        return new IntSetting(key, tomlPath, fallback, v -> choices.contains(v) ? v : fallback);
    }

    private static IntSetting clampedInt(String key, String tomlPath, int fallback, int min, int max) {
        return new IntSetting(key, tomlPath, fallback, v -> Math.clamp(v, min, max));
    }

    private static FloatSetting finiteFloat(String key, String tomlPath, float fallback) {
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v, v -> Double.isFinite(v) ? v : fallback);
    }

    private static FloatSetting exposureScale(String key, String tomlPath, float fallback) {
        // Math.clamp passes NaN through, and parseDouble accepts "nan"; a non-finite value must fall
        // back to the default rather than poison the stored setting and round-trip through the file.
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v,
                v -> Double.isFinite(v) ? Math.clamp(v, 1.0e-4, 1.0e4) : fallback);
    }

    private static FloatSetting clampedFloat(String key, String tomlPath, float fallback, float min, float max) {
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v,
                v -> Double.isFinite(v) ? Math.clamp(v, min, max) : fallback);
    }

    private static int defaultWorkerThreads() {
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4);
    }
}
