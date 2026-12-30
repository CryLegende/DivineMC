package org.bxteam.divinemc.util;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.NullMarked;

/**
 * What is left of an item whose drop was refused ({@code PlayerDropItemEvent} cancelled) when the inventory has no room to take it back.
 * CraftBukkit forgets it: wherever dropping is forbidden, closing a menu with a sword on the cursor and a full inventory destroyed the sword.
 */
@NullMarked
public final class RefusedDrop {
    private RefusedDrop() {
    }

    /** Lays it on the player, for them alone, the way {@code /give} lays what does not fit. */
    public static void lay(final LivingEntity player, final ItemStack rest) {
        final ItemEntity entity = new ItemEntity(player.level(), player.getX(), player.getY(), player.getZ(), CraftItemStack.asNMSCopy(rest), 0.0, 0.0, 0.0);
        entity.setNoPickUpDelay();
        entity.setTarget(player.getUUID());
        player.level().addFreshEntity(entity);
    }
}
