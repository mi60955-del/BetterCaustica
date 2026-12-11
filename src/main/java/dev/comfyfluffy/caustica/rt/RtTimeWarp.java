package dev.comfyfluffy.caustica.rt;

/**
 * Fast-forwards the animation clocks for a moment when the dimension's day clock jumps, which is what
 * a time-of-day command or a sleep skip looks like on the client. The speed multiplier starts at its
 * peak and decays to 1 over {@link #SECONDS}: the fastest part of the catch-up is the beginning, and a
 * half cosine eases it back to normal so the end of the burst never steps. The peak scales with the
 * size of the jump. The state is bound to the level instance, so joining a world or changing dimension
 * starts a fresh baseline instead of reading the new clock as a jump.
 */
final class RtTimeWarp {
    /** One in-game day: a jump is measured modulo this, so a whole-day jump (which keeps the same sky) is no jump. */
    static final long DAY_TICKS = 24000L;
    /**
     * Clock movement that counts as a switch. Ordinary ticking moves one tick per client tick and a frame
     * that spans several ticks still stays far below this; every time-of-day command and sleep skip is far
     * above it. The floor also absorbs a server packet that arrives after a stall.
     */
    static final long MIN_JUMP_TICKS = 400L;
    static final float MIN_PEAK = 2.0f;
    static final float MAX_PEAK = 12.0f;
    /** Wall-clock length of the burst, in seconds. */
    static final float SECONDS = 1.0f;

    private Object level;
    private long lastClockTicks;
    private float elapsed = Float.POSITIVE_INFINITY;
    private float peak = MIN_PEAK;

    /**
     * Advances the envelope by one frame and returns the multiplier this frame's animation clocks should
     * advance at. {@code level} only identifies which world the clock belongs to; {@code dtSeconds} is the
     * caller's clamped wall-clock step, so a stalled frame cannot skip the burst.
     */
    float update(Object level, long clockTicks, float dtSeconds) {
        if (level != this.level) {
            this.level = level;
            this.lastClockTicks = clockTicks;
            this.elapsed = Float.POSITIVE_INFINITY;
            return 1.0f;
        }
        long jump = Math.abs(wrapDelta(lastClockTicks, clockTicks));
        lastClockTicks = clockTicks;
        if (jump >= MIN_JUMP_TICKS) {
            float strength = Math.clamp(jump / (DAY_TICKS * 0.5f), 0.0f, 1.0f);
            peak = MIN_PEAK + (MAX_PEAK - MIN_PEAK) * strength;
            elapsed = 0.0f;
        } else if (elapsed < SECONDS) {
            elapsed = Math.min(SECONDS, elapsed + Math.max(dtSeconds, 0.0f));
        }
        if (elapsed >= SECONDS) {
            return 1.0f;
        }
        float decay = 0.5f + 0.5f * (float) Math.cos(Math.PI * (elapsed / SECONDS));
        return 1.0f + (peak - 1.0f) * decay;
    }

    /** Shortest signed distance from one unwrapped clock reading to another, in ticks. */
    static long wrapDelta(long from, long to) {
        return Math.floorMod(to - from + DAY_TICKS / 2, DAY_TICKS) - DAY_TICKS / 2;
    }
}
