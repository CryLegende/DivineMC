package org.bxteam.divinemc.util;

import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * SkyHand: other players see the configured equipment slots of an invisible player as empty.
 * <p>
 * Only what other players receive changes: the slots are left out of the spawn data, sent empty once when the player
 * turns invisible, changes to them are not sent while he stays invisible, and the real items are sent once when he
 * becomes visible again. The player's own inventory, mobs and armor stands are untouched.
 */
@NullMarked
public final class InvisibleEquipment {
    private static volatile int configuredSlots;

    private InvisibleEquipment() {
    }

    /** Reads slot names (head, chest, legs, feet, mainhand, offhand, body, saddle) and returns those not recognised. */
    public static List<String> setSlots(final List<String> names) {
        int slots = 0;
        final List<String> unknown = new ArrayList<>();
        for (final String name : names) {
            final EquipmentSlot slot = bySerializedName(name.trim().toLowerCase(Locale.ROOT));
            if (slot == null) {
                unknown.add(name);
            } else {
                slots |= 1 << slot.ordinal();
            }
        }
        configuredSlots = slots;
        return unknown;
    }

    private static @Nullable EquipmentSlot bySerializedName(final String name) {
        for (final EquipmentSlot slot : EquipmentSlot.VALUES) {
            if (slot.getSerializedName().equals(name)) {
                return slot;
            }
        }
        return null;
    }

    /** Bits (by {@link EquipmentSlot#ordinal()}) of the slots other players must see empty on this entity right now. */
    public static int hiddenSlots(final Entity entity) {
        return DivineConfig.NetworkCategory.invisibleEquipmentEnabled && entity instanceof ServerPlayer && entity.isInvisible()
            ? configuredSlots
            : 0;
    }

    public static boolean isHidden(final int hiddenSlots, final EquipmentSlot slot) {
        return (hiddenSlots & 1 << slot.ordinal()) != 0;
    }

    /** Removes the hidden slots from an equipment change about to be sent to other players; true when nothing is left. */
    public static boolean dropHidden(final LivingEntity entity, final List<Pair<EquipmentSlot, ItemStack>> items) {
        final int hidden = hiddenSlots(entity);
        if (hidden == 0) {
            return false;
        }
        items.removeIf(item -> isHidden(hidden, item.getFirst()));
        return items.isEmpty();
    }

    /**
     * Sends the slots hidden since {@code sentHidden} as empty and the ones visible again as their real item.
     * Returns the hidden slots now applied for the players tracking the entity.
     */
    public static int sendChanges(final Entity entity, final int sentHidden, final ServerEntity.Synchronizer synchronizer) {
        final int hidden = hiddenSlots(entity);
        if (hidden == sentHidden) {
            return sentHidden;
        }

        final LivingEntity living = (LivingEntity) entity;
        List<Pair<EquipmentSlot, ItemStack>> items = null;
        for (final EquipmentSlot slot : EquipmentSlot.VALUES) {
            final boolean hiddenNow = isHidden(hidden, slot);
            if (hiddenNow == isHidden(sentHidden, slot)) {
                continue;
            }
            final ItemStack real = living.getItemBySlot(slot);
            if (real.isEmpty()) {
                continue;
            }
            if (items == null) {
                items = new ArrayList<>(6);
            }
            items.add(Pair.of(slot, hiddenNow ? ItemStack.EMPTY : real.copy()));
        }
        if (items != null) {
            synchronizer.sendToTrackingPlayers(new ClientboundSetEquipmentPacket(entity.getId(), items, true));
        }
        return hidden;
    }
}
