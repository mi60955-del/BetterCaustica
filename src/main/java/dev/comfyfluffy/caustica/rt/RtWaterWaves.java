package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Int4;

/**
 * Builds the per-band data that pins the water wave field to the world.
 *
 * <p>The shaders shade water at the rebased hit position, and two terms of a wave's phase depend on where
 * that origin sits: the plane wave's {@code k d . q} moves with it, and the phase warp's noise lattice is
 * sampled in cells of the band. Folding the origin into the pushed data keeps both exact. Each heading
 * receives the phase the origin contributes, each band receives its clock phase for this frame, and the
 * lattice receives the shift split into a fractional part (which only slides the sample) and an integer
 * part (which moves the lattice). The cell hash is not periodic, so that split is what stops the warp from
 * jumping when the origin changes.
 *
 * <p>Every phase is reduced modulo 2*pi on its own. Reducing a sum of them would not be exact: 2*pi is not
 * representable, so the reduction of a sum is not the sum of the reductions.
 *
 * <p>The tables and the arithmetic below mirror water.slang, which owns them. The order and width of every
 * operation is mirrored too, because the shader adds these numbers to phases it accumulates in float32; a
 * different order would leave a slowly drifting phase offset between the two sides. {@code
 * WaterWaveConstantsTest} reads the shader and fails when the tables drift apart.
 */
public final class RtWaterWaves {
    /** Wavelength bands, matching WAVE_BANDS in water.slang. */
    static final int BANDS = 7;
    /** Headings per band, matching WAVE_PER_BAND in water.slang. */
    static final int HEADINGS = 3;
    static final float G = 9.81f;
    static final float SPEED = 0.8f;
    static final float WARP_CELLS = 3.0f;
    static final float PI = 3.14159265359f;
    static final float[] BAND_LAMBDA = {1.25f, 2.44f, 4.75f, 9.27f, 18.07f, 35.3f, 68.8f};
    static final float[] BAND_DIR_X = {
            0.825336f, -0.989987f, 0.634636f, 0.054066f, -0.714369f, 0.999441f, -0.759544f};
    static final float[] BAND_DIR_Z = {
            0.564642f, 0.141156f, -0.772811f, 0.998537f, -0.699770f, 0.033439f, 0.650455f};
    static final float[] HEADING_COS = {0.540302f, 1.0f, 0.540302f};
    static final float[] HEADING_SIN = {-0.841471f, 0.0f, 0.841471f};

    private static final double TAU = 2.0 * Math.PI;

    private RtWaterWaves() {
    }

    /** The three WorldPush arrays, in the order the shader declares them. */
    public record Frame(Float4[] phase, Float4[] previous, Int4[] cellOffset) {
    }

    /**
     * Builds one frame of wave data for the current rebase origin and clock.
     *
     * @param blockX rebase origin X in blocks, the same value the shaders subtract from the world position
     * @param blockY rebase origin Y in blocks
     * @param blockZ rebase origin Z in blocks
     * @param controls {@code worldPush.waterWave}: x height, y wavelength scale, z clock rate, w reflectance
     * @param clock unwrapped wave clock in seconds, which must not be reduced before the per-band product
     * @param previousClock the clock the previous frame's phases were built from
     */
    public static Frame frame(int blockX, int blockY, int blockZ, Float4 controls, double clock,
                              double previousClock) {
        // Mirrors waterWaveControls(): the wavelength floor keeps k finite, the rate floor keeps the field
        // still rather than running backwards.
        float scale = Math.max(controls.y(), 0.01f);
        float rate = Math.max(controls.z(), 0.0f);
        // The shader folds surfaceY into the horizontal domain, so the origin it actually shades at is
        // (blockX - blockY, blockZ - blockY) away from the world-locked field. That pair is the whole of
        // the origin's effect; no per-axis rebase state is needed beyond these two differences.
        double originX = (double) blockX - (double) blockY;
        double originZ = (double) blockZ - (double) blockY;
        Float4[] phase = new Float4[BANDS];
        Float4[] previous = new Float4[BANDS];
        Int4[] cellOffset = new Int4[BANDS];
        float[] anchors = new float[HEADINGS];
        for (int b = 0; b < BANDS; b++) {
            float lambda = BAND_LAMBDA[b] * scale;
            float k = 2.0f * PI / lambda;
            float cell = lambda * WARP_CELLS;
            float omega = (float) Math.sqrt(G * k);
            float bandClock = (float) (rate * omega * SPEED);
            double clockPhase = wrap(-(double) bandClock * clock);
            double previousPhase = wrap(-(double) bandClock * previousClock);
            for (int j = 0; j < HEADINGS; j++) {
                float cs = HEADING_COS[j];
                float sn = HEADING_SIN[j];
                float dx = cs * BAND_DIR_X[b] - sn * BAND_DIR_Z[b];
                float dz = sn * BAND_DIR_X[b] + cs * BAND_DIR_Z[b];
                anchors[j] = (float) wrap((double) k * ((double) dx * originX + (double) dz * originZ));
            }
            double cellX = originX / (double) cell;
            double cellZ = originZ / (double) cell;
            double baseX = Math.floor(cellX);
            double baseZ = Math.floor(cellZ);
            phase[b] = new Float4(anchors[0], anchors[1], anchors[2], (float) clockPhase);
            previous[b] = new Float4((float) previousPhase,
                    (float) (cellX - baseX), (float) (cellZ - baseZ), 0f);
            cellOffset[b] = new Int4((int) baseX, (int) baseZ, 0, 0);
        }
        return new Frame(phase, previous, cellOffset);
    }

    /** Reduces a phase to [0, 2*pi), which is the form the shader adds it in. */
    private static double wrap(double phase) {
        double wrapped = phase - Math.floor(phase / TAU) * TAU;
        if (wrapped < 0.0) {
            wrapped += TAU;
        }
        // Rounding at the seam can land exactly on 2*pi; keep the range half-open.
        return wrapped >= TAU ? 0.0 : wrapped;
    }
}
