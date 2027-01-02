package org.bxteam.divinemc.util;

import com.mojang.logging.LogUtils;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * SkyHand: a packet too large for the client is left out instead of disconnecting the player.
 * <p>
 * The player used to be disconnected every time the packet was built again: an inventory or a chunk full of large books
 * locked them out for good. Without it they only miss what the packet showed, and the console names them.
 */
@NullMarked
public final class OversizedPackets {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long LOG_EVERY_NS = 1_000_000_000L;
    private static volatile long lastLog = System.nanoTime() - LOG_EVERY_NS;

    private OversizedPackets() {
    }

    /** Whether the packet was left out. Never while the client is still entering: it would wait for that packet forever. */
    public static boolean leaveOut(final @Nullable Connection connection, final String packet, final int bytes) {
        final ServerPlayer player = connection == null || !DivineConfig.NetworkCategory.leaveOutOversizedPackets ? null : connection.getPlayer();
        if (player == null) {
            return false;
        }
        final long now = System.nanoTime();
        if (now - lastLog >= LOG_EVERY_NS) {
            lastLog = now;
            LOGGER.error("Left out a packet too large for {} ({}): {}, {} bytes", player.getScoreboardName(), player.blockPosition().toShortString(), packet, bytes);
        }
        return true;
    }
}
