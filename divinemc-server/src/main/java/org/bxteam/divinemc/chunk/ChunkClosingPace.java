package org.bxteam.divinemc.chunk;

/**
 * How many of the chunks nobody needs any more are closed in one tick: as many as fit in the time given, and always a share of those
 * waiting, so that the queue empties within seconds however many players leave at once.
 */
public final class ChunkClosingPace {
    /** With the share below, a chunk waits about two seconds at most. */
    private static final int SHARE = 40;
    private static final int AT_LEAST = 4;

    private final int atLeast;
    private final long nanos;

    public ChunkClosingPace(final int waiting, final long nanos) {
        this.atLeast = Math.max(AT_LEAST, (waiting + SHARE - 1) / SHARE);
        this.nanos = nanos;
    }

    /** Whether one more chunk is closed in this tick, after {@code closed} of them took {@code elapsed} nanoseconds. */
    public boolean another(final int closed, final long elapsed) {
        return closed < this.atLeast || elapsed < this.nanos;
    }
}
