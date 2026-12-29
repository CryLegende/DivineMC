package org.bxteam.divinemc.visibility;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;

/** The server's side of {@link HiddenBoxes}. */
@ApiStatus.Internal
public interface HiddenBoxesProvider {

    HiddenBoxesProvider INSTANCE = load();

    private static HiddenBoxesProvider load() {
        try {
            return (HiddenBoxesProvider) Class.forName("org.bxteam.divinemc.culling.ServerHiddenBoxesProvider").getConstructor().newInstance();
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("This server does not look through walls for plugins", e);
        }
    }

    @Nullable HiddenBoxes of(Plugin plugin, Player player);
}
