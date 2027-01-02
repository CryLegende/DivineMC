package org.bxteam.divinemc.util;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.phys.Vec3;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;

/**
 * SkyHand: caps how many "a block broke" effects one player receives at once.
 * <p>
 * The client turns each of them into up to 64 colliding particles and a sound, whatever its particle setting is. A farm
 * that breaks 260 plants in one tick makes 16 640 particles and drops a small computer's slowest frames from 17 to 35 ms.
 * Past a few dozen at once nobody can tell them apart. Blocks still change and drop as usual: only the effect is skipped.
 */
@NullMarked
public final class BlockBreakEffects {
    /** Beyond this distance, effects only get the first half of the budget, so that the ones nearby are never the ones skipped. */
    static final double FAR_SQUARED = 24.0D * 24.0D;

    private BlockBreakEffects() {
    }

    public static boolean allow(final Budget budget, final Packet<?> packet, final Vec3 viewer) {
        if (!(packet instanceof ClientboundLevelEventPacket event)
            || event.getType() != LevelEvent.PARTICLES_AND_SOUND_DESTROY_BLOCK && event.getType() != LevelEvent.PARTICLES_DESTROY_BLOCK) {
            return true;
        }
        final BlockPos pos = event.getPos();
        return budget.take(MinecraftServer.currentTick, DivineConfig.NetworkCategory.blockBreakEffectsBurst,
            DivineConfig.NetworkCategory.blockBreakEffectsPerSecond / 20.0D, pos.distToCenterSqr(viewer) > FAR_SQUARED);
    }

    /** One per connection. Locked: the worlds and regions around a player may send from different threads. */
    public static final class Budget {
        private double left = Double.NaN;
        private int lastTick;

        synchronized boolean take(final int tick, final int burst, final double perTick, final boolean far) {
            if (Double.isNaN(this.left)) {
                this.left = burst;
            } else {
                this.left = Math.min(burst, this.left + Math.max(0, tick - this.lastTick) * perTick);
            }
            this.lastTick = tick;
            if (this.left < (far ? 1.0D + burst / 2.0D : 1.0D)) {
                return false;
            }
            this.left--;
            return true;
        }
    }
}
