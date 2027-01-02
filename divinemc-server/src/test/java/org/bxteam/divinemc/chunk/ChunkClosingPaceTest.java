package org.bxteam.divinemc.chunk;

import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
class ChunkClosingPaceTest {
    /** Ticks until all the chunks are closed, each of them taking {@code cost} nanoseconds. */
    private static int ticks(final int chunks, final long cost, final long nanos) {
        int waiting = chunks;
        int ticks = 0;
        while (waiting > 0) {
            final ChunkClosingPace pace = new ChunkClosingPace(waiting, nanos);
            int closed = 0;
            while (waiting > 0 && pace.another(closed, closed * cost)) {
                closed++;
                waiting--;
            }
            ticks++;
        }
        return ticks;
    }

    @Test
    void aPlayerWhoLeavesTakesHalfASecond() {
        final int ticks = ticks(361, 30_000L, 1_000_000L); // 11 ms in one go
        assertTrue(ticks >= 8 && ticks <= 12, ticks + " ticks");
    }

    @Test
    void theQueueEmptiesEvenWhenClosingIsSlow() {
        assertTrue(ticks(5_000, 1_000_000L, 1_000_000L) < 300);
        assertEquals(1, ticks(4, 50_000_000L, 1_000_000L));
    }

    @Test
    void withoutALimitEverythingClosesAtOnce() {
        assertEquals(1, ticks(5_000, 1_000_000L, Long.MAX_VALUE));
    }
}
