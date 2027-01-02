package org.bxteam.divinemc.util;

import com.mojang.logging.LogUtils;
import io.netty.channel.Channel;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;

/**
 * SkyHand: keeps the players connected while the server thread is stuck.
 * <p>
 * Everything a player receives comes from the server thread, and both the client and the proxy give up after 30 seconds
 * without a byte: a 31 second stall used to empty the server, even though it would have recovered. The watchdog thread,
 * which notices the stall, now sends each player an empty message on a channel no client knows, which clients ignore.
 * It cannot help when the whole JVM is paused, and it changes nothing to the time after which the watchdog stops the server.
 */
@NullMarked
public final class StallKeepAlive {
    private static final Logger LOGGER = LogUtils.getLogger();
    static final long FIRST_AFTER_MS = 8_000L;
    static final long EVERY_MS = 8_000L;
    private static final Packet<?> PACKET = new ClientboundCustomPayloadPacket(
        new DiscardedPayload(Identifier.fromNamespaceAndPath("divinemc", "still_here"), new byte[0]));

    private static long lastSent;

    private StallKeepAlive() {
    }

    /** Called by the watchdog thread only. */
    public static void check(final MinecraftServer server, final long lastTick, final long now) {
        if (!DivineConfig.NetworkCategory.stallKeepAlive || !due(lastTick, lastSent, now) || !server.isRunning()) {
            return;
        }
        lastSent = now;
        int players = 0;
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
            // straight to the channel: the connection's own queue may be held by the stuck thread
            final Channel channel = player.connection.connection.channel;
            if (channel != null && channel.isActive() && player.connection.connection.getPacketListener() == player.connection) {
                channel.writeAndFlush(PACKET);
                players++;
            }
        }
        if (players > 0) {
            LOGGER.warn("The server thread has been stuck for {} s: {} player(s) kept connected", (now - lastTick) / 1000L, players);
        }
    }

    static boolean due(final long lastTick, final long lastSent, final long now) {
        return lastTick != 0L && now - lastTick >= FIRST_AFTER_MS && now - lastSent >= EVERY_MS;
    }
}
