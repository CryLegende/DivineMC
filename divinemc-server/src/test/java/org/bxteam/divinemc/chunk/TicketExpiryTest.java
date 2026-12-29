package org.bxteam.divinemc.chunk;

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** SkyHand: counted down every few ticks, a chunk ticket still lasts its whole time, whenever it is added, and little more. */
@VanillaFeature
class TicketExpiryTest {
    @Test
    void neverLessThanItsTime() {
        final long step = ChunkHolderManager.SKYHAND$EXPIRE_TICKS;
        for (int timeout = 1; timeout <= 700; timeout++) {
            for (int addedAt = 0; addedAt < step; addedAt++) {
                final Ticket ticket = new Ticket(TicketType.UNKNOWN, 33, ChunkHolderManager.skyhand$firstDelay(timeout));
                int tick = addedAt;
                do {
                    tick++;
                } while (tick % step != 0L || !ChunkHolderManager.tickTicket(ticket));
                final int lasted = tick - addedAt;
                final int asked = timeout;
                assertTrue(lasted >= asked && lasted <= asked + 2 * step - 2, () -> "a ticket of " + asked + " ticks lasted " + lasted);
            }
        }
    }
}
