package org.bxteam.divinemc.util;

import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
class TaskSpreadTest {
    @Test
    void aHundredPluginsShareTheTicksOfASecond() {
        final TaskSpread spread = new TaskSpread();
        final int[] perTick = new int[20];
        for (int i = 0; i < 100; i++) {
            perTick[(int) spread.shift("plugin" + i, 20L)]++;
        }
        for (final int tasks : perTick) {
            assertTrue(tasks >= 3 && tasks <= 7, tasks + " tasks in one tick instead of 5");
        }
    }

    @Test
    void theTasksOfOnePluginStayInStep() {
        final TaskSpread spread = new TaskSpread();
        spread.shift("first", 20L);
        assertEquals(spread.shift("second", 20L), spread.shift("second", 20L));
    }

    @Test
    void neverAPeriodLateNorMoreThanTenSeconds() {
        final TaskSpread spread = new TaskSpread();
        for (int i = 0; i < 200; i++) {
            assertEquals(0L, spread.shift("plugin" + i, 1L));
            assertTrue(spread.shift("plugin" + i, 10L) < 10L);
            assertTrue(spread.shift("plugin" + i, 72_000L) < 200L);
        }
    }
}
