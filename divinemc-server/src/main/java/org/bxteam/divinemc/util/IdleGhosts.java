package org.bxteam.divinemc.util;

import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;

/**
 * SkyHand: idle players inside configured zones stop being sent to the other players.
 * <p>
 * A player whose own input (movement, rotation, clicks, chat, commands, inventory...) has been idle for
 * {@code idle-seconds} while standing in one of the zones becomes a ghost: other players stop tracking him (their client
 * despawns him, so they get none of his moves, data or equipment), the sounds he makes are not sent to them, and he
 * neither pushes nor gets pushed. He stays in the tab list. Players with {@value #SEE_PERMISSION} still see and hear
 * him. Any input or leaving the zones brings him back on the next tracker tick.
 * <p>
 * State is written on the player's own tick thread and read by entity trackers and sound broadcasts on others.
 */
@NullMarked
public final class IdleGhosts {
    public static final String SEE_PERMISSION = "divinemc.idle-ghost.see";
    private static final int PERMISSION_CHECK_TICKS = 40;

    private static volatile Zone[] zones = new Zone[0];

    private IdleGhosts() {
    }

    /** A box of whole blocks, both corners included (like a WorldGuard region). */
    public record Zone(String world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public static Zone of(final String world, final int x1, final int y1, final int z1, final int x2, final int y2, final int z2) {
            return new Zone(world, Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2), Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2));
        }

        boolean contains(final String world, final int x, final int y, final int z) {
            return x >= this.minX && x <= this.maxX && y >= this.minY && y <= this.maxY && z >= this.minZ && z <= this.maxZ
                && this.world.equals(world);
        }
    }

    /** One per player. */
    public static final class State {
        private long lastInputMillis = Util.getMillis();
        private volatile boolean ghost;
        private volatile boolean seesGhosts;
        private int permissionCheckIn;
    }

    public static void setZones(final List<Zone> list) {
        zones = list.toArray(new Zone[0]);
    }

    /** The player did something himself: he is visible again before the next tracker tick. */
    public static void onInput(final ServerPlayer player) {
        final State state = player.skyhand$idleGhost;
        state.lastInputMillis = Util.getMillis();
        if (state.ghost) {
            state.ghost = false;
        }
    }

    public static void tickPlayer(final ServerPlayer player) {
        final State state = player.skyhand$idleGhost;
        if (!DivineConfig.NetworkCategory.idleGhostsEnabled) {
            if (state.ghost) {
                state.ghost = false;
            }
            state.permissionCheckIn = 0;
            return;
        }

        if (--state.permissionCheckIn <= 0) {
            state.permissionCheckIn = PERMISSION_CHECK_TICKS;
            state.seesGhosts = player.getBukkitEntity().hasPermission(SEE_PERMISSION);
        }

        final boolean ghost = Util.getMillis() - state.lastInputMillis >= DivineConfig.NetworkCategory.idleGhostsIdleMillis
            && player.isAlive() && !player.isSpectator() && !player.isSleeping() && !player.isPassenger() && !player.isVehicle()
            && inZone(player);
        if (ghost != state.ghost) {
            state.ghost = ghost;
        }
    }

    private static boolean inZone(final ServerPlayer player) {
        final Zone[] zones = IdleGhosts.zones;
        if (zones.length == 0) {
            return false;
        }

        final String world = player.level().bukkitName;
        final int x = Mth.floor(player.getX());
        final int y = Mth.floor(player.getY());
        final int z = Mth.floor(player.getZ());
        for (final Zone zone : zones) {
            if (zone.contains(world, x, y, z)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code viewer} must not see or hear {@code entity}. */
    public static boolean hides(final ServerPlayer viewer, final Entity entity) {
        return entity instanceof ServerPlayer player && player.skyhand$idleGhost.ghost && !viewer.skyhand$idleGhost.seesGhosts
            && DivineConfig.NetworkCategory.idleGhostsEnabled;
    }

    public static boolean isGhost(final ServerPlayer player) {
        return player.skyhand$idleGhost.ghost && DivineConfig.NetworkCategory.idleGhostsEnabled;
    }
}
