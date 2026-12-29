package org.bxteam.divinemc.culling;

import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bxteam.divinemc.config.DivineConfig;
import org.bxteam.divinemc.visibility.HiddenBoxes;
import org.bxteam.divinemc.visibility.HiddenBoxesProvider;
import org.jspecify.annotations.Nullable;

public final class ServerHiddenBoxesProvider implements HiddenBoxesProvider {
    @Override
    public @Nullable HiddenBoxes of(final Plugin plugin, final Player player) {
        if (!DivineConfig.NetworkCategory.raytraceCullingEnabled || !(player instanceof final CraftPlayer craftPlayer)) {
            return null;
        }
        final ServerPlayer handle = craftPlayer.getHandle();
        return handle.isRealPlayer && !handle.hasDisconnected() && !handle.isRemoved() ? EntityCullingManager.trackerOf(handle).watchedBy(plugin) : null;
    }
}
