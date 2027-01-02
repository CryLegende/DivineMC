package org.bxteam.divinemc.util;

import org.bukkit.support.environment.VanillaFeature;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
@NullMarked
class StallKeepAliveTest {
    @Test
    void onlyDuringAStallAndNeverThirtySecondsApart() {
        assertFalse(StallKeepAlive.due(0L, 0L, 1_000_000L), "not started");
        assertFalse(StallKeepAlive.due(1_000_000L, 0L, 1_003_000L), "a slow tick is not a stall");
        long last = 0L;
        int sent = 0;
        for (long now = 1_000_000L; now <= 1_055_000L; now += 1_000L) {
            if (StallKeepAlive.due(1_000_000L, last, now)) {
                assertTrue(now - Math.max(1_000_000L, last) < 15_000L);
                last = now;
                sent++;
            }
        }
        assertTrue(sent >= 5);
    }
}
