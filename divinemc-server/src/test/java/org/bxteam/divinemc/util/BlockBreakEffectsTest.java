package org.bxteam.divinemc.util;

import org.bukkit.support.environment.VanillaFeature;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@VanillaFeature
@NullMarked
class BlockBreakEffectsTest {
    private static int taken(final BlockBreakEffects.Budget budget, final int tick, final int asked, final boolean far) {
        int taken = 0;
        for (int i = 0; i < asked; i++) {
            if (budget.take(tick, 24, 4.0D, far)) {
                taken++;
            }
        }
        return taken;
    }

    @Test
    void keepsTheBurstThenTheRate() {
        final BlockBreakEffects.Budget budget = new BlockBreakEffects.Budget();
        assertEquals(24, taken(budget, 100, 260, false));
        assertEquals(0, taken(budget, 100, 260, false));
        assertEquals(4, taken(budget, 101, 260, false));
        assertEquals(24, taken(budget, 500, 260, false), "a rest gives the whole burst back, never more");
    }

    @Test
    void oneBlockAtATimeIsNeverSkipped() {
        final BlockBreakEffects.Budget budget = new BlockBreakEffects.Budget();
        for (int tick = 0; tick < 400; tick++) {
            assertEquals(1, taken(budget, tick, 1, false));
        }
    }

    @Test
    void farEffectsLeaveHalfForTheNearOnes() {
        final BlockBreakEffects.Budget budget = new BlockBreakEffects.Budget();
        assertEquals(12, taken(budget, 7, 260, true));
        assertEquals(12, taken(budget, 7, 260, false));
    }
}
