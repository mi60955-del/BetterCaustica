package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtTimeWarpTest {
    private static final float DT = 0.05f;

    @Test
    void firstReadingAndOrdinaryTickingStayAtNormalSpeed() {
        RtTimeWarp warp = new RtTimeWarp();
        Object level = new Object();
        assertEquals(1.0f, warp.update(level, 5000L, DT));
        for (int tick = 1; tick <= 100; tick++) {
            assertEquals(1.0f, warp.update(level, 5000L + tick, DT));
        }
    }

    @Test
    void timeSetStartsAtThePeakAndEasesBack() {
        RtTimeWarp warp = new RtTimeWarp();
        Object level = new Object();
        warp.update(level, 0L, DT);
        long clock = 6000L;
        // Quarter-day jump: half strength, so peak 7 and the jump frame is the fastest.
        float speed = warp.update(level, clock, DT);
        assertEquals(7.0f, speed, 1.0e-4f, "the burst starts at its peak");
        float previous = speed;
        for (int frame = 1; frame <= 20; frame++) {
            clock += 1L;
            speed = warp.update(level, clock, DT);
            if (frame < 20) {
                assertTrue(speed < previous, "the multiplier only slows down");
                assertTrue(speed > 1.0f);
            } else {
                assertEquals(1.0f, speed, "the burst ends after 1.0 s");
            }
            if (frame == 10) {
                assertEquals(4.0f, speed, 1.0e-4f, "halfway in, the peak has decayed halfway");
            }
            previous = speed;
        }
    }

    @Test
    void burstLengthDoesNotDependOnJumpSize() {
        assertEquals(20, framesUntilNormal(400L));
        assertEquals(20, framesUntilNormal(12000L));
    }

    @Test
    void largerJumpsBurstHarder() {
        assertEquals(7.0f, peakOf(6000L), 1.0e-4f);
        assertEquals(12.0f, peakOf(12000L), 1.0e-4f);
        assertTrue(peakOf(12000L) > peakOf(6000L));
    }

    @Test
    void jumpIsMeasuredAroundMidnight() {
        assertEquals(200L, RtTimeWarp.wrapDelta(23900L, 100L));
        assertEquals(-200L, RtTimeWarp.wrapDelta(100L, 23900L));
        assertEquals(-6000L, RtTimeWarp.wrapDelta(6000L, 0L));

        RtTimeWarp warp = new RtTimeWarp();
        Object level = new Object();
        warp.update(level, 23900L, DT);
        // Crossing midnight by ten in-game seconds is ordinary progress, not a time switch.
        assertEquals(1.0f, warp.update(level, 100L, DT));
        // A backwards /time set still starts a burst.
        float start = warp.update(level, 100L - 6000L, DT);
        assertEquals(7.0f, start, 1.0e-4f);
    }

    @Test
    void changingLevelStartsAFreshBaseline() {
        RtTimeWarp warp = new RtTimeWarp();
        Object overworld = new Object();
        Object theEnd = new Object();
        warp.update(overworld, 12000L, DT);
        assertEquals(1.0f, warp.update(theEnd, 987654L, DT),
                "a different world's clock is not a jump");
        assertEquals(1.0f, warp.update(theEnd, 987655L, DT));
    }

    private static float peakOf(long jumpTicks) {
        RtTimeWarp warp = new RtTimeWarp();
        Object level = new Object();
        warp.update(level, 0L, DT);
        return warp.update(level, jumpTicks, DT);
    }

    private static int framesUntilNormal(long jumpTicks) {
        RtTimeWarp warp = new RtTimeWarp();
        Object level = new Object();
        warp.update(level, 0L, DT);
        warp.update(level, jumpTicks, DT);
        long clock = jumpTicks;
        for (int frame = 1; frame <= 1000; frame++) {
            clock += 1L;
            if (warp.update(level, clock, DT) == 1.0f) {
                return frame;
            }
        }
        throw new AssertionError("the burst never returned to normal speed");
    }
}
