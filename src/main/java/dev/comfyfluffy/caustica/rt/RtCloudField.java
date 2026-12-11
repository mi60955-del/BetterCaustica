package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float2;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;

/**
 * Builds the per-frame lanes that pin the procedural cloud fields to the world and carry the two
 * layers' accumulated wind displacement.
 *
 * <p>The trace runs in rebased XZ, so a rebase (the terrain origin jumping once the player has walked
 * far enough) would otherwise drag both cloud layers sideways by the walked distance. Each field is
 * sampled as `(position + drift) * scale * frequency`, and the rebase origin's contribution to that
 * product is pushed as its fractional part: the noise volumes wrap at 1, so an integer shift is
 * invisible and only the remainder has to travel. The three fields have unrelated frequencies, hence
 * one anchor pair each. The flat layer's 12-block cell grid is anchored the same way through its phase
 * within one cell.
 *
 * <p>The drift offsets are accumulated by the caller in blocks of wind displacement with each layer's
 * speed already integrated, which is what lets a speed slider change the rate without rephasing the
 * field. The wind direction is the rain streaks' azimuth rotating the authored sampling wind, so one
 * control turns the whole sky; the deck's tower lean rotates with it.
 *
 * <p>The arithmetic mirrors itrp_volume.slang, which owns the frequencies. Everything here is double
 * until it is packed, because the world origin times a per-field frequency is large and its integer
 * part must be discarded exactly.
 */
public final class RtCloudField {
    /** Blocks per cell of the flat layer, mirroring FLAT_CELL in itrp_volume.slang. */
    static final double FLAT_CELL = 12.0;
    /** XZ frequency of the coverage map, mirroring the literal in volumeDensity/flatCellDensity. */
    static final double COVERAGE_FREQUENCY = 8.5e-5;
    /** The authored sampling wind, in blocks per unit drift clock, before the azimuth rotates it. */
    static final double WIND_X = 9.0;
    static final double WIND_Z = 3.5;
    /** The deck's authored tower shear at the top, in scaled blocks, before the azimuth rotates it. */
    static final double LEAN_X = 30.0;
    static final double LEAN_Z = -12.0;

    /** The four push lanes in struct order: cloudMotion, cloudAnchor, cloudField and cloudLean. */
    public record Frame(Float4 motion, Float4 anchor, Float4 field) {
    }

    private RtCloudField() {
    }

    /**
     * The authored wind rotated by the current azimuth, in blocks per unit drift clock. The visible
     * pattern travels the opposite way, exactly as the shader's `position + drift` sampling implies.
     */
    public static Float2 samplingWind(double azimuthRadians) {
        double cos = Math.cos(azimuthRadians);
        double sin = Math.sin(azimuthRadians);
        return new Float2((float) (WIND_X * cos - WIND_Z * sin),
                (float) (WIND_X * sin + WIND_Z * cos));
    }

    /** The deck's tower shear rotated to the same azimuth. */
    public static Float2 lean(double azimuthRadians) {
        double cos = Math.cos(azimuthRadians);
        double sin = Math.sin(azimuthRadians);
        return new Float2((float) (LEAN_X * cos - LEAN_Z * sin),
                (float) (LEAN_X * sin + LEAN_Z * cos));
    }

    /**
     * One frame of anchors and drift lanes.
     *
     * @param blockX rebase origin X in blocks, the same value the shaders subtract from world positions
     * @param blockZ rebase origin Z in blocks
     * @param deckDriftX deck wind displacement in blocks, in sampling direction
     * @param deckDriftZ deck wind displacement in blocks
     * @param flatDriftX flat wind displacement in blocks, in sampling direction
     * @param flatDriftZ flat wind displacement in blocks
     * @param scale the deck's rain-blended noise scale ({@code VolumeParams.scale})
     * @param baseFrequency the shape volume's XZ frequency ({@code volume.cloud-vol-base-noise})
     * @param detailFrequency the detail volume's XZ frequency ({@code volume.cloud-vol-detail-noise})
     */
    public static Frame frame(int blockX, int blockZ,
                              double deckDriftX, double deckDriftZ,
                              double flatDriftX, double flatDriftZ,
                              float scale, float baseFrequency, float detailFrequency) {
        double s = scale;
        Float4 motion = new Float4((float) deckDriftX, (float) deckDriftZ,
                (float) flatDriftX, (float) flatDriftZ);
        Float4 anchor = new Float4(
                (float) fraction(blockX * s * baseFrequency),
                (float) fraction(blockZ * s * baseFrequency),
                (float) fraction(blockX * s * detailFrequency),
                (float) fraction(blockZ * s * detailFrequency));
        // The flat grid is world grid plus drift: flatFrac is the phase of that shifted grid within
        // one cell, so boundaries sit at k*12 - flatFrac and the boxes slide with the wind.
        Float4 field = new Float4(
                (float) fraction(blockX * s * COVERAGE_FREQUENCY),
                (float) fraction(blockZ * s * COVERAGE_FREQUENCY),
                (float) fraction(blockX + flatDriftX, FLAT_CELL),
                (float) fraction(blockZ + flatDriftZ, FLAT_CELL));
        return new Frame(motion, anchor, field);
    }

    /** `value` reduced to [0, 1), which is what a wrapping sampler can see of a shift. */
    static double fraction(double value) {
        double reduced = value - Math.floor(value);
        return reduced >= 1.0 ? 0.0 : reduced;
    }

    /** `value` reduced to [0, period), used for the flat grid's phase within one cell. */
    static double fraction(double value, double period) {
        double reduced = value - Math.floor(value / period) * period;
        return reduced >= period ? 0.0 : reduced;
    }
}
