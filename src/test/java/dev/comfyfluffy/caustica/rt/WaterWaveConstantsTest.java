package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Int4;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link RtWaterWaves} to {@code water.slang}, which owns the wave field.
 *
 * <p>The host has to reproduce the shader's spectrum to the bit: each pushed anchor is {@code k d . O} for
 * the origin's own {@code O}, each clock phase is {@code -omega t}, and the lattice split is measured in the
 * band's noise cells. A wavelength edited on one side and not the other does not fail to compile; it makes
 * the field drift against the world, which is exactly the teleport the pushed data exists to remove.
 *
 * <p>Two kinds of check: the source-pairing tests read the tables out of the shader and compare them, and
 * the behavioural tests rebuild the shader's phase arithmetic from the pushed data and assert the property
 * it is there for -- that a rebase changes the numbers the host sends and not the sea.
 */
final class WaterWaveConstantsTest {
    private static final Path WATER_SHADER = Path.of("shaders/pipelines/world/water.slang");
    private static final double TAU = 2.0 * Math.PI;

    /** One {@code public static const <type> NAME = <literal>;} declaration. */
    private static final Pattern SCALAR =
            Pattern.compile("public static const \\w+\\s+(\\w+)\\s*=\\s*([^;]+);");
    /** One {@code public static const <type> NAME[...] = { ... };} declaration, array body in group 2. */
    private static final Pattern ARRAY =
            Pattern.compile("public static const \\w+\\s+(\\w+)\\s*\\[[^]]*]\\s*=\\s*\\{([^}]*)};",
                    Pattern.DOTALL);
    /** One {@code float2(x, y)} literal inside an array body. */
    private static final Pattern PAIR = Pattern.compile("\\(([-\\d.]+)\\s*,\\s*([-\\d.]+)\\)");

    @Test
    void bandCountMatchesTheShader() throws IOException {
        String source = Files.readString(WATER_SHADER);
        assertEquals(RtWaterWaves.BANDS, (int) constant(source, "WAVE_BANDS"),
                "WAVE_BANDS moved; the push arrays are sized from RtWaterWaves.BANDS");
        assertEquals(RtWaterWaves.HEADINGS, (int) constant(source, "WAVE_PER_BAND"),
                "WAVE_PER_BAND moved; the per-heading anchors are indexed from RtWaterWaves.HEADINGS");
    }

    @Test
    void spectrumTablesMatchTheShader() throws IOException {
        String source = Files.readString(WATER_SHADER);
        assertArray(RtWaterWaves.BAND_LAMBDA, array(source, "WAVE_BAND_LAMBDA"), "WAVE_BAND_LAMBDA");
        float[][] directions = pairs(source, "WAVE_BAND_DIR");
        assertEquals(RtWaterWaves.BANDS, directions.length, "WAVE_BAND_DIR lost a band");
        for (int b = 0; b < RtWaterWaves.BANDS; b++) {
            assertEquals(directions[b][0], RtWaterWaves.BAND_DIR_X[b],
                    "WAVE_BAND_DIR[" + b + "].x drifted from RtWaterWaves.BAND_DIR_X");
            assertEquals(directions[b][1], RtWaterWaves.BAND_DIR_Z[b],
                    "WAVE_BAND_DIR[" + b + "].y drifted from RtWaterWaves.BAND_DIR_Z");
        }
        float[][] rotations = pairs(source, "WAVE_HEADING_ROT");
        assertEquals(RtWaterWaves.HEADINGS, rotations.length, "WAVE_HEADING_ROT lost a heading");
        for (int j = 0; j < RtWaterWaves.HEADINGS; j++) {
            assertEquals(rotations[j][0], RtWaterWaves.HEADING_COS[j],
                    "WAVE_HEADING_ROT[" + j + "].x drifted from RtWaterWaves.HEADING_COS");
            assertEquals(rotations[j][1], RtWaterWaves.HEADING_SIN[j],
                    "WAVE_HEADING_ROT[" + j + "].y drifted from RtWaterWaves.HEADING_SIN");
        }
    }

    @Test
    void waveNumbersMatchTheShader() throws IOException {
        String source = Files.readString(WATER_SHADER);
        assertEquals((float) constant(source, "WAVE_G"), RtWaterWaves.G, "WAVE_G drifted");
        assertEquals((float) constant(source, "WAVE_SPEED"), RtWaterWaves.SPEED, "WAVE_SPEED drifted");
        assertEquals((float) constant(source, "WAVE_WARP_CELLS"), RtWaterWaves.WARP_CELLS,
                "WAVE_WARP_CELLS drifted; the lattice split is measured in cells of the band");
    }

    @Test
    void originPhasesReconstructTheWorldLockedField() {
        // The shader shades at q_local = q_world - O. Its phase is k d . q_local plus the pushed anchor, and
        // the pushed anchor is k d . O, so the pair must come out at k d . q_world for every heading.
        int blockX = 4096;
        int blockY = 62;
        int blockZ = 4096;
        Float4 controls = new Float4(1f, 1f, 1f, 1f);
        RtWaterWaves.Frame frame = RtWaterWaves.frame(blockX, blockY, blockZ, controls, 1234.5, 1234.5);
        float[][] points = {{0f, 0f}, {12f, -340f}, {-77f, 55f}, {400f, -120f}};
        float surfaceY = 62.9f;
        for (int b = 0; b < RtWaterWaves.BANDS; b++) {
            float lambda = RtWaterWaves.BAND_LAMBDA[b];
            float k = 2f * RtWaterWaves.PI / lambda;
            for (int j = 0; j < RtWaterWaves.HEADINGS; j++) {
                float cs = RtWaterWaves.HEADING_COS[j];
                float sn = RtWaterWaves.HEADING_SIN[j];
                float dx = cs * RtWaterWaves.BAND_DIR_X[b] - sn * RtWaterWaves.BAND_DIR_Z[b];
                float dz = sn * RtWaterWaves.BAND_DIR_X[b] + cs * RtWaterWaves.BAND_DIR_Z[b];
                float anchor = heading(frame, b, j);
                for (float[] point : points) {
                    float localQx = (point[0] - blockX) - (surfaceY - blockY);
                    float localQz = (point[1] - blockZ) - (surfaceY - blockY);
                    float worldQx = point[0] - surfaceY;
                    float worldQz = point[1] - surfaceY;
                    double rebuilt = (double) k * ((double) dx * localQx + (double) dz * localQz) + anchor;
                    double authored = (double) k * ((double) dx * worldQx + (double) dz * worldQz);
                    assertPhaseEquals(authored, rebuilt,
                            "band " + b + " heading " + j + " does not land on the world-locked phase");
                }
            }
        }
    }

    @Test
    void latticeSplitIsExact() {
        // q/cell + frac, sampled on the lattice at floor(...) + cellOffset, is the world-locked q_world/cell
        // sampled at floor(...); the split exists because the cell hash is not periodic.
        int blockX = -777;
        int blockY = 100;
        int blockZ = 33;
        RtWaterWaves.Frame frame = RtWaterWaves.frame(blockX, blockY, blockZ, new Float4(1f, 1f, 1f, 1f),
                17.0, 17.0);
        float[] offsets = {-3.5f, -0.25f, 0f, 0.4f, 7.75f};
        for (int b = 0; b < RtWaterWaves.BANDS; b++) {
            float cell = RtWaterWaves.BAND_LAMBDA[b] * RtWaterWaves.WARP_CELLS;
            float originX = (float) (blockX - blockY);
            float originZ = (float) (blockZ - blockY);
            float fracX = frame.previous()[b].y();
            float fracZ = frame.previous()[b].z();
            Int4 cellOffset = frame.cellOffset()[b];
            for (float offset : offsets) {
                assertLatticeAxis(originX, cell, fracX, cellOffset.x(), offset, "band " + b + " x");
                assertLatticeAxis(originZ, cell, fracZ, cellOffset.y(), offset, "band " + b + " z");
            }
        }
    }

    @Test
    void phasesStayInTheRangeTheShaderAdds() {
        int blockX = -12345;
        int blockY = 64;
        int blockZ = 98765;
        RtWaterWaves.Frame frame = RtWaterWaves.frame(blockX, blockY, blockZ, new Float4(1f, 1f, 1f, 1f),
                98765.4, 98765.3);
        for (int b = 0; b < RtWaterWaves.BANDS; b++) {
            Float4 phase = frame.phase()[b];
            Float4 previous = frame.previous()[b];
            for (float value : new float[]{phase.x(), phase.y(), phase.z(), phase.w(),
                    previous.x(), previous.y(), previous.z()}) {
                assertTrue(value >= 0f && value < (float) TAU,
                        "a pushed phase left [0, 2pi): " + value);
            }
            // A negative origin still has to floor into the lattice: truncation would put the fractional
            // part outside [0, 1) and slide the sampled pattern by a whole cell.
            float cell = RtWaterWaves.BAND_LAMBDA[b] * RtWaterWaves.WARP_CELLS;
            assertEquals((int) Math.floor((blockX - blockY) / (double) cell), frame.cellOffset()[b].x(),
                    "band " + b + " x lattice offset is not a floor");
            assertEquals((int) Math.floor((blockZ - blockY) / (double) cell), frame.cellOffset()[b].y(),
                    "band " + b + " z lattice offset is not a floor");
        }
    }

    @Test
    void clockPhaseAdvancesAtTheBandsOwnFrequency() {
        Float4 controls = new Float4(1f, 1f, 1f, 1f);
        double clock = 4000.0;
        double step = 1.0 / 60.0;
        RtWaterWaves.Frame now = RtWaterWaves.frame(0, 62, 0, controls, clock, clock - step);
        RtWaterWaves.Frame next = RtWaterWaves.frame(0, 62, 0, controls, clock + step, clock);
        for (int b = 0; b < RtWaterWaves.BANDS; b++) {
            float lambda = RtWaterWaves.BAND_LAMBDA[b];
            double k = 2.0 * RtWaterWaves.PI / lambda;
            double omega = Math.sqrt(RtWaterWaves.G * k) * RtWaterWaves.SPEED;
            double expected = -omega * step;
            double advanced = next.phase()[b].w() - now.phase()[b].w();
            assertPhaseEquals(expected, advanced, "band " + b + " clock phase advanced at the wrong rate");
            // The previous clock is the frame before, so the temporal gradient compares the right two phases.
            assertPhaseEquals(now.previous()[b].x(), now.phase()[b].w() + omega * step,
                    "band " + b + " previous clock phase is not the previous frame's");
        }
    }

    /**
     * One axis of the lattice split: {@code q/cell + frac} sampled on the lattice at {@code floor(...) +
     * cellOffset} has to be the world-locked {@code q_world/cell} sampled at {@code floor(...)}.
     */
    private static void assertLatticeAxis(float origin, float cell, float frac, int cellOffset, float offset,
                                          String message) {
        double local = offset / cell + frac;
        double world = (offset + origin) / cell;
        assertEquals((int) Math.floor(world), (int) Math.floor(local) + cellOffset,
                message + ": the shifted lattice lands in the wrong cell");
        assertEquals(world - Math.floor(world), local - Math.floor(local), 1e-5,
                message + ": the sample sits at the wrong place inside the cell");
    }

    private static void assertPhaseEquals(double expected, double actual, String message) {
        double turns = (actual - expected) / TAU;
        double error = Math.abs(turns - Math.rint(turns)) * TAU;
        assertTrue(error < 1e-2, message + " (off by " + error + " rad)");
    }

    private static float heading(RtWaterWaves.Frame frame, int band, int heading) {
        Float4 phase = frame.phase()[band];
        return heading == 0 ? phase.x() : heading == 1 ? phase.y() : phase.z();
    }

    private static void assertArray(float[] expected, float[] actual, String name) {
        assertEquals(expected.length, actual.length, name + " changed length");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], name + "[" + i + "] drifted from RtWaterWaves");
        }
    }

    /** One scalar {@code static const}; a division such as {@code 1.0 / 64.0} is evaluated. */
    private static double constant(String source, String name) {
        Matcher matcher = SCALAR.matcher(source);
        while (matcher.find()) {
            if (!matcher.group(1).equals(name)) {
                continue;
            }
            String literal = matcher.group(2).split("//")[0].trim();
            String[] parts = literal.split("/");
            assertTrue(parts.length <= 2, name + " is not a plain number or a ratio: " + literal);
            double value = number(parts[0].trim());
            return parts.length == 2 ? value / number(parts[1].trim()) : value;
        }
        throw new AssertionError(name + " is not declared in water.slang");
    }

    /** Every plain number in the braced body of {@code name[...] = { ... };}. */
    private static float[] array(String source, String name) {
        Matcher matcher = ARRAY.matcher(source);
        while (matcher.find()) {
            if (!matcher.group(1).equals(name)) {
                continue;
            }
            String[] entries = matcher.group(2).replaceAll("//[^\\n]*", "").split(",");
            float[] values = new float[entries.length];
            for (int i = 0; i < entries.length; i++) {
                values[i] = (float) number(entries[i].trim());
            }
            return values;
        }
        throw new AssertionError(name + " is not declared as an array in water.slang");
    }

    /** Every {@code float2(x, y)} in the braced body of {@code name[...] = { ... };}. */
    private static float[][] pairs(String source, String name) {
        Matcher matcher = ARRAY.matcher(source);
        while (matcher.find()) {
            if (!matcher.group(1).equals(name)) {
                continue;
            }
            Matcher pair = PAIR.matcher(matcher.group(2).replaceAll("//[^\\n]*", ""));
            java.util.List<float[]> values = new java.util.ArrayList<>();
            while (pair.find()) {
                values.add(new float[]{(float) number(pair.group(1)), (float) number(pair.group(2))});
            }
            return values.toArray(new float[0][]);
        }
        throw new AssertionError(name + " is not declared as an array of float2 in water.slang");
    }

    private static double number(String literal) {
        String trimmed = literal.trim().replace("f", "").replace("F", "");
        return Double.parseDouble(trimmed);
    }
}
