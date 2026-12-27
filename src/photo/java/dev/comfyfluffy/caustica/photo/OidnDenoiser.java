package dev.comfyfluffy.caustica.photo;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Intel Open Image Denoise (CPU) for the camera's traced frames.
 *
 * <p>The renderer hands the camera a scene-linear float image. When DLSS Ray Reconstruction is off the
 * camera either accumulates frames (multi-sample still) or takes a single noisy frame; OIDN filters what
 * path-tracing noise the accumulation did not average away. The native runtime is bundled in the photo jar
 * and extracted once, like the renderer's NGX libraries; a missing or unsupported runtime only logs a
 * warning and leaves the frame untouched.
 */
final class OidnDenoiser {
    private static final Logger LOGGER = LoggerFactory.getLogger("bettercaustica_photo");
    private static final Linker LINKER = Linker.nativeLinker();
    private static final Object LOCK = new Object();
    private static final String RESOURCE_DIR = "/bettercaustica_photo/natives/windows-x64/";
    /** Files extracted from the jar. */
    private static final String[] BUNDLED_FILES = {
            "OpenImageDenoise.dll",
            "OpenImageDenoise_core.dll",
            "OpenImageDenoise_device_cpu.dll",
            "tbb12.dll",
            "tbbbind.dll",
            "tbbbind_2_0.dll",
            "tbbbind_2_5.dll",
    };
    /** Load order for dependencies: core, TBB, CPU device, then the public API. */
    private static final String[] LOAD_ORDER = {
            "OpenImageDenoise_core.dll",
            "tbb12.dll",
            "OpenImageDenoise_device_cpu.dll",
            "OpenImageDenoise.dll",
    };
    private static final int OIDN_DEVICE_TYPE_CPU = 1;
    private static final int OIDN_FORMAT_FLOAT3 = 3;
    private static final int OIDN_QUALITY_HIGH = 6;

    private static boolean initialized;
    private static boolean failed;
    private static MemorySegment device = MemorySegment.NULL;

    private static MethodHandle oidnIsCPUDeviceSupported;
    private static MethodHandle oidnNewDevice;
    private static MethodHandle oidnCommitDevice;
    private static MethodHandle oidnNewBuffer;
    private static MethodHandle oidnWriteBuffer;
    private static MethodHandle oidnReadBuffer;
    private static MethodHandle oidnReleaseBuffer;
    private static MethodHandle oidnNewFilter;
    private static MethodHandle oidnSetFilterImage;
    private static MethodHandle oidnSetFilterBool;
    private static MethodHandle oidnSetFilterInt;
    private static MethodHandle oidnCommitFilter;
    private static MethodHandle oidnExecuteFilter;
    private static MethodHandle oidnReleaseFilter;
    private static MethodHandle oidnGetDeviceError;

    private OidnDenoiser() {
    }

    /**
     * Denoises an interleaved linear-light RGB float image, returning a fresh array, or {@code null} when
     * OIDN is unavailable or failed (the caller then keeps the original frame). Serialized because one
     * OIDN device and its error state are shared.
     */
    static float[] denoise(float[] rgb, int width, int height) {
        if (rgb == null || width <= 0 || height <= 0 || rgb.length != 3 * width * height) {
            return null;
        }
        synchronized (LOCK) {
            if (!ensureInitialized()) {
                return null;
            }
            try {
                return run(rgb, width, height);
            } catch (Throwable error) {
                LOGGER.warn("OIDN denoise failed; keeping the undenoised frame", error);
                return null;
            }
        }
    }

    private static boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            String os = System.getProperty("os.name", "").toLowerCase();
            String arch = System.getProperty("os.arch", "").toLowerCase();
            if (!os.contains("win") || !(arch.equals("x86_64") || arch.equals("amd64"))) {
                throw new IllegalStateException("bundled Open Image Denoise runtime is Windows x64 only");
            }
            Path dir = locateRuntime();
            for (String name : LOAD_ORDER) {
                Path library = dir.resolve(name);
                if ("OpenImageDenoise.dll".equals(name) || Files.isRegularFile(library)) {
                    System.load(library.toAbsolutePath().toString());
                }
            }
            bind(SymbolLookup.loaderLookup());
            if (!(boolean) oidnIsCPUDeviceSupported.invokeExact()) {
                throw new IllegalStateException("Open Image Denoise CPU device is not supported on this CPU");
            }
            MemorySegment created = (MemorySegment) oidnNewDevice.invokeExact(OIDN_DEVICE_TYPE_CPU);
            if (created == null || created.equals(MemorySegment.NULL)) {
                checkError(MemorySegment.NULL, "device creation");
                throw new IllegalStateException("Open Image Denoise returned no device");
            }
            device = created;
            oidnCommitDevice.invokeExact(device);
            checkError(device, "device initialization");
            initialized = true;
            LOGGER.info("OIDN denoiser initialized from {}", dir);
            return true;
        } catch (Throwable error) {
            failed = true;
            device = MemorySegment.NULL;
            LOGGER.warn("OIDN denoise unavailable: {}", error.toString());
            return false;
        }
    }

    private static Path locateRuntime() throws IOException {
        String override = System.getProperty("bettercaustica_photo.oidnDir");
        if (override != null && !override.isBlank()) {
            Path dir = Path.of(override);
            if (Files.isRegularFile(dir.resolve("OpenImageDenoise.dll"))) {
                return dir;
            }
        }
        Path dir = FabricLoader.getInstance().getGameDir()
                .resolve("bettercaustica-photo").resolve("natives").resolve("windows-x64");
        Files.createDirectories(dir);
        for (String name : BUNDLED_FILES) {
            Path target = dir.resolve(name);
            byte[] bytes;
            try (InputStream input = OidnDenoiser.class.getResourceAsStream(RESOURCE_DIR + name)) {
                if (input == null) {
                    throw new IOException("bundled Open Image Denoise runtime is missing " + name);
                }
                bytes = input.readAllBytes();
            }
            if (!sameBytes(target, bytes)) {
                Files.write(target, bytes);
            }
        }
        return dir;
    }

    private static boolean sameBytes(Path path, byte[] bytes) throws IOException {
        try {
            return Files.size(path) == bytes.length && Arrays.equals(Files.readAllBytes(path), bytes);
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    private static void bind(SymbolLookup lookup) {
        oidnIsCPUDeviceSupported = handle(lookup, "oidnIsCPUDeviceSupported", FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN));
        oidnNewDevice = handle(lookup, "oidnNewDevice", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        oidnCommitDevice = handle(lookup, "oidnCommitDevice", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        oidnNewBuffer = handle(lookup, "oidnNewBuffer", FunctionDescriptor.of(ValueLayout.ADDRESS,
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        oidnWriteBuffer = handle(lookup, "oidnWriteBuffer", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        oidnReadBuffer = handle(lookup, "oidnReadBuffer", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        oidnReleaseBuffer = handle(lookup, "oidnReleaseBuffer", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        oidnNewFilter = handle(lookup, "oidnNewFilter", FunctionDescriptor.of(ValueLayout.ADDRESS,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        oidnSetFilterImage = handle(lookup, "oidnSetFilterImage", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
        oidnSetFilterBool = handle(lookup, "oidnSetFilterBool", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
                ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN));
        oidnSetFilterInt = handle(lookup, "oidnSetFilterInt", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
                ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        oidnCommitFilter = handle(lookup, "oidnCommitFilter", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        oidnExecuteFilter = handle(lookup, "oidnExecuteFilter", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        oidnReleaseFilter = handle(lookup, "oidnReleaseFilter", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        oidnGetDeviceError = handle(lookup, "oidnGetDeviceError", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    }

    private static MethodHandle handle(SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(lookup.find(name)
                .orElseThrow(() -> new IllegalStateException("OpenImageDenoise missing export " + name)), descriptor);
    }

    private static float[] run(float[] rgb, int width, int height) throws Throwable {
        long bytes = Math.multiplyExact(Math.multiplyExact((long) width, height), 12L);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment input = arena.allocate(bytes);
            MemorySegment output = arena.allocate(bytes);
            MemorySegment.copy(rgb, 0, input, ValueLayout.JAVA_FLOAT, 0, rgb.length);
            MemorySegment colorBuffer = MemorySegment.NULL;
            MemorySegment outputBuffer = MemorySegment.NULL;
            MemorySegment filter = MemorySegment.NULL;
            try {
                colorBuffer = (MemorySegment) oidnNewBuffer.invokeExact(device, bytes);
                outputBuffer = (MemorySegment) oidnNewBuffer.invokeExact(device, bytes);
                checkError(device, "buffer allocation");
                oidnWriteBuffer.invokeExact(colorBuffer, 0L, bytes, input);
                MemorySegment filterType = arena.allocateFrom("RT");
                filter = (MemorySegment) oidnNewFilter.invokeExact(device, filterType);
                checkError(device, "filter creation");
                oidnSetFilterImage.invokeExact(filter, arena.allocateFrom("color"), colorBuffer,
                        OIDN_FORMAT_FLOAT3, (long) width, (long) height, 0L, 0L, 0L);
                oidnSetFilterImage.invokeExact(filter, arena.allocateFrom("output"), outputBuffer,
                        OIDN_FORMAT_FLOAT3, (long) width, (long) height, 0L, 0L, 0L);
                oidnSetFilterBool.invokeExact(filter, arena.allocateFrom("hdr"), true);
                oidnSetFilterBool.invokeExact(filter, arena.allocateFrom("srgb"), false);
                oidnSetFilterInt.invokeExact(filter, arena.allocateFrom("quality"), OIDN_QUALITY_HIGH);
                oidnCommitFilter.invokeExact(filter);
                checkError(device, "filter setup");
                oidnExecuteFilter.invokeExact(filter);
                checkError(device, "denoise");
                oidnReadBuffer.invokeExact(outputBuffer, 0L, bytes, output);
                checkError(device, "readback");
                float[] result = new float[rgb.length];
                MemorySegment.copy(output, ValueLayout.JAVA_FLOAT, 0L, result, 0, result.length);
                return result;
            } finally {
                if (!filter.equals(MemorySegment.NULL)) {
                    try {
                        oidnReleaseFilter.invokeExact(filter);
                    } catch (Throwable ignored) {
                    }
                }
                if (!colorBuffer.equals(MemorySegment.NULL)) {
                    try {
                        oidnReleaseBuffer.invokeExact(colorBuffer);
                    } catch (Throwable ignored) {
                    }
                }
                if (!outputBuffer.equals(MemorySegment.NULL)) {
                    try {
                        oidnReleaseBuffer.invokeExact(outputBuffer);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static void checkError(MemorySegment target, String operation) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment message = arena.allocate(ValueLayout.ADDRESS);
            int code = (int) oidnGetDeviceError.invokeExact(target, message);
            if (code != 0) {
                MemorySegment pointer = message.get(ValueLayout.ADDRESS, 0);
                String text = pointer.equals(MemorySegment.NULL) ? "" : pointer.reinterpret(4096).getString(0);
                throw new IllegalStateException("OIDN " + operation + " failed (" + code + "): " + text);
            }
        }
    }
}
