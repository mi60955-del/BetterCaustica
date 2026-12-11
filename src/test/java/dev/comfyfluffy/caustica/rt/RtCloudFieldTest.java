package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.rt.RtCloudField.Frame;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float2;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the invariant {@link RtCloudField} exists for: the shaders sample the cloud noise in rebased
 * XZ, so the pushed anchors have to make a fixed world point map to the same texel no matter where
 * the terrain origin currently sits. A rebase that broke this would shift the whole sky by the
 * distance the player walked, which is the bug the anchors were added for.
 *
 * <p>The sampling formulas here mirror itrp_volume.slang exactly: the deck reads
 * {@code (rebased + drift) * scale * frequency + anchor}, and the flat layer walks a grid whose
 * boundaries sit at {@code k * 12 - flatFrac} and shades each cell at its own centre plus the drift.
 */
class RtCloudFieldTest {
    private static final float SCALE = 1.7f;
    private static final float BASE_FREQUENCY = 0.0007f;
    private static final float DETAIL_FREQUENCY = 0.007f;
    private static final double FLAT_CELL = 12.0;
    private static final double TOLERANCE = 1.0e-6;

    private static Frame frame(int blockX, int blockZ, double deckDriftX, double deckDriftZ,
                               double flatDriftX, double flatDriftZ) {
        return RtCloudField.frame(blockX, blockZ, deckDriftX, deckDriftZ, flatDriftX, flatDriftZ,
                SCALE, BASE_FREQUENCY, DETAIL_FREQUENCY);
    }

    /** One texture coordinate as the shader builds it, reduced modulo the wrapping volume's period. */
    private static double uv(double rebasedPosition, double drift, double frequency, double anchor) {
        double coordinate = (rebasedPosition + drift) * (double) SCALE * frequency + anchor;
        return coordinate - Math.floor(coordinate);
    }

    @Test
    void deckSamplesTheSameTexelAcrossARebase() {
        double worldX = 1234.5;
        double worldZ = -887.25;
        double driftX = 321.75;
        double driftZ = 41.5;
        Frame before = frame(0, 0, driftX, driftZ, 0, 0);
        // A rebase lands the origin on the player, an arbitrary whole number of blocks away.
        int rebasedX = 137;
        int rebasedZ = -91;
        Frame after = frame(rebasedX, rebasedZ, driftX, driftZ, 0, 0);

        double beforeShape = uv(worldX, driftX, BASE_FREQUENCY, before.anchor().x());
        double afterShape = uv(worldX - rebasedX, driftX, BASE_FREQUENCY, after.anchor().x());
        assertEquals(beforeShape, afterShape, TOLERANCE, "shape field jumped on rebase");

        double beforeDetail = uv(worldZ, driftZ, DETAIL_FREQUENCY, before.anchor().w());
        double afterDetail = uv(worldZ - rebasedZ, driftZ, DETAIL_FREQUENCY, after.anchor().w());
        assertEquals(beforeDetail, afterDetail, TOLERANCE, "detail field jumped on rebase");

        double beforeMap = uv(worldX, driftX, RtCloudField.COVERAGE_FREQUENCY, before.field().x());
        double afterMap = uv(worldX - rebasedX, driftX, RtCloudField.COVERAGE_FREQUENCY,
                after.field().x());
        assertEquals(beforeMap, afterMap, TOLERANCE, "coverage field jumped on rebase");
    }

    @Test
    void flatGridKeepsItsWorldCellAcrossARebase() {
        double worldX = 250.0;
        double driftX = -37.5;
        Frame before = frame(100, 0, 0, 0, driftX, 0);
        Frame after = frame(237, 0, 0, 0, driftX, 0);

        assertEquals(cellCentreWorldX(before, worldX, 100, driftX),
                cellCentreWorldX(after, worldX, 237, driftX), 1.0e-3,
                "flat cell centre jumped on rebase");
    }

    @Test
    void flatBoxSlidesWhileSamplingTheSameCloudSpacePoint() {
        double driftX = 3.0;
        double boxCentre = cellCentreWorldX(frame(100, 0, 0, 0, driftX, 0), 250.0, 100, driftX);
        double sample = boxCentre + driftX;

        // Half a cell of drift later the box itself has travelled half a cell, and the point that was
        // its centre is still inside it, sampling the same place in the cloud field.
        double laterDrift = driftX + 0.5;
        double laterCentre = cellCentreWorldX(frame(100, 0, 0, 0, laterDrift, 0), boxCentre, 100,
                laterDrift);
        assertEquals(boxCentre - 0.5, laterCentre, 1.0e-3, "flat box did not slide with the wind");
        assertEquals(sample, laterCentre + laterDrift, 1.0e-3,
                "flat box re-sampled while sliding");
    }

    @Test
    void windAndLeanStartOnTheAuthoredDiagonal() {
        Float2 wind = RtCloudField.samplingWind(0.0);
        assertEquals(9.0, wind.x(), TOLERANCE);
        assertEquals(3.5, wind.y(), TOLERANCE);
        Float2 lean = RtCloudField.lean(0.0);
        assertEquals(30.0, lean.x(), TOLERANCE);
        assertEquals(-12.0, lean.y(), TOLERANCE);
    }

    @Test
    void windAndLeanRotateWithTheRainAzimuth() {
        // Rain azimuth 0 blows toward +X; a quarter turn rotates both vectors the same way.
        Float2 wind = RtCloudField.samplingWind(Math.PI / 2.0);
        assertEquals(-3.5, wind.x(), 1.0e-5);
        assertEquals(9.0, wind.y(), 1.0e-5);
        Float2 lean = RtCloudField.lean(Math.PI / 2.0);
        assertEquals(12.0, lean.x(), 1.0e-5);
        assertEquals(30.0, lean.y(), 1.0e-5);
    }

    @Test
    void fractionStaysHalfOpen() {
        assertEquals(0.25, RtCloudField.fraction(2.25), TOLERANCE);
        assertEquals(0.75, RtCloudField.fraction(-1.25), TOLERANCE);
        assertEquals(0.0, RtCloudField.fraction(3.0), TOLERANCE);
        assertEquals(1.5, RtCloudField.fraction(25.5, FLAT_CELL), TOLERANCE);
        assertTrue(RtCloudField.fraction(-0.0001) > 0.999);
    }

    /** World X of the grid cell centre containing {@code worldX}, as itrpFlatClouds walks it. */
    private static double cellCentreWorldX(Frame frame, double worldX, int blockX, double driftX) {
        double flatFrac = frame.field().z();
        double shifted = (worldX - blockX) + flatFrac;
        double cell = Math.floor(shifted / FLAT_CELL);
        double centreRebased = (cell + 0.5) * FLAT_CELL - flatFrac;
        return centreRebased + blockX;
    }
}
